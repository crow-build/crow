package crow.runtime

import crow.signals.Disposable
import crow.signals.flush
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.signal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TextStateTest {
    private fun TextState.show() = buildString {
        val t = text
        val sel = selection
        val comp = composition
        for (i in 0..t.length) {
            if (comp != null && i == comp.min) append('[')
            if (comp != null && i == comp.max) append(']')
            if (i == sel.min && i == sel.max) append('|')
            else if (i == sel.min) append('<') else if (i == sel.max) append('>')
            if (i < t.length) append(t[i])
        }
    }

    @Test
    fun typingCommitsAtTheCaret() {
        val s = TextState()
        s.commitText("h", 1)
        s.commitText("i", 1)
        assertEquals("hi|", s.show())
        s.setSelection(1, 1)
        s.commitText("e", 1)
        assertEquals("he|i", s.show())
    }

    @Test
    fun compositionIsReplacedThenCommitted() {
        val s = TextState("say ")
        s.setComposingText("he", 1)
        assertEquals("say [he]|", s.show())
        s.setComposingText("hel", 1)
        assertEquals("say [hel]|", s.show())
        s.commitText("hello", 1)
        assertEquals("say hello|", s.show())
        assertNull(s.composition)
    }

    @Test
    fun anExistingWordCanBecomeTheCompositionAgain() {
        val s = TextState("teh cat", TextRange(3))
        s.setComposingRegion(0, 3)
        assertEquals("[teh]| cat", s.show())
        s.setComposingText("the", 1)
        s.finishComposingText()
        assertEquals("the| cat", s.show())
    }

    @Test
    fun newCursorPositionFollowsInputConnectionRules() {
        val s = TextState("ab", TextRange(1))
        s.commitText("XY", 0) // 0: before the inserted text
        assertEquals("a|XYb", s.show())
        val t = TextState("ab", TextRange(1))
        t.commitText("XY", 2) // > 0: after the text, plus 1
        assertEquals("aXYb|", t.show())
    }

    @Test
    fun commitReplacesTheSelection() {
        val s = TextState("hello world", TextRange(6, 11))
        s.commitText("there", 1)
        assertEquals("hello there|", s.show())
    }

    @Test
    fun deletionNeverSplitsASurrogatePair() {
        val s = TextState("a😀") // a😀
        s.deleteSurroundingText(1, 0) // one UTF-16 unit asked: the whole emoji goes
        assertEquals("a|", s.show())
        val t = TextState("a😀b", TextRange(1))
        t.deleteSurroundingTextInCodePoints(0, 1)
        assertEquals("a|b", t.show())
        val u = TextState("abc", TextRange(1, 2))
        u.deleteSurroundingText(1, 1) // around the selection, not in it
        assertEquals("<b>", u.show())
    }

    @Test
    fun maxLengthRejectsGrowthAndTellsTheIme() {
        val s = TextState("ab")
        s.maxLength = 3
        val changes = ArrayList<TextChange>()
        s.addChangeListener { changes += it }
        s.commitText("cd", 1)
        assertEquals("ab|", s.show())
        assertTrue(changes.single().rewroteComposition)
        s.commitText("c", 1)
        assertEquals("abc|", s.show())
    }

    @Test
    fun aTransformationRewritesTheEdit() {
        val s = TextState()
        s.inputTransformation = InputTransformation { edit, _ ->
            val upper = edit.toString().uppercase()
            if (upper != edit.toString()) edit.replace(0, edit.length, upper)
        }
        val changes = ArrayList<TextChange>()
        s.addChangeListener { changes += it }
        s.commitText("hi", 1)
        assertEquals("HI|", s.show())
        assertTrue(changes.last().rewroteComposition && changes.last().fromIme)
    }

    @Test
    fun consecutiveTypingIsOneUndoStep() {
        val s = TextState()
        for (c in "hey") s.commitText(c.toString(), 1)
        s.setText("x")
        assertEquals("x|", s.show())
        s.undo()
        assertEquals("hey|", s.show())
        s.undo()
        assertEquals("|", s.show())
        assertFalse(s.canUndo)
        s.redo()
        assertEquals("hey|", s.show())
    }

    @Test
    fun readingTheTextDoesNotUpdateOnCaretMoves() {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val s = TextState("abc")
        var textRuns = 0
        var selectionRuns = 0
        root {
            renderEffect({ s.text.length }) { _, _ -> textRuns++ }
            renderEffect({ s.selection }) { _, _ -> selectionRuns++ }
        }
        flush()
        s.setSelection(1, 1)
        flush()
        s.setSelection(2, 2)
        flush()
        assertEquals(1, textRuns)
        assertEquals(3, selectionRuns)
        s.commitText("d", 1)
        flush()
        assertEquals(2, textRuns)
    }

    @Test
    fun listenersLearnWhetherTheImeCausedTheChange() {
        val s = TextState()
        val changes = ArrayList<TextChange>()
        s.addChangeListener { changes += it }
        s.commitText("a", 1)
        s.setText("b")
        assertEquals(listOf(true, false), changes.map { it.fromIme })
    }

    @Test
    fun typingWritesTheBoundSignalImmediately() {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val value = signal("hi")
        val s = TextState(value.peek())
        var signalReads = 0
        root {
            s.bindTo(value)
            renderEffect({ value.value }) { _, _ -> signalReads++ }
        }
        flush()
        assertEquals(1, signalReads)

        s.commitText("!", 1)
        assertEquals("hi!", value.value)
        flush()
        assertEquals(2, signalReads)

        // Caret-only moves do not touch the signal.
        s.setSelection(1, 1)
        flush()
        assertEquals(2, signalReads)

        // Batched IME edits write the signal once when the outermost batch commits.
        s.beginBatch()
        s.commitText("a", 1)
        s.commitText("b", 1)
        assertEquals("hi!", value.value)
        s.endBatch()
        assertEquals("hab|i!", s.show())
        assertEquals("habi!", value.value)

        // Undo and redo propagate back to the signal.
        s.undo()
        assertEquals("hi!", value.value)
        s.redo()
        assertEquals("habi!", value.value)
    }

    @Test
    fun externalWriteBecomesMinimalEditPreservingTheCaret() {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val value = signal("hello world")
        val s = TextState(value.peek())
        root {
            s.bindTo(value)
        }

        // Caret before the changed suffix stays put.
        s.setSelection(2, 2)
        assertEquals("he|llo world", s.show())
        value.value = "hello crow"
        flush()
        assertEquals("he|llo crow", s.show())

        // Caret right at the leading edge of a replaced range stays put.
        s.setSelection(6, 6)
        assertEquals("hello |crow", s.show())
        value.value = "hello world"
        flush()
        assertEquals("hello |world", s.show())

        // Caret after the changed prefix shifts by delta so it stays between the same characters.
        s.setSelection(8, 8)
        assertEquals("hello wo|rld", s.show())
        value.value = "hi world"
        flush()
        assertEquals("hi wo|rld", s.show())

        // Prepending before the caret shifts the caret by the inserted length.
        value.value = "well hi world"
        flush()
        assertEquals("well hi wo|rld", s.show())

        // Caret at the end of the common prefix ("well h") stays after "well h" when "i" becomes
        // "ello".
        s.setSelection(6, 6)
        assertEquals("well h|i world", s.show())
        value.value = "well hello world"
        flush()
        assertEquals("well h|ello world", s.show())

        // Caret strictly inside the replaced middle ("ello" -> "i") snaps to the end of the
        // replacement.
        s.setSelection(8, 8)
        assertEquals("well hel|lo world", s.show())
        value.value = "well hi world"
        flush()
        assertEquals("well hi| world", s.show())

        // Surrogate pairs sharing a high surrogate are replaced whole without splitting.
        value.value = "a\uD83D\uDE00b" // a😀b
        flush()
        s.setSelection(3, 3)
        assertEquals("a\uD83D\uDE00|b", s.show())
        value.value = "a\uD83D\uDE0Eb" // a😎b
        flush()
        assertEquals("a\uD83D\uDE0E|b", s.show())
    }

    @Test
    fun externalWriteRestartsImeOnlyWhenOverlappingComposition() {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val value = signal("hello world")
        val s = TextState(value.peek())
        root {
            s.bindTo(value)
        }
        val changes = ArrayList<TextChange>()
        s.addChangeListener { changes += it }

        // Composing "world" (6..11); an external edit to "hello" (0..5) shifts the composition
        // without restart.
        s.setComposingRegion(6, 11)
        s.setSelection(11, 11)
        changes.clear()
        value.value = "hi world"
        flush()
        assertEquals("hi [world]|", s.show())
        assertEquals(TextRange(3, 8), s.composition)
        assertFalse(changes.single().needsRestart)

        // Composing "hi" (0..2); an external edit after it ("world" -> "there") keeps the
        // composition without restart.
        s.setComposingRegion(0, 2)
        s.setSelection(2, 2)
        changes.clear()
        value.value = "hi there"
        flush()
        assertEquals("[hi]| there", s.show())
        assertEquals(TextRange(0, 2), s.composition)
        assertFalse(changes.single().needsRestart)

        // An external edit overlapping the composition clears it and requests an IME restart.
        changes.clear()
        value.value = "bye there"
        flush()
        assertEquals("bye| there", s.show())
        assertNull(s.composition)
        assertTrue(changes.single().needsRestart)

        // An insertion touching the composition's edge ends it too ("bye" -> "byes" while composing
        // "bye").
        s.setComposingRegion(0, 3)
        s.setSelection(3, 3)
        changes.clear()
        value.value = "byes there"
        flush()
        assertNull(s.composition)
        assertTrue(changes.single().needsRestart)
        assertEquals("byes there", s.text)
    }

    @Test
    fun twoWayBindingHasNoFeedbackLoop() {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val value = signal("")
        val s = TextState()
        root {
            s.bindTo(value)
        }
        val changes = ArrayList<TextChange>()
        s.addChangeListener { changes += it }

        s.commitText("a", 1)
        flush()
        assertEquals(1, changes.size)
        assertTrue(changes.single().fromIme)
        assertEquals("a", value.value)

        changes.clear()
        value.value = "ab"
        flush()
        assertEquals(1, changes.size)
        assertFalse(changes.single().fromIme)
        assertEquals("ab", s.text)

        // With an inputTransformation on TextState, external writes settle to the transformed text
        // without looping.
        s.inputTransformation = InputTransformation { edit, _ ->
            val upper = edit.toString().uppercase()
            if (upper != edit.toString()) edit.replace(0, edit.length, upper)
        }
        changes.clear()
        value.value = "hi"
        flush()
        assertEquals("HI", s.text)
        assertEquals("HI", value.value)
        assertEquals(1, changes.size)
    }

    @Test
    fun disposalStopsSyncingBothWays() {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val value = signal("start")
        val s = TextState(value.peek())
        lateinit var binding: Disposable
        root {
            binding = s.bindTo(value)
        }

        binding.dispose()
        s.commitText("!", 1)
        flush()
        assertEquals("start!", s.text)
        assertEquals("start", value.value)

        value.value = "external"
        flush()
        assertEquals("start!", s.text)

        // Disposing the enclosing owner also stops syncing in both directions.
        val value2 = signal("one")
        val s2 = TextState(value2.peek())
        lateinit var disposeOwner: () -> Unit
        root { dispose ->
            disposeOwner = dispose
            s2.bindTo(value2)
        }
        disposeOwner()
        s2.commitText("!", 1)
        flush()
        assertEquals("one!", s2.text)
        assertEquals("one", value2.value)
        value2.value = "two"
        flush()
        assertEquals("one!", s2.text)
    }

    @Test
    fun randomTwoWaySignalEditsKeepStateAndSignalConsistent() {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val tokens =
            listOf(
                "",
                "a",
                "b",
                " ",
                "hi",
                "world",
                "\uD83D\uDE00",
                "\uD83D\uDE0E",
                "e\u0301",
                "123",
            )
        repeat(200) { seed ->
            val random = kotlin.random.Random(seed)
            val initial = tokens[random.nextInt(tokens.size)]
            val sig = signal(initial)
            val s = TextState()
            val changes = ArrayList<TextChange>()
            s.addChangeListener { changes += it }
            lateinit var dispose: () -> Unit
            root { d ->
                dispose = d
                s.bindTo(sig)
            }
            // Initial bind syncs without recording an undo step.
            assertEquals(initial, s.text)
            assertFalse(s.canUndo)

            repeat(40) {
                when (random.nextInt(6)) {
                    0 ->
                        s.commitText(
                            tokens[random.nextInt(tokens.size)],
                            if (random.nextBoolean()) 1 else 0,
                        )
                    1 -> s.setComposingText(tokens[random.nextInt(tokens.size)], 1)
                    2 -> {
                        val a = random.nextInt(0, s.text.length + 1)
                        val b = random.nextInt(0, s.text.length + 1)
                        if (random.nextBoolean()) s.setSelection(a, b)
                        else s.setComposingRegion(a, b)
                    }
                    3 -> s.deleteSurroundingText(random.nextInt(0, 3), random.nextInt(0, 3))
                    4 -> {
                        if (random.nextBoolean()) s.undo() else s.redo()
                    }
                    else -> {
                        // External write: mutate prefix, middle, or suffix of the current string.
                        val cur = s.text
                        val a = random.nextInt(0, cur.length + 1)
                        val b = random.nextInt(a, cur.length + 1)
                        val rep = tokens[random.nextInt(tokens.size)]
                        sig.value = cur.substring(0, a) + rep + cur.substring(b)
                    }
                }
                flush()
                assertEquals(s.text, sig.value, "seed $seed: TextState and Signal diverged")
                assertTrue(s.selection.start in 0..s.text.length)
                assertTrue(s.selection.end in 0..s.text.length)
                s.composition?.let { c ->
                    assertTrue(
                        c.start in 0..s.text.length && c.end in 0..s.text.length && c.start < c.end
                    )
                }
                // No feedback loop: an extra flush produces no further changes.
                val countBefore = changes.size
                flush()
                assertEquals(countBefore, changes.size)
            }
            dispose()
        }
    }
}

