package crow.color

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * A clustered swatch extracted from an image by [ImagePaletteExtractor].
 *
 * Includes pre-solved WCAG AA [onTextArgb] and [onSubtitleArgb] colors so UI overlays rendered on
 * top of this swatch are immediately legible without extra contrast calculation.
 *
 * @property argb Packed `0xFFRRGGBB` centroid color.
 * @property oklch Perceptual [OklchColor] coordinates of [argb].
 * @property population Number of sampled pixels assigned to this cluster.
 * @property onTextArgb High-contrast primary title color guaranteed WCAG AA against [argb].
 * @property onSubtitleArgb Secondary text color guaranteed WCAG AA against [argb].
 */
public data class ColorSwatch(
    public val argb: Int,
    public val oklch: OklchColor,
    public val population: Int,
    public val onTextArgb: Int,
    public val onSubtitleArgb: Int,
)

/**
 * Perceptual color swatches extracted from an image's pixel buffer by [ImagePaletteExtractor].
 *
 * Beats AndroidX `Palette` by clustering in perceptually uniform OKLab/OKLCH space (instead of sRGB
 * median-cut), guaranteeing WCAG AA contrast on every swatch's text tokens, and producing a
 * complete design-system-agnostic [DynamicPalette] via [toDynamicPalette].
 */
public data class ExtractedPalette(
    public val swatches: List<ColorSwatch>,
    public val dominant: ColorSwatch?,
    public val vibrant: ColorSwatch?,
    public val lightVibrant: ColorSwatch?,
    public val darkVibrant: ColorSwatch?,
    public val muted: ColorSwatch?,
    public val lightMuted: ColorSwatch?,
    public val darkMuted: ColorSwatch?,
    public val seedColor: Int,
) {
    /** Builds a contrast-verified [DynamicPalette] directly from this artwork's [seedColor]. */
    public fun toDynamicPalette(
        dark: Boolean = false,
        style: PaletteStyle = PaletteStyle.Tonal,
    ): DynamicPalette = DynamicPalette.fromSeed(seedColor, dark = dark, style = style)
}

/**
 * Pure-JVM perceptual image palette and region-average extractor built on OKLab/OKLCH k-means.
 *
 * Designed to run off the main thread at image-decode time on any pixel buffer (`IntArray` of
 * `0xAARRGGBB` pixels from Android `Bitmap.getPixels` or JVM pixel buffers) with deterministic
 * strided sampling capped to ~4,096 pixels so even 4K artwork completes in under a millisecond.
 */
public object ImagePaletteExtractor {
    private const val DEFAULT_SEED_FALLBACK: Int = 0xFF4F6AF6.toInt()

