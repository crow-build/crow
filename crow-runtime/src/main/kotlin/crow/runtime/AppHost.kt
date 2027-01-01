package crow.runtime

import crow.signals.Context
import crow.signals.Disposable
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Owner
import crow.signals.Reactivity
import crow.signals.Read
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.detachedRoot
import crow.signals.externalSignal
import crow.signals.onCleanup
import crow.signals.onSettled
import crow.signals.renderEffect
import crow.signals.runWithOwner
import crow.signals.signal
import crow.signals.untrack
import kotlin.reflect.KClass
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Marks a top-level `@Ui` function as the entry point of a Crow application (APP-HOST.md §2 & §6,
 * APP-PROCESS.md §2).
 *
 * When the `build.crow.app` Gradle plugin is applied to an Android app module, it scans Kotlin
 * sources for `@CrowApp` at build time and generates a concrete `CrowActivity` subclass plus a
 * merged `<activity>` manifest overlay (with `configChanges`, `adjustResize`, predictive back, and
 * the `MAIN`/`LAUNCHER` intent filter) with zero reflection and zero cold-start overhead.
 *
 * @param label Optional display label for the generated launcher activity.
 * @param edgeToEdge Whether the generated host enables transparent edge-to-edge system bars by
 *   default.
 * @param activityName Simple class name of the generated Android Activity inside the module's
 *   namespace. Keep this stable across app updates so launcher shortcuts never break.
 * @param process Optional process-scoped container class (with a `()` or `(ProcessHost)` primary
 *   constructor) constructed once per OS process by a generated `CrowApplication` and passed into a
 *   1-parameter `@CrowApp` function. Defaults to `Unit::class` (no generated `Application`).
 *   Mutually exclusive with [CrowApplication].
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
public annotation class CrowApp(
    val label: String = "",
    val edgeToEdge: Boolean = true,
    val activityName: String = "CrowMainActivity",
    val process: KClass<*> = Unit::class,
)

/**
 * Marks a top-level non-`@Ui` function as the process-scoped entry point of a Crow application
 * (APP-PROCESS.md §2 & §6).
 *
 * When the `build.crow.app` Gradle plugin scans a module containing `@CrowApplication`, it
 * generates a `CrowApplication` subclass registered via `<application android:name="...">` that
 * invokes the annotated function once on process startup (and transparently earlier if a
 * `ContentProvider` reads the generated process instance before `Application.onCreate()`). Mutually
 * exclusive with `@CrowApp(process = ...)`.
 *
 * @param className Simple class name of the generated `CrowApplication` subclass inside the
 *   module's namespace.
 * @param accessor Name of the generated `Context.<accessor>` extension property when the function
 *   returns a non-`Unit` container type, or `""` to omit the extension property.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
public annotation class CrowApplication(
    val className: String = "CrowApplication",
    val accessor: String = "crowApp",
)

/** Coarse visibility and focus state of the host window (APP-HOST.md §3). */
public enum class HostLifecycle {
    /** Window is visible and interactive (Android: resumed). */
    Active,

    /** Window is visible but not focused (multi-window, system dialog, PiP). */
    Inactive,

    /** Window is not visible (Android: stopped). */
    Background,
}

/** Memory trim urgency reported by the host platform (APP-HOST.md §3). */
public enum class MemoryPressure {
    /** Backgrounded or moderate pressure: drop optional off-screen caches. */
    Moderate,

    /** Running low on memory: drop all non-essential caches and dormant UI. */
    Critical,
}

/** Reading and layout direction of the host locale. */
public enum class LayoutDirection {
    /** Left-to-right layout direction. */
    Ltr,

    /** Right-to-left layout direction. */
    Rtl,
}

/** Declarative screen orientation preference requested by a mounted screen or overlay. */
public enum class OrientationLock {
    /** Defer to the system / user rotation preference. */
    Unspecified,

    /** Prefer portrait orientation. */
    Portrait,

    /** Prefer landscape orientation. */
    Landscape,

    /** Follow the device sensor in all orientations. */
    Sensor,
}

/** Permission grant status reported by an [AppHost]. */
public enum class PermissionStatus {
    /** The permission is granted. */
    Granted,

    /** The permission is denied, and the host may still prompt the user. */
    Denied,

    /** The permission was denied permanently (e.g. "Don't ask again" or policy). */
    PermanentlyDenied,
}

/**
 * Appearance and visibility request for a single system bar (status bar or navigation bar).
 *
 * @param darkIcons `true` for dark icons (light background), `false` for light icons (dark
 *   background), or `null` to inherit from lower layers or the host default.
 * @param visible Whether the bar should be visible (`false` requests immersive hide).
 */
public data class SystemBarStyle(
    val darkIcons: Boolean? = null,
    val visible: Boolean = true,
)

