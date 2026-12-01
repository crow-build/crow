package crow.image

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.HardwareRenderer
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.media.ImageReader
import android.os.Build
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Android [Transformation] base class operating on software-readable [Bitmap]s (IMAGE-V2.md §3.2).
 *
 * Automatically copies `Bitmap.Config.HARDWARE` inputs into `ARGB_8888` when necessary so
 * subclasses can safely draw or read pixels on any API level.
 */
public abstract class BitmapTransformation : Transformation {
    /** Transforms a software-accessible [Bitmap] and returns the resulting [Bitmap]. */
    public abstract suspend fun transformBitmap(
        input: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
    ): Bitmap

    final override suspend fun transform(input: Any, targetWidth: Int, targetHeight: Int): Any {
        val bmp =
            input as? Bitmap
                ?: throw IllegalArgumentException(
                    "Expected Bitmap input for $cacheKey, got ${input::class.simpleName}"
                )
        val readable = ensureSoftware(bmp)
        return transformBitmap(readable, targetWidth, targetHeight)
    }

    internal companion object {
        fun ensureSoftware(bitmap: Bitmap): Bitmap {
            if (Build.VERSION.SDK_INT >= 26 && bitmap.config == Bitmap.Config.HARDWARE) {
                return bitmap.copy(Bitmap.Config.ARGB_8888, false)
            }
            return bitmap
        }
    }
}

/**
 * Crops the image to a centered circle with anti-aliased edges and transparent corners (IMAGE-V2.md
 * §3.2).
 */
public class CircleCropTransformation : BitmapTransformation() {
    override val cacheKey: String = "crow.image.CircleCropTransformation"

    override suspend fun transformBitmap(
        input: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
    ): Bitmap {
        val diameter = min(input.width, input.height).coerceAtLeast(1)
        val radius = diameter / 2f
        val output = Bitmap.createBitmap(diameter, diameter, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val shader = BitmapShader(input, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val dx = (diameter - input.width) / 2f
        val dy = (diameter - input.height) / 2f
        if (dx != 0f || dy != 0f) {
            val matrix = Matrix().apply { setTranslate(dx, dy) }
            shader.setLocalMatrix(matrix)
        }
        val paint =
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                this.shader = shader
            }
        canvas.drawCircle(radius, radius, radius, paint)
        return output
    }

    override fun equals(other: Any?): Boolean = other is CircleCropTransformation

    override fun hashCode(): Int = cacheKey.hashCode()
}

/**
 * Clips the image to a rounded rectangle with configurable per-corner radii in pixels (IMAGE-V2.md
 * §3.2).
 */
public class RoundedCornersTransformation(
    public val topLeftPx: Float = 0f,
    public val topRightPx: Float = 0f,
    public val bottomRightPx: Float = 0f,
    public val bottomLeftPx: Float = 0f,
) : BitmapTransformation() {
    /** Creates a [RoundedCornersTransformation] with uniform [radiusPx] on all four corners. */
    public constructor(radiusPx: Float) : this(radiusPx, radiusPx, radiusPx, radiusPx)

    init {
        require(topLeftPx >= 0f && topRightPx >= 0f && bottomRightPx >= 0f && bottomLeftPx >= 0f) {
            "Corner radii must be non-negative: ($topLeftPx, $topRightPx, $bottomRightPx, $bottomLeftPx)"
        }
    }

    override val cacheKey: String =
        "crow.image.RoundedCornersTransformation($topLeftPx,$topRightPx,$bottomRightPx,$bottomLeftPx)"

    override suspend fun transformBitmap(
        input: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
    ): Bitmap {
        val w = input.width.coerceAtLeast(1)
        val h = input.height.coerceAtLeast(1)
        val output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val shader = BitmapShader(input, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val paint =
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                this.shader = shader
            }
        val path =
            Path().apply {
                val radii =
                    floatArrayOf(
                        topLeftPx,
                        topLeftPx,
                        topRightPx,
                        topRightPx,
                        bottomRightPx,
                        bottomRightPx,
                        bottomLeftPx,
                        bottomLeftPx,
                    )
                addRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), radii, Path.Direction.CW)
            }
        canvas.drawPath(path, paint)
        return output
    }

    override fun equals(other: Any?): Boolean =
        other is RoundedCornersTransformation &&
            topLeftPx == other.topLeftPx &&
            topRightPx == other.topRightPx &&
            bottomRightPx == other.bottomRightPx &&
            bottomLeftPx == other.bottomLeftPx

    override fun hashCode(): Int = cacheKey.hashCode()
}

/**
 * Converts the image to luminance grayscale using an Android [ColorMatrix] filter (IMAGE-V2.md
 * §3.2).
 */
public class GrayscaleTransformation : BitmapTransformation() {
    override val cacheKey: String = "crow.image.GrayscaleTransformation"