class TextStateBatchTest {
    @Test
    fun aNestedBatchCommitsOnceAtTheEnd() {
        val s = TextState("helo wrld", TextRange(9))
        var transforms = 0
        s.inputTransformation = InputTransformation { _, _ -> transforms++ }
        val changes = ArrayList<TextChange>()
        s.addChangeListener { changes += it }
        s.beginBatch()
        s.beginBatch()
        s.setComposingRegion(5, 9)
        s.setComposingText("world", 1)
        s.endBatch()
        s.finishComposingText() // (with a composition, commitText would replace it)
        s.setSelection(3, 3)
        s.commitText("l", 1)
        s.endBatch()
        assertEquals("hello world", s.text)
        assertEquals(1, transforms)
        assertEquals(1, changes.size)
        assertTrue(changes.single().fromIme)
    }

    @Test
    fun anAppEditOverTheCompositionRestartsTheIme() {
        val s = TextState()
        s.setComposingText("hel", 1)
        val changes = ArrayList<TextChange>()
        s.addChangeListener { changes += it }
        s.setText("bye")
        assertTrue(changes.single().needsRestart)
        assertNull(s.composition)
    }

    @Test
    fun acceptedTypingNeedsNoRestart() {
        val s = TextState()
        s.inputTransformation = InputTransformation { edit, before ->
            if (edit.any { !it.isDigit() }) edit.revertAllChanges(before, TextRange(before.length))
        }
        val changes = ArrayList<TextChange>()
        s.addChangeListener { changes += it }
        s.commitText("4", 1)
        s.commitText("x", 1)
        assertEquals("4", s.text)
        assertEquals(listOf(false, true), changes.map { it.needsRestart })
    }
}

