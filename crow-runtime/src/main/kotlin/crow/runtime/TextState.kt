package crow.runtime

import crow.signals.Disposable
import crow.signals.Lane
import crow.signals.Signal
import crow.signals.latest
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.signal
import crow.signals.untrack
import kotlin.jvm.JvmInline

/**
 * A range of text offsets in UTF-16 code units packed into a single `Long` (zero allocation, RFC
 * §10): [start] to [end] (not necessarily ordered; reversed selections have `start > end`).
 */
@JvmInline
public value class TextRange internal constructor(private val packed: Long) {
    /**
     * Creates a range from `start` to `end` (defaults to a collapsed caret at `start`).
     *
     * @param start Anchor/start offset in UTF-16 code units.
     * @param end Focus/end offset in UTF-16 code units (defaults to `start`).
     */
    public constructor(
        start: Int,
        end: Int = start,
    ) : this((start.toLong() shl 32) or (end.toLong() and 0xFFFFFFFFL))

    /** The anchor/start offset in UTF-16 code units. */
    public val start: Int
        get() = (packed shr 32).toInt()

    /** The focus/end offset in UTF-16 code units. */
    public val end: Int
        get() = packed.toInt()

    /** The smaller of [start] and [end]. */
    public val min: Int
        get() = minOf(start, end)

    /** The larger of [start] and [end]. */
    public val max: Int
        get() = maxOf(start, end)

    /** `true` when [start] equals [end] (a zero-width caret). */
    public val collapsed: Boolean
        get() = start == end

    /** Number of UTF-16 code units covered (`max - min`). */
    public val length: Int
        get() = max - min

    /** Formats as `"TextRange(start, end)"`. */
    override fun toString(): String = "TextRange($start, $end)"
}

/**
 * Rewrites or rejects an edit before it is committed (RFC §10): a filter, a mask, a length limit,
 * or case conversion. Receives the mutable edit result and the text before the edit, mutates the
 * result in place (or reverts it), and lets the IME bridge observe only the final committed delta.
 */
public fun interface InputTransformation {
    /** Transforms [edit] in place before it commits, given the pre-edit text [before]. */
    public fun transform(edit: TextEditScope, before: CharSequence)
}

/**
 * Bidirectional offset mapping between [TextState.text] (original) and the text drawn after an
 * [OutputTransformation] (transformed) (RFC §10).
 *
 * Used by the renderer to place the caret, draw selection highlights and IME composition
 * underlines, and map taps back to offsets in the original text while the IME continues to work on
 * the untransformed [TextState.text].
 *
 * Both directions must be monotonic (`a <= b` implies `f(a) <= f(b)`) and return offsets within
 * `0..transformed.length` and `0..original.length` respectively.
 */
public interface OffsetMapping {
    /**
     * Maps an offset in the original text (`0..original.length`) to an offset in the transformed
     * text.
     */
    public fun originalToTransformed(offset: Int): Int

    /**
     * Maps an offset in the transformed text (`0..transformed.length`) back to an offset in the
     * original text.
     */
    public fun transformedToOriginal(offset: Int): Int

    /** Standard offset-mapping implementations. */
    public companion object {
        /** One-to-one offset mapping (for 1:1 character masks such as [PasswordTransformation]). */
        public val Identity: OffsetMapping =
            object : OffsetMapping {
                override fun originalToTransformed(offset: Int): Int = offset

                override fun transformedToOriginal(offset: Int): Int = offset
            }
    }
}

/**
 * The display text produced by an [OutputTransformation] together with the [OffsetMapping] between
 * original and transformed character offsets (RFC §10).
 *
 * @param text Display text rendered on screen.
 * @param offsetMapping Bidirectional mapping between original and display offsets.
 */
public class TransformedText(
    public val text: CharSequence,
    public val offsetMapping: OffsetMapping = OffsetMapping.Identity,
) {
    /** Structural equality on [text] and [offsetMapping]. */
    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is TransformedText && text == other.text && offsetMapping == other.offsetMapping)

    /** Hash code derived from [text] and [offsetMapping]. */
    override fun hashCode(): Int = 31 * text.hashCode() + offsetMapping.hashCode()

    /** Formats as `"TransformedText(text)"`. */
    override fun toString(): String = "TransformedText($text)"
}

