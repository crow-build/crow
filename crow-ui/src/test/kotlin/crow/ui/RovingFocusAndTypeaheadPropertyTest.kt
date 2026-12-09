package crow.ui

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Pure-JVM unit and seeded property tests for the shared Unicode label normalizer
 * ([normalizeSemanticLabel]), roving focus index navigation invariants ([rovingStepIndex],
 * [rovingEdgeIndex], [rovingRecoveryIndex], [rovingDirectionDelta]), and [TypeaheadState].
 */
class RovingFocusAndTypeaheadPropertyTest {

    // --- Shared Unicode normalizer ----------------------------------------------------------

    @OptIn(CrowSemanticsSpi::class)
    @Test
    fun normalizeSemanticLabelHandlesLatinArabicPersianCjkKanaAndHangul() {
        // Latin accents, case, ligatures, whitespace trim
        assertEquals("region", normalizeSemanticLabel("  Région  "))
        assertEquals("cafe", normalizeSemanticLabel("Café"))
        assertEquals("i", normalizeSemanticLabel("İ"))
        assertEquals("fi", normalizeSemanticLabel("ﬁ"))

        // Arabic & Persian folding (yeh, kaf, teh marbuta, alef variants, waw+hamza, harakat,
        // tatweel, ZWNJ/ZWJ)
        assertEquals(normalizeSemanticLabel("تنظیمات"), normalizeSemanticLabel("تنظيمات"))
        assertEquals(normalizeSemanticLabel("کتاب"), normalizeSemanticLabel("كِتـــاب"))
        assertEquals(normalizeSemanticLabel("میخواهم"), normalizeSemanticLabel("می\u200Cخواهم"))
        assertEquals(normalizeSemanticLabel("احمد"), normalizeSemanticLabel("أحمد"))
        assertEquals(normalizeSemanticLabel("احمد"), normalizeSemanticLabel("إحمد"))
        assertEquals(normalizeSemanticLabel("احمد"), normalizeSemanticLabel("آحمد"))
        assertEquals(normalizeSemanticLabel("احمد"), normalizeSemanticLabel("ٱحمد"))
        assertEquals(normalizeSemanticLabel("مدرسه"), normalizeSemanticLabel("مدرسة"))
        assertEquals(normalizeSemanticLabel("سوال"), normalizeSemanticLabel("سؤال"))
        assertEquals(normalizeSemanticLabel("رییس"), normalizeSemanticLabel("رئيس"))

        // Japanese Kana voiced/semi-voiced marks stay distinct; halfwidth NFKC-folds cleanly
        assertNotEquals(normalizeSemanticLabel("か"), normalizeSemanticLabel("が"))
        assertNotEquals(normalizeSemanticLabel("は"), normalizeSemanticLabel("ぱ"))
        assertEquals(normalizeSemanticLabel("ガ"), normalizeSemanticLabel("ｶﾞ"))

        // Korean Hangul stays NFC-composed so 각 does not prefix-match 가
        val ga = normalizeSemanticLabel("가")
        val gak = normalizeSemanticLabel("각")
        val ganada = normalizeSemanticLabel("가나다")
        assertFalse(gak.startsWith(ga), "NFC Hangul syllable 각 must not start with 가")
        assertTrue(ganada.startsWith(ga), "NFC Hangul word 가나다 must start with 가")
    }

    // --- Roving index navigation property tests ---------------------------------------------

    @Test
    fun rovingIndexNavigationInvariantsAcross1000RandomSeeds() {
        val rng = Random(0x524F_5645)
        repeat(1000) {
            val n = rng.nextInt(0, 31)
            val enabled = BooleanArray(n) { rng.nextFloat() < 0.7f }
            val enabledIndices = (0 until n).filter { enabled[it] }

            val first = rovingEdgeIndex(n, first = true) { enabled[it] }
            val last = rovingEdgeIndex(n, first = false) { enabled[it] }
            if (enabledIndices.isEmpty()) {
                assertEquals(-1, first)
                assertEquals(-1, last)
                assertEquals(-1, rovingStepIndex(n, 0, +1, loop = true) { enabled[it] })
                assertEquals(-1, rovingStepIndex(n, 0, -1, loop = false) { enabled[it] })
                assertEquals(-1, rovingRecoveryIndex(n, 0) { enabled[it] })
                return@repeat
            }

            assertEquals(enabledIndices.first(), first)
            assertEquals(enabledIndices.last(), last)

            // Non-looping monotonicity & boundary idempotence
            for (cur in enabledIndices) {
                val fwd = rovingStepIndex(n, cur, +1, loop = false) { enabled[it] }
                val bwd = rovingStepIndex(n, cur, -1, loop = false) { enabled[it] }
                assertTrue(enabled[fwd], "Forward target must be enabled")
                assertTrue(enabled[bwd], "Backward target must be enabled")
                if (cur == last) {
                    assertEquals(cur, fwd, "Non-loop forward at last enabled must stay put")
                } else {
                    assertTrue(fwd > cur, "Non-loop forward must advance strictly")
                }
                if (cur == first) {
                    assertEquals(cur, bwd, "Non-loop backward at first enabled must stay put")
                } else {
                    assertTrue(bwd < cur, "Non-loop backward must retreat strictly")
                }
            }

            // Looping cycle & invertibility
            val start = enabledIndices[rng.nextInt(enabledIndices.size)]
            var pos = start
            val visited = HashSet<Int>()
            repeat(enabledIndices.size) {
                val next = rovingStepIndex(n, pos, +1, loop = true) { enabled[it] }
                assertTrue(enabled[next], "Looping target must be enabled")
                val back = rovingStepIndex(n, next, -1, loop = true) { enabled[it] }
                assertEquals(pos, back, "Looping forward then backward must be identity")
                visited.add(next)
                pos = next
            }
            assertEquals(start, pos, "Stepping forward k times must return to start")
            assertEquals(
                enabledIndices.size,
                visited.size,
                "Full loop must visit every enabled item",
            )

            // Recovery invariants
            val lost = rng.nextInt(0, n + 1)
            val recovered = rovingRecoveryIndex(n, lost) { enabled[it] }
            assertTrue(enabled[recovered], "Recovered index must be enabled")
            val nextAtOrAfter = enabledIndices.firstOrNull { it >= lost }
            val expectedRecovery = nextAtOrAfter ?: enabledIndices.last { it < lost }
            assertEquals(expectedRecovery, recovered)
        }
    }

