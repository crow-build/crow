package crow.runtime

import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.currentOwner
import crow.signals.externalSignal
import crow.signals.onCleanup
import crow.signals.renderEffect
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Suspends until the host resolves a runtime permission request for [permission], returning the
 * resulting [PermissionStatus].
 *
 * Cancellation-safe: if the calling coroutine is cancelled while the OS permission dialog is still
 * open, the late platform callback is safely ignored without throwing.
 */
public suspend fun AppHost.awaitPermission(permission: String): PermissionStatus =
    suspendCancellableCoroutine { cont ->
        requestPermission(permission) { status ->
            if (cont.isActive) cont.resume(status)
        }
    }

/**
 * Suspends until the host resolves a batch runtime permission request for [permissions], returning
 * a map from each requested permission identifier to its resulting [PermissionStatus].
 *
 * Cancellation-safe: if the calling coroutine is cancelled before the host completes the prompt,
 * the late platform callback is safely ignored.
 */
public suspend fun AppHost.awaitPermissions(
    vararg permissions: String
): Map<String, PermissionStatus> {
    if (permissions.isEmpty()) return emptyMap()
    val list = permissions.asList()
    return suspendCancellableCoroutine { cont ->
        requestPermissions(list) { results ->
            if (cont.isActive) cont.resume(results)
        }
    }
}

/**
 * Signal-backed reactive state holder for a single platform runtime [permission] (APP-HOST.md
 * §4.4).
 *
 * Reads of [status], [isGranted], and [isPermanentlyDenied] subscribe on the immediate lane so UI
 * controls and gating flows update cleanly as soon as the user responds to a prompt or returns from
 * system Settings.
 *
 * Prefer [rememberPermissionState] inside `@Ui` components so lifecycle resume automatically calls
 * [refresh].
 *
 * @param host Backing [AppHost], or `null` when running outside a UI host.
 * @param permission Platform permission identifier (for example, `"android.permission.CAMERA"`).
 */