/**
 * Transforms how a text field's text is displayed without changing [TextState.text] (RFC §10):
 * password masking ([PasswordTransformation]), phone or card grouping ([GroupingTransformation]),
 * or visual formatting.
 *
 * Unlike [InputTransformation], which edits the buffer before commit, an [OutputTransformation] is
 * display-only: the IME and [TextState] always see the original text, and the returned
 * [TransformedText.offsetMapping] maps caret, selection, composition and tap positions between the
 * original text and what is drawn.
 */
public fun interface OutputTransformation {
    /** Produces the display [TransformedText] and offset mapping for [text]. */
    public fun transform(text: CharSequence): TransformedText
}

/**
 * An [OutputTransformation] that replaces every UTF-16 code unit with `mask` (`•` by default) for
 * display while keeping [TextState.text] and the IME buffer unchanged (RFC §10).
 *
 * Use [PasswordTransformation] directly as a singleton for the default bullet mask, or construct
 * `PasswordTransformation('*')` for a custom mask character.
 *
 * @param mask Replacement character rendered for each code unit of the original text.
 */
public class PasswordTransformation(public val mask: Char = '\u2022') : OutputTransformation {
    /** Replaces every UTF-16 code unit in [text] with [mask] using [OffsetMapping.Identity]. */
    override fun transform(text: CharSequence): TransformedText =
        TransformedText(
            if (text.isEmpty()) "" else mask.toString().repeat(text.length),
            OffsetMapping.Identity,
        )

    /**
     * Default bullet (`•`) [PasswordTransformation] instance usable directly without allocating.
     */
    public companion object : OutputTransformation by PasswordTransformation()
}

/**
 * An [OutputTransformation] that inserts `separator` between character groups of sizes given by
 * `groups` (repeating the last group size if the text continues past the listed groups), with a
 * monotonic [OffsetMapping] between original and formatted offsets (RFC §10).
 *
 * Examples:
 * - `GroupingTransformation(3, 3, 4)` formats `"4155550199"` as `"415 555 0199"` (phone number).
 * - `GroupingTransformation(4)` formats `"1234567890123456"` as `"1234 5678 9012 3456"` (card
 *   number).
 *
 * @param groups Positive character counts for successive groups; the last count repeats for
 *   remaining characters.
 * @param separator Delimiter inserted between consecutive groups.
 */
public class GroupingTransformation(
    private vararg val groups: Int,
    public val separator: CharSequence = " ",
) : OutputTransformation {
    init {
        require(groups.all { it > 0 }) { "Group sizes must be positive" }
    }

    /**
     * Formats [text] with [separator] between groups and builds the corresponding [OffsetMapping].
     */
    override fun transform(text: CharSequence): TransformedText {
        val n = text.length
        val sepLen = separator.length
        if (n == 0 || sepLen == 0 || groups.isEmpty())
            return TransformedText(text, OffsetMapping.Identity)

        var breakCount = 0
        var pos = 0
        var gIndex = 0
        while (true) {
            pos += groups[minOf(gIndex, groups.lastIndex)]
            if (pos >= n) break
            breakCount++
            gIndex++
        }
        if (breakCount == 0) return TransformedText(text, OffsetMapping.Identity)

        val breaks = IntArray(breakCount)
        val out = StringBuilder(n + breakCount * sepLen)
        var prev = 0
        pos = 0
        for (i in 0 until breakCount) {
            pos += groups[minOf(i, groups.lastIndex)]
            breaks[i] = pos
            out.append(text, prev, pos)
            out.append(separator)
            prev = pos
        }
        out.append(text, prev, n)
        val transformedLength = out.length

        val mapping =
            object : OffsetMapping {
                override fun originalToTransformed(offset: Int): Int {
                    val o = offset.coerceIn(0, n)
                    var count = 0
                    for (b in breaks) {
                        if (b < o) count++ else break
                    }
                    return o + count * sepLen
                }

                override fun transformedToOriginal(offset: Int): Int {
                    val t = offset.coerceIn(0, transformedLength)
                    for (i in breaks.indices) {
                        val b = breaks[i]
                        val sepStart = b + i * sepLen
                        val sepEnd = sepStart + sepLen
                        if (t <= sepStart) return t - i * sepLen
                        if (t <= sepEnd) return b
                    }
                    return t - breakCount * sepLen
                }
            }
        return TransformedText(out.toString(), mapping)
    }
}

