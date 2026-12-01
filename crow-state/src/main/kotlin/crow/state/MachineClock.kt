package crow.state

import crow.signals.Crow
import crow.signals.Disposable
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Injectable clock used by [StateMachine] `after(...)` timers and [TimeTravelController]
 * timestamps.
 *
 * Keeping time behind an injectable interface lets production code schedule delayed transitions on
 * `Dispatchers.Crow` while unit tests use [TestMachineClock] to advance time deterministically
 * without real wall-clock delays.
 */
public interface MachineClock {
    /** Monotonic current time in milliseconds. */
    public fun nowMs(): Long

    /**
     * Schedules [onFire] to run on the graph thread after [delay].
     *
     * Disposing the returned [Disposable] cancels the pending callback if it has not fired yet.
     */
    public fun schedule(delay: Duration, onFire: () -> Unit): Disposable
}

/**
 * Default [MachineClock] backed by [TimeSource.Monotonic] and `kotlinx.coroutines.delay` dispatched
 * onto [Dispatchers.Crow].
 */
public object SystemMachineClock : MachineClock {
    private val origin = TimeSource.Monotonic.markNow()

    override fun nowMs(): Long = origin.elapsedNow().inWholeMilliseconds

    override fun schedule(delay: Duration, onFire: () -> Unit): Disposable {
        val job = Job()
        val scope = CoroutineScope(Dispatchers.Crow + job)
        scope.launch {
            if (delay.isPositive()) {
                delay(delay)
            }
            if (job.isActive) {
                onFire()
            }
        }
        return Disposable { job.cancel() }
    }
}

/**
 * Deterministic [MachineClock] for unit and property tests.
 *
 * Scheduled timers never fire on wall-clock time; advance virtual time explicitly with [advanceBy]
 * or [advanceTo]. Tasks scheduled for the same virtual millisecond fire in FIFO registration order.
 */
public class TestMachineClock(initialTimeMs: Long = 0L) : MachineClock {
    private class ScheduledTask(
        val id: Long,
        val fireAtMs: Long,
        val onFire: () -> Unit,
        var cancelled: Boolean = false,
    )

    private var currentMs: Long = initialTimeMs
    private var nextId: Long = 0L
    private val pending = ArrayList<ScheduledTask>()

    /** Number of currently scheduled, uncancelled timers waiting to fire. */
    public val pendingCount: Int
        get() = pending.size

    override fun nowMs(): Long = currentMs

    override fun schedule(delay: Duration, onFire: () -> Unit): Disposable {
        val delayMs = delay.inWholeMilliseconds.coerceAtLeast(0L)
        val task =
            ScheduledTask(
                id = nextId++,
                fireAtMs = currentMs + delayMs,
                onFire = onFire,
            )
        pending.add(task)
        return Disposable {
            if (!task.cancelled) {
                task.cancelled = true
                pending.remove(task)
            }
        }
    }

    /**
     * Advances virtual time by [duration], firing every timer due up to the new timestamp in order.
     */
    public fun advanceBy(duration: Duration) {
        require(!duration.isNegative()) {
            "Cannot advance TestMachineClock by a negative duration: $duration"
        }
        advanceTo(currentMs + duration.inWholeMilliseconds)
    }

    /**
     * Advances virtual time to [targetMs], firing every timer due at or before [targetMs] in order.
     */
    public fun advanceTo(targetMs: Long) {
        require(targetMs >= currentMs) {
            "Cannot move TestMachineClock backwards from $currentMs ms to $targetMs ms"
        }
        while (true) {
            var earliestIdx = -1
            var earliest: ScheduledTask? = null
            for (i in pending.indices) {
                val candidate = pending[i]
                if (candidate.cancelled || candidate.fireAtMs > targetMs) continue
                if (
                    earliest == null ||
                        candidate.fireAtMs < earliest.fireAtMs ||
                        (candidate.fireAtMs == earliest.fireAtMs && candidate.id < earliest.id)
                ) {
                    earliest = candidate
                    earliestIdx = i
                }
            }
            if (earliest == null) {
                currentMs = targetMs
                return
            }
            pending.removeAt(earliestIdx)
            currentMs = earliest.fireAtMs
            if (!earliest.cancelled) {
                earliest.onFire()
            }
        }
    }
}