public class PermissionState(
    private val host: AppHost?,
    public val permission: String,
) {
    private val statusSignal =
        externalSignal(
            initial = host?.checkPermission(permission) ?: PermissionStatus.Denied,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    /** Current grant status of [permission]. Tracked on the immediate lane. */
    public val status: Read<PermissionStatus>
        get() = statusSignal

    /** `true` when [status] is [PermissionStatus.Granted]. Tracked. */
    public val isGranted: Boolean
        get() = statusSignal.value == PermissionStatus.Granted

    /** `true` when [status] is [PermissionStatus.PermanentlyDenied]. Tracked. */
    public val isPermanentlyDenied: Boolean
        get() = statusSignal.value == PermissionStatus.PermanentlyDenied

    /**
     * Re-queries [AppHost.checkPermission] and updates [status].
     *
     * Preserves [PermissionStatus.PermanentlyDenied] when the platform still reports
     * [PermissionStatus.Denied] (because `checkSelfPermission` cannot distinguish ordinary denial
     * from "Don't ask again"), while transitioning immediately to [PermissionStatus.Granted] if the
     * user enabled the permission in system Settings.
     */
    public fun refresh(): PermissionStatus {
        val checked = host?.checkPermission(permission) ?: PermissionStatus.Denied
        if (
            checked == PermissionStatus.Granted ||
                statusSignal.peek() != PermissionStatus.PermanentlyDenied
        ) {
            statusSignal.value = checked
        }
        return statusSignal.peek()
    }

    /**
     * Requests [permission] via [AppHost.requestPermission], updates [status] with the result, and
     * optionally notifies [onResult]. Call on the UI/graph thread.
     */
    public fun request(onResult: ((PermissionStatus) -> Unit)? = null) {
        val h = host
        if (h == null) {
            statusSignal.value = PermissionStatus.Denied
            onResult?.invoke(PermissionStatus.Denied)
            return
        }
        h.requestPermission(permission) { result ->
            statusSignal.value = result
            onResult?.invoke(result)
        }
    }

    /**
     * Requests [permission] and suspends until the host reports the resulting [PermissionStatus],
     * updating [status] reactively even if the awaiting coroutine was cancelled while the prompt
     * was open.
     */
    public suspend fun requestAndAwait(): PermissionStatus {
        val h = host
        if (h == null) {
            statusSignal.value = PermissionStatus.Denied
            return PermissionStatus.Denied
        }
        return suspendCancellableCoroutine { cont ->
            request { result ->
                if (cont.isActive) cont.resume(result)
            }
        }
    }
}

/**
 * Creates a reactive [PermissionState] for [permission] bound to [LocalAppHost] and scoped to the
 * calling `@Ui` owner.
 *
 * Automatically calls [PermissionState.refresh] whenever [AppHost.lifecycle] returns to
 * [HostLifecycle.Active] (for example, when the user returns from Android system Settings), with
 * zero subscriber leaks when the component unmounts.
 */
@Ui
public fun rememberPermissionState(@Once permission: String): PermissionState {
    val host = LocalAppHost.current
    val state = PermissionState(host, permission)
    if (host != null) {
        renderEffect({ host.lifecycle.value }) { life, prev ->
            if (prev != null && life == HostLifecycle.Active) {
                state.refresh()
            }
        }
    }
    return state
}

private class PermissionResultHub : AutoCloseable {
    private val lock = Any()
    private val listeners = ArrayList<(Map<String, PermissionStatus>) -> Unit>()

    fun subscribe(handler: (Map<String, PermissionStatus>) -> Unit): () -> Unit {
        synchronized(lock) { listeners += handler }
        val remove: () -> Unit = {
            synchronized(lock) { listeners.remove(handler) }
        }
        if (currentOwner() != null) onCleanup(remove)
        return remove
    }

    fun dispatch(results: Map<String, PermissionStatus>) {
        if (results.isEmpty()) return
        val snapshot = synchronized(lock) { listeners.toList() }
        if (snapshot.isEmpty()) return
        val copy = LinkedHashMap(results)
        for (listener in snapshot) listener(copy)
    }

    override fun close() {
        synchronized(lock) { listeners.clear() }
    }
}

private val PermissionResultHubKey: ProcessKey<PermissionResultHub> =
    ProcessKey("crow.runtime.permissionResults")

/**
 * Subscribes to runtime permission prompt results reported by any [AppHost] running in this process
 * (`SYSTEM.md` §5).
 *
 * Implemented as a [ProcessKey]-backed observer rather than new interface members on [ProcessHost]
 * so existing and custom [ProcessHost] implementations (including `AndroidProcessHost`,
 * `TestProcessHost`, and third-party test doubles) work automatically without breaking binary or
 * source compatibility or duplicating synchronized listener lists. Because the backing hub
 * implements [AutoCloseable], listeners are cleared automatically when [ProcessHost.owner]
 * disposes.
 *
 * Automatically unsubscribes on the caller's current [crow.signals.Owner] cleanup when called
 * inside an owner, and returns an explicit unsubscribe handle.
 */
public fun ProcessHost.onPermissionResult(
    handler: (Map<String, PermissionStatus>) -> Unit
): () -> Unit = getOrPut(PermissionResultHubKey) { PermissionResultHub() }.subscribe(handler)

/**
 * Reports resolved runtime permission prompt [results] from an [AppHost] to all active
 * [onPermissionResult] subscribers on this [ProcessHost] (`SYSTEM.md` §5).
 *
 * Called by host bridges such as `AndroidAppHost.dispatchPermissionResult` and `TestAppHost` when a
 * runtime permission prompt finishes so process-scoped permission monitors update immediately (even
 * though Android's permission dialog does not stop the Activity or toggle
 * [ProcessHost.isForeground]). No-ops when [results] is empty or no observer is attached.
 */
public fun ProcessHost.reportPermissionResult(results: Map<String, PermissionStatus>) {
    if (results.isEmpty()) return
    get(PermissionResultHubKey)?.dispatch(results)
}
