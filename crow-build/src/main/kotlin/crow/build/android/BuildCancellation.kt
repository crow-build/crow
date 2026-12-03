package crow.build.android

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thrown when an active daemon RPC job is cancelled via `build/cancel` (`docs/proposal/CLI.md`).
 *
 * Propagates out of pipeline phases, `MavenResolver` HTTP downloads, `ReentrantLock.lockInterruptibly`,
 * and tracked child processes (`aapt2`, `adb`, `apksigner`, `keytool`, `ktfmt`) so project locks
 * are released promptly and no orphan subprocesses remain.
 */
internal class BuildCancelledException(message: String = "Cancelled") : RuntimeException(message)

/**
 * Tracks one in-flight cancellable job in `crow-daemon`: its worker thread, live child processes,
 * and cancellation hooks (such as active HTTP futures or `live/dev` sessions).
 */
internal class ActiveBuildJob(
    val jobId: String,
    val thread: Thread,
) {
    private val cancelled = AtomicBoolean(false)
    private val finished = CountDownLatch(1)
    private val interruptLock = Any()
    private var active = true
    private val processes = ConcurrentHashMap.newKeySet<Process>()
    private val cancelHooks = ConcurrentHashMap.newKeySet<Runnable>()

    val isCancelled: Boolean
        get() = cancelled.get()

    fun registerProcess(proc: Process) {
        processes.add(proc)
        if (cancelled.get()) {
            BuildCancellation.destroyProcessTree(proc)
            processes.remove(proc)
            throw BuildCancelledException()
        }
    }

    fun unregisterProcess(proc: Process) {
        processes.remove(proc)
    }

    fun registerCancelHook(hook: Runnable) {
        cancelHooks.add(hook)
        if (cancelled.get()) {
            runCatching { hook.run() }
        }
    }

    fun unregisterCancelHook(hook: Runnable) {
        cancelHooks.remove(hook)
    }

    /** Marks the job cancelled, kills all tracked child processes, runs hooks, and interrupts the worker thread. */
    fun cancel() {
        cancelled.set(true)
        for (proc in processes) {
            BuildCancellation.destroyProcessTree(proc)
        }
        for (hook in cancelHooks) {
            runCatching { hook.run() }
        }
        synchronized(interruptLock) {
            if (active) {
                thread.interrupt()
            }
        }
    }

    fun finishAndClearInterrupt() {
        synchronized(interruptLock) {
            active = false
            // Clear any interrupt delivered before active became false so the worker thread
            // never hits ClosedByInterruptException while writing the RPC response frame.
            Thread.interrupted()
        }
        finished.countDown()
    }

    fun awaitFinished(timeoutMs: Long): Boolean =
        try {
            finished.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
}

/** Thread-local cancellation coordinator for in-flight `crow-daemon` jobs. */
internal object BuildCancellation {
    private val current = ThreadLocal<ActiveBuildJob?>()

    fun currentJob(): ActiveBuildJob? = current.get()

    fun isCancelled(): Boolean =
        current.get()?.isCancelled == true || Thread.currentThread().isInterrupted

    fun checkCancelled() {
        if (isCancelled()) {
            throw BuildCancelledException()
        }
    }

    inline fun <T> withJob(job: ActiveBuildJob, block: () -> T): T {
        val prev = current.get()
        current.set(job)
        return try {
            block()
        } finally {
            current.set(prev)
            job.finishAndClearInterrupt()
        }
    }

    /**
     * Associates [job] with the current worker thread for the duration of [block] without finishing
     * [job] on exit, so parallel worker tasks inherit cancellation and register hooks on the parent
     * job.
     */
    inline fun <T> withInheritedJob(job: ActiveBuildJob?, block: () -> T): T {
        if (job == null) return block()
        val prev = current.get()
        current.set(job)
        return try {
            block()
        } finally {
            current.set(prev)
        }
    }

    fun destroyProcessTree(proc: Process) {
        runCatching {
            proc.toHandle().descendants().forEach { child -> runCatching { child.destroyForcibly() } }
        }
        runCatching { proc.destroyForcibly() }
    }

    /**
     * Starts [pb], tracks its [Process] on the active job so `build/cancel` kills it immediately,
     * and converts cancellation / interruption during [handle] into [BuildCancelledException].
     */
    fun <T> runTrackedProcess(pb: ProcessBuilder, handle: (Process) -> T): T {
        checkCancelled()
        val proc = pb.start()
        val job = current.get()
        job?.registerProcess(proc)
        return try {
            val result = handle(proc)
            checkCancelled()
            result
        } catch (e: BuildCancelledException) {
            destroyProcessTree(proc)
            throw e
        } catch (e: InterruptedException) {
            destroyProcessTree(proc)
            if (isCancelled()) {
                throw BuildCancelledException()
            }
            Thread.currentThread().interrupt()
            throw e
        } catch (e: IOException) {
            if (isCancelled()) {
                destroyProcessTree(proc)
                throw BuildCancelledException()
            }
            throw e
        } finally {
            job?.unregisterProcess(proc)
            if (proc.isAlive) {
                destroyProcessTree(proc)
            }
        }
    }
}
