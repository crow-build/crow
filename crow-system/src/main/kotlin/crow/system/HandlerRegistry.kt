package crow.system

import crow.runtime.ProcessHost
import java.util.concurrent.ConcurrentHashMap

/**
 * Maximum allowed UTF-8 byte length for `crow-system` String payloads (8 KB, `SYSTEM.md` Principle
 * 2).
 */
internal const val MAX_PAYLOAD_BYTES: Int = 8 * 1024

/**
 * Validates that [payload] encodes to at most [MAX_PAYLOAD_BYTES] (8,192) bytes of UTF-8, throwing
 * [IllegalArgumentException] at the call site if it exceeds the limit.
 */
internal fun checkPayloadSize(payload: String, label: String = "payload") {
    val byteLength = payload.encodeToByteArray().size
    require(byteLength <= MAX_PAYLOAD_BYTES) {
        "$label exceeds the $MAX_PAYLOAD_BYTES-byte UTF-8 limit ($byteLength bytes)"
    }
}

/** Result of delivering an event to a [HandlerRegistry]. */
internal sealed interface DeliveryResult<out R> {
    /** A registered handler executed and returned [value]. */
    data class Delivered<out R>(val value: R) : DeliveryResult<R>

    /**
     * No handler was registered for the delivered name (for example, a job or alarm left over from
     * an older build). Callers should cancel the orphaned job or alarm and drop the delivery.
     */
    data object Orphaned : DeliveryResult<Nothing>
}

/**
 * Thread-safe registry of named suspending handlers shared across `crow-system` capabilities
 * (notifications, background work, and alarms; `SYSTEM.md` Principle 1).
 *
 * - Registering a blank name or registering the same name twice throws [IllegalArgumentException].
 * - [checkRegisteredInDebug] fails fast in debug builds so typos in `post`/`enqueue`/`set` surface
 *   at the call site.
 * - [deliver] to an unregistered name logs a warning, returns [DeliveryResult.Orphaned], and never
 *   throws so orphaned persisted jobs or alarms cannot cause a crash loop.
 */
internal class HandlerRegistry<P, R>(private val kind: String) {
    private val handlers = ConcurrentHashMap<String, suspend (P) -> R>()

    /**
     * Registers [handler] under [name]. Throws [IllegalArgumentException] if [name] is blank or
     * already registered.
     */
    internal fun register(name: String, handler: suspend (P) -> R) {
        require(name.isNotBlank()) { "$kind handler name must not be blank" }
        val existing = handlers.putIfAbsent(name, handler)
        require(existing == null) { "$kind handler '$name' is already registered" }
    }

    /** Returns `true` if a handler is currently registered under [name]. */
    internal fun isRegistered(name: String): Boolean = handlers.containsKey(name)

    /**
     * In debug builds ([isDebug] == `true`), throws [IllegalStateException] if no handler is
     * registered under [name]. No-op in release builds.
     */
    internal fun checkRegisteredInDebug(isDebug: Boolean, name: String, callSite: String) {
        if (!isDebug) return
        check(handlers.containsKey(name)) {
            "No $kind handler named '$name' is registered (called from $callSite). " +
                "Register it in your @CrowApplication / process entry before calling $callSite."
        }
    }

    /** Convenience overload reading [ProcessHost.isDebug]. */
    internal fun checkRegisteredInDebug(process: ProcessHost, name: String, callSite: String) {
        checkRegisteredInDebug(process.isDebug, name, callSite)
    }

    /**
     * Delivers [input] to the handler registered under [name]. If [name] is not registered, logs a
     * warning and returns [DeliveryResult.Orphaned] without throwing.
     */
    internal suspend fun deliver(name: String, input: P): DeliveryResult<R> {
        val handler = handlers[name]
        if (handler == null) {
            SystemLog.warn(
                TAG,
                "Orphaned $kind handler '$name': no handler registered; dropping delivery.",
            )
            return DeliveryResult.Orphaned
        }
        return DeliveryResult.Delivered(handler(input))
    }

    private companion object {
        const val TAG = "CrowSystem"
    }
}