/** What changed in a [TextState] edit, for platform bridges (the IME connection). */
public class TextChange
internal constructor(
    /** Whether the text itself changed (not just the selection or composition). */
    public val textChanged: Boolean,
    /** Whether the edit came from the IME (the bridge then has nothing to tell it). */
    public val fromIme: Boolean,
    /** Whether a transformation rewrote what the IME was composing (the IME must restart). */
    public val rewroteComposition: Boolean,
    /**
     * Whether the IME's view of the text is now wrong and input must restart: the IME's result was
     * rewritten, or an edit that didn't come from the IME replaced its composition.
     */
    public val needsRestart: Boolean = rewroteComposition,
    /**
     * Whether [TextState.maxLength] or an [InputTransformation] reverted this edit (via
     * [TextEditScope.revertAllChanges]), allowing callers to detect rejection without comparing
     * field values.
     */
    public val reverted: Boolean = false,
)

/**
 * The source of truth of an editable text (RFC §10): text, selection and IME composition, with
 * undo. Fine-grained: [text], [selection] and [composition] are separate tracked values, so UI that
 * reads only the text doesn't update on caret moves. Writes are in the immediate lane: typing is
 * never held behind async work it starts. Each [edit] is atomic and runs the [inputTransformation]
 * before committing.
 *
 * The IME operations ([commitText], [setComposingText], …) follow Android's `InputConnection`
 * semantics and are what the platform bridge calls; apps use [edit], [setText], [undo], [redo].
 */