/**
 * Fully resolved declarative window state produced by [WindowController.state] from all currently
 * active registrations across screens and overlays.
 *
 * @param statusBar Resolved status bar icon contrast and visibility.
 * @param navigationBar Resolved navigation bar icon contrast and visibility.
 * @param keepScreenOn `true` if at least one active owner requests keeping the screen awake.
 * @param secure `true` if at least one active owner requests `FLAG_SECURE` / screenshot protection.
 * @param orientation Highest-priority active orientation lock, or [OrientationLock.Unspecified].
 */
public data class ResolvedWindowState(
    val statusBar: SystemBarStyle = SystemBarStyle(),
    val navigationBar: SystemBarStyle = SystemBarStyle(),
    val keepScreenOn: Boolean = false,
    val secure: Boolean = false,
    val orientation: OrientationLock = OrientationLock.Unspecified,
)

/**
 * Physical display or window corner radii in pixels, in logical start/end order
 * (NAVIGATION-MOTION.md §3).
 *
 * Used by spatial transitions (`MaterialPredictive`, `StackedCards`, container transforms) so a
 * shrinking screen morphs smoothly from the device's physical bezel corner radius without a
 * first-frame corner jump.
 *
 * @param topStart Top-start corner radius in pixels (top-left in LTR, top-right in RTL).
 * @param topEnd Top-end corner radius in pixels (top-right in LTR, top-left in RTL).
 * @param bottomEnd Bottom-end corner radius in pixels (bottom-right in LTR, bottom-left in RTL).
 * @param bottomStart Bottom-start corner radius in pixels (bottom-left in LTR, bottom-right in
 *   RTL).
 */
public data class DisplayCorners(
    val topStart: Float = 0f,
    val topEnd: Float = 0f,
    val bottomEnd: Float = 0f,
    val bottomStart: Float = 0f,
) {
    /** `true` when all four corner radii are zero or non-positive. */
    public val isZero: Boolean
        get() = topStart <= 0f && topEnd <= 0f && bottomEnd <= 0f && bottomStart <= 0f

    /** Standard constructors and constants for [DisplayCorners]. */
    public companion object {
        /** Zero radius on all four corners (square window or unknown display corners). */
        public val Zero: DisplayCorners = DisplayCorners()

        /** Creates a [DisplayCorners] with identical [radiusPx] on all four corners. */
        public fun uniform(radiusPx: Float): DisplayCorners =
            DisplayCorners(radiusPx, radiusPx, radiusPx, radiusPx)
    }
}

private val ZeroDisplayCornersRead: Read<DisplayCorners> =
    object : Read<DisplayCorners> {
        override val value: DisplayCorners
            get() = DisplayCorners.Zero

        override fun peek(): DisplayCorners = DisplayCorners.Zero
    }

/**
 * Reactive system configuration exposed by an [AppHost] (APP-HOST.md §3).
 *
 * Every property is a reactive [Read] backed by host signals, so live configuration changes (dark
 * mode toggle, font scale, locale, RTL, reduced motion, display corners) update only the bindings
 * that read them without recreating the Activity or remounting the UI tree.
 */
public interface SystemConfig {
    /** `true` when the system is currently in dark theme / night mode. */
    public val isDarkTheme: Read<Boolean>

    /** User text scaling factor (`1.0f` at default font size). */
    public val fontScale: Read<Float>

    /** Logical display density (pixels per dp). */
    public val density: Read<Float>

    /** Current host layout direction ([LayoutDirection.Ltr] or [LayoutDirection.Rtl]). */
    public val layoutDirection: Read<LayoutDirection>

    /** `true` when the user has disabled or minimized platform animations. */
    public val reducedMotion: Read<Boolean>

    /** Primary BCP-47 locale tag (for example, `"en-US"` or `"fa-IR"`). */
    public val localeTag: Read<String>

    /** Physical display or window corner radii in pixels (zero when square or unavailable). */
    public val displayCorners: Read<DisplayCorners>
        get() = ZeroDisplayCornersRead
}

/**
 * Axis-aligned rectangle in host window pixels used as a Picture-in-Picture source rect hint.
 *
 * @param left Left edge in window pixels.
 * @param top Top edge in window pixels.
 * @param right Right edge in window pixels.
 * @param bottom Bottom edge in window pixels.
 */
public data class PipRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    /** Width in pixels (`(right - left).coerceAtLeast(0)`). */
    public val width: Int
        get() = (right - left).coerceAtLeast(0)

    /** Height in pixels (`(bottom - top).coerceAtLeast(0)`). */
    public val height: Int
        get() = (bottom - top).coerceAtLeast(0)

    /** `true` when both width and height are strictly positive. */
    public val isValid: Boolean
        get() = right > left && bottom > top
}

