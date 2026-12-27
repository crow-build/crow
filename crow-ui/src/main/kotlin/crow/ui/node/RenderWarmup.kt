package crow.ui.node

import android.annotation.TargetApi
import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.HardwareRenderer
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Build
import android.os.Process
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Prepares Android's render thread while the main thread is still starting the app.
 *
 * Android creates the GPU context and compiles (or loads) the shaders only when the first frame is
 * drawn, and that frame waits for both. Until then the render thread has nothing to do for well
 * over 100 ms, while the activity and its window are set up. So Crow draws a few tiny frames off
 * screen as early as it can, with the operations nearly every first screen has: text, a rounded
 * card, its shadow, and images. The context and the compiled shaders belong to the process, so the
 * real first frame finds them ready (docs/benchmarks/START.md).
 */
internal object RenderWarmup {
    /** Whether this process has started its warm-up. Tests reset it. */
    val started: AtomicBoolean = AtomicBoolean(false)

    /**
     * Set when the app records its own first frame. What isn't warmed up by then is skipped: the
     * real frame would only wait for it.
     */
    @Volatile var appIsDrawing: Boolean = false

    /**
     * Starts the warm-up if this process was started to show UI. One started for a job, a push or a
     * widget may never draw, and shouldn't pay for a GPU context.
     */
    fun startIfForeground() {
        if (Build.VERSION.SDK_INT < 29 || started.get()) return
        val state = RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(state)
        if (state.importance <= RunningAppProcessInfo.IMPORTANCE_FOREGROUND) start()
    }

    /** Starts the warm-up on its own thread, once per process. */
    fun start() {
        if (Build.VERSION.SDK_INT < 29 || !started.compareAndSet(false, true)) return
        Thread(
                {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
                    try {
                        drawOffscreen()
                    } catch (e: RuntimeException) {
                        // Only an optimization: without it the first frame is slower, no more.
                        Log.w("Crow", "Render warm-up failed", e)
                    }
                },
                "crow-render-warmup",
            )
            .start()
    }

    @TargetApi(29) // start() checks
    private fun drawOffscreen() {
        // The same pixel format as a window: shaders are compiled for one format.
        val target =
            ImageReader.newInstance(
                SIZE,
                SIZE,
                PixelFormat.RGBA_8888,
                2,
                HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
            )
        val renderer = HardwareRenderer()
        renderer.setLightSourceGeometry(SIZE / 2f, 0f, 600f, 800f)
        renderer.setLightSourceAlpha(0.04f, 0.19f)
        renderer.setSurface(target.surface)
        val root = RenderNode("crow-warmup")
        root.setPosition(0, 0, SIZE, SIZE)
        renderer.setContentRoot(root)

        // One operation per frame, each finished before the next is sent. While the activity's
        // window is set up, the main thread asks the render thread for things and waits: with all
        // of this in one frame it waited for every shader, which cost more than it saved.
        fun frame(draw: (Canvas) -> Unit) {
            if (appIsDrawing) return
            draw(root.beginRecording())
            root.endRecording()
            renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
            target.acquireLatestImage()?.close() // or the next frames would run out of buffers
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 16f }
        val card = roundedCard()
        frame { it.drawText("Crow", 8f, 32f, paint) }
        frame { it.drawRenderNode(card) }
        frame {
            card.elevation = 4f
            it.enableZ()
            it.drawRenderNode(card)
            it.disableZ()
        }
        // An opaque image and a fading one, from a hardware and a software bitmap: four shaders.
        // On whole pixels, as nearly every image is: other edges take another shader.
        val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val bounds = Rect(8, 8, 56, 56)
        val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
        for (bitmap in arrayOf(image.copy(Bitmap.Config.HARDWARE, false), image)) {
            for (alpha in intArrayOf(255, 128)) {
                imagePaint.alpha = alpha
                frame { it.drawBitmap(bitmap, null, bounds, imagePaint) }
            }
        }
        // Frees the surface. The GPU context and the shaders stay with the process.
        renderer.destroy()
        target.close()
    }

    @TargetApi(29) // start() checks
    private fun roundedCard(): RenderNode {
        val card = RenderNode("crow-warmup-card")
        card.setPosition(8, 8, 56, 56)
        card.setOutline(
            Outline().apply {
                setRoundRect(0, 0, 48, 48, 6f)
                alpha = 1f
            }
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.LTGRAY }
        card.beginRecording().drawRoundRect(0f, 0f, 48f, 48f, 6f, 6f, paint)
        card.endRecording()
        return card
    }

    private const val SIZE = 64
}
