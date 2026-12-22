package crow.build.headless

import crow.build.android.AndroidSdkLocator
import crow.build.android.BuildFingerprint
import crow.build.android.BuildProgressEvent
import crow.build.android.K2BuildCompiler
import crow.build.android.SourceLayout
import crow.build.android.clientEnvLookup
import crow.build.android.hostTestLibraries
import crow.build.daemon.MemoryProfile
import crow.build.resolve.CrowLock
import crow.build.resolve.MavenResolver
import crow.build.resolve.ResolutionQuery
import crow.build.resolve.ResolvedGraph
import crow.build.resolve.ResolvedGraphCache
import crow.codegen.app.AppSource
import crow.codegen.app.CrowConfigGenerator
import crow.codegen.app.findCrowAppPlanOrNull
import crow.codegen.app.generateCrowActivityKotlin
import crow.codegen.app.generateCrowApplicationKotlin
import crow.codegen.manifest.CrowManifest
import crow.codegen.manifest.DependencySpec
import crow.codegen.manifest.ManifestLoader
import crow.codegen.routes.RouteSource
import crow.codegen.routes.generateRoutes
import crow.live.CompileDiagnostic
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.withLock

/** Options for launching or configuring a `crow dev --headless` session (`AGENTIC-CLOUD.md §5.1`). */
public data class HeadlessSessionOptions(
    public val sessionId: String = "default",
    public val profile: HeadlessDeviceProfile = HeadlessDeviceProfile.resolve(),
    public val activityClass: String? = null,
    public val permissions: List<String> = emptyList(),
    public val locked: Boolean = false,
    public val androidSdkDir: File? = null,
    public val cacheDir: File = MavenResolver.defaultCacheDir(),
    public val crowHome: File = defaultCrowHome(),
    public val crowCompilerPluginJar: File? = K2BuildCompiler.findCrowCompilerPluginJar(),
    public val extraClasspath: List<File> = emptyList(),
    public val env: Map<String, String> = emptyMap(),
) {
    public companion object {
        /** Resolves `$CROW_HOME` or `~/.crow`. */
        public fun defaultCrowHome(): File {
            val envHome = System.getenv("CROW_HOME")?.trim()?.takeIf { it.isNotEmpty() }
            if (envHome != null) return File(envHome)
            return File(System.getProperty("user.home", "."), ".crow")
        }
    }
}

/** Public summary of a managed headless device session. */
public data class HeadlessSessionSummary(
    public val ok: Boolean,
    public val sessionId: String,
    public val projectDir: String,
    public val status: HeadlessSessionStatus,
    public val pid: Long? = null,
    public val socketPath: String? = null,
    public val activity: String? = null,
    public val applicationId: String? = null,
    public val device: String? = null,
    public val widthDp: Int? = null,
    public val heightDp: Int? = null,
    public val density: Float? = null,
    public val darkTheme: Boolean = false,
    public val locale: String = "en-US",
    public val fontScale: Float = 1.0f,
    public val clockFrozen: Boolean = false,
    public val restoredFromCheckpoint: Boolean = false,
    public val restoreWarning: String? = null,
    public val fidelityNotice: String = FIDELITY_NOTICE,
    public val crash: Map<String, Any?>? = null,
    public val diagnostics: List<CompileDiagnostic> = emptyList(),
    public val errorMessage: String? = null,
) {
    public companion object {
        /** Fidelity contract displayed when starting `crow dev --headless` (`AGENTIC-CLOUD.md §5.1`). */
        public const val FIDELITY_NOTICE: String =
            "Headless Android 15 session (Skia native graphics): verifies layout, semantics, state, hot reload, persistence, and screenshots; real GPU shaders, camera, BLE, push, and OS system sheets still require a phone or emulator."
    }
}

/** Result of a headless hot reload (`crow_hot_reload` / `crow reload` targeting headless). */
public data class HeadlessHotReloadOutcome(
    public val ok: Boolean,
    public val reloadedVia: String,
    public val resourceChanged: Boolean = false,
    public val needsRestart: Boolean = false,
    public val rawAgentReport: String? = null,
    public val diagnostics: List<CompileDiagnostic> = emptyList(),
    public val errorMessage: String? = null,
)

/**
 * Runs [action] for every item at the same time and returns when all are done; one that throws
 * doesn't affect the others. The daemon's exit takes as long as its slowest worker, not the sum:
 * `crow daemon restart` is waiting for it.
 */
internal fun <T> forEachAtOnce(items: List<T>, action: (T) -> Unit) {
    items
        .map { item ->
            Thread({ runCatching { action(item) } }, "crow-headless-stop").apply { start() }
        }
        .forEach { it.join() }
}

/**
 * Manages long-lived `crow dev --headless` Robolectric SDK 35 worker processes inside `crow-daemon`
 * (`AGENTIC-CLOUD.md §5.1–§5.2`).
 *
 * Responsibilities:
 * - Compiles the project with `hotReload = true` and builds cached Android resources via
 *   [TestResourcesBuilder].
 * - Launches each session in an isolated forked JVM communicating over a daemon-private Unix domain
 *   socket authenticated by a per-session random token.
 * - Supports checkpointing (on daemon idle or before heavy jobs in the `small` profile) and
 *   transparent auto-resume on the next runtime command.
 * - Routes Kotlin-only edits to `CMD_RELOAD_CLASSES` (`HidingParentClassLoader` generations) and
 *   resource/manifest edits through checkpoint -> rebuild -> restore keeping persisted app state.
 */
