package crow.color

/**
 * A perceptual 0..100 tonal ramp anchored at a fixed OKLCH [hue] and peak [chroma].
 *
 * Tone `0` is pure black (`L = 0f`), tone `100` is pure white (`L = 1f`), and intermediate tones
 * scale chroma smoothly within the sRGB gamut while holding hue rock-steady — usable by Material 3,
 * Lens, or any custom design system without Material-only dependencies.
 */
public class TonalPalette(
    public val hue: Float,
    public val chroma: Float,
) {
    private val normalizedHue: Float = normalizeHue(hue)
    private val safeChroma: Float = chroma.coerceAtLeast(0f)

    /** Returns the packed `0xAARRGGBB` color at [tone] (`0..100`). */
    public fun tone(tone: Int): Int {
        val t = tone.coerceIn(0, 100)
        if (t == 0) return 0xFF000000.toInt()
        if (t == 100) return 0xFFFFFFFF.toInt()
        val l = t / 100f
        return OklchColor(l = l, c = safeChroma, h = normalizedHue).toArgb()
    }

    /** Returns the [OklchColor] at [tone] (`0..100`) before gamut projection. */
    public fun oklch(tone: Int): OklchColor {
        val l = tone.coerceIn(0, 100) / 100f
        return OklchColor(l = l, c = safeChroma, h = normalizedHue)
    }

    public companion object {
        /**
         * Creates a [TonalPalette] from a packed `0xAARRGGBB` seed color, optionally overriding
         * [chroma].
         */
        public fun fromArgb(argb: Int, chroma: Float? = null): TonalPalette {
            val lch = argb.toOklch()
            return TonalPalette(hue = lch.h, chroma = chroma ?: lch.c)
        }
    }
}

/** Perceptual hue harmonies computed in OKLCH space so every swatch shares balanced brightness. */
public object ColorHarmonies {
    /** Returns the opposite-wheel complementary color (`+180°`). */
    public fun complementary(argb: Int): Int = argb.toOklch().rotateHue(180f).toArgb()

    /** Returns `[argb - spreadDegrees, argb, argb + spreadDegrees]`. */
    public fun analogous(argb: Int, spreadDegrees: Float = 30f): List<Int> {
        val lch = argb.toOklch()
        return listOf(
            lch.rotateHue(-spreadDegrees).toArgb(),
            argb,
            lch.rotateHue(spreadDegrees).toArgb(),
        )
    }

    /** Returns `[argb, argb + 120°, argb + 240°]`. */
    public fun triadic(argb: Int): List<Int> {
        val lch = argb.toOklch()
        return listOf(
            argb,
            lch.rotateHue(120f).toArgb(),
            lch.rotateHue(240f).toArgb(),
        )
    }

    /** Returns `[argb, argb + 180° - spreadDegrees, argb + 180° + spreadDegrees]`. */
    public fun splitComplementary(argb: Int, spreadDegrees: Float = 30f): List<Int> {
        val lch = argb.toOklch()
        return listOf(
            argb,
            lch.rotateHue(180f - spreadDegrees).toArgb(),
            lch.rotateHue(180f + spreadDegrees).toArgb(),
        )
    }

    /** Returns `[argb, argb + 90°, argb + 180°, argb + 270°]`. */
    public fun tetradic(argb: Int): List<Int> {
        val lch = argb.toOklch()
        return listOf(
            argb,
            lch.rotateHue(90f).toArgb(),
            lch.rotateHue(180f).toArgb(),
            lch.rotateHue(270f).toArgb(),
        )
    }
}

/** Aesthetic personality for [DynamicPalette.fromSeed]. */
public enum class PaletteStyle {
    /** Balanced brand chroma with softly tinted neutral surfaces. */
    Tonal,

    /** Higher saturation primary/accent with energetic tertiary hue rotation. */
    Vibrant,

    /** Bold, playful hue offsets (+35° secondary, +145° tertiary) for expressive themes. */
    Expressive,

    /** Restrained low-chroma accents suited for editorial or productivity apps. */
    Neutral,

    /** Pure grayscale tonal hierarchy preserving contrast without hue. */
    Monochrome,
}

/**
 * Design-system-agnostic, contrast-verified semantic color palette derived from any seed color or
 * artwork.
 *
 * Every foreground/background pair (`onPrimary`/`primary`, `onPrimaryContainer`/`primaryContainer`,
 * `onSecondary`/`secondary`, `onTertiary`/`tertiary`, `onSurface`/`surface`,
 * `onSurfaceVariant`/`surface`) is guaranteed via [ColorContrast.ensureContrast] to meet at least
 * WCAG AA (`4.5:1`), so apps can theme Material 3, Lens, or custom design systems directly from a
 * brand color or album/photo artwork with zero illegible combinations.
 */
