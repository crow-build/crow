package crow.live.android

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.view.PixelCopy
import android.view.Window
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A PNG of [window]'s last frame, or null when it can't be read (no surface yet, a secure window,
 * or no frame within [timeoutMs]).
 *
 * Crow draws with HWUI render nodes, which a software `Canvas` can't replay, so this copies the
 * window's surface with [PixelCopy] instead: what the screen shows, system bars included. The copy
 * completes on a short-lived thread of its own, so call this off the main thread (the agent's
 * socket thread); the main thread keeps drawing meanwhile.
 */
internal fun captureWindowPng(window: Window, timeoutMs: Long = 3_000): ByteArray? {
    val decor = window.peekDecorView() ?: return null
    val width = decor.width
    val height = decor.height
    if (width <= 0 || height <= 0) return null
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val thread = HandlerThread("crow-screenshot").apply { start() }
    try {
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
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) return null
        if (result.get() != PixelCopy.SUCCESS) return null
        return ByteArrayOutputStream(width * height / 4).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
    } finally {
        thread.quitSafely()
        bitmap.recycle()
    }
}
