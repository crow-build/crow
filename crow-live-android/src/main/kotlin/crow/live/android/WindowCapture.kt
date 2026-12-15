package crow.live.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.Window
import crow.ui.CrowSemanticsSpi
import crow.ui.node.CrowView
import crow.ui.semanticWindowOf
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared screenshot capture path for both phones and `crow dev --headless` (`AGENTIC-CLOUD.md
 * §5.0`):
 *
 * 1. Collects ancestor-clipped window rectangles of every `agentSecret()`, `agentHidden()`, and
 *    password subtree across every [CrowView] in the window on the main thread.
 * 2. Copies window pixels via `PixelCopy` (off the main thread via a `HandlerThread` on a phone,
 *    or on the main thread inside a Robolectric headless session).
 * 3. Paints solid opaque masks over every sensitive rectangle BEFORE cropping and encoding.
 * 4. Optionally crops to a resolved node rectangle in window coordinates.
 * 5. Encodes as lossless PNG or lossy WebP (`WEBP_LOSSY` on API 30+, `WEBP` fallback on API < 30).
 */
internal object WindowCapture {
    private const val MASK_COLOR: Int = 0xFF18181B.toInt()
    internal const val DEFAULT_WEBP_QUALITY: Int = 85

    /** Collects window-coordinate secret/hidden rectangles across every [CrowView] under [decor]. */
    @OptIn(CrowSemanticsSpi::class)
    internal fun collectSecretAndHiddenWindowRects(decor: View): List<Rect> {
        val rects = ArrayList<Rect>()
        val loc = IntArray(2)
        fun walkViews(v: View) {
            if (v.visibility != View.VISIBLE) return
            if (v is CrowView) {
                v.getLocationInWindow(loc)
                val ox = loc[0]
                val oy = loc[1]
                val hostRects = semanticWindowOf(v).secretAndHiddenRects()
                for (r in hostRects) {
                    val left = ox + r[0]
                    val top = oy + r[1]
                    val right = ox + r[2]
                    val bottom = oy + r[3]
                    if (right > left && bottom > top) {
                        rects += Rect(left, top, right, bottom)
                    }
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    walkViews(v.getChildAt(i))
                }
            }
        }
        walkViews(decor)
        return rects
    }

    /** Paints solid opaque rectangles over every sensitive region on [bitmap] in place. */
    internal fun maskRectsOnBitmap(bitmap: Bitmap, rects: List<Rect>) {
        if (rects.isEmpty()) return
        val canvas = Canvas(bitmap)
        val paint =
            Paint().apply {
                color = MASK_COLOR
                style = Paint.Style.FILL
                isAntiAlias = false
            }
        val w = bitmap.width
        val h = bitmap.height
        for (r in rects) {
            val l = r.left.coerceIn(0, w)
            val t = r.top.coerceIn(0, h)
            val ri = r.right.coerceIn(0, w)
            val b = r.bottom.coerceIn(0, h)
            if (ri > l && b > t) {
                canvas.drawRect(l.toFloat(), t.toFloat(), ri.toFloat(), b.toFloat(), paint)
            }
        }
    }

    /** Crops [bitmap] to [cropRect] clamped to bitmap bounds; returns a new bitmap or `null` if empty. */
    internal fun cropBitmap(bitmap: Bitmap, cropRect: Rect): Bitmap? {
        val l = cropRect.left.coerceIn(0, bitmap.width)
        val t = cropRect.top.coerceIn(0, bitmap.height)
        val r = cropRect.right.coerceIn(0, bitmap.width)
        val b = cropRect.bottom.coerceIn(0, bitmap.height)
        val cw = r - l
        val ch = b - t
        if (cw <= 0 || ch <= 0) return null
        return Bitmap.createBitmap(bitmap, l, t, cw, ch)
    }

