package crow.system

/**
 * Lightweight internal logging facade that delegates to `android.util.Log` on Android and falls
 * back to `System.err` in unmocked JVM unit tests, with an optional test [sink] hook.
 */
internal object SystemLog {
    @Volatile
    internal var sink:
        ((level: String, tag: String, message: String, throwable: Throwable?) -> Unit)? =
        null

    internal fun warn(tag: String, message: String, throwable: Throwable? = null) {
        sink?.invoke("W", tag, message, throwable)
        runCatching {
            if (throwable != null) {
                android.util.Log.w(tag, message, throwable)
            } else {
                android.util.Log.w(tag, message)
            }
        }
            .onFailure {
                System.err.println("W/$tag: $message")
                throwable?.printStackTrace(System.err)
            }
    }

    internal fun error(tag: String, message: String, throwable: Throwable? = null) {
        sink?.invoke("E", tag, message, throwable)
        runCatching {
            if (throwable != null) {
                android.util.Log.e(tag, message, throwable)
            } else {
                android.util.Log.e(tag, message)
            }
        }
            .onFailure {
                System.err.println("E/$tag: $message")
                throwable?.printStackTrace(System.err)
            }
    }
}
