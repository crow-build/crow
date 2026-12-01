package crow.raven.backend

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import crow.raven.data.ChatErrorKind
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Offline [ImageBackend] for tests, demos and the emulator: queues, runs, then writes a gradient
 * PNG derived from the prompt. Prompts containing `trigger:refusal` or `trigger:auth` fail the way
 * fal would. [synchronous] runs inline without delays (unit tests).
 */
public class FakeImageBackend(
    private val stepDelayMs: Long = 400L,
    private val synchronous: Boolean = false,
    private val executor: ExecutorService? = null,
) : ImageBackend, AutoCloseable {
    private val ownExecutor: ExecutorService? =
        if (synchronous || executor != null) {
            null
        } else {
            Executors.newCachedThreadPool { r ->
                Thread(r, "raven-fake-image").apply { isDaemon = true }
            }
        }

    override fun generate(request: ImageRequest, onEvent: (ImageEvent) -> Unit): StreamHandle {
        val cancelled = AtomicBoolean(false)
        val emit: (ImageEvent) -> Unit = { if (!cancelled.get()) onEvent(it) }
        val work = Runnable {
            fun pause(): Boolean {
                if (synchronous) return !cancelled.get()
                return try {
                    Thread.sleep(stepDelayMs)
                    !cancelled.get()
                } catch (_: InterruptedException) {
                    false
                }
            }
            val prompt = request.prompt.lowercase()
            emit(ImageEvent.Queued(0))
            if (!pause()) return@Runnable
            when {
                "trigger:refusal" in prompt ->
                    emit(
                        ImageEvent.Refused(
                            "fal's safety check declined this prompt. Try describing it differently."
                        )
                    )
                "trigger:auth" in prompt ->
                    emit(
                        imageError(
                            ChatErrorKind.Auth,
                            "fal rejected the key. Check your fal key in Settings.",
                        )
                    )
                else -> {
                    emit(ImageEvent.Running)
                    if (!pause()) return@Runnable
                    writeGradient(request)
                    emit(ImageEvent.Completed(request.outputFile, SIZE, SIZE))
                }
            }
        }
        if (synchronous) {
            work.run()
            return StreamHandle { cancelled.set(true) }
        }
        val future = (executor ?: requireNotNull(ownExecutor)).submit(work)
        return StreamHandle {
            cancelled.set(true)
            future.cancel(true)
        }
    }

    private fun writeGradient(request: ImageRequest) {
        val hue = (request.prompt.hashCode() and 0x7FFFFFFF) % 360
        val start = android.graphics.Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.6f, 0.9f))
        val end =
            android.graphics.Color.HSVToColor(
                floatArrayOf(((hue + 60) % 360).toFloat(), 0.7f, 0.5f)
            )
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val paint =
            Paint().apply {
                shader =
                    LinearGradient(
                        0f,
                        0f,
                        SIZE.toFloat(),
                        SIZE.toFloat(),
                        start,
                        end,
                        Shader.TileMode.CLAMP,
                    )
            }
        Canvas(bitmap).drawRect(0f, 0f, SIZE.toFloat(), SIZE.toFloat(), paint)
        request.outputFile.parentFile?.mkdirs()
        request.outputFile.outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }

    override fun close() {
        ownExecutor?.shutdownNow()
    }

    private companion object {
        const val SIZE = 512
    }
}