class OutputTransformationTest {
    @Test
    fun passwordTransformationMasksCharactersWithIdentityOffsets() {
        val empty = PasswordTransformation.transform("")
        assertEquals("", empty.text.toString())
        assertEquals(0, empty.offsetMapping.originalToTransformed(0))
        assertEquals(0, empty.offsetMapping.transformedToOriginal(0))

        val masked = PasswordTransformation.transform("secret")
        assertEquals("\u2022\u2022\u2022\u2022\u2022\u2022", masked.text.toString())
        for (i in 0..6) {
            assertEquals(i, masked.offsetMapping.originalToTransformed(i))
            assertEquals(i, masked.offsetMapping.transformedToOriginal(i))
        }

        val star = PasswordTransformation('*').transform("abc")
        assertEquals("***", star.text.toString())
    }

    @Test
    fun phoneGroupingFormatsAndMapsOffsetsBothWays() {
        val phone = GroupingTransformation(3, 3, 4)

        val short = phone.transform("415")
        assertEquals("415", short.text.toString())
        for (i in 0..3) {
            assertEquals(i, short.offsetMapping.originalToTransformed(i))
            assertEquals(i, short.offsetMapping.transformedToOriginal(i))
        }

        val full = phone.transform("4155550199")
        assertEquals("415 555 0199", full.text.toString())
        val m = full.offsetMapping
        // Original offsets: 0..3 -> 0..3, 4..6 -> 5..7, 7..10 -> 9..12.
        assertEquals(
            listOf(0, 1, 2, 3, 5, 6, 7, 9, 10, 11, 12),
            (0..10).map(m::originalToTransformed),
        )
        // Transformed offsets: both sides of a space (3 and 4; 7 and 8) map to the group boundary
        // (3; 6).
        assertEquals(
            listOf(0, 1, 2, 3, 3, 4, 5, 6, 6, 7, 8, 9, 10),
            (0..12).map(m::transformedToOriginal),
        )
    }

