package crow.material3

import crow.color.withAlpha
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProgressTest {
    @Test
    fun clampProgressBoundsValuesAndMapsNaNToZero() {
        assertEquals(0f, clampProgress(Float.NaN))
        assertEquals(0f, clampProgress(-0.5f))
        assertEquals(0f, clampProgress(0f))
        assertEquals(0.42f, clampProgress(0.42f))
        assertEquals(1f, clampProgress(1f))
        assertEquals(1f, clampProgress(1.8f))
    }

    @Test
    fun segmentTransformPlacesLeftAndRightEdgesExactly() {
        val width = 200f
        // For any [start, end], scaling a center-pivoted bar of width W by scaleX and shifting by
        // tx
        // places its left edge at (W/2 + tx - scaleX * W/2) and right edge at (W/2 + tx + scaleX *
        // W/2).
        val cases =
            listOf(
                0f to 0f,
                0f to 0.25f,
                0f to 0.5f,
                0f to 1f,
                0.2f to 0.7f,
                0.6f to 1f,
                0.8f to 0.8f,
            )
        for ((start, end) in cases) {
            val sx = segmentScaleX(start, end)
            val tx = segmentTranslationX(start, end, width)
            val left = width * 0.5f + tx - sx * width * 0.5f
            val right = width * 0.5f + tx + sx * width * 0.5f
            assertTrue(
                abs(left - start * width) < 1e-4f,
                "left for [$start, $end]: expected ${start * width}, got $left",
            )
            assertTrue(
                abs(right - end * width) < 1e-4f,
                "right for [$start, $end]: expected ${end * width}, got $right",
            )
        }
    }

    @Test
    fun indeterminateBarsStayOrderedInBoundsAndSeamlessAtCycleBoundaries() {
        // At boundaries (0 and 1) both bars have zero width so wrapping is seamless.
        for (boundary in listOf(0f, 1f)) {
            assertEquals(
                0f,
                segmentScaleX(indeterminateBar1Tail(boundary), indeterminateBar1Head(boundary)),
            )
            assertEquals(
                0f,
                segmentScaleX(indeterminateBar2Tail(boundary), indeterminateBar2Head(boundary)),
            )
        }

        // Across the full cycle, 0 <= tail <= head <= 1 and at least one bar is visible in the
        // interior.
        var sawBar1 = false
        var sawBar2 = false
        for (i in 0..100) {
            val p = i / 100f
            val t1 = indeterminateBar1Tail(p)
            val h1 = indeterminateBar1Head(p)
            val t2 = indeterminateBar2Tail(p)
            val h2 = indeterminateBar2Head(p)
            assertTrue(t1 in 0f..1f && h1 in 0f..1f && t1 <= h1, "bar1 invalid at p=$p: [$t1, $h1]")
            assertTrue(t2 in 0f..1f && h2 in 0f..1f && t2 <= h2, "bar2 invalid at p=$p: [$t2, $h2]")
            if (h1 - t1 > 0.1f) sawBar1 = true
            if (h2 - t2 > 0.1f) sawBar2 = true
        }
        assertTrue(sawBar1, "bar 1 should sweep across the track")
        assertTrue(sawBar2, "bar 2 should sweep across the track")
    }

    @Test
    fun defaultTrackContrastExceeds1_3AcrossEverySurfaceContainerRoleInLightAndDarkBaselines() {
        val schemes =
            listOf(
                "light baseline" to lightColorScheme(),
                "dark baseline" to darkColorScheme(),
                "light blue dynamic" to lightColorScheme(primary = 0xFF0B57D0.toInt()),
                "dark blue dynamic" to darkColorScheme(primary = 0xFFA8C7FA.toInt()),
                "light green dynamic" to lightColorScheme(primary = 0xFF146C2E.toInt()),
                "dark green dynamic" to darkColorScheme(primary = 0xFF6DD58C.toInt()),
                "light neutral dynamic" to lightColorScheme(primary = 0xFF5E5E5E.toInt()),
                "dark neutral dynamic" to darkColorScheme(primary = 0xFFC7C7C7.toInt()),
            )
        for ((schemeName, scheme) in schemes) {
            val track = scheme.primary.withAlpha(ProgressIndicatorDefaults.TRACK_ALPHA)
            val containers =
                listOf(
                    "surface" to scheme.surface,
                    "surfaceDim" to scheme.surfaceDim,
                    "surfaceBright" to scheme.surfaceBright,
                    "surfaceContainerLowest" to scheme.surfaceContainerLowest,
                    "surfaceContainerLow" to scheme.surfaceContainerLow,
                    "surfaceContainer" to scheme.surfaceContainer,
                    "surfaceContainerHigh" to scheme.surfaceContainerHigh,
                    "surfaceContainerHighest" to scheme.surfaceContainerHighest,
                )
            for ((role, bg) in containers) {
                val compositedTrack = compositeOver(track, bg)
                val trackVsBg = wcagContrast(compositedTrack, bg)
                assertTrue(
                    trackVsBg >= 1.3,
                    "$schemeName: track vs $role contrast was ${"%.2f".format(trackVsBg)}:1 (must be >= 1.3:1)",
                )
                val indicatorVsTrack = wcagContrast(scheme.primary, compositedTrack)
                assertTrue(
                    indicatorVsTrack >= 3.0,
                    "$schemeName: active indicator vs track on $role was ${"%.2f".format(indicatorVsTrack)}:1 (must be >= 3.0:1)",
                )
            }
        }
    }

    private fun compositeOver(fg: Int, bg: Int): Int {
        val a = ((fg ushr 24) and 0xFF) / 255.0
        val fr = (fg ushr 16) and 0xFF
        val fgC = (fg ushr 8) and 0xFF
        val fb = fg and 0xFF
        val br = (bg ushr 16) and 0xFF
        val bgC = (bg ushr 8) and 0xFF
        val bb = bg and 0xFF
        val r = (fr * a + br * (1.0 - a)).roundToInt().coerceIn(0, 255)
        val g = (fgC * a + bgC * (1.0 - a)).roundToInt().coerceIn(0, 255)
        val b = (fb * a + bb * (1.0 - a)).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun relativeLuminance(argb: Int): Double {
        fun lin(channel: Int): Double {
            val s = channel / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * lin((argb ushr 16) and 0xFF) +
            0.7152 * lin((argb ushr 8) and 0xFF) +
            0.0722 * lin(argb and 0xFF)
    }

    private fun wcagContrast(c1: Int, c2: Int): Double {
        val l1 = relativeLuminance(c1)
        val l2 = relativeLuminance(c2)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }
}