/**
 * Platform-neutral interactive action exposed inside a Picture-in-Picture window.
 *
 * Kept strictly free of media-framework types so core modules remain independent of any media
 * library. Hosts map [iconName] (such as `"play"`, `"pause"`, `"skip_previous"`, `"skip_next"`) to
 * platform icons and route user taps back to [onTrigger].
 *
 * @param id Stable identifier unique within a [PipConfig.actions] list.
 * @param title Short user-visible action title.
 * @param contentDescription Accessibility description for the action button (defaults to [title]).
 * @param iconName Optional semantic icon identifier mapped by the host platform.
 * @param enabled Whether the action is currently interactive.
 * @param onTrigger Callback invoked on the UI thread when the user activates this PiP action.
 */
public data class PipAction(
    val id: String,
    val title: String,
    val contentDescription: String = title,
    val iconName: String? = null,
    val enabled: Boolean = true,
    val onTrigger: () -> Unit,
)

/**
 * Platform-neutral declarative Picture-in-Picture configuration registered with
 * [WindowController.registerPipConfig].
 *
 * @param enabled Whether entering Picture-in-Picture is currently permitted.
 * @param aspectRatioNumerator Preferred PiP aspect ratio numerator (e.g. content width).
 * @param aspectRatioDenominator Preferred PiP aspect ratio denominator (e.g. content height).
 * @param sourceRect Optional source rectangle in host window pixels for smooth enter/exit morphs.
 * @param autoEnterEnabled Whether leaving the activity (e.g. swipe home) should auto-enter PiP on
 *   supported OS versions (Android 12+ `setAutoEnterEnabled`).
 * @param seamlessResizeEnabled Whether seamless resize is enabled during PiP transitions.
 * @param actions Interactive actions shown inside the PiP window.
 */
public data class PipConfig(
    val enabled: Boolean = true,
    val aspectRatioNumerator: Int = 16,
    val aspectRatioDenominator: Int = 9,
    val sourceRect: PipRect? = null,
    val autoEnterEnabled: Boolean = true,
    val seamlessResizeEnabled: Boolean = true,
    val actions: List<PipAction> = emptyList(),
)

private val FalsePipRead: Read<Boolean> =
    object : Read<Boolean> {
        override val value: Boolean
            get() = false

        override fun peek(): Boolean = false
    }

private val FalseSplashRead: Read<Boolean> =
    object : Read<Boolean> {
        override val value: Boolean
            get() = false

        override fun peek(): Boolean = false
    }

private val NullPipConfigRead: Read<PipConfig?> =
    object : Read<PipConfig?> {
        override val value: PipConfig?
            get() = null

        override fun peek(): PipConfig? = null
    }

private val NoOpDisposable: Disposable = Disposable {}

/**
 * Declarative window state coordinator owned by an [AppHost] (APP-HOST.md §4).
 *
 * Screens and overlays register contributions scoped to their [Owner]; inactive/dormant owners
 * automatically suspend their contributions and disposed owners unregister cleanly.
 */
public interface WindowController {
    /** Reactive resolved window state derived from all active registrations. */
    public val state: Read<ResolvedWindowState>

    /** `true` while the host window is currently presented in Picture-in-Picture mode. */
    public val isInPictureInPicture: Read<Boolean>
        get() = FalsePipRead

    /** Reactive resolved [PipConfig] from the highest-priority active registration, or `null`. */
    public val pipConfig: Read<PipConfig?>
        get() = NullPipConfigRead

    /**
     * `true` while at least one active splash hold registered via [registerSplashHold] is still
     * keeping the launch splash screen up (SPLASH.md §4).
     *
     * Once all active holds become ready (observed after a reactive flush) or time out, this
     * latches permanently to `false` for the rest of the session.
     */
    public val isSplashHeld: Read<Boolean>
        get() = FalseSplashRead

    /**
     * `true` if at least one splash hold was registered on this window before the splash released
     * (used by hosts such as `CrowActivity` to decide whether to call `reportFullyDrawn()`).
     */
    public val hasSplashHold: Boolean
        get() = false

    /**
     * Registers status and navigation bar styles at priority [layer] (typically `0L` for base
     * screens and `LocalBackLayer.current?.order ?: 0L` inside overlays). Returns an unsubscribe
     * callback (also registered on [owner] cleanup when non-null).
     */
    public fun registerSystemBars(
        owner: Owner?,
        layer: Long = 0L,
        statusBar: () -> SystemBarStyle,
        navigationBar: () -> SystemBarStyle,
    ): () -> Unit

    /**
     * Registers a reference-counted keep-screen-on contribution. While [owner] is active and
     * [enabled] returns `true`, [ResolvedWindowState.keepScreenOn] stays `true`.
     */
    public fun registerKeepScreenOn(owner: Owner?, enabled: () -> Boolean): () -> Unit

    /**
     * Registers a reference-counted secure-window (`FLAG_SECURE`) contribution. While [owner] is
     * active and [enabled] returns `true`, [ResolvedWindowState.secure] stays `true`.
     */
    public fun registerSecure(owner: Owner?, enabled: () -> Boolean): () -> Unit

