package crow.build.daemon

import crow.build.android.AndroidBuildPipeline
import crow.build.android.BuildCancellation
import crow.build.android.BuildCancelledException
import crow.build.android.K2BuildCompiler
import crow.build.android.TestRunner
import crow.build.headless.HeadlessSessionManager
import crow.build.headless.PreviewRunner
import crow.build.live.Tier2HotReloadService
import crow.build.resolve.ResolvedGraphCache
import crow.codegen.manifest.ConfigNode
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

private class RefCountedLock {
    val lock = ReentrantLock()
    var refs: Int = 0
}

/**
 * What every RPC handler shares: the warm compiler and the runners built on it, one lock per
 * project and the heavy-job gate on small machines.
 */
internal class DaemonServices(val config: CrowDaemonConfig, val isRunning: () -> Boolean) {
    val k2Compiler = K2BuildCompiler()
    val resolvedGraphCache = ResolvedGraphCache()
    val androidPipeline = AndroidBuildPipeline(k2Compiler).apply { graphCache = resolvedGraphCache }
    val testRunner = TestRunner(k2Compiler).apply { graphCache = resolvedGraphCache }
    val previewRunner = PreviewRunner(k2Compiler).apply { graphCache = resolvedGraphCache }
    val headlessSessionManager =
        HeadlessSessionManager(k2Compiler).apply { graphCache = resolvedGraphCache }
    val hotReloadService = Tier2HotReloadService().apply { graphCache = resolvedGraphCache }

    /** Active memory profile (injectable for deterministic small-machine tests). */
    var memoryProfile: ResolvedMemoryProfile = MemoryProfile.current()

    /**
     * Runs before forking a heavy JVM (test/preview/R8/bundletool) or exiting on idle, so running
     * headless sessions are checkpointed and stopped first.
     */
    var onCheckpointHeadlessSessions: () -> Unit = { headlessSessionManager.checkpointAll() }

    private val heavyJobLock = ReentrantLock()
    private val projectLocks = ConcurrentHashMap<String, RefCountedLock>()

    /** Current number of live per-project locks. */
    val projectLockCount: Int
        get() = projectLocks.size

    fun <T> withHeavyJob(forksJvm: Boolean, block: () -> T): T {
        if (!memoryProfile.isSmall) {
            return block()
        }
        heavyJobLock.lock()
        try {
            if (forksJvm) {
                try {
                    onCheckpointHeadlessSessions()
                } catch (_: Throwable) {
                    // Best-effort checkpoint before forking a heavy JVM.
                }
            }
            return block()
        } finally {
            heavyJobLock.unlock()
            System.gc()
        }
    }

    fun <T> withProjectLock(projectDir: File, block: () -> T): T {
        val key = runCatching { projectDir.canonicalPath }.getOrElse { projectDir.absolutePath }
        var holder: RefCountedLock? = null
        projectLocks.compute(key) { _, existing ->
            val e = existing ?: RefCountedLock()
            e.refs++
            holder = e
            e
        }
        val refLock = checkNotNull(holder)
        var locked = false
        return try {
            BuildCancellation.checkCancelled()
            try {
                refLock.lock.lockInterruptibly()
                locked = true
            } catch (e: InterruptedException) {
                if (BuildCancellation.isCancelled()) {
                    throw BuildCancelledException()
                }
                Thread.currentThread().interrupt()
                throw e
            }
            BuildCancellation.checkCancelled()
            block()
        } finally {
            if (locked) refLock.lock.unlock()
            projectLocks.compute(key) { _, existing ->
                if (existing === refLock) {
                    existing.refs--
                    if (existing.refs <= 0) null else existing
                } else {
                    existing
                }
            }
        }
    }

    fun resolveUseHeadlessRuntime(params: ConfigNode.ObjectNode, projectDir: File): Boolean {
        val raw =
            (strParam(params, "deviceTarget") ?: strParam(params, "runtimeTarget"))
                ?.trim()
                ?.lowercase()
        return when {
            raw == "headless" -> true
            raw == "device" -> false
            !raw.isNullOrEmpty() -> false
            "host" in params.entries || "port" in params.entries -> false
            else -> headlessSessionManager.hasSessionFor(projectDir)
        }
    }
}