    @Test
    fun rovingDirectionDeltaMirrorsHorizontalInRtlAndNeverMirrorsVertical() {
        // LTR normal
        assertEquals(
            +1,
            rovingDirectionDelta(KeyCodes.DPAD_RIGHT, RovingOrientation.Horizontal, rtl = false),
        )
        assertEquals(
            -1,
            rovingDirectionDelta(KeyCodes.DPAD_LEFT, RovingOrientation.Horizontal, rtl = false),
        )
        assertEquals(
            0,
            rovingDirectionDelta(KeyCodes.DPAD_DOWN, RovingOrientation.Horizontal, rtl = false),
        )
        assertEquals(
            0,
            rovingDirectionDelta(KeyCodes.DPAD_UP, RovingOrientation.Horizontal, rtl = false),
        )

        // RTL mirrors Horizontal only
        assertEquals(
            -1,
            rovingDirectionDelta(KeyCodes.DPAD_RIGHT, RovingOrientation.Horizontal, rtl = true),
        )
        assertEquals(
            +1,
            rovingDirectionDelta(KeyCodes.DPAD_LEFT, RovingOrientation.Horizontal, rtl = true),
        )
        assertEquals(
            +1,
            rovingDirectionDelta(KeyCodes.DPAD_DOWN, RovingOrientation.Vertical, rtl = true),
        )
        assertEquals(
            -1,
            rovingDirectionDelta(KeyCodes.DPAD_UP, RovingOrientation.Vertical, rtl = true),
        )
        assertEquals(
            0,
            rovingDirectionDelta(KeyCodes.DPAD_LEFT, RovingOrientation.Vertical, rtl = true),
        )

        // Both: Left/Up = prev, Right/Down = next, with horizontal mirrored in RTL
        assertEquals(
            -1,
            rovingDirectionDelta(KeyCodes.DPAD_RIGHT, RovingOrientation.Both, rtl = true),
        )
        assertEquals(
            +1,
            rovingDirectionDelta(KeyCodes.DPAD_LEFT, RovingOrientation.Both, rtl = true),
        )
        assertEquals(
            +1,
            rovingDirectionDelta(KeyCodes.DPAD_DOWN, RovingOrientation.Both, rtl = true),
        )
        assertEquals(-1, rovingDirectionDelta(KeyCodes.DPAD_UP, RovingOrientation.Both, rtl = true))

        // Reverse layout composes with RTL via XOR for horizontal and flips vertical
        assertEquals(
            -1,
            rovingDirectionDelta(
                KeyCodes.DPAD_DOWN,
                RovingOrientation.Vertical,
                rtl = false,
                reverseVertical = true,
            ),
        )
        assertEquals(
            +1,
            rovingDirectionDelta(
                KeyCodes.DPAD_UP,
                RovingOrientation.Vertical,
                rtl = false,
                reverseVertical = true,
            ),
        )
        assertEquals(
            -1,
            rovingDirectionDelta(
                KeyCodes.DPAD_RIGHT,
                RovingOrientation.Horizontal,
                rtl = false,
                reverseHorizontal = true,
            ),
        )
        assertEquals(
            +1,
            rovingDirectionDelta(
                KeyCodes.DPAD_RIGHT,
                RovingOrientation.Horizontal,
                rtl = true,
                reverseHorizontal = true,
            ),
        )
    }

    // --- Typeahead property & boundary tests ------------------------------------------------

