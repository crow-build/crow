package crow.state

import crow.signals.Read
import crow.signals.signal
import crow.signals.untrack

/**
 * Bounded O(1) ring-buffer undo/redo history over an application-chosen state slice [S].
 *
 * Call [record] right before mutating state so the pre-mutation snapshot is pushed onto the undo
 * ring buffer. Calling [undo] captures the current live snapshot onto the redo stack and restores
 * the previous snapshot; calling [redo] reverses that step. Recording a new edit clears the redo
 * stack.
 *
 * All metadata properties ([canUndo], [canRedo], [undoCount], [redoCount], [lastUndoLabel],
 * [lastRedoLabel]) are fine-grained reactive [Read]s that can bind directly to toolbar buttons.
 */
public class UndoHistory<S>(
    public val capacity: Int = 50,
    private val snapshot: () -> S,
    private val restore: (S) -> Unit,
) {
    private class Entry<S>(val label: String, val state: S)

    private class RingStack<E>(private val capacity: Int) {
        private val buffer = arrayOfNulls<Any?>(capacity)
        private var head = 0
        var size: Int = 0
            private set

        fun push(item: E) {
            if (size == capacity) {
                buffer[head] = item
                head = (head + 1) % capacity
            } else {
                val index = (head + size) % capacity
                buffer[index] = item
                size++
            }
        }

        @Suppress("UNCHECKED_CAST") // RingStack only inserts elements of type E.
        fun pop(): E? {
            if (size == 0) return null
            size--
            val index = (head + size) % capacity
            val value = buffer[index] as E
            buffer[index] = null
            return value
        }

        @Suppress("UNCHECKED_CAST") // RingStack only inserts elements of type E.
        fun peek(): E? {
            if (size == 0) return null
            val index = (head + size - 1) % capacity
            return buffer[index] as E
        }

        fun clear() {
            for (i in 0 until size) {
                buffer[(head + i) % capacity] = null
            }
            head = 0
            size = 0
        }
    }

    init {
        require(capacity > 0) { "UndoHistory capacity must be positive, got $capacity" }
    }

    private val undoStack = RingStack<Entry<S>>(capacity)
    private val redoStack = RingStack<Entry<S>>(capacity)

    private val _undoCount = signal(0)
    private val _redoCount = signal(0)
    private val _canUndo = signal(false)
    private val _canRedo = signal(false)
    private val _lastUndoLabel = signal<String?>(null)
    private val _lastRedoLabel = signal<String?>(null)

    /** `true` while at least one snapshot can be undone. */
    public val canUndo: Read<Boolean>
        get() = _canUndo

    /** `true` while at least one undone snapshot can be redone. */
    public val canRedo: Read<Boolean>
        get() = _canRedo

    /** Number of snapshots currently available to [undo]. */
    public val undoCount: Read<Int>
        get() = _undoCount

    /** Number of snapshots currently available to [redo]. */
    public val redoCount: Read<Int>
        get() = _redoCount

    /** Label of the next entry that [undo] will revert, or `null` when empty. */
    public val lastUndoLabel: Read<String?>
        get() = _lastUndoLabel

    /** Label of the next entry that [redo] will reapply, or `null` when empty. */
    public val lastRedoLabel: Read<String?>
        get() = _lastRedoLabel

    /**
     * Captures the current state via `snapshot()` (untracked) and pushes it onto the undo ring
     * buffer under [label]. Clears any pending redo branch.
     */
    public fun record(label: String = "") {
        val captured = untrack { snapshot() }
        undoStack.push(Entry(label, captured))
        redoStack.clear()
        syncSignals()
    }

    /**
     * Restores the most recently recorded snapshot and pushes the current live state onto the redo
     * stack. Returns `false` if the undo stack is empty.
     */
    public fun undo(): Boolean {
        val entry = undoStack.pop() ?: return false
        val current = untrack { snapshot() }
        redoStack.push(Entry(entry.label, current))
        untrack { restore(entry.state) }
        syncSignals()
        return true
    }

    /**
     * Reapplies the most recently undone snapshot and pushes the current live state back onto the
     * undo stack. Returns `false` if the redo stack is empty.
     */
    public fun redo(): Boolean {
        val entry = redoStack.pop() ?: return false
        val current = untrack { snapshot() }
        undoStack.push(Entry(entry.label, current))
        untrack { restore(entry.state) }
        syncSignals()
        return true
    }

    /** Drops all undo and redo entries and resets reactive counters to zero. */
    public fun clear() {
        undoStack.clear()
        redoStack.clear()
        syncSignals()
    }

    private fun syncSignals() {
        _undoCount.value = undoStack.size
        _redoCount.value = redoStack.size
        _canUndo.value = undoStack.size > 0
        _canRedo.value = redoStack.size > 0
        _lastUndoLabel.value = undoStack.peek()?.label
        _lastRedoLabel.value = redoStack.peek()?.label
    }
}

/**
 * Creates a bounded [UndoHistory] over an explicit [snapshot] / [restore] pair with zero
 * reflection.
 */
public fun <S> undoHistory(
    capacity: Int = 50,
    snapshot: () -> S,
    restore: (S) -> Unit,
): UndoHistory<S> = UndoHistory(capacity = capacity, snapshot = snapshot, restore = restore)
