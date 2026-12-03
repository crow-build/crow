package crow.runtime

import crow.signals.Read
import crow.signals.currentOwner
import crow.signals.externalSignal
import crow.signals.onCleanup

/**
 * Deterministic, controllable [AppHost] for pure-JVM and headless UI tests (installed automatically
 * by `headless` in `:crow-ui-test`) so JVM tests can drive lifecycle transitions, memory pressure,
 * live system configuration, deep links, runtime permissions, and inspect resolved declarative
 * window state with no Android device (APP-HOST.md §7).
 *
 * @param initialDarkTheme Initial value for [SystemConfig.isDarkTheme].
 * @param initialFontScale Initial value for [SystemConfig.fontScale].
 * @param initialDensity Initial value for [SystemConfig.density].
 * @param initialLayoutDirection Initial value for [SystemConfig.layoutDirection].
 * @param initialReducedMotion Initial value for [SystemConfig.reducedMotion].
 * @param initialLocaleTag Initial value for [SystemConfig.localeTag].
 * @param processHost Optional [ProcessHost] to receive forwarded permission prompt results via
 *   [reportPermissionResult].
 * @param splashTimeoutScheduler Optional timer scheduler driving `SplashHold(timeout = ...)`
 *   timeouts (e.g. a virtual clock in plain-JVM tests).
 */
