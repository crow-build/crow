package crow.state

import crow.signals.Read
import crow.signals.signal
import crow.signals.untrack

/**
 * A single immutable point in a [TimeTravelController] timeline.
 *
 * @property timestampMs Monotonic timestamp in milliseconds from the controller's [MachineClock].
 * @property label Human-readable description of the intent or transition that produced [snapshot].
 * @property snapshot Captured state value at this point in time.
 */
public data class TimeTravelEntry<out S>(
    public val timestampMs: Long,
    public val label: String,
    public val snapshot: S,
)

/**
 * Bounded ring-buffer timeline for time-travel debugging, DevTools inspection, and deterministic
 * state replay.
 *
 * Records `(timestampMs, label, snapshot)` entries up to [capacity]. Calling [jumpTo], [stepBack],
 * or [stepForward] invokes [restore] untracked and updates reactive [currentIndex] and [entries]
 * signals. Recording a new entry while positioned in the past truncates the future branch.
 */
public class TimeTravelController<S>(
    public val capacity: Int = 100,
    private val clock: MachineClock = SystemMachineClock,
    private val restore: (S) -> Unit,
) {
    init {
        require(capacity > 0) { "TimeTravelController capacity must be positive, got $capacity" }
    }

    private val buffer = arrayOfNulls<TimeTravelEntry<S>?>(capacity)
    private var head = 0
    private var size = 0
    private var cursor = -1

    private val _entries = signal<List<TimeTravelEntry<S>>>(emptyList())
    private val _currentIndex = signal(-1)
    private val _canStepBack = signal(false)
    private val _canStepForward = signal(false)

    /** Reactive immutable list of recorded timeline entries in chronological order. */
    public val entries: Read<List<TimeTravelEntry<S>>>
        get() = _entries

    /** Index of the active snapshot in [entries], or `-1` when no entries have been recorded. */
    public val currentIndex: Read<Int>
        get() = _currentIndex

    /** `true` when [stepBack] can move to an earlier entry. */
    public val canStepBack: Read<Boolean>
        get() = _canStepBack

    /** `true` when [stepForward] can move to a later entry. */
    public val canStepForward: Read<Boolean>
        get() = _canStepForward

    /**
     * Appends a snapshot under [label] at the current [MachineClock.nowMs].
     *
     * If the timeline cursor is not at the latest entry, entries after [currentIndex] are discarded
     * before appending. When full, the oldest entry is evicted in O(1).
     */
    public fun record(label: String, snapshot: S) {
        if (cursor < size - 1) {
            for (i in (cursor + 1) until size) {
                buffer[(head + i) % capacity] = null
            }
            size = cursor + 1
        }
        val entry =
            TimeTravelEntry(
                timestampMs = clock.nowMs(),
                label = label,
                snapshot = snapshot,
            )
        if (size == capacity) {
            buffer[head] = entry
            head = (head + 1) % capacity
        } else {
            buffer[(head + size) % capacity] = entry
            size++
        }
        cursor = size - 1
        syncSignals()
    }

    /**
     * Restores the snapshot at [index] (0-based into [entries]). Returns `false` if [index] is out
     * of bounds.
     */
    public fun jumpTo(index: Int): Boolean {
        if (index < 0 || index >= size) return false
        val entry = entryAt(index) ?: return false
        cursor = index
        untrack { restore(entry.snapshot) }
        syncSignals()
        return true
    }

    /**
     * Moves one entry backward in the timeline. Returns `false` if already at the start or empty.
     */
    public fun stepBack(): Boolean = jumpTo(cursor - 1)

    /**
     * Moves one entry forward in the timeline. Returns `false` if already at the latest entry or
     * empty.
     */
    public fun stepForward(): Boolean = jumpTo(cursor + 1)

    /** Clears all recorded entries and resets [currentIndex] to `-1`. */
    public fun clear() {
        for (i in 0 until size) {
            buffer[(head + i) % capacity] = null
        }
        head = 0
        size = 0
        cursor = -1
        syncSignals()
    }

    /**
     * Creates a [StoreMiddleware] that automatically records post-intent snapshots into this
     * controller after every dispatched intent.
     */
    public fun <I> recordingMiddleware(
        snapshot: () -> S,
        labelOf: (I) -> String = { it.toString() },
    ): StoreMiddleware<I> = StoreMiddleware { intent, next ->
        next(intent)
        record(labelOf(intent), untrack { snapshot() })
    }

    private fun entryAt(index: Int): TimeTravelEntry<S>? = buffer[(head + index) % capacity]

    private fun syncSignals() {
        val list = ArrayList<TimeTravelEntry<S>>(size)
        for (i in 0 until size) {
            entryAt(i)?.let { list.add(it) }
        }
        _entries.value = list
        _currentIndex.value = cursor
        _canStepBack.value = cursor > 0
        _canStepForward.value = cursor >= 0 && cursor < size - 1
    }
}
