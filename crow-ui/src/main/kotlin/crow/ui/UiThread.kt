package crow.ui

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable

public object UiClock {
    public fun uptimeMillis(): Long = SystemClock.uptimeMillis()

    public fun epochMillis(): Long = System.currentTimeMillis()

    internal fun uptimeNanos(): Long = System.nanoTime()
}

public object UiThread {
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    public val dispatcher: CoroutineDispatcher =
        object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (Looper.myLooper() === Looper.getMainLooper()) {
                    block.run()
                } else {
                    mainHandler.post(block)
                }
            }
        }

    public fun post(block: () -> Unit) {
        if (Looper.myLooper() === Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    public fun postDelayed(delayMs: Long, block: () -> Unit): () -> Unit {
        var cancelled = false
        val runnable = Runnable {
            if (!cancelled) block()
        }
        mainHandler.postDelayed(runnable, delayMs.coerceAtLeast(0L))
        return {
            if (!cancelled) {
                cancelled = true
                mainHandler.removeCallbacks(runnable)
            }
        }
    }
}