public class TestAppHost(
    initialDarkTheme: Boolean = false,
    initialFontScale: Float = 1f,
    initialDensity: Float = 1f,
    initialLayoutDirection: LayoutDirection = LayoutDirection.Ltr,
    initialReducedMotion: Boolean = false,
    initialLocaleTag: String = "en-US",
    processHost: ProcessHost? = null,
    splashTimeoutScheduler: ((delayMillis: Long, onTimeout: () -> Unit) -> () -> Unit)? = null,
) : AppHost {
    private val lifecycleSignal = externalSignal(HostLifecycle.Active)
    private val darkSignal = externalSignal(initialDarkTheme)
    private val fontScaleSignal = externalSignal(initialFontScale)
    private val densitySignal = externalSignal(initialDensity)
    private val layoutDirSignal = externalSignal(initialLayoutDirection)
    private val reducedMotionSignal = externalSignal(initialReducedMotion)
    private val localeSignal = externalSignal(initialLocaleTag)
    private val displayCornersSignal = externalSignal(DisplayCorners.Zero)

    private val deepLinkListeners = ArrayList<(String) -> Unit>()
    private val memoryListeners = ArrayList<(MemoryPressure) -> Unit>()
    private var pendingColdDeepLink: String? = null
    private val permissions = LinkedHashMap<String, PermissionStatus>()
    private val permissionPromptResponses = LinkedHashMap<String, PermissionStatus>()
    private val pendingPermissionCallbacks = ArrayList<() -> Unit>()
    private var attachedProcessHost: ProcessHost? = processHost
    private var splashTimeoutScheduler: (delayMillis: Long, onTimeout: () -> Unit) -> () -> Unit =
        splashTimeoutScheduler ?: { _, _ -> {} }

    /**
     * Binds [host] so permission prompt results forward to [reportPermissionResult] on [host]. Pass
     * `null` to detach.
     */
    public fun attachProcessHost(host: ProcessHost?) {
        attachedProcessHost = host
    }

    /** Replaces the timer used by `SplashHold(timeout = ...)`, e.g. with a virtual clock. */
    public fun setSplashTimeoutScheduler(
        scheduler: (delayMillis: Long, onTimeout: () -> Unit) -> () -> Unit
    ) {
        this.splashTimeoutScheduler = scheduler
    }

    /**
     * When `true`, [requestPermission] and [requestPermissions] park their callbacks until
     * [flushPendingPermissionPrompts] is called, allowing tests to exercise coroutine cancellation
     * and in-flight prompt state deterministically.
     */
    public var deferPermissionPrompts: Boolean = false

    /** Number of permission prompts currently parked while [deferPermissionPrompts] is `true`. */
    public val pendingPermissionPromptCount: Int
        get() = pendingPermissionCallbacks.size

    /** Completes all parked permission prompts in FIFO order. */
    public fun flushPendingPermissionPrompts() {
        while (pendingPermissionCallbacks.isNotEmpty()) {
            pendingPermissionCallbacks.removeAt(0).invoke()
        }
    }

    private val windowModel =
        WindowStateModel(
            onEnterPictureInPicture = { cfg ->
                if (cfg != null && cfg.enabled) {
                    setInPictureInPicture(true)
                    true
                } else {
                    false
                }
            },
            scheduleSplashTimeout = { delayMillis, onTimeout ->
                splashTimeoutScheduler(delayMillis, onTimeout)
            },
        )

    override val lifecycle: Read<HostLifecycle>
        get() = lifecycleSignal

    override val window: WindowController
        get() = windowModel

    override val config: SystemConfig =
        object : SystemConfig {
            override val isDarkTheme: Read<Boolean>
                get() = darkSignal

            override val fontScale: Read<Float>
                get() = fontScaleSignal

            override val density: Read<Float>
                get() = densitySignal

            override val layoutDirection: Read<LayoutDirection>
                get() = layoutDirSignal

            override val reducedMotion: Read<Boolean>
                get() = reducedMotionSignal

            override val localeTag: Read<String>
                get() = localeSignal

            override val displayCorners: Read<DisplayCorners>
                get() = displayCornersSignal
        }

    /**
     * Current resolved declarative window state (`SystemBars`, `KeepScreenOn`, `SecureWindow`,
     * `ScreenOrientation`).
     */
    public val windowState: ResolvedWindowState
        get() = window.state.value

    /** Updates [WindowController.isInPictureInPicture] reactively for PiP UI testing. */
    public fun setInPictureInPicture(inPip: Boolean) {
        windowModel.setInPictureInPicture(inPip)
    }

    /** Returns the highest-priority active [PipConfig] registered on [window], or `null`. */
    public fun currentPipConfig(): PipConfig? = windowModel.pipConfig.value

    /** Updates [lifecycle] reactively. */
    public fun setLifecycle(next: HostLifecycle) {
        lifecycleSignal.value = next
    }

    /** Delivers a [MemoryPressure] event to all active subscribers. */
    public fun trimMemory(pressure: MemoryPressure) {
        for (listener in memoryListeners.toList()) listener(pressure)
    }

    /** Updates [SystemConfig.isDarkTheme] reactively. */
    public fun setDarkTheme(dark: Boolean) {
        darkSignal.value = dark
    }

    /** Updates [SystemConfig.fontScale] reactively. */
    public fun setFontScale(scale: Float) {
        fontScaleSignal.value = scale
    }

    /** Updates [SystemConfig.density] reactively. */
    public fun setDensity(density: Float) {
        densitySignal.value = density
    }

    /** Updates [SystemConfig.layoutDirection] reactively. */
    public fun setLayoutDirection(direction: LayoutDirection) {
        layoutDirSignal.value = direction
    }

    /** Updates [SystemConfig.reducedMotion] reactively. */
    public fun setReducedMotion(reduced: Boolean) {
        reducedMotionSignal.value = reduced
    }

    /** Updates [SystemConfig.localeTag] reactively. */
    public fun setLocaleTag(tag: String) {
        localeSignal.value = tag
    }

    /** Updates [SystemConfig.displayCorners] reactively. */
    public fun setDisplayCorners(corners: DisplayCorners) {
        displayCornersSignal.value = corners
    }

    /**
     * Delivers an incoming deep link URI (buffering it as the cold link if no listener is attached
     * yet).
     */
    public fun openDeepLink(uri: String) {
        if (deepLinkListeners.isEmpty()) {
            pendingColdDeepLink = uri
            return
        }
        for (listener in deepLinkListeners.toList()) listener(uri)
    }

    /**
     * Sets the current grant status of [permission] (and optionally what a future prompt returns).
     */
    public fun setPermission(
        permission: String,
        status: PermissionStatus,
        onPromptResult: PermissionStatus = status,
    ) {
        permissions[permission] = status
        permissionPromptResponses[permission] = onPromptResult
    }

    override fun onDeepLink(handler: (uri: String) -> Unit): () -> Unit {
        deepLinkListeners += handler
        val cold = pendingColdDeepLink
        if (cold != null) {
            pendingColdDeepLink = null
            handler(cold)
        }
        val remove: () -> Unit = { deepLinkListeners.remove(handler) }
        if (currentOwner() != null) onCleanup(remove)
        return remove
    }

    override fun onMemoryPressure(handler: (MemoryPressure) -> Unit): () -> Unit {
        memoryListeners += handler
        val remove: () -> Unit = { memoryListeners.remove(handler) }
        if (currentOwner() != null) onCleanup(remove)
        return remove
    }

    override fun checkPermission(permission: String): PermissionStatus =
        permissions[permission] ?: PermissionStatus.Denied

    override fun requestPermission(permission: String, onResult: (PermissionStatus) -> Unit) {
        val deliver = {
            val next = permissionPromptResponses[permission] ?: checkPermission(permission)
            permissions[permission] = next
            attachedProcessHost?.reportPermissionResult(mapOf(permission to next))
            onResult(next)
        }
        if (deferPermissionPrompts) {
            pendingPermissionCallbacks += deliver
        } else {
            deliver()
        }
    }

    override fun requestPermissions(
        permissions: List<String>,
        onResult: (Map<String, PermissionStatus>) -> Unit,
    ) {
        if (permissions.isEmpty()) {
            onResult(emptyMap())
            return
        }
        val unique = permissions.distinct()
        val deliver = {
            val map = LinkedHashMap<String, PermissionStatus>(unique.size)
            for (perm in unique) {
                val next = permissionPromptResponses[perm] ?: checkPermission(perm)
                this.permissions[perm] = next
                map[perm] = next
            }
            attachedProcessHost?.reportPermissionResult(map)
            onResult(map)
        }
        if (deferPermissionPrompts) {
            pendingPermissionCallbacks += deliver
        } else {
            deliver()
        }
    }
}
