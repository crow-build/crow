package crow.ui

/**
 * Identifies who initiated the UI callback currently executing on the UI thread.
 *
 * Read synchronously on entry to an event or state-change callback via [changeOrigin]; capture into
 * a local variable before launching a coroutine or posting deferred work.
 */
public enum class ChangeOrigin {
    /** Direct user interaction: touch, hardware key, IME, accessibility service, or system back. */
    Person,

    /** Programmatic action executed through [SemanticWindow.perform] (such as an agent bridge). */
    Agent,

    /** Application code, reactive effects, timers, or async responses. */
    App,
}

private val currentChangeOrigin: ThreadLocal<ChangeOrigin> = ThreadLocal()

/**
 * Returns who caused the change currently being delivered on this thread.
 *
 * Set only for the synchronous duration of an input handler (and synchronous listeners it invokes,
 * such as `TextState` change listeners and `InputTransformation`); never propagates across
 * `flush()`, reactive effects, or coroutines. Defaults to [ChangeOrigin.App].
 */
public fun changeOrigin(): ChangeOrigin = currentChangeOrigin.get() ?: ChangeOrigin.App

/**
 * Executes [block] with [changeOrigin] temporarily set to [origin], restoring the previous value on
 * exit. Never wrap `flush()` or effect dispatch inside this helper.
 */
internal inline fun <R> withChangeOrigin(origin: ChangeOrigin, block: () -> R): R {
    if (origin != ChangeOrigin.App && SemanticWindowWatchers.anyActive) {
        SemanticWindowWatchers.recordNonAppOrigin(origin)
    }
    val previous = currentChangeOrigin.get()
    currentChangeOrigin.set(origin)
    return try {
        block()
    } finally {
        if (previous == null) currentChangeOrigin.remove() else currentChangeOrigin.set(previous)
    }
}
