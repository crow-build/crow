package crow.system

import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.signals.Crow
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** [ProcessKey] attaching the single `crow-system` process [CoroutineScope] per [ProcessHost]. */
internal val SystemScopeProcessKey: ProcessKey<ProcessSystemScope> = ProcessKey("crow.system.scope")

/**
 * Process-lifetime supervised [CoroutineScope] on [Dispatchers.Crow] tied to [ProcessHost.owner].
 *
 * Implements [AutoCloseable] so [ProcessHost.getOrPut] automatically cancels the underlying
 * [SupervisorJob] when [ProcessHost.owner] is disposed. Uncaught child failures are logged and
 * isolated from sibling coroutines.
 */
internal class ProcessSystemScope(
    private val onUnhandledException: (Throwable) -> Unit = { err ->
        SystemLog.error(TAG, "Unhandled exception in crow-system process scope", err)
    }
) : AutoCloseable {
    internal val job: CompletableJob = SupervisorJob()

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        onUnhandledException(throwable)
    }

    internal val scope: CoroutineScope = CoroutineScope(job + Dispatchers.Crow + exceptionHandler)

    override fun close() {
        job.cancel()
    }

    private companion object {
        const val TAG = "CrowSystem"
    }
}

/**
 * Returns the process-lifetime supervised [CoroutineScope] on [Dispatchers.Crow] for this
 * [ProcessHost], creating it lazily via [SystemScopeProcessKey] and cancelling it when
 * [ProcessHost.owner] disposes.
 */
internal val ProcessHost.systemScope: CoroutineScope
    get() =
        getOrPut(SystemScopeProcessKey) {
                val holder = ProcessSystemScope()
                if (owner.isDisposed) holder.close()
                holder
            }
            .scope
