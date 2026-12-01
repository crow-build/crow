package crow.ui

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Anchored placement is a pure function: its invariants over random anchors, sizes and windows. */
class PlacementTest {
    private class Case(
        val l: Int,
        val t: Int,
        val r: Int,
        val b: Int,
        val w: Int,
        val h: Int,
        val sl: Int,
        val st: Int,
        val sr: Int,
        val sb: Int,
        val side: PopupSide,
        val align: PopupAlignment,
        val gap: Int,
    ) {
        fun place(rtl: Boolean) =
            placePopup(l, t, r, b, w, h, sl, st, sr, sb, side, align, gap, rtl)

        /** The same case in a window mirrored left to right (what RTL means for coordinates). */
        fun mirrored(windowW: Int) =
            Case(
                windowW - r,
                t,
                windowW - l,
                b,
                w,
                h,
                windowW - sr,
                st,
                windowW - sl,
                sb,
                side,
                align,
                gap,
            )

        override fun toString() =
            "anchor [$l,$t,$r,$b] size ${w}x$h safe [$sl,$st,$sr,$sb] $side $align gap $gap"
    }

    private fun random(seed: Int): Pair<Case, Int> {
        val rnd = Random(seed)
        val windowW = 300 + rnd.nextInt(1200)
        val windowH = 300 + rnd.nextInt(2000)
        val sl = rnd.nextInt(40)
        val st = rnd.nextInt(120)
        val sr = windowW - rnd.nextInt(40)
        val sb = windowH - rnd.nextInt(400) // sometimes a keyboard
        val aw = 10 + rnd.nextInt(300)
        val ah = 10 + rnd.nextInt(200)
        val l = sl + rnd.nextInt(maxOf(1, sr - sl - aw))
        val t = st + rnd.nextInt(maxOf(1, sb - st - ah))
        val case =
            Case(
                l,
                t,
                l + aw,
                t + ah,
                10 + rnd.nextInt(500),
                10 + rnd.nextInt(900),
                sl,
                st,
                sr,
                sb,
                PopupSide.entries[rnd.nextInt(4)],
                PopupAlignment.entries[rnd.nextInt(3)],
                rnd.nextInt(24),
            )
        return case to windowW
    }

    @Test
    fun aPopupThatFitsTheSafeAreaIsAlwaysInsideIt() {
        repeat(2000) { seed ->
            val (c, _) = random(seed)
            if (c.w > c.sr - c.sl || c.h > c.sb - c.st) return@repeat
            for (rtl in listOf(false, true)) {
                val p = c.place(rtl)
                assertTrue(
                    p.x >= c.sl && p.x + c.w <= c.sr && p.y >= c.st && p.y + c.h <= c.sb,
                    "seed $seed rtl=$rtl: $c → $p",
                )
            }
        }
    }

    @Test
    fun thePreferredSideIsKeptWhenItHasRoomAndThePopupNeverCoversTheAnchorThere() {
        repeat(2000) { seed ->
            val (c, _) = random(seed)
            if (c.w > c.sr - c.sl || c.h > c.sb - c.st) return@repeat
            val p = c.place(rtl = false)
            val room =
                when (c.side) {
                    PopupSide.Below -> c.sb - (c.b + c.gap)
                    PopupSide.Above -> (c.t - c.gap) - c.st
                    PopupSide.Start -> (c.l - c.gap) - c.sl
                    PopupSide.End -> c.sr - (c.r + c.gap)
                }
            val size = if (c.side == PopupSide.Below || c.side == PopupSide.Above) c.h else c.w
            if (room < size) return@repeat
            assertEquals(c.side, p.side, "seed $seed: $c")
            when (c.side) {
                PopupSide.Below -> assertEquals(c.b + c.gap, p.y, "seed $seed: $c")
                PopupSide.Above -> assertEquals(c.t - c.gap - c.h, p.y, "seed $seed: $c")
                PopupSide.Start -> assertEquals(c.l - c.gap - c.w, p.x, "seed $seed: $c")
                PopupSide.End -> assertEquals(c.r + c.gap, p.x, "seed $seed: $c")
            }
        }
    }

    @Test
    fun rightToLeftIsTheExactMirrorOfLeftToRight() {
        repeat(2000) { seed ->
            val (c, windowW) = random(seed)
            val ltr = c.place(rtl = false)
            val rtl = c.mirrored(windowW).place(rtl = true)
            // Clamping can break the tie of an odd centre differently by a pixel; everything else
            // is exact.
            val mirroredX = windowW - (ltr.x + c.w)
            assertTrue(kotlin.math.abs(mirroredX - rtl.x) <= 1, "seed $seed: $c → $ltr vs $rtl")
            assertEquals(ltr.y, rtl.y, "seed $seed: $c")
            assertEquals(ltr.side, rtl.side, "seed $seed: $c (sides are logical)")
            assertEquals(ltr.originY, rtl.originY)
            assertEquals(1f - ltr.originX, rtl.originX, 0.0001f)
        }
    }
}
