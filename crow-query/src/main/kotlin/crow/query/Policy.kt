package crow.query

import crow.signals.Crow
import crow.signals.Disposable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * How one query's cache entries behave. Declared once with the query, not per call site, so every
 * screen reading the same data agrees on how fresh it must be.
 *
 * @param staleTime how long loaded data counts as fresh. A screen that starts observing stale data
 *   shows it at once and revalidates in the background. [Duration.ZERO] (the default) revalidates
 *   on every new observer; [Duration.INFINITE] suits data that never changes (a Pokédex entry).
 * @param gcTime how long an entry nobody observes stays cached before it is dropped. Memory
 *   pressure ([QueryClient.trim]) and the client's entry cap can drop it sooner.
 * @param retries how many times a failed fetch is retried before the error is shown.
 * @param retryDelay the wait before retry number `attempt` (1-based); exponential by default.
 * @param revalidateOnForeground revalidate stale observed entries whenever an observing scope
 *   becomes active again — both when the app returns to the foreground (via
 *   [QueryClient.onForeground] or the host reactivating its root owner) and when a covered or
 *   off-screen UI scope is revealed.
 * @param revalidateOnReconnect revalidate stale observed entries when the network comes back
 *   ([QueryClient.onReconnect]).
 */
public class QueryPolicy(
    public val staleTime: Duration = Duration.ZERO,
    public val gcTime: Duration = 5.minutes,
    public val retries: Int = 3,
    public val retryDelay: (attempt: Int) -> Duration = ::exponentialBackoff,
    public val revalidateOnForeground: Boolean = true,
    public val revalidateOnReconnect: Boolean = true,
) {
    init {
        require(retries >= 0) { "retries must be >= 0, was $retries" }
    }
}

/** 1 s, 2 s, 4 s, … capped at 30 s: backs off from a struggling server without waiting forever. */
public fun exponentialBackoff(attempt: Int): Duration {
    val seconds = 1L shl (attempt - 1).coerceIn(0, 5)
    return minOf(seconds.seconds, 30.seconds)
}

/**
 * Time for a [QueryClient]: staleness, garbage collection and retry delays. Tests pass a
 * [TestQueryClock] they advance by hand, so cache timing is deterministic.
 */
public interface QueryClock {
    /** Monotonic milliseconds; only differences matter. */
    public fun nowMillis(): Long

    /** Runs [task] on the graph thread after [delayMillis]; disposing cancels it. */
    public fun schedule(delayMillis: Long, task: () -> Unit): Disposable

    /** Default production clock implementations. */
    public companion object {
        /** Real time: a monotonic clock, timers resuming on `Dispatchers.Crow`. */
        public val Monotonic: QueryClock =
            object : QueryClock {
                private val start = TimeSource.Monotonic.markNow()
                private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Crow)

                override fun nowMillis(): Long = start.elapsedNow().inWholeMilliseconds

                override fun schedule(delayMillis: Long, task: () -> Unit): Disposable {
                    val job = scope.launch {
                        delay(delayMillis)
                        task()
                    }
                    return Disposable { job.cancel() }
                }
            }
    }
}