    /**
     * Registers a stack-aware orientation lock at priority [layer]. Highest active non-unspecified
     * lock wins.
     */
    public fun registerOrientation(
        owner: Owner?,
        layer: Long = 0L,
        lock: () -> OrientationLock,
    ): () -> Unit

    /**
     * Registers a stack-aware Picture-in-Picture configuration scoped to [owner] at priority
     * [layer]. Highest active registration returning a non-null [PipConfig] wins; automatically
     * unregisters on [owner] cleanup and when the returned [Disposable] is disposed.
     */
    public fun registerPipConfig(
        owner: Owner?,
        layer: Long = 0L,
        config: () -> PipConfig?,
    ): Disposable = NoOpDisposable

    /**
     * Requests that the host enter Picture-in-Picture mode using the current [pipConfig]. Returns
     * `true` if the host accepted the request, or `false` if PiP is unavailable or disabled.
     */
    public fun enterPictureInPicture(): Boolean = false

    /**
     * Registers an owner-scoped splash hold (SPLASH.md §4).
     *
     * While [until] returns `false` and [timeout] has not elapsed, [isSplashHeld] stays `true`. The
     * splash releases only when every active hold's [until] returns `true`, observed after a
     * reactive flush, so a hold that flips and mounts a screen with a second hold in the same flush
     * keeps the splash up. Disposing [owner] releases this hold; once the splash releases (or times
     * out), later calls are no-ops for the rest of the session.
     *
     * @param owner Ownership scope whose disposal releases this hold (or `null` for manual
     *   release).
     * @param timeout Maximum duration this hold may keep the splash up before releasing anyway.
     * @param until Signal-tracked predicate returning `true` once the startup work is ready.
     * @return An idempotent callback that releases this hold early.
     */
    public fun registerSplashHold(
        owner: Owner?,
        timeout: Duration = 3.seconds,
        until: () -> Boolean,
    ): () -> Unit = {}

    /**
     * `true` once every condition registered with [registerFullyDrawn] holds, and there is at least
     * one: the host reports the launch as fully drawn after the next frame it draws.
     */
    public val isFullyDrawn: Read<Boolean>
        get() = FalseSplashRead

    /**
     * Whether a [registerFullyDrawn] condition is registered. It then decides when the launch counts
     * as fully drawn, instead of the end of a splash hold.
     */
    public val hasFullyDrawnCondition: Boolean
        get() = false

    /**
     * Registers an owner-scoped condition for reporting the launch as fully drawn, without holding
     * the splash or the first frame. Disposing [owner] withdraws it.
     *
     * @param until Signal-tracked predicate returning `true` once the content that matters is shown.
     * @return An idempotent callback that withdraws the condition.
     */
    public fun registerFullyDrawn(owner: Owner?, until: () -> Boolean): () -> Unit = {}
}

/**
 * Pure-JVM reactive implementation of [WindowController] shared by Android and headless tests
 * (APP-HOST.md §4 & §9, SPLASH.md §4).
 *
 * Uses [Owner.active] so covered or dormant screens automatically drop their `SystemBars`,
 * `KeepScreenOn`, `SecureWindow`, `ScreenOrientation`, and Picture-in-Picture contributions without
 * unmounting, and coordinates one-shot, owner-scoped splash holds with per-hold timeouts.
 *
 * @param onEnterPictureInPicture Host callback invoked by [enterPictureInPicture].
 * @param scheduleSplashTimeout Schedules a one-shot delayed callback (in milliseconds) on the graph
 *   thread for a splash hold timeout, returning an idempotent cancellation callback.
 * @param onSplashTimeout Invoked when a splash hold expires due to its timeout (hosts log a
 *   debug-build warning).
 */