    /**
     * Extracts up to [maxColors] perceptual color clusters from an `0xAARRGGBB` [pixels] buffer of
     * dimensions [width] × [height].
     *
     * Pixels with `alpha < 128` are ignored. Returns an empty [ExtractedPalette] (with fallback
     * [ExtractedPalette.seedColor]) if no opaque pixels are present.
     */
    public fun extract(
        pixels: IntArray,
        width: Int,
        height: Int,
        maxColors: Int = 12,
        maxSamples: Int = 4096,
    ): ExtractedPalette {
        val k = maxColors.coerceIn(1, 32)
        if (width <= 0 || height <= 0 || pixels.isEmpty()) {
            return emptyPalette()
        }
        val totalPixels = min(pixels.size, width * height)
        val stride = max(1, sqrt(totalPixels.toDouble() / maxSamples.coerceAtLeast(64)).toInt())

        // 1. Deterministic strided sampling into parallel OKLab arrays (zero boxed allocations per
        // pixel).
        val cap = ((width + stride - 1) / stride) * ((height + stride - 1) / stride)
        val sampleL = FloatArray(cap)
        val sampleA = FloatArray(cap)
        val sampleB = FloatArray(cap)
        var count = 0

        // Coarse perceptual OKLCH histogram (6 L × 4 C × 12 H = 288 bins) for deterministic
        // centroid seeding.
        val binCount = 6 * 4 * 12
        val binPop = IntArray(binCount)
        val binSumL = FloatArray(binCount)
        val binSumA = FloatArray(binCount)
        val binSumB = FloatArray(binCount)

        var y = 0
        while (y < height) {
            val rowOffset = y * width
            var x = 0
            while (x < width) {
                val idx = rowOffset + x
                if (idx < totalPixels) {
                    val argb = pixels[idx]
                    val alpha = (argb ushr 24) and 0xFF
                    if (alpha >= 128) {
                        val lab = argb.toOklab()
                        sampleL[count] = lab.l
                        sampleA[count] = lab.a
                        sampleB[count] = lab.b
                        count++

                        val lch = lab.toOklch()
                        val lBin = (lch.l * 5.999f).toInt().coerceIn(0, 5)
                        val cBin = ((lch.c / 0.24f) * 3.999f).toInt().coerceIn(0, 3)
                        val hBin = ((lch.h / 360f) * 11.999f).toInt().coerceIn(0, 11)
                        val bIdx = (lBin * 4 + cBin) * 12 + hBin
                        binPop[bIdx]++
                        binSumL[bIdx] += lab.l
                        binSumA[bIdx] += lab.a
                        binSumB[bIdx] += lab.b
                    }
                }
                x += stride
            }
            y += stride
        }

        if (count == 0) return emptyPalette()

        // 2. Seed up to k centroids from the most populated perceptual bins (preferring distinct
        // hues/tones).
        val populatedBins = ArrayList<Int>(32)
        for (i in 0 until binCount) {
            if (binPop[i] > 0) populatedBins += i
        }
        populatedBins.sortByDescending { binPop[it] }

        val clusterCount = min(k, populatedBins.size)
        val centL = FloatArray(clusterCount)
        val centA = FloatArray(clusterCount)
        val centB = FloatArray(clusterCount)
        for (c in 0 until clusterCount) {
            val b = populatedBins[c]
            val inv = 1f / binPop[b]
            centL[c] = binSumL[b] * inv
            centA[c] = binSumA[b] * inv
            centB[c] = binSumB[b] * inv
        }

        // 3. Refine centroids with 8 iterations of perceptual OKLab k-means.
        val sumL = FloatArray(clusterCount)
        val sumA = FloatArray(clusterCount)
        val sumB = FloatArray(clusterCount)
        val pop = IntArray(clusterCount)

        for (iter in 0 until 8) {
            sumL.fill(0f)
            sumA.fill(0f)
            sumB.fill(0f)
            pop.fill(0)

            for (i in 0 until count) {
                val sl = sampleL[i]
                val sa = sampleA[i]
                val sb = sampleB[i]
                var best = 0
                var bestDist = Float.MAX_VALUE
                for (c in 0 until clusterCount) {
                    val dl = sl - centL[c]
                    val da = sa - centA[c]
                    val db = sb - centB[c]
                    val d = dl * dl + da * da + db * db
                    if (d < bestDist) {
                        bestDist = d
                        best = c
                    }
                }
                sumL[best] += sl
                sumA[best] += sa
                sumB[best] += sb
                pop[best]++
            }

            for (c in 0 until clusterCount) {
                val p = pop[c]
                if (p > 0) {
                    val inv = 1f / p
                    centL[c] = sumL[c] * inv
                    centA[c] = sumA[c] * inv
                    centB[c] = sumB[c] * inv
                }
            }
        }

        // 4. Build contrast-solved swatches sorted by population descending.
        val swatches = ArrayList<ColorSwatch>(clusterCount)
        for (c in 0 until clusterCount) {
            val p = pop[c]
            if (p <= 0) continue
            val lab = OklabColor(centL[c], centA[c], centB[c], 1f)
            val argb = lab.toArgb()
            val oklch = argb.toOklch()
            val bestText =
                ColorContrast.ensureContrast(
                    foregroundArgb = ColorContrast.bestOnColor(argb),
                    backgroundArgb = argb,
                    minRatio = ColorContrast.WCAG_AA,
                )
            val bestSubtitle =
                ColorContrast.ensureContrast(
                    foregroundArgb = blendOklab(bestText, argb, 0.22f),
                    backgroundArgb = argb,
                    minRatio = ColorContrast.WCAG_AA,
                )
            swatches +=
                ColorSwatch(
                    argb = argb,
                    oklch = oklch,
                    population = p,
                    onTextArgb = bestText,
                    onSubtitleArgb = bestSubtitle,
                )
        }
        swatches.sortByDescending { it.population }
        val maxPop = swatches.firstOrNull()?.population ?: 1

        // 5. Score perceptual targets in OKLCH space.
        val dominant = swatches.firstOrNull()
        val vibrant =
            pickTarget(
                swatches,
                maxPop,
                targetL = 0.60f,
                minL = 0.35f,
                maxL = 0.80f,
                targetC = 0.20f,
                minC = 0.08f,
                maxC = 0.40f,
            )
        val lightVibrant =
            pickTarget(
                swatches,
                maxPop,
                targetL = 0.80f,
                minL = 0.65f,
                maxL = 0.95f,
                targetC = 0.16f,
                minC = 0.06f,
                maxC = 0.40f,
            )
        val darkVibrant =
            pickTarget(
                swatches,
                maxPop,
                targetL = 0.38f,
                minL = 0.15f,
                maxL = 0.52f,
                targetC = 0.16f,
                minC = 0.06f,
                maxC = 0.40f,
            )
        val muted =
            pickTarget(
                swatches,
                maxPop,
                targetL = 0.58f,
                minL = 0.35f,
                maxL = 0.78f,
                targetC = 0.05f,
                minC = 0.0f,
                maxC = 0.10f,
            )
        val lightMuted =
            pickTarget(
                swatches,
                maxPop,
                targetL = 0.82f,
                minL = 0.66f,
                maxL = 0.96f,
                targetC = 0.04f,
                minC = 0.0f,
                maxC = 0.09f,
            )
        val darkMuted =
            pickTarget(
                swatches,
                maxPop,
                targetL = 0.34f,
                minL = 0.10f,
                maxL = 0.50f,
                targetC = 0.04f,
                minC = 0.0f,
                maxC = 0.09f,
            )

        // Theme seed prefers a well-represented chromatic swatch over gray backgrounds.
        val seedSwatch =
            swatches
                .filter { it.population >= max(1, (count * 0.015f).toInt()) }
                .maxByOrNull { s ->
                    val chromaScore = (s.oklch.c / 0.22f).coerceIn(0f, 1.3f) * 0.65f
                    val lPenalty = 1f - abs(s.oklch.l - 0.58f).coerceIn(0f, 0.6f)
                    val popScore = (s.population.toFloat() / maxPop.toFloat()) * 0.35f
                    chromaScore * lPenalty + popScore
                } ?: dominant

        return ExtractedPalette(
            swatches = swatches,
            dominant = dominant,
            vibrant = vibrant,
            lightVibrant = lightVibrant,
            darkVibrant = darkVibrant,
            muted = muted,
            lightMuted = lightMuted,
            darkMuted = darkMuted,
            seedColor = seedSwatch?.argb ?: DEFAULT_SEED_FALLBACK,
        )
    }

