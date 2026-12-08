package crow.signals

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob

/**
 * The current owner's [Owner.coroutineScope]. Call it while mounting (or inside an owner-restoring
 * handler) and launch from the captured scope when running in coroutines or unowned callbacks.
 *
 * @throws NoOwnerException outside an owner.
 */
public fun currentCoroutineScope(): CoroutineScope {
    val owner =
        Runtime.owner
            ?: throw NoOwnerException(
                "currentCoroutineScope() needs an owner: capture it while mounting, then launch from it"
            )
    return owner.coroutineScope
}

/**
 * [Owner.coroutineScope]'s implementation: a supervisor job whose failures go to [owner]'s
 * boundary.
 */
internal class OwnerCoroutineScope(owner: Owner) : CoroutineScope {
    override val coroutineContext: CoroutineContext =
        SupervisorJob() +
            GraphDispatcher +
            CoroutineExceptionHandler { _, error -> reportUncaught(owner, error) }

    override fun toString(): String = "OwnerCoroutineScope"
}

/** What a disposed owner hands out: `launch` on it starts nothing. Shared, so it costs nothing. */
internal object CancelledScope : CoroutineScope {
    override val coroutineContext: CoroutineContext = Job().apply { cancel() } + GraphDispatcher

    override fun toString(): String = "CancelledScope"
}

/**
 * Routes a coroutine's uncaught [error] to [owner]'s nearest error boundary.
 *
 * Never calls [handleError] directly: the failure may surface off the graph thread (after
 * `withContext(Dispatchers.IO)`), outside a flush (where [handleError] throws into kotlinx, which
 * would only log it), or inside a tracking scope. Queued on the graph thread, it runs inside a
 * flush with no observer. A disposed owner has lost its parent, so its failure is reported as
 * uncaught (thrown out of [flush]) rather than dropped.
 */
internal fun reportUncaught(owner: Owner, error: Throwable) {
    Runtime.tasks.add(Runnable { handleError(if (owner.isDisposed) null else owner, error) })
    Runtime.scheduler.requestFlush()
}