public class WindowStateModel(
    private val onEnterPictureInPicture: (PipConfig?) -> Boolean = { false },
    private val scheduleSplashTimeout: (delayMillis: Long, onTimeout: () -> Unit) -> () -> Unit =
        { _, _ ->
            {}
        },
    private val onSplashTimeout: (Duration) -> Unit = {},
) : WindowController {
    private var nextOrder = 0L
    private val version = signal(0)
    private val pipVersion = signal(0)
    private val pipModeSignal = externalSignal(false, Equality.Structural, Lane.Immediate)
    private val splashHeldSignal = externalSignal(false, Equality.Structural, Lane.Immediate)
    private var splashReleased: Boolean = false
    private var splashHoldRegistered: Boolean = false
    private var splashReleaseCheckScheduled: Boolean = false

    private class BarEntry(
        val owner: Owner?,
        val layer: Long,
        val order: Long,
        val statusBar: () -> SystemBarStyle,
        val navigationBar: () -> SystemBarStyle,
    )

    private class FlagEntry(
        val owner: Owner?,
        val enabled: () -> Boolean,
    )

    private class OrientationEntry(
        val owner: Owner?,
        val layer: Long,
        val order: Long,
        val lock: () -> OrientationLock,
    )

    private class PipEntry(
        val owner: Owner?,
        val layer: Long,
        val order: Long,
        val config: () -> PipConfig?,
    )

    private class SplashHoldEntry(
        val owner: Owner?,
        val timeout: Duration,
        val until: () -> Boolean,
    ) {
        var satisfied: Boolean = false
        var active: Boolean = true
        var disposeTracker: (() -> Unit)? = null
        var cancelTimeout: (() -> Unit)? = null
    }

    private val barEntries = ArrayList<BarEntry>()
    private val keepOnEntries = ArrayList<FlagEntry>()
    private val secureEntries = ArrayList<FlagEntry>()
    private val orientationEntries = ArrayList<OrientationEntry>()
    private val pipEntries = ArrayList<PipEntry>()
    private val splashHolds = ArrayList<SplashHoldEntry>()
    private val fullyDrawnEntries = ArrayList<FlagEntry>()
    private val fullyDrawnVersion = signal(0)

    override val isFullyDrawn: Read<Boolean> = derived {
        fullyDrawnVersion.value
        // Every condition is read, so each one is tracked whatever the others say.
        fullyDrawnEntries.isNotEmpty() && fullyDrawnEntries.count { it.enabled() } == fullyDrawnEntries.size
    }

    override val hasFullyDrawnCondition: Boolean
        get() = fullyDrawnEntries.isNotEmpty()

    override fun registerFullyDrawn(owner: Owner?, until: () -> Boolean): () -> Unit {
        if (owner != null && owner.isDisposed) return {}
        val entry = FlagEntry(owner, until)
        fullyDrawnEntries += entry
        bumpFullyDrawn()
        val remove: () -> Unit = {
            if (fullyDrawnEntries.remove(entry)) bumpFullyDrawn()
        }
        if (owner != null) runWithOwner(owner) { onCleanup(remove) }
        return remove
    }

    private fun bumpFullyDrawn() {
        untrack { fullyDrawnVersion.value = fullyDrawnVersion.peek() + 1 }
    }

    override val isInPictureInPicture: Read<Boolean>
        get() = pipModeSignal

    override val isSplashHeld: Read<Boolean>
        get() = splashHeldSignal

    override val hasSplashHold: Boolean
        get() = splashHoldRegistered

    override val pipConfig: Read<PipConfig?> = derived {
        pipVersion.value
        val activePip =
            pipEntries
                .filter { it.owner == null || (!it.owner.isDisposed && it.owner.active.value) }
                .sortedWith(compareBy<PipEntry>({ it.layer }, { it.order }))
        var resolved: PipConfig? = null
        for (i in activePip.indices.reversed()) {
            val candidate = activePip[i].config()
            if (candidate != null) {
                resolved = candidate
                break
            }
        }
        resolved
    }

    /** Updates [isInPictureInPicture] reactively when the host enters or exits PiP mode. */
    public fun setInPictureInPicture(inPip: Boolean) {
        pipModeSignal.value = inPip
    }

    override val state: Read<ResolvedWindowState> = derived {
        version.value
        val activeBars =
            barEntries
                .filter { it.owner == null || (!it.owner.isDisposed && it.owner.active.value) }
                .sortedWith(compareBy<BarEntry>({ it.layer }, { it.order }))

        val statusStyle = resolveBar(activeBars) { it.statusBar() }
        val navStyle = resolveBar(activeBars) { it.navigationBar() }

        val keepOn = keepOnEntries.any { entry ->
            (entry.owner == null || (!entry.owner.isDisposed && entry.owner.active.value)) &&
                entry.enabled()
        }
        val secure = secureEntries.any { entry ->
            (entry.owner == null || (!entry.owner.isDisposed && entry.owner.active.value)) &&
                entry.enabled()
        }

        val activeOrientations =
            orientationEntries
                .filter { it.owner == null || (!it.owner.isDisposed && it.owner.active.value) }
                .sortedWith(compareBy<OrientationEntry>({ it.layer }, { it.order }))
        var orientation = OrientationLock.Unspecified
        for (i in activeOrientations.indices.reversed()) {
            val candidate = activeOrientations[i].lock()
            if (candidate != OrientationLock.Unspecified) {
                orientation = candidate
                break
            }
        }

        ResolvedWindowState(
            statusBar = statusStyle,
            navigationBar = navStyle,
            keepScreenOn = keepOn,
            secure = secure,
            orientation = orientation,
        )
    }

    private inline fun resolveBar(
        activeSorted: List<BarEntry>,
        read: (BarEntry) -> SystemBarStyle,
    ): SystemBarStyle {
        if (activeSorted.isEmpty()) return SystemBarStyle()
        var darkIcons: Boolean? = null
        var visible = true
        var visibleSet = false
        for (i in activeSorted.indices.reversed()) {
            val style = read(activeSorted[i])
            if (!visibleSet) {
                visible = style.visible
                visibleSet = true
            }
            if (darkIcons == null && style.darkIcons != null) {
                darkIcons = style.darkIcons
            }
        }
        return SystemBarStyle(darkIcons = darkIcons, visible = visible)
    }

    override fun registerSystemBars(
        owner: Owner?,
        layer: Long,
        statusBar: () -> SystemBarStyle,
        navigationBar: () -> SystemBarStyle,
    ): () -> Unit {
        val entry = BarEntry(owner, layer, ++nextOrder, statusBar, navigationBar)
        barEntries += entry
        bump()
        val remove: () -> Unit = {
            if (barEntries.remove(entry)) bump()
        }
        if (owner != null) onCleanup(remove)
        return remove
    }

    override fun registerKeepScreenOn(owner: Owner?, enabled: () -> Boolean): () -> Unit {
        val entry = FlagEntry(owner, enabled)
        keepOnEntries += entry
        bump()
        val remove: () -> Unit = {
            if (keepOnEntries.remove(entry)) bump()
        }
        if (owner != null) onCleanup(remove)
        return remove
    }

    override fun registerSecure(owner: Owner?, enabled: () -> Boolean): () -> Unit {
        val entry = FlagEntry(owner, enabled)
        secureEntries += entry
        bump()
        val remove: () -> Unit = {
            if (secureEntries.remove(entry)) bump()
        }
        if (owner != null) onCleanup(remove)
        return remove
    }

    override fun registerOrientation(
        owner: Owner?,
        layer: Long,
        lock: () -> OrientationLock,
    ): () -> Unit {
        val entry = OrientationEntry(owner, layer, ++nextOrder, lock)
        orientationEntries += entry
        bump()
        val remove: () -> Unit = {
            if (orientationEntries.remove(entry)) bump()
        }
        if (owner != null) onCleanup(remove)
        return remove
    }

    override fun registerPipConfig(
        owner: Owner?,
        layer: Long,
        config: () -> PipConfig?,
    ): Disposable {
        val entry = PipEntry(owner, layer, ++nextOrder, config)
        pipEntries += entry
        bumpPip()
        val remove: () -> Unit = {
            if (pipEntries.remove(entry)) bumpPip()
        }
        if (owner != null && !owner.isDisposed) runWithOwner(owner) { onCleanup(remove) }
        return Disposable(remove)
    }

    override fun enterPictureInPicture(): Boolean {
        val cfg = untrack { pipConfig.value }
        if (cfg == null || !cfg.enabled) return false
        return onEnterPictureInPicture(cfg)
    }

    override fun registerSplashHold(
        owner: Owner?,
        timeout: Duration,
        until: () -> Boolean,
    ): () -> Unit {
        if (splashReleased) return {}
        if (owner != null && owner.isDisposed) return {}

        splashHoldRegistered = true
        val entry = SplashHoldEntry(owner, timeout, until)
        splashHolds += entry

        // Track `until` under a detached root so releasing/timing out/disposing immediately unlinks
        // every signal read by `until` with zero leaked subscribers.
        entry.disposeTracker = detachedRoot { dispose ->
            renderEffect({ entry.until() }) { ready, _ ->
                entry.satisfied = ready
                if (ready) {
                    scheduleSplashReleaseCheck()
                } else if (!splashReleased) {
                    splashHeldSignal.value = true
                }
            }
            dispose
        }

        if (!entry.satisfied && !splashReleased) {
            splashHeldSignal.value = true
        } else if (entry.satisfied) {
            scheduleSplashReleaseCheck()
        }

        if (!splashReleased && entry.active && timeout.isFinite()) {
            val delayMs = timeout.inWholeMilliseconds.coerceAtLeast(0L)
            entry.cancelTimeout =
                scheduleSplashTimeout(delayMs) {
                    onHoldTimeout(entry)
                }
        }

        val remove: () -> Unit = {
            removeSplashHold(entry)
        }
        if (owner != null && !owner.isDisposed) {
            runWithOwner(owner) { onCleanup(remove) }
        }
        return remove
    }

    /**
     * Permanently marks the splash screen as released for this session (one-shot).
     *
     * Called automatically once all registered holds are satisfied or time out, and by hosts after
     * the first frame draws without any hold so screens mounted later cannot re-engage
     * [isSplashHeld]. Cancels active timers and disposes all hold subscriptions immediately.
     */
    public fun releaseSplash() {
        if (splashReleased) return
        splashReleased = true
        splashReleaseCheckScheduled = false
        val remaining = splashHolds.toList()
        splashHolds.clear()
        for (entry in remaining) {
            entry.active = false
            entry.cancelTimeout?.invoke()
            entry.cancelTimeout = null
            entry.disposeTracker?.invoke()
            entry.disposeTracker = null
        }
        splashHeldSignal.value = false
    }

    private fun removeSplashHold(entry: SplashHoldEntry) {
        if (!entry.active) return
        entry.active = false
        entry.cancelTimeout?.invoke()
        entry.cancelTimeout = null
        entry.disposeTracker?.invoke()
        entry.disposeTracker = null
        splashHolds.remove(entry)
        if (!splashReleased) {
            scheduleSplashReleaseCheck()
        }
    }

    private fun onHoldTimeout(entry: SplashHoldEntry) {
        if (splashReleased || !entry.active) return
        if (entry.satisfied) {
            entry.cancelTimeout = null
            return
        }
        val readyNow =
            try {
                untrack { entry.until() }
            } catch (_: Throwable) {
                false
            }
        if (readyNow) {
            entry.satisfied = true
            entry.cancelTimeout = null
            scheduleSplashReleaseCheck()
            return
        }
        entry.active = false
        entry.cancelTimeout = null
        entry.disposeTracker?.invoke()
        entry.disposeTracker = null
        splashHolds.remove(entry)
        try {
            onSplashTimeout(entry.timeout)
        } finally {
            if (Reactivity.isFlushing) {
                scheduleSplashReleaseCheck()
            } else {
                evaluateSplashRelease()
            }
        }
    }

    private fun scheduleSplashReleaseCheck() {
        if (splashReleased || splashReleaseCheckScheduled) return
        splashReleaseCheckScheduled = true
        // Schedule with owner = null so disposing a hold's owner before the flush settles cannot
        // suppress the post-flush release evaluation.
        runWithOwner(null) {
            onSettled {
                splashReleaseCheckScheduled = false
                evaluateSplashRelease()
            }
        }
    }

    private fun evaluateSplashRelease() {
        if (splashReleased || !splashHoldRegistered) return
        val iter = splashHolds.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (!e.active || (e.owner != null && e.owner.isDisposed)) {
                e.active = false
                e.cancelTimeout?.invoke()
                e.cancelTimeout = null
                e.disposeTracker?.invoke()
                e.disposeTracker = null
                iter.remove()
            }
        }
        if (splashHolds.all { it.satisfied }) {
            releaseSplash()
        }
    }

    private fun bump() {
        untrack { version.value = version.peek() + 1 }
    }

    private fun bumpPip() {
        untrack { pipVersion.value = pipVersion.peek() + 1 }
    }
}