    /**
     * Computes the perceptually uniform OKLab average color over the pixel rectangle `[left, right)
     * × [top, bottom)`.
     *
     * Ideal for adaptive text/glass tinting behind a specific UI region (such as a toolbar, badge,
     * or caption sitting over hero photography).
     */
    public fun averageRegion(
        pixels: IntArray,
        width: Int,
        height: Int,
        left: Int = 0,
        top: Int = 0,
        right: Int = width,
        bottom: Int = height,
        fallbackArgb: Int = 0xFF000000.toInt(),
    ): Int {
        if (width <= 0 || height <= 0 || pixels.isEmpty()) return fallbackArgb
        val x0 = left.coerceIn(0, width)
        val y0 = top.coerceIn(0, height)
        val x1 = right.coerceIn(x0, width)
        val y1 = bottom.coerceIn(y0, height)
        if (x0 >= x1 || y0 >= y1) return fallbackArgb

        val area = (x1 - x0) * (y1 - y0)
        val stride = max(1, sqrt(area.toDouble() / 1024.0).toInt())
        var sumL = 0.0
        var sumA = 0.0
        var sumB = 0.0
        var count = 0
        var y = y0
        while (y < y1) {
            val row = y * width
            var x = x0
            while (x < x1) {
                val idx = row + x
                if (idx < pixels.size) {
                    val argb = pixels[idx]
                    if (((argb ushr 24) and 0xFF) >= 128) {
                        val lab = argb.toOklab()
                        sumL += lab.l
                        sumA += lab.a
                        sumB += lab.b
                        count++
                    }
                }
                x += stride
            }
            y += stride
        }
        if (count == 0) return fallbackArgb
        val inv = 1.0 / count
        return OklabColor(
                (sumL * inv).toFloat(),
                (sumA * inv).toFloat(),
                (sumB * inv).toFloat(),
                1f,
            )
            .toArgb()
    }

    private fun pickTarget(
        swatches: List<ColorSwatch>,
        maxPop: Int,
        targetL: Float,
        minL: Float,
        maxL: Float,
        targetC: Float,
        minC: Float,
        maxC: Float,
    ): ColorSwatch? {
        var best: ColorSwatch? = null
        var bestScore = -1f
        for (s in swatches) {
            val l = s.oklch.l
            val c = s.oklch.c
            if (l < minL || l > maxL || c < minC || c > maxC) continue
            val lScore = 1f - abs(l - targetL)
            val cScore = 1f - (abs(c - targetC) / 0.25f).coerceIn(0f, 1f)
            val pScore = s.population.toFloat() / maxPop.toFloat()
            val score = cScore * 0.45f + lScore * 0.35f + pScore * 0.20f
            if (score > bestScore) {
                bestScore = score
                best = s
            }
        }
        return best
    }

    private fun emptyPalette(): ExtractedPalette =
        ExtractedPalette(
            swatches = emptyList(),
            dominant = null,
            vibrant = null,
            lightVibrant = null,
            darkVibrant = null,
            muted = null,
            lightMuted = null,
            darkMuted = null,
            seedColor = DEFAULT_SEED_FALLBACK,
        )
}
