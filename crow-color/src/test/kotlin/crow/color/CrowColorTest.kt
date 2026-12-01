package crow.color

import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CrowColorTest {

    @Test
    fun srgbOklabOklchRoundTripsStayWithinOneLsbAcrossRandomColors() {
        val fixed =
            intArrayOf(
                0xFF000000.toInt(),
                0xFFFFFFFF.toInt(),
                0xFFFF0000.toInt(),
                0xFF00FF00.toInt(),
                0xFF0000FF.toInt(),
                0xFF808080.toInt(),
                0xFFD97706.toInt(),
                0x802563EB.toInt(),
            )
        val rng = Random(42)
        val all = fixed.toList() + List(200) { (0xFF shl 24) or rng.nextInt(0x1000000) }
        for (argb in all) {
            val viaLab = argb.toOklab().toArgb()
            val viaLch = argb.toOklch().toArgb()
            assertChannelsClose(argb, viaLab, 1)
            assertChannelsClose(argb, viaLch, 1)
        }
    }

    @Test
    fun gamutMappingAndPremultipliedBlendingBehavePerceptually() {
        // Out-of-gamut OKLCH color clips cleanly while keeping hue close to target.
        val overSaturated = OklchColor(l = 0.65f, c = 0.50f, h = 145f)
        val mapped = overSaturated.toArgb().toOklch()
        assertEquals(0.65f, mapped.l, 0.03f)
        assertTrue(abs(mapped.h - 145f) < 3f, "expected hue near 145°, got ${mapped.h}")

        // Premultiplied blend from opaque white to transparent black must stay pure white at 50%
        // alpha,
        // NOT muddy gray!
        val midFade = blendOklab(0xFFFFFFFF.toInt(), 0x00000000, 0.5f)
        val alpha = (midFade ushr 24) and 0xFF
        val r = (midFade ushr 16) and 0xFF
        val g = (midFade ushr 8) and 0xFF
        val b = midFade and 0xFF
        assertTrue(alpha in 126..129)
        assertTrue(
            r >= 252 && g >= 252 && b >= 252,
            "premultiplied fade darkened white to ($r,$g,$b)",
        )

        // Multi-stop ColorRamp samples endpoints and midpoint cleanly.
        val ramp = ColorRamp(listOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt()))
        assertEquals(0xFFFF0000.toInt(), ramp.sample(0f))
        assertEquals(0xFF00FF00.toInt(), ramp.sample(0.5f))
        assertEquals(0xFF0000FF.toInt(), ramp.sample(1f))
    }

    @Test
    fun wcagApcaAndEnsureContrastGuaranteeLegibility() {
        assertEquals(21f, ColorContrast.wcagRatio(0xFF000000.toInt(), 0xFFFFFFFF.toInt()), 0.05f)
        assertEquals(1f, ColorContrast.wcagRatio(0xFF336699.toInt(), 0xFF336699.toInt()), 0.01f)

        val darkOnLightApca = ColorContrast.apcaContrast(0xFF000000.toInt(), 0xFFFFFFFF.toInt())
        val lightOnDarkApca = ColorContrast.apcaContrast(0xFFFFFFFF.toInt(), 0xFF000000.toInt())
        assertTrue(darkOnLightApca > 100f, "expected APCA > 100, got $darkOnLightApca")
        assertTrue(lightOnDarkApca < -100f, "expected APCA < -100, got $lightOnDarkApca")

        // Property test: ensureContrast always reaches >= 4.5:1 for diverse light/dark surfaces.
        val rng = Random(99)
        val surfaces =
            intArrayOf(
                0xFFFFFFFF.toInt(),
                0xFFF5F3EF.toInt(),
                0xFF121316.toInt(),
                0xFF1F2430.toInt(),
                0xFFD97706.toInt(),
                0xFF1D4ED8.toInt(),
            )
        for (bg in surfaces) {
            repeat(20) {
                val fg = (0xFF shl 24) or rng.nextInt(0x1000000)
                val solved = ColorContrast.ensureContrast(fg, bg, ColorContrast.WCAG_AA)
                val ratio = ColorContrast.wcagRatio(solved, bg)
                assertTrue(
                    ratio >= ColorContrast.WCAG_AA - 0.05f,
                    "expected >=4.5:1, got $ratio for bg=${bg.toUInt().toString(16)}",
                )
            }
        }
    }

    @Test
    fun dynamicPaletteGuaranteesWcagContrastAcrossAllStylesAndSeeds() {
        val seeds =
            intArrayOf(
                0xFFD97706.toInt(), // Amber
                0xFF0D9488.toInt(), // Teal
                0xFFDC2626.toInt(), // Crimson
                0xFF2563EB.toInt(), // Cobalt
                0xFF9333EA.toInt(), // Violet
                0xFF6B7280.toInt(), // Neutral gray
            )
        for (seed in seeds) {
            for (style in PaletteStyle.entries) {
                for (dark in listOf(false, true)) {
                    val p = DynamicPalette.fromSeed(seed, dark = dark, style = style)
                    assertTrue(
                        ColorContrast.meetsWcag(p.onPrimary, p.primary),
                        "onPrimary/primary failed ($style, dark=$dark)",
                    )
                    assertTrue(
                        ColorContrast.meetsWcag(p.onPrimaryContainer, p.primaryContainer),
                        "onPrimaryContainer failed ($style, dark=$dark)",
                    )
                    assertTrue(
                        ColorContrast.meetsWcag(p.onSecondary, p.secondary),
                        "onSecondary failed ($style, dark=$dark)",
                    )
                    assertTrue(
                        ColorContrast.meetsWcag(p.onTertiary, p.tertiary),
                        "onTertiary failed ($style, dark=$dark)",
                    )
                    assertTrue(
                        ColorContrast.meetsWcag(p.onSurface, p.surface),
                        "onSurface failed ($style, dark=$dark)",
                    )
                    assertTrue(
                        ColorContrast.meetsWcag(p.onSurfaceVariant, p.surface),
                        "onSurfaceVariant failed ($style, dark=$dark)",
                    )
                }
            }
        }

        // Harmonies return expected counts and rotated hues.
        assertEquals(3, ColorHarmonies.analogous(0xFF2563EB.toInt()).size)
        assertEquals(3, ColorHarmonies.triadic(0xFF2563EB.toInt()).size)
        assertEquals(3, ColorHarmonies.splitComplementary(0xFF2563EB.toInt()).size)
        assertEquals(4, ColorHarmonies.tetradic(0xFF2563EB.toInt()).size)
    }

    @Test
    fun imagePaletteExtractorFindsDominantVibrantSeedAndRegionAverages() {
        val w = 64
        val h = 64
        val pixels = IntArray(w * h)
        val charcoal = 0xFF1E2028.toInt()
        val coral = 0xFFEF4444.toInt()
        val sage = 0xFF6B8E78.toInt()

        for (y in 0 until h) {
            for (x in 0 until w) {
                pixels[y * w + x] =
                    when {
                        x < 4 || x >= w - 4 -> 0x00000000 // Transparent margins ignored
                        y < 18 && x in 12..52 -> coral // Vibrant hero strip
                        y in 18..28 && x in 12..52 -> sage // Muted accent strip
                        else -> charcoal // Dominant background
                    }
            }
        }

        val extracted = ImagePaletteExtractor.extract(pixels, w, h, maxColors = 6)
        val dom = assertNotNull(extracted.dominant)
        val vib = assertNotNull(extracted.vibrant)
        assertChannelsClose(charcoal, dom.argb, 12)
        assertChannelsClose(coral, vib.argb, 12)
        // Theme seed picks vibrant coral over dark charcoal background.
        assertChannelsClose(coral, extracted.seedColor, 15)

        // Every extracted swatch includes WCAG AA contrast-solved onText and onSubtitle.
        for (swatch in extracted.swatches) {
            assertTrue(ColorContrast.meetsWcag(swatch.onTextArgb, swatch.argb))
            assertTrue(ColorContrast.meetsWcag(swatch.onSubtitleArgb, swatch.argb))
        }

        // Region averages accurately reflect top (coral) vs bottom (charcoal) halves.
        val topHeroAvg =
            ImagePaletteExtractor.averageRegion(
                pixels,
                w,
                h,
                left = 14,
                top = 2,
                right = 50,
                bottom = 16,
            )
        val bottomAvg =
            ImagePaletteExtractor.averageRegion(
                pixels,
                w,
                h,
                left = 10,
                top = 36,
                right = 54,
                bottom = 60,
            )
        assertChannelsClose(coral, topHeroAvg, 8)
        assertChannelsClose(charcoal, bottomAvg, 8)

        // One-call artwork -> contrast-safe DynamicPalette.
        val theme = extracted.toDynamicPalette(dark = true, style = PaletteStyle.Vibrant)
        assertTrue(ColorContrast.meetsWcag(theme.onPrimary, theme.primary))
        assertTrue(ColorContrast.meetsWcag(theme.onSurface, theme.surface))
    }

    @Test
    fun intWithAlphaReplacesAlphaClampedAndPreservesRgb() {
        assertEquals(0x1A1D1B20, 0xFF1D1B20.toInt().withAlpha(0.10f))
        assertEquals(0x611D1B20, 0x001D1B20.withAlpha(0.38f))
        assertEquals(0x001D1B20, 0xFF1D1B20.toInt().withAlpha(-0.5f))
        assertEquals(0xFF1D1B20.toInt(), 0x001D1B20.withAlpha(1.5f))
        assertEquals(0x80ABCDEF.toInt(), 0x12ABCDEF.withAlpha(0.5f))
    }

    private fun assertChannelsClose(expected: Int, actual: Int, tolerance: Int) {
        val ea = (expected ushr 24) and 0xFF
        val er = (expected ushr 16) and 0xFF
        val eg = (expected ushr 8) and 0xFF
        val eb = expected and 0xFF
        val aa = (actual ushr 24) and 0xFF
        val ar = (actual ushr 16) and 0xFF
        val ag = (actual ushr 8) and 0xFF
        val ab = actual and 0xFF
        assertTrue(
            abs(ea - aa) <= tolerance &&
                abs(er - ar) <= tolerance &&
                abs(eg - ag) <= tolerance &&
                abs(eb - ab) <= tolerance,
            "expected #${expected.toUInt().toString(16)}, got #${actual.toUInt().toString(16)} (tol=$tolerance)",
        )
    }
}