/**
 * Platform-free contract between a Crow UI tree and its host window/application (APP-HOST.md §3).
 *
 * Provided via [LocalAppHost] by `CrowActivity`, embedded `CrowView` fallbacks, and headless tests
 * in `crow-ui-test`. Subsystems (`crow-router`, `crow-image`, `crow-query`) and user code read
 * [LocalAppHost] instead of touching Android `Activity` APIs directly.
 */
public interface AppHost {
    /** Current window visibility/focus lifecycle state as a signal. */
    public val lifecycle: Read<HostLifecycle>

    /**
     * Reactive system configuration (dark mode, font scale, density, RTL, reduced motion, locale).
     */
    public val config: SystemConfig

    /**
     * Declarative window controller for system bars, keep-screen-on, secure window, orientation,
     * and PiP.
     */
    public val window: WindowController

    /** `true` while the host window is currently presented in Picture-in-Picture mode. */
    public val isInPictureInPicture: Read<Boolean>
        get() = window.isInPictureInPicture

    /**
     * Subscribes to incoming external deep-link URIs: the cold launch URI (delivered to every
     * handler that subscribes during the first mount, not only the first one), then warm
     * `onNewIntent` / OS open-URL events. Automatically unsubscribes on the
     * current [Owner]'s cleanup when called inside an owner; returns an explicit unsubscribe
     * handle.
     */
    public fun onDeepLink(handler: (uri: String) -> Unit): () -> Unit