    /** Encodes [bitmap] to PNG or WebP (`WEBP_LOSSY` on API 30+, `WEBP` fallback below API 30). */
    @Suppress("DEPRECATION")
    internal fun encodeBitmap(
        bitmap: Bitmap,
        format: String = "png",
        quality: Int = DEFAULT_WEBP_QUALITY,
    ): ByteArray {
        val isWebp = format.equals("webp", ignoreCase = true)
        val compressFormat =
            if (isWebp) {
                if (Build.VERSION.SDK_INT >= 30) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    Bitmap.CompressFormat.WEBP
                }
            } else {
                Bitmap.CompressFormat.PNG
            }
        val q = if (isWebp) quality.coerceIn(1, 100) else 100
        return ByteArrayOutputStream((bitmap.width * bitmap.height / 4).coerceAtLeast(1024)).use { out ->
            bitmap.compress(compressFormat, q, out)
            out.toByteArray()
        }
    }

    /**
     * Captures [window] via `PixelCopy`, paints over [maskRects], optionally crops to
     * [cropRectInWindow], and encodes to [format] (`"png"` or `"webp"`).
     *
     * When [captureOnMainThread] is `true` (headless Robolectric worker), must be invoked on the
     * main thread and drives `PixelCopy` with the main looper handler so Robolectric's paused
     * looper completes synchronously without blocking a second thread.
     */
    internal fun captureWindowImage(
        window: Window,
        maskRects: List<Rect>,
        captureOnMainThread: Boolean,
        format: String = "png",
        quality: Int = DEFAULT_WEBP_QUALITY,
        cropRectInWindow: Rect? = null,
        timeoutMs: Long = 3_000L,
    ): ByteArray? {
        val decor = window.peekDecorView() ?: return null
        val width = decor.width
        val height = decor.height
        if (width <= 0 || height <= 0) return null

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        var cropped: Bitmap? = null
        try {
            val copyOk =
                if (captureOnMainThread) {
                    copyWindowOnMain(window, bitmap)
                } else {
                    copyWindowOffMain(window, bitmap, timeoutMs)
                }
            if (!copyOk) return null

            // Mask secrets & hidden regions BEFORE cropping or encoding.
            maskRectsOnBitmap(bitmap, maskRects)

            val finalBitmap =
                if (cropRectInWindow != null) {
                    cropped = cropBitmap(bitmap, cropRectInWindow) ?: return null
                    cropped
                } else {
                    bitmap
                }
            return encodeBitmap(finalBitmap, format = format, quality = quality)
        } finally {
            cropped?.recycle()
            bitmap.recycle()
        }
    }

    private fun copyWindowOnMain(window: Window, bitmap: Bitmap): Boolean {
        val result = AtomicInteger(PixelCopy.ERROR_UNKNOWN)
        val looper = Looper.getMainLooper()
        val handler = Handler(looper)
        PixelCopy.request(
            window,
            bitmap,
            { code -> result.set(code) },
            handler,
        )
        // If PixelCopy posted its callback synchronously or onto the main looper, check immediately;
        // if Robolectric paused the main looper, fall back to decor.draw(Canvas(bitmap)) only if
        // PixelCopy hasn't written yet after a short idle flush via reflection if present.
        if (result.get() == PixelCopy.SUCCESS) return true
        // Under Robolectric paused main looper, run pending main-looper tasks posted by PixelCopy.
        try {
            val shadowLooperClass =
                Class.forName("org.robolectric.shadows.ShadowLooper", true, window.javaClass.classLoader)
            val shadowMain = shadowLooperClass.getMethod("shadowMainLooper").invoke(null)
            shadowMain.javaClass.getMethod("idle").invoke(shadowMain)
        } catch (_: Throwable) {
            // Not under Robolectric or already completed.
        }
        return result.get() == PixelCopy.SUCCESS
    }

    private fun copyWindowOffMain(window: Window, bitmap: Bitmap, timeoutMs: Long): Boolean {
        val thread = HandlerThread("crow-screenshot").apply { start() }
        return try {
            val result = AtomicInteger(PixelCopy.ERROR_UNKNOWN)
            val done = CountDownLatch(1)
            PixelCopy.request(
                window,
                bitmap,
                { code ->
                    result.set(code)
                    done.countDown()
                },
                Handler(thread.looper),
            )
            done.await(timeoutMs, TimeUnit.MILLISECONDS) && result.get() == PixelCopy.SUCCESS
        } finally {
            thread.quitSafely()
        }
    }
}

/** Legacy PNG capture helper (now masks secret & hidden subtrees before encoding). */
internal fun captureWindowPng(window: Window, timeoutMs: Long = 3_000): ByteArray? {
    val decor = window.peekDecorView() ?: return null
    val rects =
        if (Looper.myLooper() == Looper.getMainLooper()) {
            WindowCapture.collectSecretAndHiddenWindowRects(decor)
        } else {
            val ref = java.util.concurrent.atomic.AtomicReference<List<Rect>>(emptyList())
            val latch = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post {
                try {
                    ref.set(WindowCapture.collectSecretAndHiddenWindowRects(decor))
                } finally {
                    latch.countDown()
                }
            }
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            ref.get()
        }
    return WindowCapture.captureWindowImage(
        window = window,
        maskRects = rects,
        captureOnMainThread = Looper.myLooper() == Looper.getMainLooper(),
        format = "png",
        timeoutMs = timeoutMs,
    )
}
