package crow.lens

import crow.ui.GlassStyle
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/** The dark presets against iOS 27.3, photographed over pages of one color. */
class LensDarkGlassTest {
    /** A page, a toolbar button over it, a popover over it. */
    private val ios =
        listOf(
            Triple(0x000000, 0x202020, 0x202020),
            Triple(0x0A0A0A, 0x2A2A2A, 0x272727),
            Triple(0x1C1C1C, 0x3B3B3B, 0x363636),
            Triple(0x323232, 0x4E4E4E, 0x474747),
            Triple(0x4D4D4D, 0x646464, 0x5A5A5A),
            Triple(0x6E6E6E, 0x7B7B7B, 0x6C6C6C),
            Triple(0x999999, 0x949494, 0x7B7B7B),
            Triple(0xC8C8C8, 0xA9A9A9, 0x818181),
            Triple(0xFFFFFF, 0xB9B9B9, 0x797979),
            Triple(0x5A1414, 0x862E2E, 0x7B2A2A),
            Triple(0xC82828, 0xF73939, 0xE23232),
            Triple(0x101850, 0x2C367D, 0x283173),
            Triple(0x2850DC, 0x3665FF, 0x2F5BF2),
            Triple(0x28A03C, 0x25AA3C, 0x1F9332),
            Triple(0xFFA000, 0xF59300, 0xC77700),
        )

    /** What the glass shader makes of [page] away from the edges: saturation, lift, tint. */
    private fun GlassStyle.over(page: Int): IntArray {
        val c = FloatArray(3) { (page shr (16 - 8 * it) and 0xFF) / 255f }
        val luminance = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]
        val a = (tint ushr 24) / 255f
        return IntArray(3) {
            val vivid = luminance + (c[it] - luminance) * saturation
            val lifted = vivid * (1f + lift * (1f - luminance))
            val smoke = (tint shr (16 - 8 * it) and 0xFF) / 255f
            ((lifted * (1f - a) + smoke * a).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        }
    }

    private fun farthest(style: GlassStyle, page: Int, glass: Int): Int =
        style.over(page).withIndex().maxOf { (i, v) ->
            abs(v - (glass shr (16 - 8 * i) and 0xFF))
        }

    @Test
    fun darkChromeShowsGraysAndColorsAsIosDoes() {
        for ((page, button) in ios.map { it.first to it.second }) for (style in
            listOf(LensGlass.ChromeDark, LensGlass.ControlDark)) {
            val off = farthest(style, page, button)
            assertTrue(off <= 4, "over #%06X: $off levels from iOS".format(page))
        }
    }

    @Test
    fun darkPanelsShowGraysAndColorsAsIosDoes() {
        for ((page, _, popover) in ios) {
            val off = farthest(LensGlass.PanelDark, page, popover)
            assertTrue(off <= 7, "over #%06X: $off levels from iOS".format(page))
        }
    }
}