    /**
     * Subscribes to host [MemoryPressure] notifications. Automatically unsubscribes on the current
     * [Owner]'s cleanup when called inside an owner; returns an explicit unsubscribe handle.
     */
    public fun onMemoryPressure(handler: (MemoryPressure) -> Unit): () -> Unit

    /** Checks the current grant status of a platform [permission] identifier. */
    public fun checkPermission(permission: String): PermissionStatus = PermissionStatus.Denied

    /**
     * Requests a platform [permission] from the user, delivering the resulting [PermissionStatus].
     */
    public fun requestPermission(permission: String, onResult: (PermissionStatus) -> Unit) {
        onResult(checkPermission(permission))
    }

    /**
     * Requests multiple platform [permissions] from the user, delivering a map from each requested
     * permission identifier to its resulting [PermissionStatus].
     *
     * Hosts with native batch permission prompts (such as Android's `Activity.requestPermissions`)
     * override this to present a single system flow; the default implementation requests each
     * distinct permission sequentially via [requestPermission].
     */
    public fun requestPermissions(
        permissions: List<String>,
        onResult: (Map<String, PermissionStatus>) -> Unit,
    ) {
        if (permissions.isEmpty()) {
            onResult(emptyMap())
            return
        }
        val unique = permissions.distinct()
        val results = LinkedHashMap<String, PermissionStatus>(unique.size)
        fun next(index: Int) {
            if (index >= unique.size) {
                onResult(results)
                return
            }
            val perm = unique[index]
            requestPermission(perm) { status ->
                results[perm] = status
                next(index + 1)
            }
        }
        next(0)
    }
}

