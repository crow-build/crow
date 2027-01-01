@file:kotlin.jvm.JvmMultifileClass
@file:kotlin.jvm.JvmName("WindowKt")

package crow.ui

import crow.runtime.HostLifecycle
import crow.runtime.LocalAppHost
import crow.runtime.LocalBackLayer
import crow.runtime.Once
import crow.runtime.OrientationLock
import crow.runtime.PermissionStatus
import crow.runtime.SystemBarStyle
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.currentOwner
import crow.signals.effect
import crow.signals.externalSignal
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Declares status and navigation bar icon contrast and visibility for the enclosing screen or
 * overlay (APP-HOST.md §4.1).
 *
 * Registrations are scoped to the caller's [crow.signals.Owner] and ordered by `(overlayLayer,
 * mountOrder)`: a modal sheet or dialog calling `SystemBars(darkIcons = false)` automatically
 * switches bar icons to light while open and restores the underlying screen's bar contrast the
 * moment it closes or becomes dormant.
 *
 * [statusBar] and [navigationBar] are tracked lambdas (`@Once`); reads inside them update the host
 * window reactively without remounting.
 */
@Ui
public fun SystemBars(
    @Once statusBar: () -> SystemBarStyle = { SystemBarStyle() },
    @Once navigationBar: () -> SystemBarStyle = { SystemBarStyle() },
) {
    val host = LocalAppHost.current ?: return
    val layer = LocalBackLayer.current?.order ?: 0L
    host.window.registerSystemBars(
        owner = currentOwner(),
        layer = layer,
        statusBar = statusBar,
        navigationBar = navigationBar,
    )
}

/**
 * Convenience overload of [SystemBars] applying the same [darkIcons] and [visible] values to both
 * the status bar and the navigation bar.
 *
 * [darkIcons] and [visible] are live props: changing a theme signal updates the window bars in
 * place without remounting.
 */
@Ui
public fun SystemBars(
    darkIcons: Boolean,
    visible: Boolean = true,
) {
    val host = LocalAppHost.current ?: return
    val layer = LocalBackLayer.current?.order ?: 0L
    host.window.registerSystemBars(
        owner = currentOwner(),
        layer = layer,
        statusBar = { SystemBarStyle(darkIcons = darkIcons, visible = visible) },
        navigationBar = { SystemBarStyle(darkIcons = darkIcons, visible = visible) },
    )
}

/**
 * Keeps the device screen awake (`FLAG_KEEP_SCREEN_ON`) while this owner is active and [enabled]
 * returns `true` (APP-HOST.md §4.2).
 *
 * Reference-counted across all active owners: dormant screens on a back stack automatically release
 * their hold until they return to the foreground.
 */
@Ui
public fun KeepScreenOn(@Once enabled: () -> Boolean = { true }) {
    val host = LocalAppHost.current ?: return
    host.window.registerKeepScreenOn(currentOwner(), enabled)
}

/**
 * Keeps the launch splash screen visible while [until] returns `false`, up to [timeout] (SPLASH.md
 * §4).
 *
 * Call this from your `@CrowApp` entry point or initial screen when startup work (session
 * restoration, local database hydration, initial route resolution) must complete before the first
 * frame is shown.
 *
 * - **Signal-tracked:** [until] runs inside a reactive computation, never polled per frame.
 * - **Coordinated across holds:** when multiple `SplashHold`s are active (including a second hold
 *   mounted in the same flush that satisfies the first), the splash stays up until every active
 *   hold's [until] is `true`, observed after a flush.
 * - **Owner-scoped:** disposing the declaring owner releases its hold automatically.
 * - **One-shot:** once the splash releases (or times out), later `SplashHold` calls are no-ops for
 *   the rest of the session.
 * - **Timeout safety:** if [until] is still `false` after [timeout], this hold releases anyway and
 *   logs a warning in debug builds so a stalled task cannot freeze the splash screen.
 *
 * On Android (`CrowActivity`), this holds the first frame via a pre-draw listener on API 31+ (or
 * Crow's launch splash overlay on API 26–30) and invokes `Activity.reportFullyDrawn()` once on the
 * first frame drawn after release. To report later than that, or without holding anything, add a
 * [ReportFullyDrawn].
 *
 * @param until Signal-tracked predicate returning `true` once the startup work is ready.
 * @param timeout Maximum duration this hold may keep the splash screen up before releasing anyway.
 */
@Ui
public fun SplashHold(
    @Once until: () -> Boolean,
    @Once timeout: Duration = 3.seconds,
) {
    val host = LocalAppHost.current ?: return
    host.window.registerSplashHold(
        owner = currentOwner(),
        timeout = timeout,
        until = until,
    )
}

/**
 * Tells Android the app is fully drawn once [until] returns `true`: the end of its "time to full
 * display", which Play Console and Macrobenchmark show.
 *
 * It holds nothing. The first frame appears as soon as it can, and the report follows the first
 * frame drawn with the condition met:
 * ```
 * ReportFullyDrawn(until = { posts.isNotEmpty() && firstImagesShown })
 * ```
 *
 * With several on screen, the report waits for all of them; one that unmounts first no longer
 * counts. The launch is reported once, and this then takes over from [SplashHold], which otherwise
 * reports when it lets go. Call `Activity.reportFullyDrawn()` yourself only outside Crow's UI: it is
 * easy to be a frame early.
 *
 * @param until Signal-tracked predicate returning `true` once the content that matters is shown.
 */
@Ui
public fun ReportFullyDrawn(@Once until: () -> Boolean = { true }) {
    val host = LocalAppHost.current ?: return
    host.window.registerFullyDrawn(currentOwner(), until)
}

/**
 * Protects the host window against screenshots and screen recordings (`FLAG_SECURE`) while this
 * owner is active and [enabled] returns `true` (APP-HOST.md §4.2, OVERLAYS.md decision #7).
 *
 * Reference-counted across all active owners (for example, a PIN dialog and a secure checkout
 * screen): the flag stays set until every active requester disables or unmounts.
 */
@Ui
public fun SecureWindow(@Once enabled: () -> Boolean = { true }) {
    val host = LocalAppHost.current ?: return
    host.window.registerSecure(currentOwner(), enabled)
}

/**
 * Requests a screen orientation [lock] while this owner is active (APP-HOST.md §4.3).
 *
 * Stack-aware across screens and overlays: the highest active non-[OrientationLock.Unspecified]
 * registration wins, automatically unlocking on back/pop or dormancy.
 */
@Ui
public fun ScreenOrientation(@Once lock: () -> OrientationLock) {
    val host = LocalAppHost.current ?: return
    val layer = LocalBackLayer.current?.order ?: 0L
    host.window.registerOrientation(currentOwner(), layer, lock)
}

/** Reactive handle returned by [permissionState] to observe and request a runtime permission. */
public interface PermissionHandle {
    /** Current [PermissionStatus] as a reactive read (re-checked automatically on resume). */
    public val status: Read<PermissionStatus>

    /** Prompts the user for the permission on the UI thread. */
    public fun request()
}

/**
 * Observes and requests an Android runtime [permission] (for example, `Manifest.permission.CAMERA`)
 * via [LocalAppHost] (APP-HOST.md §4.4).
 *
 * Automatically re-checks the grant status whenever the host window returns to
 * [HostLifecycle.Active] (such as returning from system Settings).
 */
@Ui
public fun permissionState(@Once permission: String): PermissionHandle {
    val host = LocalAppHost.current
    val current = externalSignal(host?.checkPermission(permission) ?: PermissionStatus.Denied)
    if (host != null) {
        effect({ host.lifecycle.value }) { life, _ ->
            if (life == HostLifecycle.Active) {
                val checked = host.checkPermission(permission)
                if (
                    checked == PermissionStatus.Granted ||
                        current.peek() != PermissionStatus.PermanentlyDenied
                ) {
                    current.value = checked
                }
            }
        }
    }
    return object : PermissionHandle {
        override val status: Read<PermissionStatus>
            get() = current

        override fun request() {
            host?.requestPermission(permission) { result -> current.value = result }
        }
    }
}
