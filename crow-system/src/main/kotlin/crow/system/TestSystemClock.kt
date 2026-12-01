package crow.system

import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.signals.Disposable
import java.util.PriorityQueue
import kotlin.time.Duration

/**
 * Shared deterministic fake clock for `crow-system` test doubles (`FakeNotifications`, `FakeWork`,
 * `FakeAlarms`, `FakeForeground`, and `FakePermissions`; `SYSTEM.md` "Testing").
 *
 * All test doubles attached to the same [ProcessHost] share a single [TestSystemClock] instance so
 * cross-capability chains (such as an alarm handler that enqueues delayed background work) advance
 * together in exact chronological order.
 *
 * @param initialTimeMillis Starting fake epoch time in milliseconds (defaults to
 *   [DEFAULT_INITIAL_TIME_MILLIS], 2026-01-01T00:00:00Z).
 */
public class TestSystemClock(initialTimeMillis: Long = DEFAULT_INITIAL_TIME_MILLIS) {
    private class ScheduledTask(
        val dueMillis: Long,
        val seq: Long,
        val action: () -> Unit,
    ) : Comparable<ScheduledTask> {
        @Volatile var cancelled: Boolean = false

        override fun compareTo(other: ScheduledTask): Int {
            val byTime = dueMillis.compareTo(other.dueMillis)
            return if (byTime != 0) byTime else seq.compareTo(other.seq)
        }
    }

    private val lock = Any()
    private var currentMillis: Long = initialTimeMillis
    private var nextSeq: Long = 0L
    private val queue = PriorityQueue<ScheduledTask>()

    /** Current fake epoch timestamp in milliseconds. */
    public val nowMillis: Long
        get() = synchronized(lock) { currentMillis }

    /**
     * Advances the fake clock by non-negative [duration], stepping [nowMillis] to each due
     * scheduled callback in chronological order so callbacks that schedule further work see the
     * exact firing timestamp.
     *
     * @throws IllegalArgumentException if [duration] is negative.
     */
    public fun advanceBy(duration: Duration) {
        require(!duration.isNegative()) {
            "Cannot advance TestSystemClock by a negative duration: $duration"
        }
        val delta = duration.inWholeMilliseconds
        val target = synchronized(lock) { currentMillis + delta }
        advanceTo(target)
    }

    /**
     * Advances the fake clock forward to [epochMillis], firing every scheduled callback due at or
     * before [epochMillis] in chronological order.
     *
     * @throws IllegalArgumentException if [epochMillis] is earlier than [nowMillis].
     */
    public fun advanceTo(epochMillis: Long) {
        synchronized(lock) {
            require(epochMillis >= currentMillis) {
                "Cannot advance TestSystemClock backwards from $currentMillis to $epochMillis"
            }
        }
        while (true) {
            val next =
                synchronized(lock) {
                    while (queue.peek()?.cancelled == true) {
                        queue.poll()
                    }
                    val head = queue.peek()
                    if (head != null && head.dueMillis <= epochMillis) {
                        queue.poll()
                        if (head.dueMillis > currentMillis) {
                            currentMillis = head.dueMillis
                        }
                        head
                    } else {
                        if (epochMillis > currentMillis) {
                            currentMillis = epochMillis
                        }
                        null
                    }
                } ?: break
            if (!next.cancelled) {
                next.action()
            }
        }
    }

    /**
     * Schedules [action] to run when the clock reaches [epochMillis] via [advanceBy] or
     * [advanceTo]. Disposing the returned [Disposable] cancels the scheduled task.
     */
    internal fun scheduleAt(epochMillis: Long, action: () -> Unit): Disposable {
        val task =
            synchronized(lock) {
                ScheduledTask(dueMillis = epochMillis, seq = nextSeq++, action = action).also {
                    queue.add(it)
                }
            }
        return Disposable {
            task.cancelled = true
            synchronized(lock) { queue.remove(task) }
        }
    }

    /**
     * Schedules [action] to run after [delay] from the current [nowMillis].
     *
     * @throws IllegalArgumentException if [delay] is negative.
     */
    internal fun scheduleAfter(delay: Duration, action: () -> Unit): Disposable {
        require(!delay.isNegative()) { "Cannot schedule a task with negative delay: $delay" }
        val due = synchronized(lock) { currentMillis + delay.inWholeMilliseconds }
        return scheduleAt(due, action)
    }

    public companion object {
        /** Default starting epoch timestamp (`2026-01-01T00:00:00Z`). */
        public const val DEFAULT_INITIAL_TIME_MILLIS: Long = 1_767_225_600_000L
    }
}

/** [ProcessKey] attaching one shared [TestSystemClock] per non-Android [ProcessHost]. */
internal val SystemClockProcessKey: ProcessKey<TestSystemClock> =
    ProcessKey("crow.system.testClock")

/** Shared [TestSystemClock] attached lazily to this [ProcessHost] for `crow-system` fakes. */
internal val ProcessHost.systemClock: TestSystemClock
    get() = getOrPut(SystemClockProcessKey) { TestSystemClock() }