public data class DynamicPalette(
    public val seed: Int,
    public val isDark: Boolean,
    public val style: PaletteStyle,
    public val primary: Int,
    public val onPrimary: Int,
    public val primaryContainer: Int,
    public val onPrimaryContainer: Int,
    public val secondary: Int,
    public val onSecondary: Int,
    public val secondaryContainer: Int,
    public val onSecondaryContainer: Int,
    public val tertiary: Int,
    public val onTertiary: Int,
    public val surface: Int,
    public val surfaceContainer: Int,
    public val surfaceContainerHigh: Int,
    public val onSurface: Int,
    public val onSurfaceVariant: Int,
    public val outline: Int,
    public val outlineVariant: Int,
    public val primaryPalette: TonalPalette,
    public val secondaryPalette: TonalPalette,
    public val tertiaryPalette: TonalPalette,
    public val neutralPalette: TonalPalette,
) {
    public companion object {
        /**
         * Generates a complete contrast-verified [DynamicPalette] from [seedArgb] in [style].
         *
         * Pure-JVM perceptual calculation with zero Android framework dependencies.
         */
        public fun fromSeed(
            seedArgb: Int,
            dark: Boolean = false,
            style: PaletteStyle = PaletteStyle.Tonal,
        ): DynamicPalette {
            val lch = seedArgb.toOklch()
            val baseHue = lch.h
            val baseC = lch.c.coerceIn(0.03f, 0.24f)

            val (pChroma, sHue, sChroma, tHue, tChroma, nChroma) =
                when (style) {
                    PaletteStyle.Tonal ->
                        StyleSpec(
                            pChroma = baseC.coerceIn(0.11f, 0.19f),
                            sHue = normalizeHue(baseHue + 18f),
                            sChroma = (baseC * 0.45f).coerceIn(0.04f, 0.08f),
                            tHue = normalizeHue(baseHue + 60f),
                            tChroma = (baseC * 0.72f).coerceIn(0.08f, 0.15f),
                            nChroma = (baseC * 0.09f).coerceIn(0.008f, 0.018f),
                        )
                    PaletteStyle.Vibrant ->
                        StyleSpec(
                            pChroma = (baseC * 1.25f).coerceIn(0.15f, 0.25f),
                            sHue = normalizeHue(baseHue + 28f),
                            sChroma = (baseC * 0.70f).coerceIn(0.08f, 0.14f),
                            tHue = normalizeHue(baseHue + 90f),
                            tChroma = (baseC * 0.95f).coerceIn(0.12f, 0.20f),
                            nChroma = (baseC * 0.12f).coerceIn(0.010f, 0.024f),
                        )
                    PaletteStyle.Expressive ->
                        StyleSpec(
                            pChroma = (baseC * 1.15f).coerceIn(0.14f, 0.23f),
                            sHue = normalizeHue(baseHue + 40f),
                            sChroma = (baseC * 0.85f).coerceIn(0.09f, 0.16f),
                            tHue = normalizeHue(baseHue + 145f),
                            tChroma = (baseC * 0.95f).coerceIn(0.11f, 0.19f),
                            nChroma = (baseC * 0.11f).coerceIn(0.010f, 0.022f),
                        )
                    PaletteStyle.Neutral ->
                        StyleSpec(
                            pChroma = (baseC * 0.45f).coerceIn(0.04f, 0.08f),
                            sHue = baseHue,
                            sChroma = (baseC * 0.30f).coerceIn(0.025f, 0.055f),
                            tHue = normalizeHue(baseHue + 45f),
                            tChroma = (baseC * 0.45f).coerceIn(0.04f, 0.08f),
                            nChroma = (baseC * 0.05f).coerceIn(0.004f, 0.010f),
                        )
                    PaletteStyle.Monochrome ->
                        StyleSpec(
                            pChroma = 0f,
                            sHue = 0f,
                            sChroma = 0f,
                            tHue = 0f,
                            tChroma = 0f,
                            nChroma = 0f,
                        )
                }

            val primaryPal = TonalPalette(baseHue, pChroma)
            val secondaryPal = TonalPalette(sHue, sChroma)
            val tertiaryPal = TonalPalette(tHue, tChroma)
            val neutralPal = TonalPalette(baseHue, nChroma)

            val surface = if (dark) neutralPal.tone(16) else neutralPal.tone(98)
            val surfaceContainer = if (dark) neutralPal.tone(21) else neutralPal.tone(94)
            val surfaceContainerHigh = if (dark) neutralPal.tone(26) else neutralPal.tone(90)

            val rawPrimary = if (dark) primaryPal.tone(76) else primaryPal.tone(50)
            val primary =
                ColorContrast.ensureContrast(rawPrimary, surface, ColorContrast.WCAG_AA_LARGE)
            val onPrimary =
                ColorContrast.ensureContrast(
                    foregroundArgb = if (dark) primaryPal.tone(18) else primaryPal.tone(99),
                    backgroundArgb = primary,
                    minRatio = ColorContrast.WCAG_AA,
                )

            val primaryContainer = if (dark) primaryPal.tone(32) else primaryPal.tone(91)
            val onPrimaryContainer =
                ColorContrast.ensureContrast(
                    foregroundArgb = if (dark) primaryPal.tone(92) else primaryPal.tone(24),
                    backgroundArgb = primaryContainer,
                    minRatio = ColorContrast.WCAG_AA,
                )

            val rawSecondary = if (dark) secondaryPal.tone(76) else secondaryPal.tone(50)
            val secondary =
                ColorContrast.ensureContrast(rawSecondary, surface, ColorContrast.WCAG_AA_LARGE)
            val onSecondary =
                ColorContrast.ensureContrast(
                    foregroundArgb = if (dark) secondaryPal.tone(18) else secondaryPal.tone(99),
                    backgroundArgb = secondary,
                    minRatio = ColorContrast.WCAG_AA,
                )

            val secondaryContainer = if (dark) secondaryPal.tone(32) else secondaryPal.tone(90)
            val onSecondaryContainer =
                ColorContrast.ensureContrast(
                    foregroundArgb = if (dark) secondaryPal.tone(92) else secondaryPal.tone(24),
                    backgroundArgb = secondaryContainer,
                    minRatio = ColorContrast.WCAG_AA,
                )

            val rawTertiary = if (dark) tertiaryPal.tone(76) else tertiaryPal.tone(52)
            val tertiary =
                ColorContrast.ensureContrast(rawTertiary, surface, ColorContrast.WCAG_AA_LARGE)
            val onTertiary =
                ColorContrast.ensureContrast(
                    foregroundArgb = if (dark) tertiaryPal.tone(18) else tertiaryPal.tone(99),
                    backgroundArgb = tertiary,
                    minRatio = ColorContrast.WCAG_AA,
                )

            val onSurface =
                ColorContrast.ensureContrast(
                    foregroundArgb = if (dark) neutralPal.tone(93) else neutralPal.tone(18),
                    backgroundArgb = surface,
                    minRatio = ColorContrast.WCAG_AAA,
                )
            val onSurfaceVariant =
                ColorContrast.ensureContrast(
                    foregroundArgb = if (dark) neutralPal.tone(76) else neutralPal.tone(42),
                    backgroundArgb = surface,
                    minRatio = ColorContrast.WCAG_AA,
                )
            val outline = if (dark) neutralPal.tone(58) else neutralPal.tone(56)
            val outlineVariant = if (dark) neutralPal.tone(33) else neutralPal.tone(83)

            return DynamicPalette(
                seed = seedArgb,
                isDark = dark,
                style = style,
                primary = primary,
                onPrimary = onPrimary,
                primaryContainer = primaryContainer,
                onPrimaryContainer = onPrimaryContainer,
                secondary = secondary,
                onSecondary = onSecondary,
                secondaryContainer = secondaryContainer,
                onSecondaryContainer = onSecondaryContainer,
                tertiary = tertiary,
                onTertiary = onTertiary,
                surface = surface,
                surfaceContainer = surfaceContainer,
                surfaceContainerHigh = surfaceContainerHigh,
                onSurface = onSurface,
                onSurfaceVariant = onSurfaceVariant,
                outline = outline,
                outlineVariant = outlineVariant,
                primaryPalette = primaryPal,
                secondaryPalette = secondaryPal,
                tertiaryPalette = tertiaryPal,
                neutralPalette = neutralPal,
            )
        }
    }
}

private data class StyleSpec(
    val pChroma: Float,
    val sHue: Float,
    val sChroma: Float,
    val tHue: Float,
    val tChroma: Float,
    val nChroma: Float,
)
