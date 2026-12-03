package crow.query

import crow.signals.Disposable
import crow.signals.flush
import kotlin.time.Duration

/**
 * Deterministic [QueryClock] for unit and property tests.
 *
 * Scheduled timers never fire on wall-clock time; advance virtual time explicitly with [advanceBy]
 * or [advanceTo]. Due timers run in `(at, seq)` order (earliest timestamp first, FIFO registration
 * order on ties), flushing the reactive graph after each timer fires.
 *
 * Pass an instance to [QueryClient] (`QueryClient(clock = TestQueryClock())`) to test `staleTime`,
 * `gcTime`, and retry backoff deterministically on the JVM.
 *
 * @param initialTimeMillis Starting virtual monotonic time in milliseconds.
 */
public class TestQueryClock(initialTimeMillis: Long = 0L) : QueryClock {
    private class ScheduledTask(
        val at: Long,
        val seq: Long,
        val run: () -> Unit,
        var cancelled: Boolean = false,
    )

    private var now: Long = initialTimeMillis
    private var nextSeq: Long = 0L
    private val tasks = ArrayList<ScheduledTask>()

    /** Number of currently scheduled, uncancelled timers waiting to fire. */
    public val pendingCount: Int
        get() = tasks.size

    override fun nowMillis(): Long = now

    override fun schedule(delayMillis: Long, task: () -> Unit): Disposable {
        val clampedDelay = delayMillis.coerceAtLeast(0L)
        val scheduled = ScheduledTask(at = now + clampedDelay, seq = nextSeq++, run = task)
        tasks += scheduled
        return Disposable {
            if (!scheduled.cancelled) {
                scheduled.cancelled = true
                tasks.remove(scheduled)
            }
        }
    }

    /**
     * Advances virtual time by [duration], running due timers in `(at, seq)` order and flushing
     * after each.
     */
    public fun advanceBy(duration: Duration) {
        require(!duration.isNegative()) {
            "Cannot advance TestQueryClock by a negative duration: $duration"
        }
        advanceTo(now + duration.inWholeMilliseconds)
    }

    /**
     * Advances virtual time to [millis], running due timers in `(at, seq)` order and flushing after
     * each.
     */
    public fun advanceTo(millis: Long) {
        require(millis >= now) { "Cannot move TestQueryClock backwards from $now ms to $millis ms" }
        while (true) {
            var earliestIdx = -1
            var earliest: ScheduledTask? = null
            for (i in tasks.indices) {
                val candidate = tasks[i]
                if (candidate.cancelled || candidate.at > millis) continue
                if (
                    earliest == null ||
                        candidate.at < earliest.at ||
                        (candidate.at == earliest.at && candidate.seq < earliest.seq)
                ) {
                    earliest = candidate
                    earliestIdx = i
                }
            }
            if (earliest == null) {
                now = millis
                return
            }
            tasks.removeAt(earliestIdx)
            now = earliest.at
            if (!earliest.cancelled) {
                earliest.run()
                flush()
            }
        }
    }
}
