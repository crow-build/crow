package crow.runtime

import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.renderEffect
import crow.signals.root
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Property-based fuzz tests and regression tests for [TextState].
 *
 * ## Seeds and configurations
 * [randomOperationsPreserveTextStateInvariants] runs 2,000 deterministic seeds (`0 until 2_000`),
 * 60 random steps per seed, cycling across four configurations (`seed % 4`):
 * 0. Plain [TextState] (no transformation, unbounded length).
 * 1. Digits-only [InputTransformation] (alternating between a filter-in-place and a reject/revert
 *    transformation).
 * 2. Bounded [TextState.maxLength] (chosen from `{0, 1, 2, 3, 5, 8, 12}`).
 * 3. Both digits-only [InputTransformation] and bounded [TextState.maxLength].
 *
 * [longSequencesExceedingMaxUndoStayConsistent] runs 50 seeds (`10_000 until 10_050`) of 200 steps
 * each to exercise `MAX_UNDO` (100) eviction.
 * [deletionsFromMidSurrogateSelectionsNeverSplitSurrogatePairs] runs 500 seeds (`20_000 until
 * 20_500`) placing the selection at arbitrary UTF-16 offsets (including mid-surrogate) before
 * issuing deletions.
 *
 * ## Alphabet and operations
 * Input text combines ASCII, digits, supplementary-plane surrogate pairs (`😀`, `𝄞`, `🚀`),
 * regional-indicator flags (`🇺🇸`), ZWJ sequences (`👨‍👩‍👧‍👦`), and combining-mark sequences
 * (`é`, `ä`, `1́`, `ộ`). Operations cover `commitText`, `setComposingText`,
 * `setComposingRegion`, `finishComposingText`, `deleteSurroundingText`,
 * `deleteSurroundingTextInCodePoints`, `setSelection`, `deleteRange`, nested
 * `beginBatch`/`endBatch` (depth 1..3) plus unmatched `endBatch`, `edit`, `setText`, `undo`, and
 * `redo`.
 *
 * ## Invariants verified
 * - Selection and composition bounds stay within `0..text.length`; any non-null composition is
 *   ordered and non-empty (`start < end`).
 * - Composition is `null` after `commitText`, `finishComposingText`, `deleteRange`, `edit`,
 *   `setText`, `undo`, `redo`, and any rewritten IME edit.
 * - No deletion or IME operation splits a UTF-16 surrogate pair (no unpaired surrogates).
 * - In plain mode, `commitText`/`setComposingText` replace `composition ?: selection`, and
 *   `deleteSurroundingText`/`deleteSurroundingTextInCodePoints` preserve the selected substring.
 * - A nested batch publishes zero changes while open (leaving state untouched and not invoking
 *   `inputTransformation`) and publishes exactly one [TextChange] on the outermost `endBatch`; an
 *   unmatched `endBatch` publishes nothing.
 * - Any text-changing edit leaves `canUndo == true`; `undo` immediately after a text-changing app
 *   edit (`edit` or `setText`) restores the exact previous text and selection, and `redo` restores
 *   the edit's result.
 * - Transformation and length invariants hold after every step (`text.all { it.isDigit() }` when
 *   digits-only is enabled; `text.length <= maxLength` when bounded).
 * - `TextChange.needsRestart` is `true` if and only if an IME operation's result was rewritten
 *   (checked against an untransformed mirror [TextState]) or an app edit (`edit`, `setText`,
 *   `undo`, `redo`) changed text while a composition was active.
 */
class TextStateFuzzTest {
    private val unicodeTokens =
        listOf(
            "",
            "a",
            "b",
            " ",
            "\n",
            "0",
            "4",
            "9",
            "hi",
            "123",
            "a1b2",
            "\uD83D\uDE00", // 😀
            "\uD834\uDD1E", // 𝄞
            "\uD83D\uDE80", // 🚀
            "\uD83C\uDDFA\uD83C\uDDF8", // 🇺🇸
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66", // 👨‍👩‍👧‍👦
            "e\u0301",
            "a\u0308",
            "1\u0301",
            "o\u0302\u0323",
            "a\uD83D\uDE00e\u0301",
            "1\uD83D\uDE002",
        )