    override suspend fun transformBitmap(
        input: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
    ): Bitmap {
        val w = input.width.coerceAtLeast(1)
        val h = input.height.coerceAtLeast(1)
        val output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val matrix = ColorMatrix().apply { setSaturation(0f) }
        val paint =
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(matrix)
            }
        canvas.drawBitmap(input, 0f, 0f, paint)
        return output
    }

    override fun equals(other: Any?): Boolean = other is GrayscaleTransformation

    override fun hashCode(): Int = cacheKey.hashCode()
}

/**
 * Applies a Gaussian-like blur of [radius] pixels (optionally downscaled by [sampling] >= `1f`
 * before blurring for speed) (IMAGE-V2.md §3.2).
 *
 * Uses Android's GPU-accelerated `RenderEffect.createBlurEffect` on API 31+ when hardware rendering
 * is available, falling back seamlessly to an exact pure-Kotlin Stack Blur on API < 31 and
 * software/headless hosts.
 *
 * @param radius Blur radius in pixels (must be > 0).
 * @param sampling Downsample factor applied before blurring (`1f` keeps native resolution).
 */
public class BlurTransformation(
    public val radius: Float = 10f,
    public val sampling: Float = 1f,
) : BitmapTransformation() {
    init {
        require(radius > 0f) { "Blur radius must be > 0, got $radius" }
        require(sampling >= 1f) { "Blur sampling must be >= 1, got $sampling" }
    }

    override val cacheKey: String = "crow.image.BlurTransformation($radius,$sampling)"

    override suspend fun transformBitmap(
        input: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
    ): Bitmap {
        val scaledW = (input.width / sampling).roundToInt().coerceAtLeast(1)
        val scaledH = (input.height / sampling).roundToInt().coerceAtLeast(1)
        val working =
            if (scaledW != input.width || scaledH != input.height) {
                Bitmap.createScaledBitmap(input, scaledW, scaledH, true)
            } else {
                input
            }

        if (Build.VERSION.SDK_INT >= 31) {
            renderEffectBlurApi31(working, radius)?.let {
                return it
            }
        }
        return stackBlur(working, radius.roundToInt().coerceIn(1, 254))
    }

    @android.annotation.TargetApi(31)
    private fun renderEffectBlurApi31(src: Bitmap, blurRadius: Float): Bitmap? {
        var reader: ImageReader? = null
        var renderer: HardwareRenderer? = null
        return try {
            val w = src.width
            val h = src.height
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 1)
            val node =
                RenderNode("crow-blur").apply {
                    setPosition(0, 0, w, h)
                    setRenderEffect(
                        RenderEffect.createBlurEffect(blurRadius, blurRadius, Shader.TileMode.CLAMP)
                    )
                }
            val recCanvas = node.beginRecording()
            recCanvas.drawBitmap(src, 0f, 0f, null)
            node.endRecording()

            renderer =
                HardwareRenderer().apply {
                    setSurface(reader.surface)
                    setContentRoot(node)
                    createRenderRequest().setWaitForPresent(true).syncAndDraw()
                }
            val image = reader.acquireNextImage() ?: return null
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * w
                val paddedW = w + rowPadding / pixelStride
                val temp = Bitmap.createBitmap(paddedW, h, Bitmap.Config.ARGB_8888)
                temp.copyPixelsFromBuffer(buffer)
                if (paddedW == w) temp else Bitmap.createBitmap(temp, 0, 0, w, h)
            } finally {
                image.close()
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { renderer?.destroy() }
            runCatching { reader?.close() }
        }
    }

    override fun equals(other: Any?): Boolean =
        other is BlurTransformation && radius == other.radius && sampling == other.sampling

    override fun hashCode(): Int = cacheKey.hashCode()
}

/**
 * Pure-Kotlin Stack Blur (Mario Klingemann algorithm) producing smooth, O(W * H) radius-independent
 * Gaussian-like blur on ARGB_8888 pixels.
 */