    @Test
    fun typeaheadRespectsTimeoutBoundaryLazily() {
        var now = 0L
        val ta = TypeaheadState(timeoutMillis = 500L, clock = { now })
        val items = listOf("Apple", "Apricot", "Banana", "Blueberry")

        assertFalse(ta.isActive)
        assertEquals("", ta.query)

        assertEquals(0, ta.match("a", items.size, -1, { items[it] }))
        assertTrue(ta.isActive)
        assertEquals("a", ta.query)

        // Exact boundary (dt == 500 ms): still active, refines to "ap"
        now = 500L
        assertTrue(ta.isActive)
        assertEquals(0, ta.match("p", items.size, 0, { items[it] }))
        assertEquals("ap", ta.query)

        // Exact boundary + 1 (dt == 501 ms): expired lazily without any timer
        now = 1001L
        assertFalse(ta.isActive)
        assertEquals("", ta.query)

        // Fresh query after timeout
        assertEquals(2, ta.match("b", items.size, 0, { items[it] }))
        assertEquals("b", ta.query)
        ta.reset()
        assertFalse(ta.isActive)
        assertEquals("", ta.query)
    }

    @Test
    fun typeaheadCyclesRepeatedCharactersAndPrioritizesDoubleLetterMatch() {
        var now = 100L
        val ta = TypeaheadState(timeoutMillis = 500L, clock = { now })
        val fruits = listOf("Apple", "Apricot", "Avocado", "Banana")

        // Starting from Banana (3), repeated 'a' cycles 0 -> 1 -> 2 -> 0
        var cur = ta.match("a", fruits.size, 3, { fruits[it] })
        assertEquals(0, cur)
        now += 100L
        cur = ta.match("a", fruits.size, cur, { fruits[it] })
        assertEquals(1, cur)
        now += 100L
        cur = ta.match("a", fruits.size, cur, { fruits[it] })
        assertEquals(2, cur)
        now += 100L
        cur = ta.match("a", fruits.size, cur, { fruits[it] })
        assertEquals(0, cur)

        // When an item actually starts with "aa", multi-char match wins before cycling
        ta.reset()
        val withAardvark = listOf("Aardvark", "Apple", "Apricot")
        cur = ta.match("a", withAardvark.size, 2, { withAardvark[it] })
        assertEquals(0, cur)
        now += 100L
        cur = ta.match("a", withAardvark.size, cur, { withAardvark[it] })
        assertEquals(0, cur, "\"aa\" should stay on Aardvark")
    }

    @Test
    fun typeaheadRefinesMultiWordSpaceAndUnicodeLabels() {
        var now = 0L
        val ta = TypeaheadState(timeoutMillis = 500L, clock = { now })
        val actions = listOf("Save", "Save as", "Send")

        var cur = ta.match("s", actions.size, -1, { actions[it] })
        assertEquals(0, cur)
        cur = ta.match("a", actions.size, cur, { actions[it] })
        assertEquals(0, cur)
        cur = ta.match("v", actions.size, cur, { actions[it] })
        assertEquals(0, cur)
        cur = ta.match("e", actions.size, cur, { actions[it] })
        assertEquals(0, cur)
        cur = ta.match(" ", actions.size, cur, { actions[it] })
        assertEquals(1, cur, "Trailing space in query must advance from 'Save' to 'Save as'")
        cur = ta.match("a", actions.size, cur, { actions[it] })
        assertEquals(1, cur)

        // Unicode labels: Persian/Arabic, Latin accents, CJK, Kana, Hangul
        val intl =
            listOf(
                "Éclair",
                "تنظیمات",
                "كتاب",
                "設定",
                "かばん",
                "がっこう",
                "각도",
                "가나다",
            )
        ta.reset()
        assertEquals(0, ta.match("e", intl.size, -1, { intl[it] }))
        ta.reset()
        assertEquals(1, ta.match("تنظيم", intl.size, -1, { intl[it] }))
        ta.reset()
        assertEquals(2, ta.match("کت", intl.size, -1, { intl[it] }))
        ta.reset()
        assertEquals(3, ta.match("設", intl.size, -1, { intl[it] }))
        ta.reset()
        assertEquals(5, ta.match("が", intl.size, -1, { intl[it] }))
        ta.reset()
        assertEquals(7, ta.match("가", intl.size, -1, { intl[it] }))
    }

    @Test
    fun typeaheadNeverReturnsDisabledItemAcross500RandomTrials() {
        val rng = Random(0x5459_5045)
        val pool =
            listOf("Alpha", "Apricot", "Beta", "Berry", "Gamma", "Delta", "Éclair", "تنظیمات")
        repeat(500) {
            var now = 0L
            val ta = TypeaheadState(timeoutMillis = 500L, clock = { now })
            val n = rng.nextInt(1, 20)
            val labels = List(n) { pool[rng.nextInt(pool.size)] }
            val enabled = BooleanArray(n) { rng.nextFloat() < 0.65f }
            var cur = rng.nextInt(-1, n)
            repeat(8) {
                now += rng.nextLong(0L, 700L)
                val ch = pool[rng.nextInt(pool.size)].substring(0, 1)
                val res = ta.match(ch, n, cur, { labels[it] }, { enabled[it] })
                if (res >= 0) {
                    assertTrue(res in 0 until n)
                    assertTrue(enabled[res], "Typeahead must never return a disabled item")
                    cur = res
                }
            }
        }
    }
}