    private val digitTokens = listOf("", "0", "1", "7", "42", "905")
    private val maxLengths = intArrayOf(0, 1, 2, 3, 5, 8, 12)

    private sealed interface ImeOp {
        fun apply(state: TextState)

        val clearsComposition: Boolean
            get() = false
    }

    private data class CommitText(val text: String, val cursor: Int) : ImeOp {
        override fun apply(state: TextState) = state.commitText(text, cursor)

        override val clearsComposition: Boolean
            get() = true
    }

    private data class SetComposingText(val text: String, val cursor: Int) : ImeOp {
        override fun apply(state: TextState) = state.setComposingText(text, cursor)

        override val clearsComposition: Boolean
            get() = text.isEmpty()
    }

    private data class SetComposingRegion(val start: Int, val end: Int) : ImeOp {
        override fun apply(state: TextState) = state.setComposingRegion(start, end)
    }

    private data object FinishComposing : ImeOp {
        override fun apply(state: TextState) = state.finishComposingText()

        override val clearsComposition: Boolean
            get() = true
    }

    private data class DeleteSurrounding(val before: Int, val after: Int) : ImeOp {
        override fun apply(state: TextState) = state.deleteSurroundingText(before, after)
    }

    private data class DeleteSurroundingCodePoints(val before: Int, val after: Int) : ImeOp {
        override fun apply(state: TextState) =
            state.deleteSurroundingTextInCodePoints(before, after)
    }

    private data class SetSelection(val start: Int, val end: Int) : ImeOp {
        override fun apply(state: TextState) = state.setSelection(start, end)
    }

    private data class DeleteRange(val start: Int, val end: Int) : ImeOp {
        override fun apply(state: TextState) = state.deleteRange(start, end)

        override val clearsComposition: Boolean
            get() = true
    }

    private fun String.escape(): String = buildString {
        append('"')
        for (c in this@escape) {
            when {
                c == '\n' -> append("\\n")
                c.code in 0x20..0x7E -> append(c)
                else -> append("\\u%04X".format(c.code))
            }
        }
        append('"')
    }

