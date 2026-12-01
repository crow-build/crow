package crow.lens

import crow.color.toOklch
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

/**
 * `LensColors.fromSeed`: the seed's hue, Lens's lightness and chroma, never a muddy or neon accent.
 */
class SeedAccentTest {

    private fun hueDistance(a: Float, b: Float): Float {
        val d = abs(a - b) % 360f
        return if (d > 180f) 360f - d else d
    }

    @Test
    fun keepsTheHueAndLandsInLensAccentBand() {
        val seeds =
            listOf(
                0xFF6B4F3A.toInt(), // muddy brown wallpaper
                0xFF00FF66.toInt(), // neon green
                0xFF1B2A6B.toInt(), // deep navy
                0xFFF2C9D6.toInt(), // pale pink
                0xFFFF7A00.toInt(), // orange
            )
        for (seed in seeds) {
            val accent = LensColors.fromSeed(seed).toOklch()
            val source = seed.toOklch()
            assertTrue(
                hueDistance(source.h, accent.h) < 6f,
                "hue kept for ${Integer.toHexString(seed)}: ${source.h} -> ${accent.h}",
            )
            assertTrue(
                accent.l in 0.515f..0.665f,
                "lightness in band for ${Integer.toHexString(seed)}: ${accent.l}",
            )
            assertTrue(
                accent.c in 0.06f..0.225f,
                "chroma in band for ${Integer.toHexString(seed)}: ${accent.c}",
            )
        }
    }

    @Test
    fun aGrayWallpaperGivesTheNeutralAccent() {
        assertEquals(LensColors.Zinc, LensColors.fromSeed(0xFF808080.toInt()))
        assertEquals(LensColors.Zinc, LensColors.fromSeed(0xFF8A8580.toInt()))
    }

    @Test
    fun theResultIsOpaqueEvenFromATranslucentSeed() {
        val accent = LensColors.fromSeed(0x802563EB.toInt())
        assertEquals(0xFF, accent ushr 24)
    }
}
