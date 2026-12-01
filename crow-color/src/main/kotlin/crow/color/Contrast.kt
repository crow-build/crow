package crow.color

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** WCAG 2.1 and APCA (WCAG 3) perceptual contrast math and automatic OKLCH contrast solving. */
public object ColorContrast {
    /** WCAG 2.1 minimum contrast ratio for normal body text (AA). */
    public const val WCAG_AA: Float = 4.5f

    /**
     * WCAG 2.1 minimum contrast ratio for large text (`>= 18pt` or `14pt` bold) and UI components.
     */
    public const val WCAG_AA_LARGE: Float = 3.0f

    /** WCAG 2.1 enhanced contrast ratio for normal text (AAA). */
    public const val WCAG_AAA: Float = 7.0f

    /**
     * Composites a potentially translucent [foregroundArgb] over an opaque [backgroundArgb] using
     * standard Porter-Duff `SRC_OVER` in sRGB so contrast calculations reflect what renders on
     * screen.
     */
    public fun compositeOver(foregroundArgb: Int, backgroundArgb: Int): Int {
        val fa = ((foregroundArgb ushr 24) and 0xFF) / 255f
        if (fa >= 0.999f) return foregroundArgb or (0xFF shl 24)
        if (fa <= 0.001f) return backgroundArgb or (0xFF shl 24)
        val inv = 1f - fa
        val fr = (foregroundArgb ushr 16) and 0xFF
        val fg = (foregroundArgb ushr 8) and 0xFF
        val fb = foregroundArgb and 0xFF
        val br = (backgroundArgb ushr 16) and 0xFF
        val bg = (backgroundArgb ushr 8) and 0xFF
        val bb = backgroundArgb and 0xFF
        val r = (fr * fa + br * inv).toInt().coerceIn(0, 255)
        val g = (fg * fa + bg * inv).toInt().coerceIn(0, 255)
        val b = (fb * fa + bb * inv).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /**
     * Returns the WCAG 2.1 relative luminance `Y` of [argb] in `0.0..1.0` (`0.0` = pure black,
     * `1.0` = pure white). Alpha is ignored; call [compositeOver] first for translucent colors.
     */
    public fun relativeLuminance(argb: Int): Double {
        val r = srgbToLinear(((argb ushr 16) and 0xFF) / 255.0)
        val g = srgbToLinear(((argb ushr 8) and 0xFF) / 255.0)
        val b = srgbToLinear((argb and 0xFF) / 255.0)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    /**
     * Returns the WCAG 2.1 contrast ratio between [foregroundArgb] and [backgroundArgb] in
     * `1f..21f`. Translucent foregrounds are automatically composited over [backgroundArgb].
     */
    public fun wcagRatio(foregroundArgb: Int, backgroundArgb: Int): Float {
        val fg = compositeOver(foregroundArgb, backgroundArgb)
        val l1 = relativeLuminance(fg)
        val l2 = relativeLuminance(backgroundArgb)
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return ((lighter + 0.05) / (darker + 0.05)).toFloat()
    }

    /**
     * Returns `true` when [foregroundArgb] on [backgroundArgb] satisfies [minRatio] (default WCAG
     * AA `4.5f`).
     */
    public fun meetsWcag(
        foregroundArgb: Int,
        backgroundArgb: Int,
        minRatio: Float = WCAG_AA,
    ): Boolean = wcagRatio(foregroundArgb, backgroundArgb) >= minRatio

    /**
     * Computes the **APCA** (Accessible Perceptual Contrast Algorithm, WCAG 3 candidate) lightness
     * contrast `Lc` in approximately `-108f..+106f`.
     *
     * Positive values indicate dark text on a light background; negative values indicate light text
     * on a dark background. Unlike WCAG 2.1 (which overestimates contrast on dark backgrounds),
     * APCA accounts for human polarity sensitivity: `abs(Lc) >= 60` is comfortable for body text
     * and `abs(Lc) >= 45` for large headings.
     */
    public fun apcaContrast(textArgb: Int, backgroundArgb: Int): Float {
        val fg = compositeOver(textArgb, backgroundArgb)
        var yTxt = apcaLuminance(fg)
        var yBg = apcaLuminance(backgroundArgb)

        // Soft-clamp near black.
        val blkThrs = 0.022
        val blkClmp = 1.414
        if (yTxt < blkThrs) yTxt += (blkThrs - yTxt).pow(blkClmp)
        if (yBg < blkThrs) yBg += (blkThrs - yBg).pow(blkClmp)

        if (abs(yBg - yTxt) < 0.0005) return 0f

        val sapc: Double
        val outputContrast: Double
        if (yBg > yTxt) {
            // Normal polarity: dark text on light background.
            sapc = (yBg.pow(0.56) - yTxt.pow(0.57)) * 1.14
            outputContrast = if (sapc < 0.1) 0.0 else (sapc - 0.027) * 100.0
        } else {
            // Reverse polarity: light text on dark background.
            sapc = (yBg.pow(0.65) - yTxt.pow(0.62)) * 1.14
            outputContrast = if (sapc > -0.1) 0.0 else (sapc + 0.027) * 100.0
        }
        return outputContrast.toFloat()
    }

    /**
     * Picks whichever of [lightCandidate] or [darkCandidate] achieves higher perceptual contrast
     * against [backgroundArgb].
     */
    public fun bestOnColor(
        backgroundArgb: Int,
        lightCandidate: Int = 0xFFFFFFFF.toInt(),
        darkCandidate: Int = 0xFF111318.toInt(),
    ): Int {
        val lightScore = abs(apcaContrast(lightCandidate, backgroundArgb))
        val darkScore = abs(apcaContrast(darkCandidate, backgroundArgb))
        return if (lightScore >= darkScore) lightCandidate else darkCandidate
    }

    /**
     * Adjusts [foregroundArgb]'s OKLCH lightness (preserving exact hue and maximum in-gamut chroma)
     * until its WCAG 2.1 contrast ratio against [backgroundArgb] reaches at least [minRatio].
     *
     * If [foregroundArgb] already meets [minRatio], returns it unchanged. If neither direction can
     * reach [minRatio] with the input chroma (for instance, on a mid-gray background at AAA 7:1),
     * falls back cleanly to whichever polarity achieves the highest possible contrast (up to pure
     * white or pure black).
     */
    public fun ensureContrast(
        foregroundArgb: Int,
        backgroundArgb: Int,
        minRatio: Float = WCAG_AA,
    ): Int {
        if (wcagRatio(foregroundArgb, backgroundArgb) >= minRatio) return foregroundArgb

        val fgLch = foregroundArgb.toOklch()
        val bgL = backgroundArgb.toOklch().l
        val alpha = fgLch.alpha

        fun searchToward(targetL: Float): Pair<Int, Float> {
            var lo = 0f
            var hi = 1f
            var bestColor = OklchColor(targetL, 0f, fgLch.h, alpha).toArgb()
            var bestRatio = wcagRatio(bestColor, backgroundArgb)
            for (i in 0 until 16) {
                val mid = (lo + hi) * 0.5f
                val l = fgLch.l + (targetL - fgLch.l) * mid
                val candidate = OklchColor(l, fgLch.c, fgLch.h, alpha).toArgb()
                val ratio = wcagRatio(candidate, backgroundArgb)
                if (ratio >= minRatio) {
                    bestColor = candidate
                    bestRatio = ratio
                    hi = mid // Found passing color; try staying closer to original lightness.
                } else {
                    lo = mid
                    if (ratio > bestRatio) {
                        bestColor = candidate
                        bestRatio = ratio
                    }
                }
            }
            return bestColor to bestRatio
        }

        // Prefer moving away from the background's lightness first, then check the opposite side.
        val primaryTarget = if (bgL < 0.55f) 1f else 0f
        val secondaryTarget = if (primaryTarget == 1f) 0f else 1f
        val first = searchToward(primaryTarget)
        if (first.second >= minRatio) return first.first
        val second = searchToward(secondaryTarget)
        if (second.second >= minRatio) return second.first
        return if (first.second >= second.second) first.first else second.first
    }

    private fun apcaLuminance(argb: Int): Double {
        val r = (((argb ushr 16) and 0xFF) / 255.0).pow(2.4)
        val g = (((argb ushr 8) and 0xFF) / 255.0).pow(2.4)
        val b = ((argb and 0xFF) / 255.0).pow(2.4)
        return 0.2126729 * r + 0.7151522 * g + 0.0721750 * b
    }
}