internal fun stackBlur(src: Bitmap, radius: Int): Bitmap {
    val w = src.width
    val h = src.height
    val out = src.copy(Bitmap.Config.ARGB_8888, true)
    if (radius < 1 || w < 1 || h < 1) return out

    val pix = IntArray(w * h)
    out.getPixels(pix, 0, w, 0, 0, w, h)

    val wm = w - 1
    val hm = h - 1
    val wh = w * h
    val div = radius + radius + 1

    val a = IntArray(wh)
    val r = IntArray(wh)
    val g = IntArray(wh)
    val b = IntArray(wh)

    val vmin = IntArray(maxOf(w, h))
    var divsum = (div + 1) shr 1
    divsum *= divsum
    val dv = IntArray(256 * divsum)
    for (i in dv.indices) {
        dv[i] = i / divsum
    }

    var yw = 0
    var yi = 0

    val stack = Array(div) { IntArray(4) }
    val r1 = radius + 1

    // Horizontal pass.
    for (y in 0 until h) {
        var asum = 0
        var rsum = 0
        var gsum = 0
        var bsum = 0
        var ainsum = 0
        var rinsum = 0
        var ginsum = 0
        var binsum = 0
        var aoutsum = 0
        var routsum = 0
        var goutsum = 0
        var boutsum = 0

        for (i in -radius..radius) {
            val p = pix[yi + min(wm, maxOf(i, 0))]
            val sir = stack[i + radius]
            sir[0] = (p ushr 24) and 0xFF
            sir[1] = (p ushr 16) and 0xFF
            sir[2] = (p ushr 8) and 0xFF
            sir[3] = p and 0xFF
            val rbs = r1 - abs(i)
            asum += sir[0] * rbs
            rsum += sir[1] * rbs
            gsum += sir[2] * rbs
            bsum += sir[3] * rbs
            if (i > 0) {
                ainsum += sir[0]
                rinsum += sir[1]
                ginsum += sir[2]
                binsum += sir[3]
            } else {
                aoutsum += sir[0]
                routsum += sir[1]
                goutsum += sir[2]
                boutsum += sir[3]
            }
        }
        var stackpointer = radius

        for (x in 0 until w) {
            a[yi] = dv[asum]
            r[yi] = dv[rsum]
            g[yi] = dv[gsum]
            b[yi] = dv[bsum]

            asum -= aoutsum
            rsum -= routsum
            gsum -= goutsum
            bsum -= boutsum

            val stackstart = stackpointer - radius + div
            var sir = stack[stackstart % div]
            aoutsum -= sir[0]
            routsum -= sir[1]
            goutsum -= sir[2]
            boutsum -= sir[3]

            if (y == 0) {
                vmin[x] = min(x + radius + 1, wm)
            }
            val p = pix[yw + vmin[x]]
            sir[0] = (p ushr 24) and 0xFF
            sir[1] = (p ushr 16) and 0xFF
            sir[2] = (p ushr 8) and 0xFF
            sir[3] = p and 0xFF

            ainsum += sir[0]
            rinsum += sir[1]
            ginsum += sir[2]
            binsum += sir[3]

            asum += ainsum
            rsum += rinsum
            gsum += ginsum
            bsum += binsum

            stackpointer = (stackpointer + 1) % div
            sir = stack[stackpointer % div]

            aoutsum += sir[0]
            routsum += sir[1]
            goutsum += sir[2]
            boutsum += sir[3]

            ainsum -= sir[0]
            rinsum -= sir[1]
            ginsum -= sir[2]
            binsum -= sir[3]

            yi++
        }
        yw += w
    }

    // Vertical pass.
    for (x in 0 until w) {
        var asum = 0
        var rsum = 0
        var gsum = 0
        var bsum = 0
        var ainsum = 0
        var rinsum = 0
        var ginsum = 0
        var binsum = 0
        var aoutsum = 0
        var routsum = 0
        var goutsum = 0
        var boutsum = 0

        var yp = -radius * w
        for (i in -radius..radius) {
            yi = maxOf(0, yp) + x
            val sir = stack[i + radius]
            sir[0] = a[yi]
            sir[1] = r[yi]
            sir[2] = g[yi]
            sir[3] = b[yi]
            val rbs = r1 - abs(i)
            asum += a[yi] * rbs
            rsum += r[yi] * rbs
            gsum += g[yi] * rbs
            bsum += b[yi] * rbs
            if (i > 0) {
                ainsum += sir[0]
                rinsum += sir[1]
                ginsum += sir[2]
                binsum += sir[3]
            } else {
                aoutsum += sir[0]
                routsum += sir[1]
                goutsum += sir[2]
                boutsum += sir[3]
            }
            if (i < hm) yp += w
        }
        yi = x
        var stackpointer = radius
        for (y in 0 until h) {
            pix[yi] = (dv[asum] shl 24) or (dv[rsum] shl 16) or (dv[gsum] shl 8) or dv[bsum]

            asum -= aoutsum
            rsum -= routsum
            gsum -= goutsum
            bsum -= boutsum

            val stackstart = stackpointer - radius + div
            var sir = stack[stackstart % div]
            aoutsum -= sir[0]
            routsum -= sir[1]
            goutsum -= sir[2]
            boutsum -= sir[3]

            if (x == 0) {
                vmin[y] = min(y + r1, hm) * w
            }
            val p = x + vmin[y]
            sir[0] = a[p]
            sir[1] = r[p]
            sir[2] = g[p]
            sir[3] = b[p]

            ainsum += sir[0]
            rinsum += sir[1]
            ginsum += sir[2]
            binsum += sir[3]

            asum += ainsum
            rsum += rinsum
            gsum += ginsum
            bsum += binsum

            stackpointer = (stackpointer + 1) % div
            sir = stack[stackpointer]

            aoutsum += sir[0]
            routsum += sir[1]
            goutsum += sir[2]
            boutsum += sir[3]

            ainsum -= sir[0]
            rinsum -= sir[1]
            ginsum -= sir[2]
            binsum -= sir[3]

            yi += w
        }
    }

    out.setPixels(pix, 0, w, 0, 0, w, h)
    return out
}