    private fun hasUnpairedSurrogate(text: CharSequence): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate()) {
                if (i + 1 >= text.length || !text[i + 1].isLowSurrogate()) return true
                i += 2
            } else if (c.isLowSurrogate()) {
                return true
            } else {
                i++
            }
        }
        return false
    }

    private fun codePointBoundaries(text: String): List<Int> {
        val out = ArrayList<Int>(text.length + 1)
        var i = 0
        while (i < text.length) {
            out += i
            i +=
                if (
                    text[i].isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()
                )
                    2
                else 1
        }
        out += text.length
        return out
    }

    private fun randomBoundary(
        random: Random,
        text: String,
        allowOutOfBounds: Boolean = true,
    ): Int {
        if (allowOutOfBounds && random.nextInt(10) == 0) {
            return if (random.nextBoolean()) -random.nextInt(1, 5)
            else text.length + random.nextInt(1, 5)
        }
        val bounds = codePointBoundaries(text)
        return bounds[random.nextInt(bounds.size)]
    }

    private fun randomToken(random: Random, digitsOnly: Boolean): String =
        if (digitsOnly && random.nextBoolean()) digitTokens[random.nextInt(digitTokens.size)]
        else unicodeTokens[random.nextInt(unicodeTokens.size)]

    private fun randomCursorPos(random: Random): Int =
        when (random.nextInt(20)) {
            0 -> Int.MIN_VALUE
            1 -> Int.MAX_VALUE
            else -> random.nextInt(-3, 5)
        }

    private fun randomDeleteCount(random: Random): Int =
        when (random.nextInt(12)) {
            0 -> 0
            1 -> -1
            2 -> 20
            3 -> Int.MAX_VALUE
            else -> random.nextInt(1, 5)
        }

    private fun randomImeOp(random: Random, text: String, digitsOnly: Boolean): ImeOp =
        when (random.nextInt(8)) {
            0 -> CommitText(randomToken(random, digitsOnly), randomCursorPos(random))
            1 -> SetComposingText(randomToken(random, digitsOnly), randomCursorPos(random))
            2 -> SetComposingRegion(randomBoundary(random, text), randomBoundary(random, text))
            3 -> FinishComposing
            4 -> DeleteSurrounding(randomDeleteCount(random), randomDeleteCount(random))
            5 -> DeleteSurroundingCodePoints(randomDeleteCount(random), randomDeleteCount(random))
            6 -> SetSelection(randomBoundary(random, text), randomBoundary(random, text))
            else -> {
                // Exercise both code-point-aligned and arbitrary UTF-16 ranges in deleteRange.
                val start =
                    if (text.isNotEmpty() && random.nextInt(3) == 0)
                        random.nextInt(-1, text.length + 2)
                    else randomBoundary(random, text)
                val end =
                    if (text.isNotEmpty() && random.nextInt(3) == 0)
                        random.nextInt(-1, text.length + 2)
                    else randomBoundary(random, text)
                DeleteRange(start, end)
            }
        }

    private fun mirrorOf(state: TextState): TextState {
        val m = TextState(state.text, state.selection)
        val c = state.composition
        if (c != null) m.setComposingRegion(c.start, c.end)
        return m
    }

    private fun checkStateInvariants(
        state: TextState,
        digitsOnly: Boolean,
        maxLength: Int,
        where: String,
    ) {
        val text = state.text
        val sel = state.selection
        val comp = state.composition
        assertTrue(
            sel.start in 0..text.length,
            "selection.start out of bounds: $sel for len ${text.length}, $where",
        )
        assertTrue(
            sel.end in 0..text.length,
            "selection.end out of bounds: $sel for len ${text.length}, $where",
        )
        if (comp != null) {
            assertTrue(
                comp.start in 0..text.length,
                "composition.start out of bounds: $comp for len ${text.length}, $where",
            )
            assertTrue(
                comp.end in 0..text.length,
                "composition.end out of bounds: $comp for len ${text.length}, $where",
            )
            assertTrue(
                comp.start < comp.end,
                "composition must be ordered and non-empty: $comp, $where",
            )
        }
        assertFalse(
            hasUnpairedSurrogate(text),
            "unpaired surrogate in ${text.map { "\\u%04X".format(it.code) }}, $where",
        )
        if (digitsOnly) {
            assertTrue(text.all { it.isDigit() }, "non-digit found in '$text', $where")
        }
        assertTrue(
            text.length <= maxLength,
            "length ${text.length} > maxLength $maxLength for '$text', $where",
        )
    }

    private fun runSeed(seed: Int, steps: Int = 60) {
        val random = Random(seed)
        val mode = seed % 4
        val digitsOnly = mode == 1 || mode == 3
        val maxLength =
            if (mode == 2 || mode == 3) maxLengths[random.nextInt(maxLengths.size)]
            else Int.MAX_VALUE
        val filterInPlace = (seed / 4) % 2 == 0

        val initial = buildString {
            repeat(random.nextInt(0, 4)) {
                val tok =
                    if (digitsOnly) digitTokens[random.nextInt(digitTokens.size)]
                    else unicodeTokens[random.nextInt(unicodeTokens.size)]
                if (length + tok.length <= maxLength) append(tok)
            }
        }
        val initialSel = TextRange(randomBoundary(random, initial), randomBoundary(random, initial))
        val state = TextState(initial, initialSel)
        state.maxLength = maxLength

        var transformCalls = 0
        if (digitsOnly) {
            state.inputTransformation =
                if (filterInPlace) {
                    InputTransformation { edit, _ ->
                        transformCalls++
                        val original = edit.toString()
                        val filtered = original.filter { it.isDigit() }
                        if (filtered != original) edit.replace(0, edit.length, filtered)
                    }
                } else {
                    InputTransformation { edit, before ->
                        transformCalls++
                        if (edit.any { !it.isDigit() })
                            edit.revertAllChanges(before, TextRange(before.length))
                    }
                }
        }

        val changes = ArrayList<TextChange>()
        state.addChangeListener { changes += it }
        val trace = ArrayList<String>()
        trace +=
            "init(text=${initial.escape()}, sel=$initialSel, mode=$mode, maxLen=$maxLength, filter=$filterInPlace)"
        checkStateInvariants(state, digitsOnly, maxLength, "seed $seed init")

        repeat(steps) { step ->
            val where =
                "seed $seed step $step (mode=$mode, maxLen=$maxLength, filter=$filterInPlace) trace=${trace.takeLast(6)}"
            when (random.nextInt(12)) {
                0,
                1,
                2,
                3,
                4,
                5 -> {
                    // Single IME operation.
                    val op = randomImeOp(random, state.text, digitsOnly)
                    val mirror = mirrorOf(state)
                    val prevText = state.text
                    val prevSel = state.selection
                    val prevComp = state.composition
                    val beforeChanges = changes.size

                    op.apply(state)
                    op.apply(mirror)
                    trace += "ime:$op"

                    assertEquals(
                        beforeChanges + 1,
                        changes.size,
                        "single IME op publishes one change, $where",
                    )
                    val change = changes.last()
                    val expectedRewrote = state.text != mirror.text
                    assertTrue(change.fromIme, "IME op must report fromIme=true, $where")
                    assertEquals(
                        state.text != prevText,
                        change.textChanged,
                        "textChanged mismatch, $where",
                    )
                    assertEquals(
                        expectedRewrote,
                        change.rewroteComposition,
                        "rewroteComposition mismatch, $where",
                    )
                    assertEquals(
                        expectedRewrote,
                        change.needsRestart,
                        "needsRestart mismatch for IME op, $where",
                    )
                    if (state.text != prevText) {
                        assertTrue(
                            state.canUndo,
                            "canUndo must be true after text-changing IME op $op, $where",
                        )
                    }
                    if (op.clearsComposition || expectedRewrote) {
                        assertNull(state.composition, "composition must be null after $op, $where")
                    }
                    if (mode == 0) {
                        // In plain mode, verify exact IME semantics for replacement and surrounding
                        // delete.
                        when (op) {
                            is CommitText -> {
                                val r = prevComp ?: prevSel
                                val expected =
                                    prevText.substring(0, r.min) +
                                        op.text +
                                        prevText.substring(r.max)
                                assertEquals(
                                    expected,
                                    state.text,
                                    "commitText must replace composition ?: selection, $where",
                                )
                            }
                            is SetComposingText -> {
                                val r = prevComp ?: prevSel
                                val expected =
                                    prevText.substring(0, r.min) +
                                        op.text +
                                        prevText.substring(r.max)
                                assertEquals(
                                    expected,
                                    state.text,
                                    "setComposingText must replace composition ?: selection, $where",
                                )
                                val expectedComp =
                                    if (op.text.isEmpty()) null
                                    else TextRange(r.min, r.min + op.text.length)
                                assertEquals(
                                    expectedComp,
                                    state.composition,
                                    "setComposingText composition range mismatch, $where",
                                )
                            }
                            is DeleteSurrounding,
                            is DeleteSurroundingCodePoints -> {
                                val selectedBefore = prevText.substring(prevSel.min, prevSel.max)
                                val selectedAfter =
                                    state.text.substring(state.selection.min, state.selection.max)
                                assertEquals(
                                    selectedBefore,
                                    selectedAfter,
                                    "surrounding delete must preserve selected text, $where",
                                )
                            }
                            else -> {}
                        }
                    }
                    checkStateInvariants(state, digitsOnly, maxLength, "$where after $op")
                }

                6,
                7 -> {
                    // Nested IME batch (depth 1..3).
                    val mirror = mirrorOf(state)
                    val liveMirror = mirrorOf(state)
                    val prevText = state.text
                    val prevSelection = state.selection
                    val prevComposition = state.composition
                    val beforeChanges = changes.size
                    val beforeTransforms = transformCalls

                    val outerDepth = random.nextInt(1, 4)
                    var depth = 0
                    var lastOpClearedComposition = false
                    var anyOp = false

                    fun openLevel() {
                        state.beginBatch()
                        mirror.beginBatch()
                        depth++
                        assertEquals(
                            beforeChanges,
                            changes.size,
                            "beginBatch must not publish, $where",
                        )
                    }

                    fun closeLevel() {
                        state.endBatch()
                        mirror.endBatch()
                        depth--
                        if (depth > 0) {
                            assertEquals(
                                beforeChanges,
                                changes.size,
                                "inner endBatch must not publish, $where",
                            )
                            assertEquals(
                                prevText,
                                state.text,
                                "text must stay frozen mid-batch, $where",
                            )
                            assertEquals(
                                prevSelection,
                                state.selection,
                                "selection must stay frozen mid-batch, $where",
                            )
                            assertEquals(
                                prevComposition,
                                state.composition,
                                "composition must stay frozen mid-batch, $where",
                            )
                            assertEquals(
                                beforeTransforms,
                                transformCalls,
                                "transform must not run mid-batch, $where",
                            )
                        }
                    }

                    val batchOps = ArrayList<ImeOp>()
                    openLevel()
                    val opCount = random.nextInt(0, 7)
                    repeat(opCount) {
                        if (depth < outerDepth && random.nextInt(3) == 0) openLevel()
                        val op = randomImeOp(random, liveMirror.text, digitsOnly)
                        batchOps += op
                        op.apply(state)
                        op.apply(mirror)
                        op.apply(liveMirror)
                        anyOp = true
                        if (op.clearsComposition) {
                            lastOpClearedComposition = true
                        } else if (op is SetComposingText || op is SetComposingRegion) {
                            lastOpClearedComposition = false
                        }
                        assertEquals(
                            beforeChanges,
                            changes.size,
                            "mid-batch op must not publish, $where",
                        )
                        assertEquals(
                            prevText,
                            state.text,
                            "text must stay frozen mid-batch, $where",
                        )
                        assertEquals(
                            beforeTransforms,
                            transformCalls,
                            "transform must not run mid-batch, $where",
                        )
                        if (depth > 1 && random.nextInt(3) == 0) closeLevel()
                    }
                    while (depth > 0) closeLevel()
                    trace += "batch:$batchOps"

                    assertEquals(
                        beforeChanges + 1,
                        changes.size,
                        "batch must publish exactly one change, $where",
                    )
                    if (digitsOnly) {
                        assertEquals(
                            beforeTransforms + 1,
                            transformCalls,
                            "batch must run transform once, $where",
                        )
                    }
                    val change = changes.last()
                    val expectedRewrote = state.text != mirror.text
                    assertTrue(change.fromIme, "batch must report fromIme=true, $where")
                    assertEquals(
                        state.text != prevText,
                        change.textChanged,
                        "batch textChanged mismatch, $where",
                    )
                    assertEquals(
                        expectedRewrote,
                        change.rewroteComposition,
                        "batch rewroteComposition mismatch, $where",
                    )
                    assertEquals(
                        expectedRewrote,
                        change.needsRestart,
                        "batch needsRestart mismatch, $where",
                    )
                    if (state.text != prevText) {
                        assertTrue(
                            state.canUndo,
                            "canUndo must be true after text-changing batch=$batchOps, $where",
                        )
                    }
                    if ((anyOp && lastOpClearedComposition) || expectedRewrote) {
                        assertNull(
                            state.composition,
                            "composition must be null after batch, $where",
                        )
                    }
                    checkStateInvariants(
                        state,
                        digitsOnly,
                        maxLength,
                        "$where after batch=$batchOps",
                    )
                }

                8 -> {
                    // Unmatched endBatch when not in a batch must be a no-op.
                    val beforeChanges = changes.size
                    state.endBatch()
                    trace += "unmatchedEndBatch"
                    assertEquals(
                        beforeChanges,
                        changes.size,
                        "unmatched endBatch must not publish, $where",
                    )
                    checkStateInvariants(
                        state,
                        digitsOnly,
                        maxLength,
                        "$where after unmatched endBatch",
                    )
                }

                9,
                10 -> {
                    // App edit: setText or edit { ... }.
                    val prevText = state.text
                    val prevSelection = state.selection
                    val hadComposition = state.composition != null
                    val beforeChanges = changes.size

                    if (random.nextBoolean()) {
                        val replacement = buildString {
                            repeat(random.nextInt(0, 4)) { append(randomToken(random, digitsOnly)) }
                        }
                        state.setText(replacement)
                        trace += "setText(${replacement.escape()})"
                    } else {
                        val a = randomBoundary(random, prevText)
                        val b = randomBoundary(random, prevText)
                        val lo = minOf(a, b)
                        val hi = maxOf(a, b)
                        val tok = randomToken(random, digitsOnly)
                        val kind = random.nextInt(4)
                        state.edit {
                            when (kind) {
                                0 -> replace(lo, hi, tok)
                                1 -> insert(lo, tok)
                                2 -> delete(lo, hi)
                                else -> select(a, b)
                            }
                        }
                        trace += "edit(kind=$kind, $lo..$hi, ${tok.escape()})"
                    }

                    assertEquals(
                        beforeChanges + 1,
                        changes.size,
                        "app edit publishes one change, $where",
                    )
                    val change = changes.last()
                    val textChanged = state.text != prevText
                    assertFalse(change.fromIme, "app edit must report fromIme=false, $where")
                    assertEquals(
                        textChanged,
                        change.textChanged,
                        "app edit textChanged mismatch, $where",
                    )
                    assertFalse(
                        change.rewroteComposition,
                        "app edit rewroteComposition must be false, $where",
                    )
                    assertEquals(
                        hadComposition && textChanged,
                        change.needsRestart,
                        "app edit needsRestart mismatch, $where",
                    )
                    assertNull(state.composition, "composition must be null after app edit, $where")
                    checkStateInvariants(state, digitsOnly, maxLength, "$where after app edit")

                    // Verify undo after a text-changing app edit restores exact previous text &
                    // selection.
                    if (textChanged) {
                        val afterText = state.text
                        val afterSelection = state.selection
                        assertTrue(
                            state.canUndo,
                            "canUndo must be true after text-changing app edit, $where",
                        )
                        state.undo()
                        assertEquals(
                            prevText,
                            state.text,
                            "undo must restore previous text after app edit, $where",
                        )
                        assertEquals(
                            prevSelection,
                            state.selection,
                            "undo must restore previous selection after app edit, $where",
                        )
                        assertNull(state.composition, "composition must be null after undo, $where")
                        checkStateInvariants(
                            state,
                            digitsOnly,
                            maxLength,
                            "$where after app-edit undo probe",
                        )
                        if (random.nextBoolean()) {
                            assertTrue(state.canRedo, "canRedo must be true after undo, $where")
                            state.redo()
                            assertEquals(
                                afterText,
                                state.text,
                                "redo must restore app edit text, $where",
                            )
                            assertEquals(
                                afterSelection,
                                state.selection,
                                "redo must restore app edit selection, $where",
                            )
                            assertNull(
                                state.composition,
                                "composition must be null after redo, $where",
                            )
                            checkStateInvariants(
                                state,
                                digitsOnly,
                                maxLength,
                                "$where after app-edit redo probe",
                            )
                        }
                    }
                }

                else -> {
                    // Standalone undo or redo (possibly while a composition is active).
                    val doUndo = random.nextBoolean()
                    val canDo = if (doUndo) state.canUndo else state.canRedo
                    val prevText = state.text
                    val hadComposition = state.composition != null
                    val beforeChanges = changes.size

                    if (doUndo) state.undo() else state.redo()
                    trace += if (doUndo) "undo" else "redo"

                    if (!canDo) {
                        assertEquals(
                            beforeChanges,
                            changes.size,
                            "no-op undo/redo must not publish, $where",
                        )
                    } else {
                        assertEquals(
                            beforeChanges + 1,
                            changes.size,
                            "undo/redo must publish one change, $where",
                        )
                        val change = changes.last()
                        val textChanged = state.text != prevText
                        assertFalse(change.fromIme, "undo/redo must report fromIme=false, $where")
                        assertEquals(
                            textChanged,
                            change.textChanged,
                            "undo/redo textChanged mismatch, $where",
                        )
                        assertFalse(
                            change.rewroteComposition,
                            "undo/redo rewroteComposition must be false, $where",
                        )
                        assertEquals(
                            hadComposition && textChanged,
                            change.needsRestart,
                            "undo/redo needsRestart mismatch, $where",
                        )
                        assertNull(
                            state.composition,
                            "composition must be null after undo/redo, $where",
                        )
                    }
                    checkStateInvariants(
                        state,
                        digitsOnly,
                        maxLength,
                        "$where after ${if (doUndo) "undo" else "redo"}",
                    )
                }
            }
        }
    }

    @Test
    fun randomOperationsPreserveTextStateInvariants() {
        repeat(2_000) { seed ->
            runSeed(seed)
        }
    }

    @Test
    fun longSequencesExceedingMaxUndoStayConsistent() {
        for (seed in 10_000 until 10_050) {
            runSeed(seed, steps = 200)
        }
    }

    @Test
    fun deletionsFromMidSurrogateSelectionsNeverSplitSurrogatePairs() {
        val surrogateHeavy =
            listOf("a", "\uD83D\uDE00", "\uD83C\uDDFA\uD83C\uDDF8", "e\u0301", "\uD834\uDD1E")
        for (seed in 20_000 until 20_500) {
            val random = Random(seed)
            val initial = buildString {
                repeat(random.nextInt(1, 7)) {
                    append(surrogateHeavy[random.nextInt(surrogateHeavy.size)])
                }
            }
            val state = TextState(initial)
            repeat(15) { step ->
                val len = state.text.length
                val s = random.nextInt(-1, len + 2)
                val e = random.nextInt(-1, len + 2)
                state.setSelection(s, e)
                val before = randomDeleteCount(random)
                val after = randomDeleteCount(random)
                val beforeText = state.text
                when (random.nextInt(3)) {
                    0 -> {
                        state.deleteSurroundingText(before, after)
                        if (before <= 0 && after <= 0) {
                            assertEquals(
                                beforeText,
                                state.text,
                                "zero/negative deleteSurroundingText must be a no-op, seed $seed step $step",
                            )
                        }
                    }
                    1 -> {
                        state.deleteSurroundingTextInCodePoints(before, after)
                        if (before <= 0 && after <= 0) {
                            assertEquals(
                                beforeText,
                                state.text,
                                "zero/negative deleteSurroundingTextInCodePoints must be a no-op, seed $seed step $step",
                            )
                        }
                    }
                    else ->
                        state.deleteRange(random.nextInt(-1, len + 2), random.nextInt(-1, len + 2))
                }
                checkStateInvariants(
                    state,
                    digitsOnly = false,
                    maxLength = Int.MAX_VALUE,
                    where = "mid-surrogate seed $seed step $step",
                )
            }
        }
    }

    // --- Regression tests for bugs discovered by the fuzzer ----------------------------------

    @Test
    fun failingSeedsRegression() {
        // Seed 0: caught restore() missing needsRestart on undo during composition, deleteRange
        // splitting
        // a surrogate pair, and deleteSurroundingTextInCodePoints spinning on Int.MAX_VALUE.
        runSeed(0)
        // Seed 1: caught recordUndo() sentinel collision (0 - 1 == -1) dropping the first undo
        // snapshot.
        runSeed(1)
        // Seed 8: caught cursorAfter() placing the caret mid-surrogate on newCursorPosition > 1.
        runSeed(8)
    }

    @Test
    fun undoAndRedoDuringCompositionRequestRestart() {
        val s = TextState("hello")
        val changes = ArrayList<TextChange>()
        s.addChangeListener { changes += it }

        s.setComposingText(" world", 1)
        assertEquals(TextRange(5, 11), s.composition)
        s.undo()
        assertEquals("hello", s.text)
        assertNull(s.composition)
        assertTrue(
            changes.last().needsRestart,
            "undo replacing an active composition must request restart",
        )

        s.setComposingRegion(0, 5)
        s.redo()
        assertEquals("hello world", s.text)
        assertNull(s.composition)
        assertTrue(
            changes.last().needsRestart,
            "redo replacing an active composition must request restart",
        )
    }

    @Test
    fun canUndoAndCanRedoReactToUndoAndRedo() {
        Reactivity.scheduler = Scheduler.Manual
        val s = TextState()
        val observed = ArrayList<Pair<Boolean, Boolean>>()
        root {
            renderEffect({ s.canUndo to s.canRedo }) { value, _ -> observed += value }
        }
        flush()
        s.setText("a")
        flush()
        s.undo()
        flush()
        s.redo()
        flush()
        assertEquals(
            listOf(
                false to false,
                true to false,
                false to true,
                true to false,
            ),
            observed,
        )
    }

    @Test
    fun deleteSurroundingHandlesExtremeAndZeroCounts() {
        // Overflow in sel.max + Int.MAX_VALUE previously turned negative and deleted nothing.
        val s = TextState("a\uD83D\uDE00bc", TextRange(1))
        s.deleteSurroundingText(0, Int.MAX_VALUE)
        assertEquals("a", s.text)

        // Large code-point counts previously looped Int.MAX_VALUE times instead of stopping at
        // bounds.
        val t = TextState("a\uD83D\uDE00bc", TextRange(3))
        t.deleteSurroundingTextInCodePoints(Int.MAX_VALUE, Int.MAX_VALUE)
        assertEquals("", t.text)

        // Zero and negative counts must not delete even when the selection is mid-surrogate.
        val u = TextState("\uD83D\uDE00", TextRange(1))
        u.deleteSurroundingText(0, 0)
        assertEquals("\uD83D\uDE00", u.text)
        u.deleteSurroundingText(-1, -1)
        assertEquals("\uD83D\uDE00", u.text)
    }

    @Test
    fun cursorAfterAndDeletionsNeverSplitSurrogatePairs() {
        // Minimal repro of seed 8 step 48: newCursorPosition > 1 landed between \uD83D and \uDE00.
        val s = TextState("4a\uD83D\uDE00e\u0301", TextRange(1))
        s.setComposingText("a\u0308", 3)
        s.finishComposingText()
        s.commitText("\n", 3)
        assertFalse(
            hasUnpairedSurrogate(s.text),
            "commitText after newCursorPosition > 1 split a surrogate pair",
        )

        // deleteRange with an unaligned UTF-16 offset must expand to the full surrogate pair.
        val t = TextState("a\uD83D\uDE00b")
        t.deleteRange(1, 2)
        assertEquals("ab", t.text)
        assertFalse(hasUnpairedSurrogate(t.text))

        // deleteSurroundingText / InCodePoints from a mid-surrogate selection must not leave an
        // unpaired half.
        val u = TextState("a\uD83D\uDE00b", TextRange(2))
        u.deleteSurroundingTextInCodePoints(1, 0)
        assertEquals("ab", u.text)
        val v = TextState("a\uD83D\uDE00b", TextRange(2))
        v.deleteSurroundingText(1, 1)
        assertEquals("ab", v.text)
    }

    @Test
    fun singleCharCommitAtStartRecordsUndoSnapshot() {
        // Minimal repro of seed 1 step 14: cursor at 0 collided with lastTypingEnd == -1 sentinel.
        val s = TextState()
        s.commitText("a", 0)
        assertEquals("a", s.text)
        assertEquals(TextRange(0), s.selection)
        assertTrue(s.canUndo)
        s.undo()
        assertEquals("", s.text)
        assertEquals(TextRange(0), s.selection)

        // A deletion followed by a 1-char insert at the same offset must not coalesce into the
        // delete.
        val t = TextState("ab")
        t.deleteRange(1, 2)
        t.commitText("b", 1)
        t.undo()
        assertEquals("a", t.text)
        t.undo()
        assertEquals("ab", t.text)
    }
}