    @Test
    fun randomGroupingTransformationsKeepRoundTripOffsetsMonotonicAndInBounds() {
        val alphabet = "0123456789abcdefghijklmnopqrstuvwxyz"
        val separators = listOf("", " ", "-", " - ", ") ")
        repeat(1_000) { seed ->
            val random = kotlin.random.Random(seed)
            val len = random.nextInt(0, 40)
            val original =
                buildString(len) {
                    repeat(len) { append(alphabet[random.nextInt(alphabet.length)]) }
                }
            val groupCount = random.nextInt(1, 5)
            val groups = IntArray(groupCount) { random.nextInt(1, 7) }
            val separator = separators[random.nextInt(separators.size)]
            val transformation = GroupingTransformation(*groups, separator = separator)
            val out = transformation.transform(original)
            val tLen = out.text.length
            val m = out.offsetMapping

            // Endpoints match.
            assertEquals(0, m.originalToTransformed(0), "seed $seed")
            assertEquals(tLen, m.originalToTransformed(len), "seed $seed")
            assertEquals(0, m.transformedToOriginal(0), "seed $seed")
            assertEquals(len, m.transformedToOriginal(tLen), "seed $seed")

            // Forward and original -> transformed -> original round-trip stay monotonic and in
            // bounds.
            var lastForward = -1
            var lastOrigRoundTrip = -1
            for (o in 0..len) {
                val f = m.originalToTransformed(o)
                assertTrue(
                    f in 0..tLen,
                    "seed $seed: originalToTransformed($o) = $f out of 0..$tLen",
                )
                assertTrue(
                    f >= lastForward,
                    "seed $seed: originalToTransformed not monotonic at $o ($lastForward -> $f)",
                )
                lastForward = f

                val rt = m.transformedToOriginal(f)
                assertTrue(rt in 0..len, "seed $seed: round-trip($o) = $rt out of 0..$len")
                assertTrue(
                    rt >= lastOrigRoundTrip,
                    "seed $seed: original round-trip not monotonic at $o ($lastOrigRoundTrip -> $rt)",
                )
                lastOrigRoundTrip = rt
                assertEquals(
                    o,
                    rt,
                    "seed $seed: exact round-trip failed at original offset $o (f=$f, rt=$rt)",
                )
            }

            // Reverse and transformed -> original -> transformed round-trip stay monotonic and in
            // bounds.
            var lastReverse = -1
            var lastTransRoundTrip = -1
            for (t in 0..tLen) {
                val r = m.transformedToOriginal(t)
                assertTrue(r in 0..len, "seed $seed: transformedToOriginal($t) = $r out of 0..$len")
                assertTrue(
                    r >= lastReverse,
                    "seed $seed: transformedToOriginal not monotonic at $t ($lastReverse -> $r)",
                )
                lastReverse = r

                val rt = m.originalToTransformed(r)
                assertTrue(
                    rt in 0..tLen,
                    "seed $seed: transformed round-trip($t) = $rt out of 0..$tLen",
                )
                assertTrue(
                    rt >= lastTransRoundTrip,
                    "seed $seed: transformed round-trip not monotonic at $t ($lastTransRoundTrip -> $rt)",
                )
                lastTransRoundTrip = rt
            }
        }
    }

    @Test
    fun inputTransformationRevertAllChangesRestoresTextAndSelection() {
        val state =
            TextState("1234").apply {
                inputTransformation = InputTransformation { edit, _ ->
                    if (edit.any { !it.isDigit() }) edit.revertAllChanges()
                }
            }
        state.setSelection(1, 3)

        // Rejected edit must restore both the pre-edit text and the non-collapsed selection.
        state.commitText("ab", 1)
        assertEquals("1234", state.text)
        assertEquals(TextRange(1, 3), state.selection)

        // Accepted edit still applies normally.
        state.commitText("99", 1)
        assertEquals("1994", state.text)
        assertEquals(TextRange(3, 3), state.selection)
    }

    @Test
    fun clearEmptiesTextResetsSelectionClearsCompositionAndSupportsUndo() {
        val state = TextState("hello")
        state.setComposingText(" world", 1)
        assertEquals("hello world", state.text)
        assertEquals(TextRange(5, 11), state.composition)

        state.clear()
        assertEquals("", state.text)
        assertEquals(TextRange(0), state.selection)
        assertNull(state.composition)
        assertTrue(state.canUndo)

        state.undo()
        assertEquals("hello world", state.text)
    }
}