/**
 * Context providing the active [AppHost] (`null` only when running raw signal graphs outside any UI
 * host).
 */
public val LocalAppHost: Context<AppHost?> = contextOf(null)

/**
 * Typed key for process-scoped capabilities attached to a [ProcessHost] (APP-PROCESS.md §3.1).
 *
 * Uses object identity rather than [name] equality so independent feature modules cannot collide
 * accidentally. Allows optional Android feature modules (`crow-notifications`, `crow-work`,
 * `crow-media`, `crow-widgets`, `crow-shortcuts`, `crow-biometrics`) to attach lazily initialized,
 * process-lifetime services to [ProcessHost] without adding dependencies to `crow-runtime` or
 * `crow-ui`.
 */
public class ProcessKey<T : Any>(public val name: String) {
    override fun toString(): String = "ProcessKey($name)"
}

/**
 * Platform-free contract for the running application process (APP-PROCESS.md §3).
 *
 * Outlives individual [AppHost] windows: created once when the OS boots the process (even for
 * background workers, services, receivers, widgets, or content providers with no UI attached) and
 * shared by every window in multi-window or warm-relaunch sessions.
 */
public interface ProcessHost {
    /** `true` in debuggable builds (Android: `ApplicationInfo.FLAG_DEBUGGABLE`). */
    public val isDebug: Boolean

    /**
     * `true` in the primary application process (`false` in secondary `android:process=":..."`
     * processes).
     */
    public val isMainProcess: Boolean

    /**
     * OS process identifier string (Android: `Application.getProcessName()`, or synthetic in
     * headless tests).
     */
    public val processName: String

    /**
     * Writable private application data directory path for durable local storage (Android:
     * `context.filesDir.absolutePath`), or `null` in ephemeral / in-memory hosts such as
     * `TestProcessHost`.
     */
    public val dataDir: String?
        get() = null

    /**
     * Reactive app-wide foreground state: `true` while at least one window/Activity of this process
     * is started/visible, `false` when the whole app is backgrounded (Crow's zero-AndroidX
     * equivalent of `ProcessLifecycleOwner`).
     */
    public val isForeground: Read<Boolean>

    /**
     * Process-lifetime reactive [Owner] for long-lived resources, `QueryClient`, `effect { }`
     * listeners watching [isForeground], and capability attachments. Explicitly disposed in
     * `TestProcessHost.close()` during JVM tests.
     */
    public val owner: Owner

    /**
     * Registers a process-wide memory-pressure listener (runs even when no Activity is alive).
     * Automatically unsubscribes on the caller's current [Owner] cleanup when called inside one,
     * and returns an explicit unsubscribe handle.
     */
    public fun onMemoryPressure(handler: (MemoryPressure) -> Unit): () -> Unit

    /**
     * Returns the process-scoped capability registered under [key], creating and caching it via
     * [create] (under [owner]) on first access. If the created instance implements [AutoCloseable],
     * it is closed automatically when [owner] is disposed (for example, in
     * `TestProcessHost.close()`). Implementations must be thread-safe so background workers and the
     * UI thread share one instance cleanly, and must not enter [owner] off the graph thread (the
     * reactive runtime is confined to it): created there, [create] runs without an owner, so a
     * capability whose creation builds reactive state (effects) must first be reached on the graph
     * thread.
     */
    public fun <T : Any> getOrPut(key: ProcessKey<T>, create: () -> T): T

    /** Returns the capability currently attached under [key], or `null` if not yet installed. */
    public fun <T : Any> get(key: ProcessKey<T>): T?
}

/**
 * Ambient [ProcessHost] provided automatically by `CrowActivity` when hosted in a `CrowApplication`
 * (`null` inside plain/legacy `android.app.Application` hosts).
 */
public val LocalProcessHost: Context<ProcessHost?> = contextOf(null)

/**
 * The [ProcessHost] of the enclosing `CrowApplication` or test/preview host, untracked.
 *
 * Call inside `@Ui` code at mount time when your screen or graph requires a [ProcessHost] without
 * null-checking [LocalProcessHost] (`LocalProcessHost.current`). Throws [IllegalStateException]
 * outside a host; read [LocalProcessHost] directly only for optional capabilities that must degrade
 * cleanly inside a plain Android `Application`.
 */
public fun processHost(): ProcessHost =
    untrack { LocalProcessHost.current }
        ?: throw IllegalStateException(
            "processHost() found no ProcessHost: use @CrowApp / CrowApplication, " +
                "or pass processHost = TestProcessHost() in tests"
        )
