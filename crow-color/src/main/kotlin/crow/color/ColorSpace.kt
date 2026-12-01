package crow.color

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A color in Bjorn Ottosson's perceptually uniform **OKLab** color space with straight [alpha] in
 * `0f..1f`.
 *
 * Equal Euclidean distances in OKLab correspond closely to equal perceived color differences, and
 * premultiplied interpolation in OKLab avoids sRGB's muddy gray midpoints between complementary
 * hues.
 *
 * @property l Perceived lightness in `0f..1f` (`0f` = black, `1f` = white).
 * @property a Green–red chromatic axis (typically `-0.4f..0.4f`).
 * @property b Blue–yellow chromatic axis (typically `-0.4f..0.4f`).
 * @property alpha Opacity in `0f..1f`.
 */
public data class OklabColor(
    public val l: Float,
    public val a: Float,
    public val b: Float,
    public val alpha: Float = 1f,
) {
    /**
     * Converts this OKLab color to cylindrical [OklchColor] (lightness, chroma, hue in degrees).
     */
    public fun toOklch(): OklchColor {
        val c = sqrt(a * a + b * b)
        val h =
            if (c < 1e-6f) 0f
            else normalizeHue((atan2(b.toDouble(), a.toDouble()) * 180.0 / PI).toFloat())
        return OklchColor(l = l, c = c, h = h, alpha = alpha)
    }

    /** Returns `true` when this color lies inside the standard sRGB display gamut. */
    public fun inSrgbGamut(): Boolean {
        val (r, g, bLin) = oklabToLinearRgb(l.toDouble(), a.toDouble(), b.toDouble())
        return r >= -1e-4 &&
            r <= 1.0001 &&
            g >= -1e-4 &&
            g <= 1.0001 &&
            bLin >= -1e-4 &&
            bLin <= 1.0001
    }

    /**
     * Converts this OKLab color to packed 32-bit `0xAARRGGBB` sRGB.
     *
     * Colors outside the sRGB gamut are gamut-mapped toward the achromatic axis at the same
     * lightness and hue (preserving perceived lightness and hue rather than clipping RGB channels
     * independently, which would twist hue).
     */
    public fun toArgb(): Int {
        val lClamped = l.coerceIn(0f, 1f).toDouble()
        val aVal = a.toDouble()
        val bVal = b.toDouble()
        var (r, g, bl) = oklabToLinearRgb(lClamped, aVal, bVal)
        val eps = 1e-4
        if (r < -eps || r > 1.0 + eps || g < -eps || g > 1.0 + eps || bl < -eps || bl > 1.0 + eps) {
            // Binary-search the largest in-gamut chroma scale t in [0, 1] at fixed L and hue.
            var lo = 0.0
            var hi = 1.0
            for (i in 0 until 14) {
                val mid = (lo + hi) * 0.5
                val (mr, mg, mb) = oklabToLinearRgb(lClamped, aVal * mid, bVal * mid)
                if (
                    mr >= -eps &&
                        mr <= 1.0 + eps &&
                        mg >= -eps &&
                        mg <= 1.0 + eps &&
                        mb >= -eps &&
                        mb <= 1.0 + eps
                ) {
                    lo = mid
                } else {
                    hi = mid
                }
            }
            val mapped = oklabToLinearRgb(lClamped, aVal * lo, bVal * lo)
            r = mapped.first
            g = mapped.second
            bl = mapped.third
        }
        val aByte = (alpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        val rByte = (linearToSrgb(r.coerceIn(0.0, 1.0)) * 255.0).roundToInt().coerceIn(0, 255)
        val gByte = (linearToSrgb(g.coerceIn(0.0, 1.0)) * 255.0).roundToInt().coerceIn(0, 255)
        val bByte = (linearToSrgb(bl.coerceIn(0.0, 1.0)) * 255.0).roundToInt().coerceIn(0, 255)
        return (aByte shl 24) or (rByte shl 16) or (gByte shl 8) or bByte
    }
}

/**
 * Cylindrical representation of OKLab (**OKLCH**: perceived Lightness, Chroma, Hue in degrees).
 *
 * Ideal for algorithmic color design: adjusting [l] changes perceived brightness without drifting
 * hue; adjusting [c] controls saturation; rotating [h] traverses perceptual color harmonies.
 *
 * @property l Perceived lightness in `0f..1f`.
 * @property c Chroma (`>= 0f`; `0f` = neutral gray, ~`0.32f` = peak sRGB primaries).
 * @property h Hue angle in degrees `[0f, 360f)`.
 * @property alpha Opacity in `0f..1f`.
 */
public data class OklchColor(
    public val l: Float,
    public val c: Float,
    public val h: Float,
    public val alpha: Float = 1f,
) {
    /** Converts this OKLCH color to Cartesian [OklabColor]. */
    public fun toOklab(): OklabColor {
        val rad = h.toDouble() * PI / 180.0
        val chroma = c.coerceAtLeast(0f).toDouble()
        return OklabColor(
            l = l,
            a = (chroma * cos(rad)).toFloat(),
            b = (chroma * sin(rad)).toFloat(),
            alpha = alpha,
        )
    }

    /** Returns `true` when this color lies inside the standard sRGB display gamut. */
    public fun inSrgbGamut(): Boolean = toOklab().inSrgbGamut()

    /** Converts to packed `0xAARRGGBB` sRGB with hue-preserving chroma gamut mapping. */
    public fun toArgb(): Int = toOklab().toArgb()

    /** Returns a copy with [l] clamped to `0f..1f`. */
    public fun withLightness(lightness: Float): OklchColor = copy(l = lightness.coerceIn(0f, 1f))

    /** Returns a copy with [c] clamped `>= 0f`. */
    public fun withChroma(chroma: Float): OklchColor = copy(c = chroma.coerceAtLeast(0f))

    /** Returns a copy with [h] rotated by [degrees] (wrapped into `[0f, 360f)`). */
    public fun rotateHue(degrees: Float): OklchColor = copy(h = normalizeHue(h + degrees))

    /** Returns a copy with [alpha] clamped to `0f..1f`. */
    public fun withAlpha(alpha: Float): OklchColor = copy(alpha = alpha.coerceIn(0f, 1f))

    /**
     * Returns the highest chroma at this [l] and [h] that stays inside the sRGB gamut.
     *
     * Useful when building vivid tonal palettes or verifying maximum saturation at any lightness.
     */
    public fun maxInGamutChroma(): Float {
        val lClamped = l.coerceIn(0f, 1f).toDouble()
        if (lClamped <= 0.0 || lClamped >= 1.0) return 0f
        val rad = h.toDouble() * PI / 180.0
        val cosH = cos(rad)
        val sinH = sin(rad)
        var lo = 0.0
        var hi = 0.40
        for (i in 0 until 16) {
            val mid = (lo + hi) * 0.5
            val (r, g, b) = oklabToLinearRgb(lClamped, mid * cosH, mid * sinH)
            if (r >= 0.0 && r <= 1.0 && g >= 0.0 && g <= 1.0 && b >= 0.0 && b <= 1.0) {
                lo = mid
            } else {
                hi = mid
            }
        }
        return lo.toFloat()
    }
}

/** Converts a packed `0xAARRGGBB` sRGB color into perceptually uniform [OklabColor]. */
public fun Int.toOklab(): OklabColor {
    val alpha = ((this ushr 24) and 0xFF) / 255f
    val r = srgbToLinear(((this ushr 16) and 0xFF) / 255.0)
    val g = srgbToLinear(((this ushr 8) and 0xFF) / 255.0)
    val b = srgbToLinear((this and 0xFF) / 255.0)

    val l = 0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b
    val m = 0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b
    val s = 0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b

    val lCbrt = cbrt(l)
    val mCbrt = cbrt(m)
    val sCbrt = cbrt(s)

    return OklabColor(
        l = (0.2104542553 * lCbrt + 0.7936177850 * mCbrt - 0.0040720468 * sCbrt).toFloat(),
        a = (1.9779984951 * lCbrt - 2.4285922050 * mCbrt + 0.4505937099 * sCbrt).toFloat(),
        b = (0.0259040371 * lCbrt + 0.7827717662 * mCbrt - 0.8086757660 * sCbrt).toFloat(),
        alpha = alpha,
    )
}

/** Converts a packed `0xAARRGGBB` sRGB color into cylindrical [OklchColor]. */
public fun Int.toOklch(): OklchColor = toOklab().toOklch()

/**
 * Returns this packed `0xAARRGGBB` color with its alpha channel replaced by [alpha] (clamped to
 * `0f..1f`), preserving the RGB channels.
 */
public fun Int.withAlpha(alpha: Float): Int {
    val a = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
    return (a shl 24) or (this and 0x00FFFFFF)
}

/**
 * Perceptually blends [startArgb] and [endArgb] at [fraction] (`0f..1f`) in premultiplied OKLab.
 *
 * Premultiplying by alpha ensures fading to/from `0x00000000` (transparent black) never introduces
 * dark fringes, and OKLab keeps perceived brightness and saturation smooth across the midpoint.
 */
public fun blendOklab(startArgb: Int, endArgb: Int, fraction: Float): Int {
    val t = fraction.coerceIn(0f, 1f)
    if (t <= 0f) return startArgb
    if (t >= 1f) return endArgb
    val c1 = startArgb.toOklab()
    val c2 = endArgb.toOklab()
    val a1 = c1.alpha
    val a2 = c2.alpha
    val aOut = a1 + (a2 - a1) * t
    if (aOut < 1e-5f) return 0
    val invA = 1f / aOut
    val lOut = (c1.l * a1 + (c2.l * a2 - c1.l * a1) * t) * invA
    val aAxis = (c1.a * a1 + (c2.a * a2 - c1.a * a1) * t) * invA
    val bAxis = (c1.b * a1 + (c2.b * a2 - c1.b * a1) * t) * invA
    return OklabColor(lOut, aAxis, bAxis, aOut).toArgb()
}

/**
 * Blends [startArgb] and [endArgb] in cylindrical OKLCH (preserving vivid chroma through rainbow
 * transitions). When [shorterArc] is `true`, takes the shortest angular path around the hue wheel.
 */
public fun blendOklch(
    startArgb: Int,
    endArgb: Int,
    fraction: Float,
    shorterArc: Boolean = true,
): Int {
    val t = fraction.coerceIn(0f, 1f)
    if (t <= 0f) return startArgb
    if (t >= 1f) return endArgb
    val c1 = startArgb.toOklch()
    val c2 = endArgb.toOklch()
    val aOut = c1.alpha + (c2.alpha - c1.alpha) * t
    val lOut = c1.l + (c2.l - c1.l) * t
    val chromaOut = c1.c + (c2.c - c1.c) * t
    // When either endpoint is nearly achromatic, carry the chromatic endpoint's hue cleanly.
    val hOut =
        when {
            c1.c < 1e-4f -> c2.h
            c2.c < 1e-4f -> c1.h
            else -> {
                var delta = c2.h - c1.h
                if (shorterArc) {
                    if (delta > 180f) delta -= 360f
                    if (delta < -180f) delta += 360f
                } else {
                    if (delta in 0f..180f) delta -= 360f else if (delta in -180f..0f) delta += 360f
                }
                normalizeHue(c1.h + delta * t)
            }
        }
    return OklchColor(lOut, chromaOut, hOut, aOut).toArgb()
}

/**
 * A multi-stop perceptual color ramp that samples smoothly across [stops] in OKLab space.
 *
 * Useful for charts, heatmaps, audio meters, and smooth multi-page backdrop gradients.
 */
public class ColorRamp(stops: List<Int>) {
    private val colors: IntArray = IntArray(stops.size) { stops[it] }

    init {
        require(stops.isNotEmpty()) { "ColorRamp requires at least one color stop" }
    }

    /** Samples the ramp at [position] in `0f..1f`. */
    public fun sample(position: Float): Int {
        if (colors.size == 1) return colors[0]
        val clamped = position.coerceIn(0f, 1f)
        val scaled = clamped * (colors.size - 1)
        val idx = scaled.toInt().coerceIn(0, colors.size - 2)
        val local = scaled - idx
        return blendOklab(colors[idx], colors[idx + 1], local)
    }
}

/** Wraps an arbitrary hue angle in degrees into `[0f, 360f)`. */
public fun normalizeHue(degrees: Float): Float {
    val mod = degrees % 360f
    return if (mod < 0f) mod + 360f else if (abs(mod) < 1e-6f) 0f else mod
}

internal fun srgbToLinear(c: Double): Double =
    if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

internal fun linearToSrgb(c: Double): Double =
    if (c <= 0.0031308) 12.92 * c else 1.055 * c.pow(1.0 / 2.4) - 0.055

private fun oklabToLinearRgb(l: Double, a: Double, b: Double): Triple<Double, Double, Double> {
    val lCbrt = l + 0.3963377774 * a + 0.2158037573 * b
    val mCbrt = l - 0.1055613458 * a - 0.0638541728 * b
    val sCbrt = l - 0.0894841775 * a - 1.2914855480 * b

    val l3 = lCbrt * lCbrt * lCbrt
    val m3 = mCbrt * mCbrt * mCbrt
    val s3 = sCbrt * sCbrt * sCbrt

    val r = +4.0767416621 * l3 - 3.3077115913 * m3 + 0.2309699292 * s3
    val g = -1.2684380046 * l3 + 2.6097574011 * m3 - 0.3413193965 * s3
    val bl = -0.0041960863 * l3 - 0.7034186147 * m3 + 1.7076147010 * s3
    return Triple(r, g, bl)
}
