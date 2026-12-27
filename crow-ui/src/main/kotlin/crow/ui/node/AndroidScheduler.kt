package crow.ui.node

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush

/**
 * Flushes the reactive graph on an asynchronous main-looper message (RFC §5.5).
 *
 * Asynchronous messages bypass the sync barrier `ViewRootImpl` posts while a traversal is pending,
 * and enqueue at normal position so input and lifecycle messages are not starved. Hosts also flush
 * at the start of measure and after input handlers.
 *
 * Use [AndroidScheduler] for prompt off-vsync flushes, or [FrameAlignedScheduler] to coalesce
 * flushes onto the next Choreographer frame.
 */
public object AndroidScheduler : Scheduler {
    private val handler: Handler by lazy {
        if (Build.VERSION.SDK_INT >= 28) Handler.createAsync(Looper.getMainLooper())
        else Handler(Looper.getMainLooper())
    }
    private val flushRunnable = Runnable { flush() }

    /**
     * Posts an asynchronous message to the main [Looper] to run `flush()`.
     *
     * Thread-safe: may be called from any thread; the flush itself always executes on the main
     * thread.
     */
    override fun requestFlush() {
        val message = Message.obtain(handler, flushRunnable)
        message.isAsynchronous = true
        handler.sendMessage(message)
    }

    /**
     * Installs this scheduler as `Reactivity.scheduler` for the process. Call once on the main
     * thread, as early as possible: in `Application.onCreate` if the app has its own.
     *
     * In a process started to show UI, this also prepares the GPU for the first frame in the
     * background, which is why earlier is better.
     */
    public fun install() {
        Reactivity.scheduler = this
        RenderWarmup.startIfForeground()
    }
}

/**
 * Flushes the reactive graph at the start of the next Choreographer frame (RFC §5.5: every frame
 * starts with a flush).
 *
 * Reactions and bindings run inside the frame callback, immediately before Android's layout and
 * draw traversal.
 */
public object FrameAlignedScheduler : Scheduler {
    private val callback = android.view.Choreographer.FrameCallback { flush() }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val post = Runnable {
        android.view.Choreographer.getInstance().postFrameCallback(callback)
    }

    /**
     * Schedules `flush()` on the next main-thread Choreographer frame.
     *
     * Thread-safe: posts directly to Choreographer when called on the main thread, or bounces to
     * the main [Looper] first when called from a background thread.
     */
    override fun requestFlush() {
        // Choreographer is per thread; a coroutine resuming off the main thread asks from there.
        if (Looper.myLooper() === Looper.getMainLooper()) post.run() else mainHandler.post(post)
    }

    /**
     * Installs this scheduler as `Reactivity.scheduler` for the process. Call once on the main
     * thread.
     */
    public fun install() {
        Reactivity.scheduler = this
    }
}