public class TextState(
    initial: String = "",
    initialSelection: TextRange = TextRange(initial.length),
) {
    private val buffer = StringBuilder(initial)
    private val textValue = signal(initial, lane = Lane.Immediate)
    private val selectionValue =
        signal(clamp(initialSelection, initial.length), lane = Lane.Immediate)
    private val compositionValue = signal<TextRange?>(null, lane = Lane.Immediate)
    private val undoDepth = signal(0, lane = Lane.Immediate)

    /** The text. Tracked. */
    public val text: String
        get() = textValue.value

    /** The selection (collapsed: the caret). Tracked. */
    public val selection: TextRange
        get() = selectionValue.value

    /** The range the IME is composing, or null. Tracked. */
    public val composition: TextRange?
        get() = compositionValue.value

    /** Runs before each edit commits; see [InputTransformation]. */
    public var inputTransformation: InputTransformation? = null

    /**
     * Edits that would make the text longer than this are rejected (the IME is told to restart).
     */
    public var maxLength: Int = Int.MAX_VALUE

    private val listeners = ArrayList<(TextChange) -> Unit>(1)

    /** Registers a listener for every committed change; returns its remover. */
    public fun addChangeListener(listener: (TextChange) -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    // --- Editing -----------------------------------------------------------------------------

    /** Edits the text atomically: [block] works on a copy; the result commits in one change. */
    public fun edit(block: TextEditScope.() -> Unit) {
        commit(fromIme = false, keepComposition = false, block)
    }

    /** Replaces the whole text and puts the caret at its end. */
    public fun setText(value: String): Unit = edit {
        replace(0, length, value)
        select(value.length)
    }

    /** Clears the text and resets the caret to `0`. */
    public fun clear(): Unit = setText("")

    // --- Undo --------------------------------------------------------------------------------

    private class Snapshot(val text: String, val selection: TextRange)

    private val undoStack = ArrayList<Snapshot>()
    private val redoStack = ArrayList<Snapshot>()
    private var lastTypingEnd = -1

    /** Whether [undo] would do something. Tracked. */
    public val canUndo: Boolean
        get() = undoDepth.value.let { undoStack.isNotEmpty() }

    /** Whether [redo] would do something. Tracked. */
    public val canRedo: Boolean
        get() = undoDepth.value.let { redoStack.isNotEmpty() }

    /** Restores the previous snapshot from the undo stack, if any. Call on the UI/graph thread. */
    public fun undo() {
        val previous = undoStack.removeLastOrNull() ?: return
        redoStack += Snapshot(buffer.toString(), selectionValue.peek())
        restore(previous)
    }

    /**
     * Re-applies the most recently undone snapshot from the redo stack, if any. Call on the
     * UI/graph thread.
     */
    public fun redo() {
        val next = redoStack.removeLastOrNull() ?: return
        undoStack += Snapshot(buffer.toString(), selectionValue.peek())
        restore(next)
    }

    private fun restore(snapshot: Snapshot) {
        val textChanged = snapshot.text != buffer.toString()
        val hadComposition = compositionValue.peek() != null
        buffer.setLength(0)
        buffer.append(snapshot.text)
        lastTypingEnd = -1
        undoDepth.value = undoDepth.peek() + 1
        publish(
            snapshot.selection,
            null,
            TextChange(
                textChanged = textChanged,
                fromIme = false,
                rewroteComposition = false,
                needsRestart = hadComposition && textChanged,
            ),
        )
    }

    // --- IME operations (Android InputConnection semantics) ------------------------------------

    /**
     * Replaces the composition (or else the selection) with [text]; the caret goes per
     * [newCursorPosition].
     */
    public fun commitText(text: CharSequence, newCursorPosition: Int): Unit =
        imeEdit(keepComposition = false) {
            val range = composition ?: selection
            replace(range.min, range.max, text)
            select(cursorAfter(range.min, text.length, newCursorPosition))
        }

    /**
     * Replaces the composition (or else the selection) with [text] and marks it as the composition.
     */
    public fun setComposingText(text: CharSequence, newCursorPosition: Int): Unit =
        imeEdit(keepComposition = true) {
            val range = composition ?: selection
            replace(range.min, range.max, text)
            composition =
                if (text.isEmpty()) null else TextRange(range.min, range.min + text.length)
            select(cursorAfter(range.min, text.length, newCursorPosition))
        }

    /** Marks existing text from [start] to [end] as the composition. */
    public fun setComposingRegion(start: Int, end: Int): Unit =
        imeEdit(keepComposition = true) {
            val a = start.coerceIn(0, length)
            val b = end.coerceIn(0, length)
            composition = if (a == b) null else TextRange(minOf(a, b), maxOf(a, b))
        }

    /** Ends the composition, keeping its text. */
    public fun finishComposingText(): Unit = imeEdit(keepComposition = false) {}

    /**
     * Deletes [before] UTF-16 units before the selection and [after] units after it, leaving the
     * selection itself; never splits a surrogate pair.
     */
    public fun deleteSurroundingText(before: Int, after: Int): Unit =
        imeEdit(keepComposition = true) {
            val sel = selection
            var afterStart = sel.max
            var afterEnd = sel.max
            if (after > 0) {
                if (isMidSurrogate(afterStart)) afterStart--
                afterEnd = sel.max + minOf(after, length - sel.max)
                if (isMidSurrogate(afterEnd)) afterEnd++
            }
            var beforeStart = sel.min
            var beforeEnd = minOf(sel.min, afterStart)
            if (before > 0) {
                beforeStart = sel.min - minOf(before, sel.min)
                if (isMidSurrogate(beforeStart)) beforeStart--
                if (isMidSurrogate(beforeEnd)) beforeEnd++
                // Cap at afterStart so a collapsed mid-surrogate pair isn't deleted twice.
                if (after > 0) beforeEnd = minOf(beforeEnd, afterStart)
            }
            deleteKeepingComposition(afterStart, afterEnd)
            deleteKeepingComposition(beforeStart, beforeEnd)
        }

    /** Like [deleteSurroundingText], counting code points. */
    public fun deleteSurroundingTextInCodePoints(before: Int, after: Int): Unit =
        imeEdit(keepComposition = true) {
            val sel = selection
            var afterStart = sel.max
            var afterEnd = sel.max
            if (after > 0) {
                if (isMidSurrogate(afterStart)) afterStart--
                var remaining = after
                while (remaining > 0 && afterEnd < length) {
                    afterEnd +=
                        if (
                            afterEnd + 1 < length &&
                                charAt(afterEnd).isHighSurrogate() &&
                                charAt(afterEnd + 1).isLowSurrogate()
                        )
                            2
                        else 1
                    remaining--
                }
            }
            var beforeStart = sel.min
            var beforeEnd = minOf(sel.min, afterStart)
            if (before > 0) {
                var remaining = before
                while (remaining > 0 && beforeStart > 0) {
                    beforeStart -=
                        if (
                            beforeStart >= 2 &&
                                charAt(beforeStart - 1).isLowSurrogate() &&
                                charAt(beforeStart - 2).isHighSurrogate()
                        )
                            2
                        else 1
                    remaining--
                }
                if (isMidSurrogate(beforeEnd)) beforeEnd++
                if (after > 0) beforeEnd = minOf(beforeEnd, afterStart)
            }
            deleteKeepingComposition(afterStart, afterEnd)
            deleteKeepingComposition(beforeStart, beforeEnd)
        }

    /**
     * Deletes [start] until [end] (a backspace or forward delete the platform resolved to grapheme
     * bounds).
     */
    public fun deleteRange(start: Int, end: Int): Unit =
        imeEdit(keepComposition = false) {
            var a = minOf(start, end).coerceIn(0, length)
            var b = maxOf(start, end).coerceIn(a, length)
            if (isMidSurrogate(a)) a--
            if (a < b) {
                if (isMidSurrogate(b)) b++
                delete(a, b)
            }
            select(a)
        }

    // --- Batches ---------------------------------------------------------------------------------

    private var batchDepth = 0
    private var batch: TextEditScope? = null
    private var batchBefore = ""
    private var batchSelection = TextRange(0)
    private var batchHadComposition = false

    /**
     * Starts an IME batch: operations until the matching [endBatch] (batches nest) apply as one
     * atomic edit, transformed, recorded and published once.
     */
    public fun beginBatch() {
        if (batchDepth++ > 0) return
        batchBefore = buffer.toString()
        batchSelection = selectionValue.peek()
        batchHadComposition = compositionValue.peek() != null
        batch = TextEditScope(StringBuilder(buffer), selectionValue.peek(), compositionValue.peek())
    }

    /** Ends an IME batch; the outermost one commits. */
    public fun endBatch() {
        if (batchDepth == 0) return
        if (--batchDepth > 0) return
        val scope = batch ?: return
        batch = null
        finish(
            scope,
            batchBefore,
            batchSelection,
            fromIme = true,
            hadComposition = batchHadComposition,
        )
    }

    /** Moves the selection (clamped to the text). */
    public fun setSelection(start: Int, end: Int): Unit =
        imeEdit(keepComposition = true) {
            select(start.coerceIn(0, length), end.coerceIn(0, length))
        }

    private fun TextEditScope.cursorAfter(
        start: Int,
        insertedLength: Int,
        newCursorPosition: Int,
    ): Int {
        // Long arithmetic prevents overflow on extreme positions; snap off a surrogate pair split.
        val raw =
            if (newCursorPosition > 0) start.toLong() + insertedLength + newCursorPosition - 1L
            else start.toLong() + newCursorPosition
        val clamped = raw.coerceIn(0L, length.toLong()).toInt()
        return if (isMidSurrogate(clamped)) if (newCursorPosition > 0) clamped + 1 else clamped - 1
        else clamped
    }

    private fun imeEdit(keepComposition: Boolean, block: TextEditScope.() -> Unit) =
        commit(fromIme = true, keepComposition = keepComposition, block)

    // --- Commit ------------------------------------------------------------------------------

    private fun commit(
        fromIme: Boolean,
        keepComposition: Boolean,
        block: TextEditScope.() -> Unit,
    ) {
        val open = batch
        if (open != null && fromIme) {
            // Inside an IME batch: accumulate; the outermost endBatch commits.
            open.block()
            if (!keepComposition) open.composition = null
            return
        }
        val before = buffer.toString()
        val beforeSelection = selectionValue.peek()
        val hadComposition = compositionValue.peek() != null
        val scope = TextEditScope(StringBuilder(buffer), beforeSelection, compositionValue.peek())
        scope.block()
        // Operations that don't maintain the composition (commits, app edits) end it.
        if (!keepComposition) scope.composition = null
        finish(scope, before, beforeSelection, fromIme, hadComposition)
    }

    private fun finish(
        scope: TextEditScope,
        before: String,
        beforeSelection: TextRange,
        fromIme: Boolean,
        hadComposition: Boolean,
    ) {
        val imeResult = scope.toString()
        if (scope.length > maxLength && scope.length > before.length)
            scope.revert(before, beforeSelection)
        inputTransformation?.transform(scope, before)
        val after = scope.toString()
        val textChanged = after != before
        // The IME composed one result; a transformation (or the length limit) changed it.
        val rewrote = fromIme && after != imeResult
        if (textChanged) recordUndo(before, beforeSelection, scope, fromIme)
        buffer.setLength(0)
        buffer.append(after)
        val composition =
            if (rewrote) null
            else scope.composition?.let { if (it.max <= after.length) it else null }
        val restart = rewrote || (!fromIme && hadComposition && textChanged)
        publish(
            clamp(scope.selection, after.length),
            composition,
            TextChange(textChanged, fromIme, rewrote, restart, reverted = scope.reverted),
        )
    }

    private fun recordUndo(
        before: String,
        beforeSelection: TextRange,
        scope: TextEditScope,
        fromIme: Boolean,
    ) {
        // Consecutive typing (a single insertion right where the last one ended) is one undo step.
        val singleChar = fromIme && scope.length == before.length + 1 && scope.selection.collapsed
        val typed = singleChar && lastTypingEnd >= 0 && scope.selection.start - 1 == lastTypingEnd
        if (!typed) undoStack += Snapshot(before, beforeSelection)
        if (undoStack.size > MAX_UNDO) undoStack.removeAt(0)
        redoStack.clear()
        lastTypingEnd = if (singleChar) scope.selection.start else -1
        undoDepth.value = undoDepth.peek() + 1
    }

    private fun publish(selection: TextRange, composition: TextRange?, change: TextChange) {
        val text = buffer.toString()
        textValue.value = text
        selectionValue.value = selection
        compositionValue.value = composition
        for (listener in listeners.toList()) listener(change)
    }

    internal fun currentText(): String = buffer.toString()

    /**
     * Applies [target] as a minimal edit: keeps the common prefix and suffix (without splitting
     * UTF-16 surrogate pairs) and replaces only the middle range, so the caret stays in place
     * relative to surrounding text and an active IME composition survives unless the replaced range
     * overlaps it.
     */
    internal fun replaceMinimal(target: String, recordUndo: Boolean = true) {
        val before = buffer.toString()
        if (target == before) return
        val beforeLen = before.length
        val targetLen = target.length
        val minLen = minOf(beforeLen, targetLen)

        var prefix = 0
        while (prefix < minLen && before[prefix] == target[prefix]) {
            prefix++
        }
        if (
            prefix > 0 &&
                before[prefix - 1].isHighSurrogate() &&
                ((prefix < beforeLen && before[prefix].isLowSurrogate()) ||
                    (prefix < targetLen && target[prefix].isLowSurrogate()))
        ) {
            prefix--
        }

        var suffix = 0
        val maxSuffix = minLen - prefix
        while (
            suffix < maxSuffix && before[beforeLen - 1 - suffix] == target[targetLen - 1 - suffix]
        ) {
            suffix++
        }
        if (
            suffix > 0 &&
                before[beforeLen - suffix].isLowSurrogate() &&
                ((beforeLen - suffix > 0 && before[beforeLen - suffix - 1].isHighSurrogate()) ||
                    (targetLen - suffix > 0 && target[targetLen - suffix - 1].isHighSurrogate()))
        ) {
            suffix--
        }

        val start = prefix
        val beforeEnd = beforeLen - suffix
        val targetEnd = targetLen - suffix
        val beforeSelection = selectionValue.peek()
        val beforeComposition = compositionValue.peek()
        // An insertion touching the composition's edge also ends it: the IME would otherwise keep
        // composing a word the caret has moved past (or whose text grew under it).
        val overlapsComposition =
            beforeComposition != null &&
                if (start == beforeEnd) {
                    start >= beforeComposition.min && start <= beforeComposition.max
                } else {
                    beforeEnd > beforeComposition.min && start < beforeComposition.max
                }
        val composingWord =
            if (beforeComposition != null && !overlapsComposition) {
                before.substring(beforeComposition.min, beforeComposition.max)
            } else {
                null
            }

        val scope =
            TextEditScope(
                StringBuilder(buffer),
                beforeSelection,
                if (overlapsComposition) null else beforeComposition,
            )
        scope.replace(start, beforeEnd, target.subSequence(start, targetEnd))

        if (scope.length > maxLength && scope.length > before.length)
            scope.revert(before, beforeSelection)
        inputTransformation?.transform(scope, before)
        val after = scope.toString()
        val textChanged = after != before
        if (textChanged && recordUndo) recordUndo(before, beforeSelection, scope, fromIme = false)
        buffer.setLength(0)
        buffer.append(after)

        val shiftedComp = scope.composition
        val compositionIntact =
            composingWord != null &&
                shiftedComp != null &&
                shiftedComp.min >= 0 &&
                shiftedComp.max <= after.length &&
                after.substring(shiftedComp.min, shiftedComp.max) == composingWord
        val composition = if (compositionIntact) shiftedComp else null
        val restart = beforeComposition != null && !compositionIntact && textChanged
        publish(
            clamp(scope.selection, after.length),
            composition,
            TextChange(
                textChanged,
                fromIme = false,
                rewroteComposition = false,
                needsRestart = restart,
                reverted = scope.reverted,
            ),
        )
    }

    private companion object {
        const val MAX_UNDO = 100

        fun clamp(range: TextRange, length: Int) =
            TextRange(range.start.coerceIn(0, length), range.end.coerceIn(0, length))
    }
}

/**
 * Binds this [TextState] two-way to [signal] within the current owner (RFC §10):
 * - Edits committed to this [TextState] (typing, IME batches, programmatic edits, undo/redo) write
 *   back to [signal] immediately without a feedback loop.
 * - External writes to [signal] apply as a *minimal* edit (keeping the common prefix and suffix and
 *   replacing only the changed middle), so the caret stays in place relative to surrounding text
 *   when possible and the IME restarts only if the edit overlaps its active composition.
 *
 * Use this (or `TextField(signal)`) when a form only needs the text as a [Signal]; use [TextState]
 * directly when you need [TextState.inputTransformation], [TextState.maxLength], selection, or
 * undo/redo.
 *
 * **Filtering belongs in [TextState.inputTransformation], not in an effect or `onValueChange`
 * callback that rewrites [signal]:** out-of-process IMEs keep their own shadow buffer and composing
 * span, so rewriting text asynchronously after commit desynchronizes the keyboard and jumps the
 * caret, whereas [TextState.inputTransformation] runs atomically before commit and tells the IME
 * bridge when to restart input.
 *
 * **Owner & threading:** Must be called on the UI/graph thread inside an active owner. Syncing
 * stops when the returned [Disposable] is disposed or when the enclosing owner is disposed.
 */
public fun TextState.bindTo(signal: Signal<String>): Disposable {
    var syncing = false
    var initial = true
    val effect =
        renderEffect({ latest { signal.value } }) { value, _ ->
            val recordUndo = !initial
            initial = false
            if (value != currentText()) {
                syncing = true
                try {
                    replaceMinimal(value, recordUndo = recordUndo)
                } finally {
                    syncing = false
                }
                val after = currentText()
                if (after != value) {
                    untrack { signal.value = after }
                }
            }
        }
    val stopListener = addChangeListener { change ->
        if (!syncing && change.textChanged) {
            untrack { signal.value = currentText() }
        }
    }
    onCleanup(stopListener)
    return Disposable {
        stopListener()
        effect.dispose()
    }
}

/** The working copy an edit changes; committed atomically by [TextState]. */
public class TextEditScope
internal constructor(
    private val text: StringBuilder,
    selection: TextRange,
    composition: TextRange?,
) : CharSequence {
    private val initialText: String = text.toString()
    private val initialSelection: TextRange = selection

    /** The selection after the edit. */
    public var selection: TextRange = selection
        private set

    /** The composition after the edit (IME operations maintain it). */
    public var composition: TextRange? = composition
        internal set

    /** True when [revert] was invoked and not superseded by a subsequent [replace]. */
    internal var reverted: Boolean = false
        private set

    /** Current length of the working text buffer in UTF-16 code units. */
    override val length: Int
        get() = text.length

    /** Returns the UTF-16 code unit at [index]. */
    override fun get(index: Int): Char = text[index]

    /**
     * Returns a subsequence of the working buffer from [startIndex] (inclusive) to [endIndex]
     * (exclusive).
     */
    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
        text.subSequence(startIndex, endIndex)

    /** Returns the current working buffer text as a [String]. */
    override fun toString(): String = text.toString()

    internal fun charAt(index: Int): Char = text[index]

    internal fun isMidSurrogate(index: Int): Boolean =
        index in 1 until length && text[index - 1].isHighSurrogate() && text[index].isLowSurrogate()

    /**
     * Replaces [start] until [end] with [replacement]; the selection and composition shift with the
     * text.
     */
    public fun replace(start: Int, end: Int, replacement: CharSequence) {
        reverted = false
        val a = start.coerceIn(0, length)
        val b = end.coerceIn(a, length)
        text.deleteRange(a, b)
        text.insert(a, replacement)
        val delta = replacement.length - (b - a)
        selection =
            TextRange(shift(selection.start, a, b, delta), shift(selection.end, a, b, delta))
        composition = composition?.let { c ->
            when {
                b <= c.min -> TextRange(c.min + delta, c.max + delta)
                a >= c.max -> c
                else -> {
                    val s = shift(c.start, a, b, delta)
                    val e = shift(c.end, a, b, delta)
                    if (s >= e) null else TextRange(s, e)
                }
            }
        }
    }

    /** Inserts [value] at [index], shifting selection and composition accordingly. */
    public fun insert(index: Int, value: CharSequence): Unit = replace(index, index, value)

    /**
     * Deletes characters from [start] (inclusive) to [end] (exclusive), shifting selection and
     * composition.
     */
    public fun delete(start: Int, end: Int): Unit = replace(start, end, "")

    /** Selects [start] to [end] (a caret when equal). */
    public fun select(start: Int, end: Int = start) {
        selection = TextRange(start.coerceIn(0, length), end.coerceIn(0, length))
    }

    /**
     * Undoes everything this edit did, restoring the text and selection captured before the edit
     * started (for example, inside an [InputTransformation] rejecting invalid input).
     */
    public fun revertAllChanges(): Unit = revert(initialText, initialSelection)

    /**
     * Undoes everything this edit did (a transformation rejecting it), restoring explicit [before]
     * and [beforeSelection].
     */
    public fun revertAllChanges(before: CharSequence, beforeSelection: TextRange): Unit =
        revert(before, beforeSelection)

    internal fun revert(before: CharSequence, beforeSelection: TextRange) {
        text.setLength(0)
        text.append(before)
        selection = beforeSelection
        composition = null
        reverted = true
    }

    internal fun deleteKeepingComposition(start: Int, end: Int) {
        if (start < end) replace(start, end, "")
    }

    // A position before the replaced range stays put; one at or after the range's end shifts by
    // delta (so pure insertions advance a caret at the insertion point); one inside moves to the
    // end.
    private fun shift(position: Int, start: Int, end: Int, delta: Int): Int =
        when {
            position < start -> position
            position >= end -> position + delta
            position == start -> position
            else -> end + delta
        }
}