public class HeadlessSessionManager(
    private val k2Compiler: K2BuildCompiler = K2BuildCompiler(),
) : AutoCloseable {
    internal var graphCache: ResolvedGraphCache = ResolvedGraphCache()
    internal var startNoProgressTimeoutMs: Long = DEFAULT_START_NO_PROGRESS_TIMEOUT_MS
    internal var startMaxTimeoutMs: Long = DEFAULT_START_MAX_TIMEOUT_MS
    internal var workerProcessLauncher: ((cmd: List<String>, workDir: File) -> Process)? = null
    internal var cdsEnabled: Boolean = true
    internal var cdsArchiveOverride: File? = null
    internal var lastCdsReused: Boolean = false
        private set
    internal var lastCdsArchiveFile: File? = null
        private set
    internal var lastCompileCacheHit: Boolean = false
        private set
    internal var hotReloadWarmupEnabled: Boolean = true
    internal var hotReloadWarmupPasses: Int? = null
    internal var hotReloadWarmupIdleMs: Long = DEFAULT_HOT_RELOAD_WARMUP_IDLE_MS
    internal var availableProcessorsProvider: () -> Int = { Runtime.getRuntime().availableProcessors() }
    internal var warmupClockNanos: () -> Long = System::nanoTime
    internal var warmupAwait: (Condition, Long) -> Unit = { condition, timeoutMs ->
        if (timeoutMs <= 0L) {
            condition.await()
        } else {
            condition.await(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    private val closed = AtomicBoolean(false)
    private val k2WarmupCompletedPasses = AtomicInteger(0)
    private val warmupInFlight = AtomicBoolean(false)
    private val warmupCancelRequested = AtomicBoolean(false)
    private val warmupDoneLatch = AtomicReference<CountDownLatch?>(null)
    private val warmupThread = AtomicReference<Thread?>(null)
    private val warmupLock = ReentrantLock()
    private val warmupCondition: Condition = warmupLock.newCondition()
    private var inFlightToolCalls: Int = 0
    private var lastToolCallEndedNanos: Long = 0L

    /** Returns how many background K2 warm-up passes have finished in this manager. */
    internal fun completedWarmupPasses(): Int = k2WarmupCompletedPasses.get()

    /** Returns `true` if a background warm-up thread is currently active (waiting or compiling). */
    internal fun isWarmupInFlight(): Boolean = warmupInFlight.get()

    /** Returns the current background warm-up thread, if one is active (used by tests). */
    internal fun activeWarmupThread(): Thread? = warmupThread.get()

    /**
     * Number of background K2 warm-up passes to run on this host.
     *
     * On single-core machines (`availableProcessors <= 1`), background K2 compilation competes with
     * interactive session tool calls on the sole CPU while incremental Kotlin compilation already
     * keeps reloads cheap, so warm-up defaults to 0 passes. Multi-core hosts keep the 4-pass
     * default so the first real hot reload stays warm.
     */
    internal fun effectiveWarmupPasses(): Int {
        if (!hotReloadWarmupEnabled) return 0
        val explicit = hotReloadWarmupPasses
        if (explicit != null) return explicit.coerceAtLeast(0)
        if (availableProcessorsProvider() <= 1) return 0
        return DEFAULT_HOT_RELOAD_WARMUP_PASSES
    }

    /** Records start of a tool call so warm-up never starts a pass while a call is in flight. */
    internal fun onToolCallStarted() {
        warmupLock.withLock {
            inFlightToolCalls++
            warmupCondition.signalAll()
        }
    }

    /** Records completion of a tool call and resets the idle window before the next warm-up pass. */
    internal fun onToolCallFinished() {
        warmupLock.withLock {
            if (inFlightToolCalls > 0) inFlightToolCalls--
            lastToolCallEndedNanos = warmupClockNanos()
            warmupCondition.signalAll()
        }
    }

    /** Wakes any warm-up thread waiting on idle time (used by deterministic fake-clock tests). */
    internal fun notifyWarmupStateChanged() {
        warmupLock.withLock {
            warmupCondition.signalAll()
        }
    }

    /** Cancels background warm-up and immediately wakes any thread waiting for idle time. */
    internal fun cancelHotReloadWarmup() {
        warmupCancelRequested.set(true)
        warmupLock.withLock {
            warmupCondition.signalAll()
        }
    }

    private inline fun <T> trackToolCall(block: () -> T): T {
        onToolCallStarted()
        try {
            return block()
        } finally {
            onToolCallFinished()
        }
    }

    /** Waits for any in-flight background hot-reload warm-up thread to finish (used by tests). */
    internal fun awaitHotReloadWarmup(timeoutMs: Long = 30_000L): Boolean {
        val latch = warmupDoneLatch.get() ?: return true
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    internal data class WorkerStartWaitResult(
        val readyPayload: Map<String, Any?>?,
        val lastPhase: String,
        val errorMessage: String?,
        val outputTail: StringBuilder,
        val readerThread: Thread,
    )

    private class ManagedSession(
        val sessionId: String,
        val projectDir: File,
        val sessionDir: File,
        var options: HeadlessSessionOptions,
        var profile: HeadlessDeviceProfile,
        var process: Process?,
        var socketPath: Path?,
        var authToken: String?,
        var status: HeadlessSessionStatus,
        var activity: String?,
        var applicationId: String?,
        var mainClassesDir: File,
        var resourceFingerprint: String,
        var classHashes: Map<String, String>,
        var workerClasspath: List<File>,
        var offlineSdkDir: File,
        var mergedManifest: File,
        var clockFrozen: Boolean = false,
        var restoredFromCheckpoint: Boolean = false,
        var restoreWarning: String? = null,
        var crash: Map<String, Any?>? = null,
        val outputTail: StringBuilder = StringBuilder(),
        var outputReaderThread: Thread? = null,
        var cdsCanonicalArchive: File? = null,
        var cdsStagingArchive: File? = null,
        var moduleName: String = "",
        var jvmTarget: Int = 17,
        var compileClasspath: List<File> = emptyList(),
        var routesEnabled: Boolean = false,
        var sessionBuildDir: File? = null,
        var sourceLayout: SourceLayout? = null,
    )

    private val sessions = ConcurrentHashMap<String, ManagedSession>()
    private val projectLocks = ConcurrentHashMap<String, Any>()

    private fun lockFor(projectDir: File): Any =
        projectLocks.computeIfAbsent(projectDir.canonicalPath) { Any() }

    /** Returns `true` if any headless session worker is currently running. */
    public fun hasRunningSession(): Boolean =
        sessions.values.any { it.status == HeadlessSessionStatus.RUNNING && it.process?.isAlive == true }

    /** Returns `true` if [projectDir] currently has a running or checkpointed headless session. */
    public fun hasSessionFor(projectDir: File): Boolean {
        val key = projectDir.canonicalPath
        val existing = sessions[key]
        if (existing != null && existing.status != HeadlessSessionStatus.STOPPED) return true
        val diskMeta = File(projectDir.canonicalFile, ".crow/build/headless/sessions/default/session.json")
        if (!diskMeta.isFile) return false
        val parsed = runCatching { WorkerJson.parseObject(diskMeta.readText()) }.getOrNull() ?: return false
        return parsed["status"] == HeadlessSessionStatus.CHECKPOINTED.wireName
    }

    /** Lists all tracked sessions across projects. */
    public fun listSessions(): List<HeadlessSessionSummary> =
        sessions.values.map { summarize(refreshState(it)) }

    /**
     * Starts a headless session for [projectDir] (or returns/resumes the existing one).
     *
     * When [restart] is `true`, any existing running session is stopped first (keeping or wiping
     * `app-data/` according to [wipeData]).
     */
    public fun startOrResume(
        projectDir: File,
        options: HeadlessSessionOptions = HeadlessSessionOptions(),
        restart: Boolean = false,
        wipeData: Boolean = false,
        onProgress: (BuildProgressEvent) -> Unit = {},
    ): HeadlessSessionSummary =
        trackToolCall {
            val canonicalDir = projectDir.canonicalFile
            synchronized(lockFor(canonicalDir)) {
                val key = canonicalDir.path
                val existing = sessions[key]?.let(::refreshState)
                if (
                    existing != null &&
                        !restart &&
                        existing.status == HeadlessSessionStatus.RUNNING &&
                        existing.process?.isAlive == true &&
                        existing.profile == options.profile
                ) {
                    return@trackToolCall summarize(existing)
                }
                if (existing != null && existing.process?.isAlive == true) {
                    stopWorkerProcess(existing, graceful = true)
                }

                val sessionDir =
                    File(canonicalDir, ".crow/build/headless/sessions/${options.sessionId}")
                if (wipeData && sessionDir.exists()) {
                    sessionDir.deleteRecursively()
                }
                sessionDir.mkdirs()

                val compiled =
                    compileProjectForHeadless(canonicalDir, options, onProgress)
                        ?: return@trackToolCall HeadlessSessionSummary(
                            ok = false,
                            sessionId = options.sessionId,
                            projectDir = canonicalDir.path,
                            status = HeadlessSessionStatus.STOPPED,
                            errorMessage = "No Kotlin source files found in ${canonicalDir.path}",
                        )
                if (!compiled.ok) {
                    return@trackToolCall HeadlessSessionSummary(
                        ok = false,
                        sessionId = options.sessionId,
                        projectDir = canonicalDir.path,
                        status = HeadlessSessionStatus.STOPPED,
                        diagnostics = compiled.diagnostics,
                        errorMessage = compiled.errorMessage,
                    )
                }

                launchWorkerLocked(
                    canonicalDir = canonicalDir,
                    sessionDir = sessionDir,
                    options = options,
                    compiled = compiled,
                    onProgress = onProgress,
                )
            }
        }

    /** Checkpoints the running headless session for [projectDir], if any. */
    public fun checkpoint(projectDir: File): HeadlessSessionSummary? {
        val canonicalDir = projectDir.canonicalFile
        synchronized(lockFor(canonicalDir)) {
            val s = sessions[canonicalDir.path]?.let(::refreshState) ?: return null
            if (s.status != HeadlessSessionStatus.RUNNING || s.process?.isAlive != true) {
                return summarize(s)
            }
            checkpointLocked(s)
            return summarize(s)
        }
    }

    /** Checkpoints every currently running headless session across all projects. */
    public fun checkpointAll() {
        for ((_, session) in sessions) {
            synchronized(lockFor(session.projectDir)) {
                val refreshed = refreshState(session)
                if (refreshed.status == HeadlessSessionStatus.RUNNING && refreshed.process?.isAlive == true) {
                    runCatching { checkpointLocked(refreshed) }
                }
            }
        }
    }

    /** Stops the headless session for [projectDir] (optionally wiping persisted app data). */
    public fun stop(projectDir: File, wipeData: Boolean = false): HeadlessSessionSummary? {
        val canonicalDir = projectDir.canonicalFile
        synchronized(lockFor(canonicalDir)) {
            val s = sessions.remove(canonicalDir.path)
            if (s != null) {
                if (sessions.isEmpty()) cancelHotReloadWarmup()
                stopWorkerProcess(s, graceful = true)
                s.status = HeadlessSessionStatus.STOPPED
                if (wipeData && s.sessionDir.exists()) s.sessionDir.deleteRecursively()
                return summarize(s)
            }
            if (wipeData) {
                val dir = File(canonicalDir, ".crow/build/headless/sessions/default")
                if (dir.exists()) dir.deleteRecursively()
            }
            return null
        }
    }

    /** Returns current status for [projectDir] without waking a checkpointed session. */
    public fun status(projectDir: File): HeadlessSessionSummary =
        trackToolCall {
            val canonicalDir = projectDir.canonicalFile
            synchronized(lockFor(canonicalDir)) {
                val s = sessions[canonicalDir.path]?.let(::refreshState)
                if (s != null) {
                    val sockPath = s.socketPath
                    val token = s.authToken
                    if (s.status == HeadlessSessionStatus.RUNNING && sockPath != null && token != null) {
                        val live =
                            runCatching {
                                HeadlessSessionSocket.sendControl(
                                    sockPath,
                                    token,
                                    mapOf("cmd" to "status"),
                                )
                            }
                                .getOrNull()
                        if (live != null && live["ok"] == true) {
                            s.clockFrozen = (live["clockFrozen"] as? Boolean) ?: s.clockFrozen
                            // WorkerJson always decodes JSON objects with String keys.
                            @Suppress("UNCHECKED_CAST")
                            val crashMap = live["crash"] as? Map<String, Any?>
                            if (crashMap != null) {
                                s.crash = crashMap
                                s.status = HeadlessSessionStatus.CRASHED
                            }
                        }
                    }
                    return@trackToolCall summarize(s)
                }
                val diskMeta = File(canonicalDir, ".crow/build/headless/sessions/default/session.json")
                if (diskMeta.isFile) {
                    val m = runCatching { WorkerJson.parseObject(diskMeta.readText()) }.getOrNull()
                    if (m != null) {
                        val st =
                            HeadlessSessionStatus.entries.firstOrNull { it.wireName == m["status"] }
                                ?: HeadlessSessionStatus.CHECKPOINTED
                        return@trackToolCall HeadlessSessionSummary(
                            ok = st != HeadlessSessionStatus.CRASHED,
                            sessionId = (m["sessionId"] as? String) ?: "default",
                            projectDir = canonicalDir.path,
                            status = st,
                            activity = m["activity"] as? String,
                            applicationId = m["applicationId"] as? String,
                            device = m["device"] as? String,
                            widthDp = (m["widthDp"] as? Number)?.toInt(),
                            heightDp = (m["heightDp"] as? Number)?.toInt(),
                            density = (m["density"] as? Number)?.toFloat(),
                            darkTheme = (m["darkTheme"] as? Boolean) ?: false,
                            locale = (m["locale"] as? String) ?: "en-US",
                            fontScale = (m["fontScale"] as? Number)?.toFloat() ?: 1.0f,
                        )
                    }
                }
                HeadlessSessionSummary(
                    ok = false,
                    sessionId = "default",
                    projectDir = canonicalDir.path,
                    status = HeadlessSessionStatus.STOPPED,
                    errorMessage = "No headless session exists for ${canonicalDir.path}. Start one with 'crow dev --headless' or crow_session(action=\"start\").",
                )
            }
        }

    /**
     * Recompiles [projectDir] and hot-reloads the running headless session:
     * - Kotlin-only changes use `CMD_RELOAD_CLASSES` over `HidingParentClassLoader` keeping UI state.
     * - Resource / `AndroidManifest.xml` changes (or `needsRestart: true`) checkpoint, rebuild, and
     *   restart the worker restoring `app-data/` + `state.parcel`.
     */
    public fun hotReload(
        projectDir: File,
        options: HeadlessSessionOptions? = null,
        onProgress: (BuildProgressEvent) -> Unit = {},
    ): HeadlessHotReloadOutcome =
        trackToolCall {
            val canonicalDir = projectDir.canonicalFile
            synchronized(lockFor(canonicalDir)) {
                val active = ensureRunningLocked(canonicalDir, options)
                    ?: return@trackToolCall HeadlessHotReloadOutcome(
                        ok = false,
                        reloadedVia = "none",
                        errorMessage = "No headless session running for ${canonicalDir.path}",
                    )
                val effectiveOptions = options ?: active.options
                // Yield any background K2 warm-up immediately so the real reload never waits behind extra passes.
                cancelHotReloadWarmup()
                val compiled =
                    compileProjectForHeadless(canonicalDir, effectiveOptions, onProgress)
                        ?: return@trackToolCall HeadlessHotReloadOutcome(
                            ok = false,
                            reloadedVia = "none",
                            errorMessage = "No Kotlin source files found in ${canonicalDir.path}",
                        )
                if (!compiled.ok) {
                    return@trackToolCall HeadlessHotReloadOutcome(
                        ok = false,
                        reloadedVia = "compile-error",
                        diagnostics = compiled.diagnostics,
                        errorMessage = compiled.errorMessage,
                    )
                }

                val resourceChanged = compiled.resourceFingerprint != active.resourceFingerprint
                if (resourceChanged) {
                    checkpointLocked(active)
                    val restarted =
                        launchWorkerLocked(
                            canonicalDir = canonicalDir,
                            sessionDir = active.sessionDir,
                            options = effectiveOptions.copy(profile = active.profile),
                            compiled = compiled,
                        )
                    return@trackToolCall HeadlessHotReloadOutcome(
                        ok = restarted.ok,
                        reloadedVia = "checkpoint-restart",
                        resourceChanged = true,
                        needsRestart = false,
                        errorMessage = restarted.errorMessage,
                    )
                }

                val changedClassFiles = diffChangedClasses(compiled.mainClassesDir, compiled.classHashes, active.classHashes)
                active.classHashes = compiled.classHashes
                active.compileClasspath = compiled.compileClasspath
                active.moduleName = compiled.moduleName
                active.jvmTarget = compiled.jvmTarget
                active.routesEnabled = compiled.routesEnabled
                active.sessionBuildDir = compiled.sessionBuildDir
                active.sourceLayout = compiled.sourceLayout
                if (changedClassFiles.isEmpty()) {
                    return@trackToolCall HeadlessHotReloadOutcome(
                        ok = true,
                        reloadedVia = "unchanged",
                        rawAgentReport = """{"ok":true,"reloadedKeys":[],"remountedSlots":0,"preservedStates":0,"retainedInstances":0,"rolledBackKeys":[],"elapsedMs":0,"error":null,"needsRestart":false}""",
                    )
                }

                val jarBytes = packClassesJar(compiled.mainClassesDir, changedClassFiles)
                val sock = active.socketPath ?: error("Missing headless socket path")
                val tok = active.authToken ?: error("Missing headless auth token")
                val reportJson = HeadlessSessionSocket.reloadClasses(sock, tok, jarBytes)
                val parsed = runCatching { WorkerJson.parseObject(reportJson) }.getOrNull()
                val ok = (parsed?.get("ok") as? Boolean) ?: false
                val needsRestart = (parsed?.get("needsRestart") as? Boolean) ?: false

                if (needsRestart) {
                    checkpointLocked(active)
                    val restarted =
                        launchWorkerLocked(
                            canonicalDir = canonicalDir,
                            sessionDir = active.sessionDir,
                            options = effectiveOptions.copy(profile = active.profile),
                            compiled = compiled,
                        )
                    return@trackToolCall HeadlessHotReloadOutcome(
                        ok = restarted.ok,
                        reloadedVia = "checkpoint-restart",
                        resourceChanged = false,
                        needsRestart = true,
                        rawAgentReport = reportJson,
                        errorMessage = restarted.errorMessage,
                    )
                }

                HeadlessHotReloadOutcome(
                    ok = ok,
                    reloadedVia = "classes",
                    resourceChanged = false,
                    needsRestart = false,
                    rawAgentReport = reportJson,
                    errorMessage = if (ok) null else (parsed?.get("error") as? String),
                )
            }
        }

    /** Runs `CMD_SEMANTIC_SNAPSHOT` against the project's headless session (auto-resuming if checkpointed). */
    public fun semanticSnapshot(projectDir: File, argsJson: String = "{}"): String =
        withRunningSession(projectDir) { sock, tok, _ ->
            HeadlessSessionSocket.semanticSnapshot(sock, tok, argsJson)
        }

    /** Runs `CMD_SEMANTIC_QUERY` against the project's headless session. */
    public fun semanticQuery(projectDir: File, argsJson: String = "{}"): String =
        withRunningSession(projectDir) { sock, tok, _ ->
            HeadlessSessionSocket.semanticQuery(sock, tok, argsJson)
        }

    /** Runs `CMD_SEMANTIC_ACT` against the project's headless session (refusing time waits when clock frozen). */
    public fun semanticAct(projectDir: File, argsJson: String): String =
        withRunningSession(projectDir) { sock, tok, session ->
            if (session.clockFrozen && containsTimeDependentStep(argsJson)) {
                return@withRunningSession """{"ok":false,"error":{"message":"Headless session clock is frozen; unfreeze or advance the clock before running wait/waitFor steps."}}"""
            }
            HeadlessSessionSocket.semanticAct(sock, tok, argsJson)
        }

    /** Captures a PNG or WebP screenshot (optionally node-cropped) from the headless session. */
    public fun screenshot(projectDir: File, optionsJson: String = ""): ByteArray =
        withRunningSession(projectDir) { sock, tok, _ ->
            HeadlessSessionSocket.screenshot(sock, tok, optionsJson)
        }

    /** Runs `CMD_INSPECT_TREE` against the headless session. */
    public fun inspectTree(projectDir: File, filter: String? = null): String =
        withRunningSession(projectDir) { sock, tok, _ ->
            HeadlessSessionSocket.inspectTree(sock, tok, filter)
        }

    /** Runs `CMD_INSPECT_GRAPH` against the headless session. */
    public fun inspectGraph(projectDir: File, filter: String? = null): String =
        withRunningSession(projectDir) { sock, tok, _ ->
            HeadlessSessionSocket.inspectGraph(sock, tok, filter)
        }

    /** Runs `CMD_HIT_TEST` against the headless session. */
    public fun hitTest(projectDir: File, x: Float, y: Float): String =
        withRunningSession(projectDir) { sock, tok, _ ->
            HeadlessSessionSocket.hitTest(sock, tok, x, y)
        }

    /** Runs `CMD_TRACE_CAPTURE` against the headless session (timings stripped by agent). */
    public fun captureTrace(projectDir: File, durationMs: Int): String =
        withRunningSession(projectDir) { sock, tok, _ ->
            HeadlessSessionSocket.captureTrace(sock, tok, durationMs)
        }

    /** Runs legacy `CMD_ACT` against the headless session. */
    public fun act(projectDir: File, actionJson: String): String =
        withRunningSession(projectDir) { sock, tok, _ ->
            HeadlessSessionSocket.act(sock, tok, actionJson)
        }

    /** Fetches incremental logs since [cursor] from the headless session. */
    public fun logs(
        projectDir: File,
        cursor: Long = 0L,
        level: String? = null,
        limit: Int = 200,
    ): Map<String, Any?> =
        trackToolCall {
            val canonicalDir = projectDir.canonicalFile
            synchronized(lockFor(canonicalDir)) {
                val s = sessions[canonicalDir.path]?.let(::refreshState)
                val sockPath = s?.socketPath
                val token = s?.authToken
                if (s != null && s.status == HeadlessSessionStatus.RUNNING && sockPath != null && token != null) {
                    return@trackToolCall HeadlessSessionSocket.sendControl(
                        sockPath,
                        token,
                        linkedMapOf(
                            "cmd" to "logs",
                            "cursor" to cursor,
                            "level" to level,
                            "limit" to limit,
                        ),
                    )
                }
                if (s != null && s.crash != null) {
                    return@trackToolCall linkedMapOf(
                        "ok" to true,
                        "cursor" to cursor,
                        "entries" to emptyList<Any>(),
                        "crash" to s.crash,
                    )
                }
                val crashFile = File(canonicalDir, ".crow/build/headless/sessions/default/crash.json")
                val diskCrash =
                    if (crashFile.isFile) runCatching { WorkerJson.parseObject(crashFile.readText()) }.getOrNull()
                    else null
                linkedMapOf(
                    "ok" to (s != null || diskCrash != null),
                    "cursor" to cursor,
                    "entries" to emptyList<Any>(),
                    "crash" to diskCrash,
                    "error" to if (s == null && diskCrash == null) "No headless session for ${canonicalDir.path}" else null,
                )
            }
        }

    /** Updates runtime device config (`darkTheme`, `locale`, `fontScale`, `widthDp`, `heightDp`, `density`). */
    public fun updateConfig(projectDir: File, patch: Map<String, Any?>): Map<String, Any?> =
        withRunningSession(projectDir) { sock, tok, session ->
            val cmd = LinkedHashMap<String, Any?>(patch)
            cmd["cmd"] = "config"
            val reply = HeadlessSessionSocket.sendControl(sock, tok, cmd)
            if (reply["ok"] == true) {
                session.profile =
                    session.profile.copy(
                        widthDp = (reply["widthDp"] as? Number)?.toInt() ?: session.profile.widthDp,
                        heightDp = (reply["heightDp"] as? Number)?.toInt() ?: session.profile.heightDp,
                        density = (reply["density"] as? Number)?.toFloat() ?: session.profile.density,
                        darkTheme = (reply["darkTheme"] as? Boolean) ?: session.profile.darkTheme,
                        locale = (reply["locale"] as? String) ?: session.profile.locale,
                        fontScale = (reply["fontScale"] as? Number)?.toFloat() ?: session.profile.fontScale,
                    )
            }
            reply
        }

    /** Grants or denies runtime permissions inside the headless session. */
    public fun updatePermissions(
        projectDir: File,
        grant: List<String> = emptyList(),
        deny: List<String> = emptyList(),
    ): Map<String, Any?> =
        withRunningSession(projectDir) { sock, tok, _ ->
            HeadlessSessionSocket.sendControl(
                sock,
                tok,
                linkedMapOf("cmd" to "permissions", "grant" to grant, "deny" to deny),
            )
        }

    /** Freezes, unfreezes, or advances the headless session's virtual clock. */
    public fun controlClock(projectDir: File, action: String, ms: Long = 0L): Map<String, Any?> =
        withRunningSession(projectDir) { sock, tok, session ->
            val reply =
                HeadlessSessionSocket.sendControl(
                    sock,
                    tok,
                    linkedMapOf("cmd" to "clock", "action" to action, "ms" to ms),
                )
            if (reply["ok"] == true) {
                session.clockFrozen = (reply["clockFrozen"] as? Boolean) ?: session.clockFrozen
            }
            reply
        }

    override fun close() {
        closed.set(true)
        cancelHotReloadWarmup()
        forEachAtOnce(sessions.values.toList()) { stopWorkerProcess(it, graceful = true) }
        sessions.clear()
    }

    private fun <T> withRunningSession(
        projectDir: File,
        block: (Path, String, ManagedSession) -> T,
    ): T =
        trackToolCall {
            val canonicalDir = projectDir.canonicalFile
            val session =
                synchronized(lockFor(canonicalDir)) {
                    ensureRunningLocked(canonicalDir, null)
                        ?: throw IOException(
                            "No headless session active for ${canonicalDir.path}. Start one with 'crow dev --headless' or crow_session(action=\"start\")."
                        )
                }
            val sock = session.socketPath ?: throw IOException("Headless session socket unavailable")
            val tok = session.authToken ?: throw IOException("Headless session auth token unavailable")
            block(sock, tok, session)
        }

    private fun ensureRunningLocked(
        canonicalDir: File,
        optionsOverride: HeadlessSessionOptions?,
    ): ManagedSession? {
        val existing = sessions[canonicalDir.path]?.let(::refreshState)
        if (existing != null) {
            if (existing.status == HeadlessSessionStatus.RUNNING && existing.process?.isAlive == true) {
                return existing
            }
            if (existing.status == HeadlessSessionStatus.CHECKPOINTED) {
                val opts = optionsOverride ?: existing.options.copy(profile = existing.profile)
                val compiled = compileProjectForHeadless(canonicalDir, opts) {} ?: return null
                if (!compiled.ok) {
                    throw IOException(compiled.errorMessage ?: "Failed to compile while resuming headless session")
                }
                val resumed = launchWorkerLocked(canonicalDir, existing.sessionDir, opts, compiled)
                if (!resumed.ok) {
                    throw IOException(resumed.errorMessage ?: "Failed to resume checkpointed headless session")
                }
                return sessions[canonicalDir.path]
            }
            if (existing.status == HeadlessSessionStatus.CRASHED) {
                val msg = (existing.crash?.get("message") as? String).orEmpty()
                throw IOException(
                    "Headless session crashed ($msg). Inspect crow_logs or restart with crow_session(action=\"restart\")."
                )
            }
        }
        // Check if a checkpointed session exists on disk from an earlier daemon run.
        val diskMeta = File(canonicalDir, ".crow/build/headless/sessions/default/session.json")
        if (diskMeta.isFile) {
            val m = runCatching { WorkerJson.parseObject(diskMeta.readText()) }.getOrNull()
            if (m != null && m["status"] == HeadlessSessionStatus.CHECKPOINTED.wireName) {
                val restoredProfile =
                    HeadlessDeviceProfile(
                        name = (m["device"] as? String) ?: "phone",
                        widthDp = (m["widthDp"] as? Number)?.toInt() ?: 411,
                        heightDp = (m["heightDp"] as? Number)?.toInt() ?: 914,
                        density = (m["density"] as? Number)?.toFloat()
                            ?: HeadlessDeviceProfile.DEFAULT_DENSITY,
                        darkTheme = (m["darkTheme"] as? Boolean) ?: false,
                        locale = (m["locale"] as? String) ?: "en-US",
                        fontScale = (m["fontScale"] as? Number)?.toFloat() ?: 1.0f,
                    )
                val opts = (optionsOverride ?: HeadlessSessionOptions()).copy(profile = restoredProfile)
                val compiled = compileProjectForHeadless(canonicalDir, opts) {} ?: return null
                if (!compiled.ok) {
                    throw IOException(compiled.errorMessage ?: "Failed to compile while resuming headless session")
                }
                val sessionDir = diskMeta.parentFile
                val resumed = launchWorkerLocked(canonicalDir, sessionDir, opts, compiled)
                if (!resumed.ok) {
                    throw IOException(resumed.errorMessage ?: "Failed to resume checkpointed headless session")
                }
                return sessions[canonicalDir.path]
            }
        }
        return null
    }

    private fun checkpointLocked(session: ManagedSession) {
        cancelHotReloadWarmup()
        val sock = session.socketPath
        val tok = session.authToken
        if (sock != null && tok != null && session.process?.isAlive == true) {
            runCatching {
                HeadlessSessionSocket.sendControl(sock, tok, mapOf("cmd" to "checkpoint"))
            }
            runCatching { session.process?.waitFor(10, TimeUnit.SECONDS) }
        }
        if (session.process?.isAlive == true) {
            runCatching { session.process?.destroyForcibly() }
            runCatching { session.process?.waitFor(2, TimeUnit.SECONDS) }
            session.cdsStagingArchive?.let { runCatching { it.delete() } }
        } else {
            val canonical = session.cdsCanonicalArchive
            if (canonical != null) {
                HeadlessCdsCache.commitStagingArchive(session.cdsStagingArchive, canonical)
            }
        }
        session.cdsStagingArchive = null
        if (sock != null) runCatching { Files.deleteIfExists(sock) }
        session.process = null
        session.socketPath = null
        session.authToken = null
        session.status = HeadlessSessionStatus.CHECKPOINTED
    }

    private fun stopWorkerProcess(session: ManagedSession, graceful: Boolean) {
        val sock = session.socketPath
        val tok = session.authToken
        if (graceful && sock != null && tok != null && session.process?.isAlive == true) {
            runCatching {
                HeadlessSessionSocket.sendControl(sock, tok, mapOf("cmd" to "stop"))
            }
            runCatching { session.process?.waitFor(5, TimeUnit.SECONDS) }
        }
        if (session.process?.isAlive == true) {
            runCatching { session.process?.destroy() }
            if (!runCatching { session.process?.waitFor(3, TimeUnit.SECONDS) == true }.getOrDefault(false)) {
                runCatching { session.process?.destroyForcibly() }
            }
            session.cdsStagingArchive?.let { runCatching { it.delete() } }
        } else {
            val canonical = session.cdsCanonicalArchive
            if (canonical != null) {
                HeadlessCdsCache.commitStagingArchive(session.cdsStagingArchive, canonical)
            }
        }
        session.cdsStagingArchive = null
        if (sock != null) runCatching { Files.deleteIfExists(sock) }
        session.process = null
        session.socketPath = null
        session.authToken = null
    }

    private fun refreshState(session: ManagedSession): ManagedSession {
        if (session.status == HeadlessSessionStatus.RUNNING && session.process?.isAlive != true) {
            val crashFile = File(session.sessionDir, "crash.json")
            if (crashFile.isFile) {
                session.crash = runCatching { WorkerJson.parseObject(crashFile.readText()) }.getOrNull()
                session.status = HeadlessSessionStatus.CRASHED
            } else {
                val tail = synchronized(session.outputTail) { session.outputTail.toString().takeLast(2000) }
                val exit = runCatching { session.process?.exitValue() }.getOrNull()
                session.crash =
                    linkedMapOf(
                        "message" to "Headless worker exited unexpectedly (exit=$exit)",
                        "output" to tail,
                    )
                session.status = HeadlessSessionStatus.CRASHED
            }
            session.socketPath?.let { runCatching { Files.deleteIfExists(it) } }
        }
        return session
    }

    private fun summarize(s: ManagedSession): HeadlessSessionSummary =
        HeadlessSessionSummary(
            ok = s.status == HeadlessSessionStatus.RUNNING || s.status == HeadlessSessionStatus.CHECKPOINTED,
            sessionId = s.sessionId,
            projectDir = s.projectDir.path,
            status = s.status,
            pid = runCatching { s.process?.pid() }.getOrNull(),
            socketPath = s.socketPath?.toString(),
            activity = s.activity,
            applicationId = s.applicationId,
            device = s.profile.name,
            widthDp = s.profile.widthDp,
            heightDp = s.profile.heightDp,
            density = s.profile.density,
            darkTheme = s.profile.darkTheme,
            locale = s.profile.locale,
            fontScale = s.profile.fontScale,
            clockFrozen = s.clockFrozen,
            restoredFromCheckpoint = s.restoredFromCheckpoint,
            restoreWarning = s.restoreWarning,
            crash = s.crash,
            errorMessage =
                if (s.status == HeadlessSessionStatus.CRASHED) {
                    (s.crash?.get("message") as? String) ?: "Headless session crashed"
                } else {
                    null
                },
        )

    private data class CompiledHeadlessApp(
        val ok: Boolean,
        val mainClassesDir: File,
        val sessionBuildDir: File,
        val compileFingerprint: String,
        val resourceFingerprint: String,
        val classHashes: Map<String, String>,
        val workerClasspath: List<File>,
        val offlineSdkDir: File,
        val mergedManifest: File,
        val applicationId: String,
        val moduleName: String = "",
        val jvmTarget: Int = 17,
        val compileClasspath: List<File> = emptyList(),
        val allMainSources: List<File> = emptyList(),
        val routesEnabled: Boolean = false,
        val sourceLayout: SourceLayout? = null,
        val diagnostics: List<CompileDiagnostic> = emptyList(),
        val errorMessage: String? = null,
    )

    private fun compileProjectForHeadless(
        canonicalDir: File,
        options: HeadlessSessionOptions,
        onProgress: (BuildProgressEvent) -> Unit,
    ): CompiledHeadlessApp? {
        val loaded = ManifestLoader.load(canonicalDir)
        val manifest = loaded.manifest
        RobolectricToolchain.validateProjectRobolectricProperties(canonicalDir)

        val layout = SourceLayout(canonicalDir, manifest)
        val mainSources = layout.mainSources()
        if (mainSources.isEmpty()) return null

        val extraDeps = LinkedHashMap<String, DependencySpec>(manifest.testDependencies)
        val hasLiveAndroid =
            (manifest.dependencies.keys + extraDeps.keys).any { raw ->
                ManifestLoader.normalizeDependencyCoordinate(raw) == "build.crow:crow-live-android"
            }
        if (!hasLiveAndroid) {
            extraDeps["build.crow:crow-live-android"] = DependencySpec.Bom()
        }
        val hasUiTest =
            (manifest.dependencies.keys + extraDeps.keys).any { raw ->
                ManifestLoader.normalizeDependencyCoordinate(raw) == "build.crow:crow-ui-test"
            }
        if (!hasUiTest) {
            extraDeps["build.crow:crow-ui-test"] = DependencySpec.Bom()
        }

        val lockFile = File(canonicalDir, CrowLock.FILENAME)
        val query =
            ResolutionQuery(
                variantKey = "android-headless-session",
                preferredUsages = ResolutionQuery.AndroidTest.preferredUsages,
                preferredPlatforms = ResolutionQuery.AndroidTest.preferredPlatforms,
                preferredJvmEnvironments = ResolutionQuery.AndroidTest.preferredJvmEnvironments,
            )
        val resolved: ResolvedGraph =
            graphCache.get(
                projectDir = canonicalDir,
                manifest = manifest,
                query = query,
                extraDependencies = extraDeps,
                cacheDir = options.cacheDir,
                lockFile = lockFile,
                locked = options.locked,
            )
                ?: run {
                    val existingLock = CrowLock.readOrNull(lockFile)
                    val resolver = MavenResolver(cacheDir = options.cacheDir)
                    val fresh =
                        resolver.resolve(
                            projectDir = canonicalDir,
                            manifest = manifest,
                            query = query,
                            extraDependencies = extraDeps,
                            existingLock = existingLock,
                            locked = options.locked,
                            onResolveProgress = { prog ->
                                onProgress(prog.toBuildProgressEvent("resolve", 20))
                            },
                        )
                    graphCache.put(
                        projectDir = canonicalDir,
                        manifest = manifest,
                        query = query,
                        extraDependencies = extraDeps,
                        cacheDir = options.cacheDir,
                        lockFile = lockFile,
                        locked = options.locked,
                        graph = fresh,
                    )
                    fresh
                }

        val sdkTools =
            AndroidSdkLocator.locate(
                projectDir = canonicalDir,
                explicitSdkDir = options.androidSdkDir,
            )
        val androidJar =
            sdkTools.androidJar(manifest.android.compileSdk, manifest.android.compileSdkMinor)

        val testResources =
            TestResourcesBuilder.build(
                projectDir = canonicalDir,
                manifest = manifest,
                resolved = resolved,
                mainSources = mainSources,
                androidSdkDir = options.androidSdkDir,
                cacheDir = options.cacheDir,
            )
        val resFingerprintFile = File(canonicalDir, ".crow/build/headless/res/fingerprint.sha256")
        val resourceFingerprint =
            if (resFingerprintFile.isFile) resFingerprintFile.readText().trim()
            else CrowLock.sha256Hex(testResources.resourceApk)

        val buildRoot = File(canonicalDir, ".crow/build/headless/session-build").apply { mkdirs() }
        val genDir = File(buildRoot, "gen").apply { mkdirs() }
        val generatedMain = generateMainSources(canonicalDir, manifest, mainSources, genDir, options.env)
        val allMainSources = mainSources + generatedMain

        val projectRuntimeLibs =
            buildList {
                add(testResources.rClassesJar)
                addAll(resolved.classpathJars)
                addAll(options.extraClasspath)
            }
        val runtimeLibs =
            K2BuildCompiler.ensureKotlinStdlibOnClasspath(
                buildList {
                    addAll(projectRuntimeLibs)
                    addAll(hostTestLibraries(existingClasspath = projectRuntimeLibs))
                }
                    .distinctBy { it.canonicalPath }
            )
        val compileClasspath =
            buildList {
                addAll(runtimeLibs)
                add(androidJar)
            }
                .distinctBy { it.canonicalPath }

        val mainClassesDir = File(buildRoot, "main-classes")
        val compileStampFile = File(buildRoot, "compile-stamp.json")
        val compileFingerprint =
            computeHeadlessCompileFingerprint(
                moduleName = "${manifest.kotlinModuleName}_headless",
                jvmTarget = manifest.crow.jvmTarget,
                applicationId = manifest.resolvedApplicationId,
                resourceFingerprint = resourceFingerprint,
                sources = allMainSources,
                compileClasspath = compileClasspath,
                pluginJar = options.crowCompilerPluginJar,
            )

        val cachedHashes = tryReadValidCompileStamp(compileStampFile, compileFingerprint, mainClassesDir)
        val finalClassHashes: Map<String, String>
        if (cachedHashes != null) {
            lastCompileCacheHit = true
            finalClassHashes = cachedHashes
        } else {
            lastCompileCacheHit = false
            if (compileStampFile.exists()) runCatching { compileStampFile.delete() }
            mainClassesDir.mkdirs()

            val compileRes =
                k2Compiler.compileIncremental(
                    moduleName = "${manifest.kotlinModuleName}_headless",
                    sources = allMainSources,
                    classpath = compileClasspath,
                    outputDir = mainClassesDir,
                    icCacheDir = File(buildRoot, "ic"),
                    snapshotCacheDir = File(options.cacheDir, "ic-classpath-snapshots"),
                    rootProjectDir = canonicalDir,
                    jvmTarget = manifest.crow.jvmTarget,
                    crowCompilerPluginJar = options.crowCompilerPluginJar,
                    hotReload = true,
                ).outcome
            if (!compileRes.ok) {
                return CompiledHeadlessApp(
                    ok = false,
                    mainClassesDir = mainClassesDir,
                    sessionBuildDir = buildRoot,
                    compileFingerprint = compileFingerprint,
                    resourceFingerprint = resourceFingerprint,
                    classHashes = emptyMap(),
                    workerClasspath = emptyList(),
                    offlineSdkDir = options.cacheDir,
                    mergedManifest = testResources.mergedManifest,
                    applicationId = manifest.resolvedApplicationId,
                    diagnostics = compileRes.diagnostics,
                    errorMessage =
                        compileRes.diagnostics.joinToString("\n") { d ->
                            val loc = if (d.file != null) "${d.file}:${d.line}:${d.column}: " else ""
                            "$loc${d.message}"
                        }.ifBlank { "Kotlin compilation failed" },
                )
            }
            finalClassHashes = hashClassFiles(mainClassesDir)
            writeCompileStamp(compileStampFile, compileFingerprint, finalClassHashes)
        }

        val offlineSdkDir =
            RobolectricToolchain.ensureOfflineSdkDir(
                cacheDir = options.cacheDir,
                locked = options.locked,
            )

        val resourceDirs =
            listOf(
                File(canonicalDir, "src/test/resources"),
                File(canonicalDir, "src/main/resources"),
            )
                .filter { it.isDirectory }
        val workerCodeLocations = workerCodeSourceLocations()
        val workerClasspath =
            buildList {
                add(mainClassesDir)
                addAll(resourceDirs)
                add(testResources.testConfigClasspathDir)
                add(testResources.fallbackRobolectricConfigDir)
                add(testResources.rClassesJar)
                addAll(runtimeLibs)
                add(androidJar)
                for (loc in workerCodeLocations) {
                    if (loc.exists()) add(loc)
                }
            }
                .filter { it.exists() }
                .distinctBy { it.canonicalPath }

        val routesEnabled = manifest.routes.enabled || manifest.crow.routes

        return CompiledHeadlessApp(
            ok = true,
            mainClassesDir = mainClassesDir,
            sessionBuildDir = buildRoot,
            compileFingerprint = compileFingerprint,
            resourceFingerprint = resourceFingerprint,
            classHashes = finalClassHashes,
            workerClasspath = workerClasspath,
            offlineSdkDir = offlineSdkDir,
            mergedManifest = testResources.mergedManifest,
            applicationId = manifest.resolvedApplicationId,
            moduleName = "${manifest.kotlinModuleName}_headless",
            jvmTarget = manifest.crow.jvmTarget,
            compileClasspath = compileClasspath,
            allMainSources = allMainSources,
            routesEnabled = routesEnabled,
            sourceLayout = layout,
        )
    }

    private fun launchWorkerLocked(
        canonicalDir: File,
        sessionDir: File,
        options: HeadlessSessionOptions,
        compiled: CompiledHeadlessApp,
        onProgress: (BuildProgressEvent) -> Unit = {},
    ): HeadlessSessionSummary {
        val uniqueSockKey =
            "${options.sessionId}-${Integer.toHexString(canonicalDir.path.hashCode())}-${ProcessHandle.current().pid()}"
        val socketPath = HeadlessSessionSocket.resolveSocketPath(options.crowHome, uniqueSockKey)
        HeadlessSessionSocket.ensurePrivateSocketDir(socketPath.parent)
        Files.deleteIfExists(socketPath)
        val authToken = HeadlessSessionSocket.generateToken()

        val ipcDir = File(sessionDir, "ipc").apply { mkdirs() }
        val reqFile = File(ipcDir, "session-req.json")
        val readyFile = File(ipcDir, "session-ready.json").apply { if (exists()) delete() }
        val argFile = File(ipcDir, "session-worker.args")
        val crashFile = File(sessionDir, "crash.json")
        if (crashFile.exists()) crashFile.delete()

        val payload =
            linkedMapOf<String, Any?>(
                "mode" to "session",
                "sessionId" to options.sessionId,
                "sessionDir" to sessionDir.absolutePath,
                "socketPath" to socketPath.toString(),
                "authToken" to authToken,
                "mergedManifest" to compiled.mergedManifest.absolutePath,
                "activityClass" to options.activityClass,
                "permissions" to options.permissions,
                "device" to options.profile.name,
                "widthDp" to options.profile.widthDp,
                "heightDp" to options.profile.heightDp,
                "density" to options.profile.density.toDouble(),
                "statusBarDp" to options.profile.statusBarDp,
                "navBarDp" to options.profile.navBarDp,
                "darkTheme" to options.profile.darkTheme,
                "locale" to options.profile.locale,
                "fontScale" to options.profile.fontScale.toDouble(),
            )
        reqFile.writeText(WorkerJson.encode(payload))

        val javaBin = resolveJavaExecutable()
        val memFlags = MemoryProfile.workerJvmFlags(MemoryProfile.current(), shortLived = false)
        // Use C1-only compilation on the headless session worker: avoids C2 startup CPU/RSS
        // spikes (~50-90 MiB lower RSS) while keeping act/screenshot/reload latency fast.
        val baseJvmFlags =
            buildList {
                addAll(memFlags)
                if ("-XX:TieredStopAtLevel=1" !in memFlags) {
                    add("-XX:TieredStopAtLevel=1")
                }
                add("--add-opens=java.base/java.io=ALL-UNNAMED")
            }

        val cdsPlan =
            HeadlessCdsCache.prepare(
                cacheDir = options.cacheDir,
                sessionBuildDir = compiled.sessionBuildDir,
                classpath = compiled.workerClasspath,
                projectDirsFingerprint = "${compiled.compileFingerprint}:${compiled.resourceFingerprint}",
                javaBin = javaBin,
                baseJvmFlags = baseJvmFlags,
                enabled = cdsEnabled,
                overrideArchiveFile = cdsArchiveOverride,
            )
        lastCdsReused = cdsPlan.reusingArchive
        lastCdsArchiveFile = cdsPlan.archiveFile

        val cpString = cdsPlan.jarClasspath.joinToString(File.pathSeparator) { it.absolutePath }
        argFile.writeText("-cp\n${HeadlessWorker.quoteArgfileToken(cpString)}\n")

        val nativeLibCacheDir = File(options.cacheDir, "robolectric/native-lib")
        val disableConscrypt = !projectConfiguresConscryptMode(canonicalDir)
        val cmd =
            buildList {
                add(javaBin.absolutePath)
                addAll(baseJvmFlags)
                addAll(cdsPlan.jvmFlags)
                add("-Djava.awt.headless=true")
                add("-Dcrow.headless.session=${options.sessionId}")
                add("-D${CrowCachedNativeRuntimeLoader.PROP_NATIVE_LIB_CACHE_DIR}=${nativeLibCacheDir.absolutePath}")
                add("-Drobolectric.offline=true")
                add("-Drobolectric.dependency.dir=${compiled.offlineSdkDir.absolutePath}")
                if (disableConscrypt) {
                    add("-Drobolectric.conscryptMode=OFF")
                }
                add("@${argFile.absolutePath}")
                add("crow.build.headless.WorkerMain")
                add(reqFile.absolutePath)
                add(readyFile.absolutePath)
            }

        val proc =
            workerProcessLauncher?.invoke(cmd, canonicalDir)
                ?: ProcessBuilder(cmd).directory(canonicalDir).redirectErrorStream(true).start()
        runCatching { proc.outputStream.close() }

        val waitResult =
            awaitWorkerStartup(
                proc = proc,
                readyFile = readyFile,
                sessionId = options.sessionId,
                noProgressTimeoutMs = startNoProgressTimeoutMs,
                maxTimeoutMs = startMaxTimeoutMs,
                onPhase = { phase ->
                    onProgress(
                        BuildProgressEvent(
                            phase = "headless",
                            message = "Headless session startup: $phase",
                        )
                    )
                },
            )
        val readyPayload = waitResult.readyPayload
        val outputTail = waitResult.outputTail
        val readerThread = waitResult.readerThread

        if (readyPayload == null || readyPayload["ok"] != true) {
            val err =
                (readyPayload?.get("errorMessage") as? String)
                    ?: waitResult.errorMessage
                    ?: "Headless session failed to start (last phase: ${waitResult.lastPhase})"
            runCatching { proc.destroyForcibly() }
            runCatching { Files.deleteIfExists(socketPath) }
            cdsPlan.stagingArchiveFile?.let { runCatching { it.delete() } }
            val startupOut = synchronized(outputTail) { outputTail.toString() }
            if (cdsPlan.reusingArchive) {
                HeadlessCdsCache.invalidateIfRejected(cdsPlan.archiveFile, startupOut)
            }
            return HeadlessSessionSummary(
                ok = false,
                sessionId = options.sessionId,
                projectDir = canonicalDir.path,
                status = HeadlessSessionStatus.CRASHED,
                errorMessage = err,
            )
        }

        if (cdsPlan.reusingArchive) {
            val startupOut = synchronized(outputTail) { outputTail.toString() }
            if (HeadlessCdsCache.invalidateIfRejected(cdsPlan.archiveFile, startupOut)) {
                lastCdsReused = false
            }
        }

        val managed =
            ManagedSession(
                sessionId = options.sessionId,
                projectDir = canonicalDir,
                sessionDir = sessionDir,
                options = options,
                profile = options.profile,
                process = proc,
                socketPath = socketPath,
                authToken = authToken,
                status = HeadlessSessionStatus.RUNNING,
                activity = readyPayload["activity"] as? String,
                applicationId = (readyPayload["applicationId"] as? String) ?: compiled.applicationId,
                mainClassesDir = compiled.mainClassesDir,
                resourceFingerprint = compiled.resourceFingerprint,
                classHashes = compiled.classHashes,
                workerClasspath = compiled.workerClasspath,
                offlineSdkDir = compiled.offlineSdkDir,
                mergedManifest = compiled.mergedManifest,
                restoredFromCheckpoint = (readyPayload["restoredFromCheckpoint"] as? Boolean) ?: false,
                restoreWarning = readyPayload["restoreWarning"] as? String,
                outputTail = outputTail,
                outputReaderThread = readerThread,
                cdsCanonicalArchive = if (cdsEnabled) cdsPlan.archiveFile else null,
                cdsStagingArchive = cdsPlan.stagingArchiveFile,
                moduleName = compiled.moduleName,
                jvmTarget = compiled.jvmTarget,
                compileClasspath = compiled.compileClasspath,
                routesEnabled = compiled.routesEnabled,
                sessionBuildDir = compiled.sessionBuildDir,
                sourceLayout = compiled.sourceLayout,
            )
        sessions[canonicalDir.path] = managed
        scheduleHotReloadWarmup(compiled, options)
        return summarize(managed)
    }

    private fun generateMainSources(
        canonicalDir: File,
        manifest: CrowManifest,
        mainSources: List<File>,
        genDir: File,
        env: Map<String, String>,
    ): List<File> {
        val generated = ArrayList<File>()
        run {
            val resolvedFlavor =
                manifest.resolveFlavor(
                    envLookup = clientEnvLookup(env),
                    includeReleaseSigning = false,
                )
            val cfgPkg = resolvedFlavor.manifest.packageName.ifBlank { resolvedFlavor.applicationId }
            val cfgOut = File(genDir, "config/${cfgPkg.replace('.', '/')}/CrowConfig.kt")
            BuildFingerprint.writeTextIfChanged(
                cfgOut,
                CrowConfigGenerator.generate(resolvedFlavor, isDebug = true),
            )
            generated += cfgOut
        }
        if (manifest.routes.enabled || manifest.crow.routes) {
            val routesDir =
                crow.build.android.routesDirCandidates(canonicalDir, manifest).firstOrNull {
                    it.isDirectory
                }
            if (routesDir != null) {
                val routeSources =
                    routesDir
                        .walkTopDown()
                        .filter { it.isFile && it.extension == "kt" }
                        .sortedBy { it.canonicalPath }
                        .map { f ->
                            RouteSource(
                                f.relativeTo(routesDir).path.replace(File.separatorChar, '/'),
                                f.readText(),
                            )
                        }
                        .toList()
                if (routeSources.isNotEmpty()) {
                    val routesPkg = manifest.routes.packageName ?: "${manifest.packageName}.routes"
                    val outFile = File(genDir, "routes/${routesPkg.replace('.', '/')}/Routes.kt")
                    BuildFingerprint.writeTextIfChanged(
                        outFile,
                        generateRoutes(routeSources, routesPkg),
                    )
                    generated += outFile
                }
            }
        }
        val initialAppSources =
            mainSources.map { f ->
                AppSource(
                    f.relativeTo(canonicalDir).path.replace(File.separatorChar, '/'),
                    f.readText(),
                )
            }
        val crowPlan = findCrowAppPlanOrNull(initialAppSources)
        if (crowPlan != null) {
            val targetPkg = manifest.packageName.ifBlank { crowPlan.defaultPackageName }
            crowPlan.process?.let { proc ->
                val out = File(genDir, "app/${targetPkg.replace('.', '/')}/${proc.className}.kt")
                BuildFingerprint.writeTextIfChanged(
                    out,
                    generateCrowApplicationKotlin(proc, targetPkg),
                )
                generated += out
            }
            crowPlan.app?.let { entry ->
                val out =
                    File(genDir, "app/${targetPkg.replace('.', '/')}/${entry.activityName}.kt")
                BuildFingerprint.writeTextIfChanged(
                    out,
                    generateCrowActivityKotlin(entry, targetPkg, crowPlan.process),
                )
                generated += out
            }
        }
        val activeGenPaths = generated.map { it.canonicalPath }.toSet()
        genDir.walkBottomUp().forEach { f ->
            if (f != genDir) {
                if (f.isFile && f.canonicalPath !in activeGenPaths) {
                    f.delete()
                } else if (f.isDirectory && f.list()?.isEmpty() == true) {
                    f.delete()
                }
            }
        }
        return generated
    }

    private fun hashClassFiles(classesDir: File): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        if (!classesDir.isDirectory) return out
        classesDir
            .walkTopDown()
            .filter { it.isFile && it.extension == "class" }
            .sortedBy { it.canonicalPath }
            .forEach { f ->
                val rel = f.relativeTo(classesDir).path.replace(File.separatorChar, '/')
                out[rel] = CrowLock.sha256Hex(f)
            }
        return out
    }

    private fun diffChangedClasses(
        classesDir: File,
        current: Map<String, String>,
        previous: Map<String, String>,
    ): List<File> =
        current.entries
            .filter { (rel, hash) -> previous[rel] != hash }
            .map { (rel, _) -> File(classesDir, rel) }
            .filter { it.isFile }

    private fun packClassesJar(classesDir: File, files: List<File>): ByteArray =
        ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                for (f in files) {
                    val rel = f.relativeTo(classesDir).path.replace(File.separatorChar, '/')
                    zos.putNextEntry(ZipEntry(rel))
                    zos.write(f.readBytes())
                    zos.closeEntry()
                }
            }
            baos.toByteArray()
        }

    /**
     * Whether an act's steps wait on time (`waitFor`, `waitUntil`), which can never finish while the
     * session clock is frozen. Reads the steps' `action` fields: a button labelled "Wait" is a tap.
     */
    internal fun containsTimeDependentStep(argsJson: String): Boolean {
        val steps =
            runCatching { WorkerJson.parseObject(argsJson)["steps"] as? List<*> }.getOrNull()
                ?: return false
        return steps.any { step ->
            val action = ((step as? Map<*, *>)?.get("action") as? String)?.lowercase()
            action == "waitfor" || action == "waituntil"
        }
    }

    /**
     * Warms the in-process K2 + `crow-compiler` JIT off the critical path when a headless session
     * is idle so the agent's first real `crow_hot_reload` runs at steady-state speed on multi-core
     * machines without competing with initial tool calls.
     *
     * Skipped by default on single-core machines (`availableProcessors <= 1`), and waits before
     * each pass until no tool call is in flight and [hotReloadWarmupIdleMs] has elapsed since the
     * last call finished. Compiles a scratch copy of the project sources into a throwaway temp
     * directory; never touches the live worker, `HotRegistry`, `main-classes/`, app state, or
     * screenshots, and exits immediately on reload, checkpoint, stop, or close.
     */
    private fun scheduleHotReloadWarmup(
        compiled: CompiledHeadlessApp,
        options: HeadlessSessionOptions,
    ) {
        val targetPasses = effectiveWarmupPasses()
        if (closed.get() || targetPasses <= 0 || k2WarmupCompletedPasses.get() >= targetPasses) return
        if (compiled.allMainSources.isEmpty() || compiled.compileClasspath.isEmpty()) return

        val moduleName = compiled.moduleName.ifBlank { "crow_warmup" }
        val jvmTarget = compiled.jvmTarget
        val classpath = compiled.compileClasspath.toList()
        val pluginJar = options.crowCompilerPluginJar
        val snapshotCacheDir = File(options.cacheDir, "ic-classpath-snapshots")
        val sourceSnapshots =
            compiled.allMainSources.mapNotNull { src ->
                runCatching { src.name to src.readBytes() }.getOrNull()
            }
        if (sourceSnapshots.isEmpty()) return

        var scratchRoot: File? = null
        var outDir: File? = null
        var icDir: File? = null
        var scratchSources: List<File> = emptyList()
        var baseFirstSourceText = ""

        startWarmupLoop(
            targetPasses = targetPasses,
            onCleanup = {
                scratchRoot?.let { runCatching { it.deleteRecursively() } }
            },
        ) { passIdx ->
            val root =
                scratchRoot
                    ?: runCatching { Files.createTempDirectory("crow-k2-warmup-").toFile() }
                        .getOrNull()
                        ?.also { dir ->
                            scratchRoot = dir
                            val srcDir = File(dir, "src").apply { mkdirs() }
                            outDir = File(dir, "out").apply { mkdirs() }
                            icDir = File(dir, "ic").apply { mkdirs() }
                            scratchSources =
                                sourceSnapshots.mapIndexed { idx, (name, bytes) ->
                                    File(srcDir, "s${idx}_$name").apply { writeBytes(bytes) }
                                }
                            baseFirstSourceText = scratchSources.first().readText()
                        }
                    ?: return@startWarmupLoop
            val compiledOutDir = outDir ?: return@startWarmupLoop
            val compiledIcDir = icDir ?: return@startWarmupLoop
            if (passIdx > 0) {
                scratchSources.first().writeText("$baseFirstSourceText\n// warmup pass $passIdx\n")
            }
            runCatching {
                k2Compiler.compileIncremental(
                    moduleName = moduleName,
                    sources = scratchSources,
                    classpath = classpath,
                    outputDir = compiledOutDir,
                    icCacheDir = compiledIcDir,
                    snapshotCacheDir = snapshotCacheDir,
                    rootProjectDir = root,
                    jvmTarget = jvmTarget,
                    crowCompilerPluginJar = pluginJar,
                    hotReload = true,
                )
            }
        }
    }

    /**
     * Blocks the warm-up thread until no tool call is in flight and at least
     * [hotReloadWarmupIdleMs] has elapsed since the last tool call ended, or returns `false`
     * immediately when cancelled or closed.
     */
    private fun awaitIdleForWarmupPass(): Boolean {
        val idleNanos = hotReloadWarmupIdleMs.coerceAtLeast(0L) * 1_000_000L
        warmupLock.withLock {
            while (true) {
                if (closed.get() || warmupCancelRequested.get()) return false
                if (inFlightToolCalls == 0) {
                    val elapsed = warmupClockNanos() - lastToolCallEndedNanos
                    if (elapsed >= idleNanos) return true
                    val remainingNs = idleNanos - elapsed
                    val waitMs = ((remainingNs + 999_999L) / 1_000_000L).coerceAtLeast(1L)
                    try {
                        warmupAwait(warmupCondition, waitMs)
                    } catch (_: InterruptedException) {
                        if (closed.get() || warmupCancelRequested.get()) return false
                    }
                } else {
                    try {
                        warmupAwait(warmupCondition, 0L)
                    } catch (_: InterruptedException) {
                        if (closed.get() || warmupCancelRequested.get()) return false
                    }
                }
            }
        }
    }

    /**
     * Launches the idle-gated background warm-up loop running up to [targetPasses] passes.
     * Returns `true` if a warm-up thread was started, or `false` if skipped (closed, 0 passes,
     * already warm, or another warm-up thread is already active).
     */
    internal fun startWarmupLoop(
        targetPasses: Int,
        onCleanup: () -> Unit = {},
        runPass: (passIndex: Int) -> Unit,
    ): Boolean {
        if (closed.get() || targetPasses <= 0 || k2WarmupCompletedPasses.get() >= targetPasses) {
            return false
        }
        if (!warmupInFlight.compareAndSet(false, true)) return false

        warmupLock.withLock {
            if (closed.get()) {
                warmupInFlight.set(false)
                return false
            }
            warmupCancelRequested.set(false)
            if (inFlightToolCalls == 0) {
                lastToolCallEndedNanos = warmupClockNanos()
            }
        }

        val latch = CountDownLatch(1)
        warmupDoneLatch.set(latch)

        val thread =
            Thread(
                {
                    try {
                        var passIdx = 0
                        while (
                            !closed.get() &&
                                !warmupCancelRequested.get() &&
                                k2WarmupCompletedPasses.get() < targetPasses
                        ) {
                            if (!awaitIdleForWarmupPass()) break
                            runPass(passIdx)
                            passIdx++
                            k2WarmupCompletedPasses.incrementAndGet()
                        }
                    } finally {
                        runCatching { onCleanup() }
                        warmupThread.set(null)
                        warmupInFlight.set(false)
                        latch.countDown()
                    }
                },
                "crow-headless-k2-warmup",
            )
                .apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY
                }
        warmupThread.set(thread)
        thread.start()
        return true
    }

    internal fun computeHeadlessCompileFingerprint(
        moduleName: String,
        jvmTarget: Int,
        applicationId: String,
        resourceFingerprint: String,
        sources: List<File>,
        compileClasspath: List<File>,
        pluginJar: File?,
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        fun feed(s: String) {
            md.update(s.encodeToByteArray())
            md.update(0)
        }
        feed("headless-compile-v1")
        // A new Crow can compile the same sources differently (compiler flags, plugin wiring).
        val effectiveCrowVersion =
            BuildFingerprint.toolVersionOverrideForTests ?: crow.codegen.CrowVersion.CURRENT
        feed("crow:$effectiveCrowVersion|kotlin:${crow.codegen.CrowVersion.KOTLIN}")
        feed("crow-build:${codeSourceIdentity(HeadlessSessionManager::class.java)}")
        feed(moduleName)
        feed(jvmTarget.toString())
        feed(applicationId)
        feed(resourceFingerprint)
        if (pluginJar != null && pluginJar.isFile) {
            feed("plugin:${pluginJar.canonicalPath}:${pluginJar.length()}:${pluginJar.lastModified()}")
        } else {
            feed("plugin:none")
        }
        for (src in sources.sortedBy { it.canonicalPath }) {
            feed("src:${src.canonicalPath}:${src.length()}:${CrowLock.sha256Hex(src)}")
        }
        for (cp in compileClasspath) {
            if (cp.isFile) {
                feed("cp:${cp.canonicalPath}:${cp.length()}:${cp.lastModified()}")
            } else if (cp.isDirectory) {
                // A directory's own mtime doesn't change when a file inside it is edited.
                feed("cpdir:${cp.canonicalPath}")
                cp.walkTopDown()
                    .filter { it.isFile }
                    .sortedBy { it.path }
                    .forEach { feed("cpfile:${it.path}:${it.length()}:${it.lastModified()}") }
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Identity of the jar (path, size, mtime) or class directory a class was loaded from. */
    private fun codeSourceIdentity(cls: Class<*>): String {
        val loc = cls.protectionDomain?.codeSource?.location ?: return "unknown"
        val file = runCatching { File(loc.toURI()) }.getOrNull() ?: return loc.toString()
        return if (file.isFile) "${file.canonicalPath}:${file.length()}:${file.lastModified()}"
        else file.canonicalPath
    }

    private fun tryReadValidCompileStamp(
        stampFile: File,
        expectedFingerprint: String,
        mainClassesDir: File,
    ): Map<String, String>? {
        if (!stampFile.isFile || !mainClassesDir.isDirectory) return null
        val parsed = runCatching { WorkerJson.parseObject(stampFile.readText()) }.getOrNull() ?: return null
        if (parsed["fingerprint"] != expectedFingerprint) return null
        val rawHashes = parsed["classHashes"] as? Map<*, *> ?: return null
        if (rawHashes.isEmpty()) return null
        val out = LinkedHashMap<String, String>(rawHashes.size)
        for ((k, v) in rawHashes) {
            val rel = k as? String ?: return null
            val hash = v as? String ?: return null
            val f = File(mainClassesDir, rel)
            if (!f.isFile || f.length() <= 0L) return null
            out[rel] = hash
        }
        return out
    }

    private fun writeCompileStamp(
        stampFile: File,
        fingerprint: String,
        classHashes: Map<String, String>,
    ) {
        val payload =
            linkedMapOf<String, Any?>(
                "fingerprint" to fingerprint,
                "classHashes" to classHashes,
            )
        runCatching { WorkerMain.writeResponseAtomically(stampFile, payload) }
    }

    private fun projectConfiguresConscryptMode(projectDir: File): Boolean {
        val propsFile = File(projectDir, "src/test/resources/robolectric.properties")
        if (!propsFile.isFile) return false
        val props = Properties()
        return runCatching {
            propsFile.inputStream().use(props::load)
            !props.getProperty("conscryptMode").isNullOrBlank()
        }
            .getOrDefault(false)
    }

    private fun workerCodeSourceLocations(): List<File> =
        buildList {
            val loc = HeadlessSessionManager::class.java.protectionDomain?.codeSource?.location
            if (loc != null) {
                runCatching { File(loc.toURI()) }.getOrNull()?.let { add(it) }
            }
            // In Gradle test runs, META-INF/services/org.robolectric.pluginapi.NativeRuntimeLoader
            // lives in build/resources/main rather than build/classes/kotlin/main.
            val serviceUrl =
                HeadlessSessionManager::class.java
                    .classLoader
                    ?.getResource("META-INF/services/org.robolectric.pluginapi.NativeRuntimeLoader")
            if (serviceUrl != null && serviceUrl.protocol == "file") {
                runCatching { File(serviceUrl.toURI()).parentFile?.parentFile?.parentFile }
                    .getOrNull()
                    ?.takeIf { it.isDirectory }
                    ?.let { add(it) }
            }
        }
            .distinctBy { it.canonicalPath }

    private fun resolveJavaExecutable(): File {
        val javaHome = System.getProperty("java.home")
        val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val exe = File(javaHome, if (isWin) "bin/java.exe" else "bin/java")
        return if (exe.isFile) exe else File(if (isWin) "java.exe" else "java")
    }

    internal companion object {
        internal const val DEFAULT_START_NO_PROGRESS_TIMEOUT_MS: Long = 60_000L
        internal const val DEFAULT_START_MAX_TIMEOUT_MS: Long = 300_000L
        internal const val DEFAULT_HOT_RELOAD_WARMUP_PASSES: Int = 4
        internal const val DEFAULT_HOT_RELOAD_WARMUP_IDLE_MS: Long = 1_000L

        /**
         * Waits for a spawned headless worker process to write [readyFile], extending the deadline
         * whenever the worker reports a new startup phase via [HeadlessSessionWorker.PHASE_LINE_PREFIX]
         * on stderr, bounded by [noProgressTimeoutMs] between phases and [maxTimeoutMs] overall.
         */
        internal fun awaitWorkerStartup(
            proc: Process,
            readyFile: File,
            sessionId: String,
            noProgressTimeoutMs: Long = DEFAULT_START_NO_PROGRESS_TIMEOUT_MS,
            maxTimeoutMs: Long = DEFAULT_START_MAX_TIMEOUT_MS,
            pollIntervalMs: Long = 25L,
            onPhase: (String) -> Unit = {},
            clockNanos: () -> Long = System::nanoTime,
        ): WorkerStartWaitResult {
            val outputTail = StringBuilder()
            val startNanos = clockNanos()
            val lastProgressNanos = AtomicLong(startNanos)
            val lastPhase = AtomicReference(HeadlessSessionWorker.PHASE_PROCESS_SPAWNED)

            val readerThread =
                Thread(
                        {
                            try {
                                proc.inputStream.bufferedReader().use { reader ->
                                    while (true) {
                                        val line = reader.readLine() ?: break
                                        if (line.startsWith(HeadlessSessionWorker.PHASE_LINE_PREFIX)) {
                                            val phase =
                                                line.removePrefix(HeadlessSessionWorker.PHASE_LINE_PREFIX).trim()
                                            if (phase.isNotEmpty()) {
                                                lastPhase.set(phase)
                                                lastProgressNanos.set(clockNanos())
                                                runCatching { onPhase(phase) }
                                            }
                                            continue
                                        }
                                        synchronized(outputTail) {
                                            outputTail.append(line).append('\n')
                                            if (outputTail.length > 16_384) {
                                                outputTail.delete(0, outputTail.length - 8_192)
                                            }
                                        }
                                    }
                                }
                            } catch (_: Throwable) {}
                        },
                        "crow-headless-log-$sessionId",
                    )
                    .apply {
                        isDaemon = true
                        start()
                    }

            val noProgressNanos = noProgressTimeoutMs.coerceAtLeast(1L) * 1_000_000L
            val maxNanos = maxTimeoutMs.coerceAtLeast(noProgressTimeoutMs.coerceAtLeast(1L)) * 1_000_000L
            var readyPayload: Map<String, Any?>? = null
            var failureReason: String? = null

            while (true) {
                if (readyFile.isFile && readyFile.length() > 0L) {
                    readyPayload = runCatching { WorkerJson.parseObject(readyFile.readText()) }.getOrNull()
                    if (readyPayload != null) break
                }
                if (!proc.isAlive) {
                    runCatching { readerThread.join(500L) }
                    if (readyFile.isFile && readyFile.length() > 0L) {
                        readyPayload = runCatching { WorkerJson.parseObject(readyFile.readText()) }.getOrNull()
                    }
                    if (readyPayload == null) {
                        val phase = lastPhase.get()
                        val exitCode = runCatching { proc.exitValue() }.getOrDefault(-1)
                        val tail = synchronized(outputTail) { outputTail.toString().trim().takeLast(2000) }
                        failureReason =
                            buildString {
                                append("Headless session worker exited with code $exitCode during phase '$phase'")
                                if (tail.isNotBlank()) append(":\n").append(tail)
                            }
                    }
                    break
                }
                val now = clockNanos()
                val totalElapsedNanos = now - startNanos
                val stalledNanos = now - lastProgressNanos.get()
                if (totalElapsedNanos >= maxNanos || stalledNanos >= noProgressNanos) {
                    val phase = lastPhase.get()
                    val elapsedMs = totalElapsedNanos / 1_000_000L
                    val stalledMs = stalledNanos / 1_000_000L
                    runCatching { proc.destroyForcibly() }
                    runCatching { proc.waitFor(2, TimeUnit.SECONDS) }
                    runCatching { readerThread.join(500L) }
                    val tail = synchronized(outputTail) { outputTail.toString().trim().takeLast(2000) }
                    failureReason =
                        buildString {
                            if (totalElapsedNanos >= maxNanos && stalledNanos < noProgressNanos) {
                                append(
                                    "Timed out after ${maxTimeoutMs}ms overall cap waiting for headless session to start " +
                                        "(last phase: $phase, elapsed: ${elapsedMs}ms)"
                                )
                            } else {
                                append(
                                    "Timed out after ${noProgressTimeoutMs}ms with no progress waiting for headless session to start " +
                                        "(last phase: $phase, stalled: ${stalledMs}ms, elapsed: ${elapsedMs}ms)"
                                )
                            }
                            if (tail.isNotBlank()) append(":\n").append(tail)
                        }
                    break
                }
                Thread.sleep(pollIntervalMs)
            }

            return WorkerStartWaitResult(
                readyPayload = readyPayload,
                lastPhase = lastPhase.get(),
                errorMessage = failureReason,
                outputTail = outputTail,
                readerThread = readerThread,
            )
        }
    }
}
