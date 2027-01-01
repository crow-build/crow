package crow.ui.node

import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ShortcutManager
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.Animatable as AndroidAnimatable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.Rational
import android.view.SurfaceView
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.ImageView
import android.window.SplashScreenView
import crow.motion.Motion
import crow.runtime.AppHost
import crow.runtime.EXTRA_SHARE_TOKEN
import crow.runtime.EXTRA_SHORTCUT_ID
import crow.runtime.HostLifecycle
import crow.runtime.LayoutDirection
import crow.runtime.LocalAppHost
import crow.runtime.LocalProcessHost
import crow.runtime.MemoryPressure
import crow.runtime.OrientationLock
import crow.runtime.PermissionStatus
import crow.runtime.PipConfig
import crow.runtime.ProcessHost
import crow.runtime.ResolvedWindowState
import crow.runtime.SystemConfig
import crow.runtime.Ui
import crow.runtime.WindowController
import crow.runtime.WindowStateModel
import crow.runtime.deliverShareToken
import crow.runtime.reportPermissionResult
import crow.runtime.reportShortcutUsed
import crow.signals.Owner
import crow.signals.Read
import crow.signals.currentOwner
import crow.signals.detachedRoot
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.ui.ActivityResultRegistry
import crow.ui.LocalActivityResultRegistry
import crow.ui.SplashOverlayConfig
import crow.ui.SplashOverlayController
import crow.ui.SplashThemeConfig
import crow.ui.enableEdgeToEdge
import crow.ui.isLightBackgroundColor
import crow.ui.readSplashThemeConfig
import crow.ui.saveInstanceState
import crow.ui.setContent
import crow.ui.setSystemBarIcons
import java.time.Duration as JavaDuration
import java.time.Instant
import kotlin.time.Duration

/**
 * Pure-platform base `Activity` for Crow apps (APP-HOST.md §2 & §5), extending
 * `android.app.Activity` directly with zero AndroidX dependencies.
 *
 * Pre-wires every Android host responsibility out of the box:
 * - Installs [AndroidScheduler].
 * - Declarative, reactive splash screen (`SPLASH.md` §§2–4): holds via `crow.ui.SplashHold`
 *   (pre-draw on API 31+ checking one cached boolean, Crow overlay on API 26–30 fresh task-root
 *   launches), performs the zero-blank-frame API 31+ handover and AVD path, swaps API 26–30's
 *   `windowBackground` to a plain color once the overlay is up, and invokes [reportFullyDrawn] once
 *   on the first post-release draw only when at least one hold was registered.
 * - Edge-to-edge transparent system bars via [edgeToEdge] (default `true`).
 * - [CrowView] creation, `savedInstanceState` + encrypted vault save/restore, and vault deletion
 *   when `isFinishing`.
 * - Reactive [AppHost] provided via [LocalAppHost] (lifecycle, live `SystemConfig` signals on
 *   configuration changes, cold & warm deep links, `onTrimMemory` pressure, declarative
 *   `SystemBars` / `KeepScreenOn` / `SecureWindow` / `ScreenOrientation` / `SplashHold`, runtime
 *   permissions, and process-death-safe `activityResult` contracts).
 * - Pre-API 33 `onBackPressed` forwarding to `CrowView.handleBack()`.
 *
 * Most apps should annotate `@CrowApp @Ui fun App()` and let the `build.crow.app` Gradle plugin
 * generate a `CrowActivity` subclass and manifest entry automatically; subclass `CrowActivity`
 * directly only when you need custom Android `Activity` callbacks (such as Picture-in-Picture or
 * NFC).
 */
public abstract class CrowActivity : Activity() {
    /** Whether [enableEdgeToEdge] is called in [onCreate]. Defaults to `true`. */
    protected open val edgeToEdge: Boolean
        get() = true

    /** The mounted [CrowView] hosting [Content]. Initialized during [onCreate]. */
    protected lateinit var hostView: CrowView
        private set

    private lateinit var androidHost: AndroidAppHost
    private lateinit var resultRegistry: ActivityResultRegistry
    private var rootOwner: Owner? = null
    private var windowObserver: Owner? = null
    private var lastAppliedWindowState: ResolvedWindowState? = null
    private var currentPipConfig: PipConfig? = null
    private var lastAppliedPipKey: PipParamsKey? = null
    private var pipReceiver: BroadcastReceiver? = null
    private val consumedNotificationTapTokens = LinkedHashSet<String>()
    private val mainHandler: Handler by
        lazy(LazyThreadSafetyMode.NONE) {
            Handler(Looper.getMainLooper())
        }
    private val pendingSplashTimeouts = LinkedHashSet<Runnable>()
    private var splashHeldCached: Boolean = false
    private var splashPreDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var splashPostDrawListener: ViewTreeObserver.OnDrawListener? = null
    private var splashPostDrawRunnable: Runnable? = null
    private var fullyDrawnReported: Boolean = false
    private var fullyDrawnListener: ViewTreeObserver.OnDrawListener? = null
    private var splashOverlayHandlesHold: Boolean = false
    private var splashWindowBgSwapped: Boolean = false
    private var splashWindowBgSwapRunnable: Runnable? = null
    private var splashHandoverView: PlatformSplashView? = null
    private var splashHandoverDrawListener: ViewTreeObserver.OnDrawListener? = null
    private var splashHandoverRunnable: Runnable? = null
    private var splashAvdView: PlatformSplashView? = null
    private var splashAvdDelayRunnable: Runnable? = null
    internal var api31SplashListenerInstalled: Boolean = false
        private set

    private val splashIconLocScratch = IntArray(2)
    private val splashHostLocScratch = IntArray(2)
    private val pipBroadcastAction: String by
        lazy(LazyThreadSafetyMode.NONE) {
            "crow.ui.node.PIP_ACTION.${System.identityHashCode(this)}"
        }

    /** The [AppHost] bridged to this Activity and provided via [LocalAppHost]. */
    public val appHost: AppHost
        get() = androidHost

    /** Root `@Ui` content of this Activity. Invoked once during [onCreate]. */
    @Ui protected abstract fun Content()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AndroidScheduler.install()
        if (edgeToEdge) enableEdgeToEdge()
        val splashTheme = resolveSplashThemeConfig()
        val isFreshLaunch = savedInstanceState == null
        val isApi31Plus = Build.VERSION.SDK_INT >= 31
        val showApi26SplashOverlay =
            !isApi31Plus && isFreshLaunch && isTaskRoot && splashTheme != null
        if (splashTheme != null && isFreshLaunch && (isApi31Plus || isTaskRoot)) {
            // Keep bar icons matched to the splash background immediately after enableEdgeToEdge()
            // so light system mode + dark splash never flashes bar icons on frame 0.
            window?.setSystemBarIcons(dark = isLightBackgroundColor(splashTheme.backgroundColor))
        }
        if (!isApi31Plus && splashTheme != null && !showApi26SplashOverlay) {
            // Restored or in-task launch on API 26–30 shows no splash overlay; still swap away the
            // layer-list windowBackground so the logo never appears behind resize/rotation/IME.
            swapWindowBackgroundToPlainColor(splashTheme.backgroundColor)
        }
        warnIfMissingConfigChanges()

        @Suppress("DEPRECATION") // Platform Activity.startActivityForResult has zero AndroidX deps.
        resultRegistry = ActivityResultRegistry { intent, code ->
            startActivityForResult(intent, code)
        }
        resultRegistry.restoreState(savedInstanceState)

        val processHost = (application as? CrowApplication)?.processHost
        androidHost =
            AndroidAppHost(
                activity = this,
                onEnterPip = { cfg -> enterPictureInPictureInternal(cfg) },
                processHost = processHost,
                scheduleSplashTimeout = { delayMillis, onTimeout ->
                    val runnable =
                        object : Runnable {
                            override fun run() {
                                pendingSplashTimeouts.remove(this)
                                if (!isDestroyed) {
                                    onTimeout()
                                    flush()
                                }
                            }
                        }
                    pendingSplashTimeouts += runnable
                    mainHandler.postDelayed(runnable, delayMillis)
                    val cancel: () -> Unit = {
                        if (pendingSplashTimeouts.remove(runnable)) {
                            mainHandler.removeCallbacks(runnable)
                        }
                    }
                    cancel
                },
                onSplashTimeout = { timeout ->
                    val isDebug =
                        (applicationInfo.flags and
                            android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                    if (isDebug) {
                        Log.w(
                            "CrowActivity",
                            "SplashHold timed out after $timeout; releasing splash screen.",
                        )
                    }
                },
            )
        // A restored activity (rotation, resize, back from Recents after process death) or an
        // in-task launch on API 26–30 shows no system splash (SPLASH.md §2), and the one-shot hold
        // belongs only to the launch that had a splash.
        if (!isFreshLaunch || (!isApi31Plus && !isTaskRoot)) {
            androidHost.releaseSplash()
        }
        if (isApi31Plus && isFreshLaunch && splashTheme != null) {
            installApi31SplashExitListener(splashTheme)
        }
        savedInstanceState?.getStringArrayList(STATE_CONSUMED_TAP_TOKENS)?.let { restored ->
            consumedNotificationTapTokens.addAll(restored)
        }
        // Cold launch deep link only on fresh start (APP-HOST.md decision #4: process-death restore
        // keeps the restored back stack instead of replaying the original launch URI), except for
        // notification taps carrying an unconsumed one-time token (SYSTEM.md §1). A shortcut launch
        // is live only on a fresh start that isn't a Recents replay (SHORTCUTS.md §4.2): a restore
        // hands back the intent this activity already handled, so neither its route nor its usage
        // is replayed.
        val initialUri = intent?.dataString
        val tapToken =
            intent?.getStringExtra(EXTRA_NOTIFICATION_TAP_TOKEN)?.takeIf { it.isNotBlank() }
        val shortcutId = intent?.getStringExtra(EXTRA_SHORTCUT_ID)?.takeIf { it.isNotBlank() }
        val fromHistory = ((intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        val shareToken = intent?.getStringExtra(EXTRA_SHARE_TOKEN)?.takeIf { it.isNotBlank() }
        if (shareToken != null && !fromHistory && savedInstanceState == null) {
            processHost?.deliverShareToken(shareToken)
        }
        val liveShortcut = shortcutId != null && !fromHistory && savedInstanceState == null
        if (liveShortcut && shortcutId != null) {
            reportShortcutUsage(processHost, shortcutId)
        }
        if (initialUri != null) {
            val shouldDeliver =
                when {
                    tapToken != null -> markNotificationTapTokenConsumed(tapToken)
                    shortcutId != null -> liveShortcut
                    savedInstanceState == null -> true
                    else -> false
                }
            if (shouldDeliver) {
                androidHost.setInitialDeepLink(initialUri)
            }
        }

        hostView = CrowView(this)
        setContentView(hostView)

        var lastApplied: ResolvedWindowState? = null
        windowObserver = detachedRoot {
            renderEffect({ androidHost.window.state.value }) { state, _ ->
                applyWindowState(state, lastApplied)
                lastApplied = state
                lastAppliedWindowState = state
            }
            renderEffect({ androidHost.window.pipConfig.value }) { pip, _ ->
                applyPipConfig(pip)
            }
            renderEffect({ androidHost.window.isSplashHeld.value }) { held, _ ->
                onSplashHeldChanged(held)
            }
            renderEffect({ androidHost.window.isFullyDrawn.value }) { ready, _ ->
                if (ready) reportFullyDrawnAfterNextFrame()
            }
            currentOwner()!!
        }

        rootOwner =
            hostView.setContent(savedInstanceState, androidHost) {
                LocalProcessHost(processHost) {
                    LocalActivityResultRegistry(resultRegistry) {
                        Content()
                    }
                }
            }

        if (showApi26SplashOverlay) {
            splashOverlayHandlesHold = true
            attachApi26SplashOverlay(splashTheme)
        }

        // Sync cached splash hold immediately after mounting Content() so any pre-draw pass
        // running before onStart()'s flush already sees a hold registered at mount.
        onSplashHeldChanged(androidHost.window.isSplashHeld.peek())
        armSplashPostDrawListener()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Window.getInsetsController() can be null during onCreate/onStart before the window
        // attaches; re-apply the current SystemBars style now so bar icons never stay stuck on
        // the theme's starting-window polarity (for example on a Recents restore without splash).
        lastAppliedWindowState?.let(::applySystemBars)
    }

    override fun onStart() {
        // Wake the screen before super.onStart() reports the app in the foreground, so its effects
        // run on that change instead of resuming late with it already folded in.
        rootOwner?.setActive(true)
        super.onStart()
        androidHost.setLifecycle(HostLifecycle.Inactive)
        flush()
    }

    override fun onResume() {
        super.onResume()
        androidHost.setLifecycle(HostLifecycle.Active)
        androidHost.refreshReducedMotion()
        flush()
    }

    override fun onPause() {
        androidHost.setLifecycle(HostLifecycle.Inactive)
        flush()
        super.onPause()
    }

    override fun onStop() {
        androidHost.setLifecycle(HostLifecycle.Background)
        // super.onStop() reports the app in the background (ProcessHost.isForeground); flush while
        // the screen is still active so effects that react to leaving (hiding revealed secrets,
        // saving drafts) run now, then pause the screen's animations, clocks and effects.
        super.onStop()
        flush()
        rootOwner?.setActive(false)
        flush()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) setIntent(intent)
        if (intent == null) return
        val fromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        val shareToken = intent.getStringExtra(EXTRA_SHARE_TOKEN)?.takeIf { it.isNotBlank() }
        if (shareToken != null) {
            if (!fromHistory) {
                (application as? CrowApplication)?.processHost?.deliverShareToken(shareToken)
                flush()
            }
            return
        }
        val shortcutId = intent.getStringExtra(EXTRA_SHORTCUT_ID)?.takeIf { it.isNotBlank() }
        if (shortcutId != null && fromHistory) return
        if (shortcutId != null) {
            reportShortcutUsage((application as? CrowApplication)?.processHost, shortcutId)
        }
        val uri = intent.dataString ?: return
        val tapToken =
            intent.getStringExtra(EXTRA_NOTIFICATION_TAP_TOKEN)?.takeIf { it.isNotBlank() }
        if (tapToken != null && !markNotificationTapTokenConsumed(tapToken)) return
        androidHost.dispatchDeepLink(uri)
        flush()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        finishSplashExitOnConfigChange()
        if (splashWindowBgSwapped && Build.VERSION.SDK_INT < 31) {
            resolveSplashThemeConfig()?.let { updated ->
                swapWindowBackgroundToPlainColor(updated.backgroundColor)
            }
        }
        val wasDark = androidHost.config.isDarkTheme.peek()
        androidHost.updateConfiguration(newConfig)
        // A live light/dark switch: bars no screen styles follow the new theme, as a recreated
        // activity's would. Declared SystemBars keep their own contrast.
        if (androidHost.config.isDarkTheme.peek() != wasDark) {
            applySystemBars(lastAppliedWindowState ?: ResolvedWindowState())
        }
        flush()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        val pressure =
            when {
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> MemoryPressure.Critical
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE ||
                    level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> MemoryPressure.Moderate
                else -> null
            }
        if (pressure != null) {
            androidHost.dispatchMemoryPressure(pressure)
            flush()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::hostView.isInitialized) hostView.saveInstanceState(outState)
        if (::resultRegistry.isInitialized) resultRegistry.saveState(outState)
        if (consumedNotificationTapTokens.isNotEmpty()) {
            outState.putStringArrayList(
                STATE_CONSUMED_TAP_TOKENS,
                ArrayList(consumedNotificationTapTokens),
            )
        }
    }

    @Deprecated("Forwarding back to Crow on APIs without OnBackInvokedCallback")
    override fun onBackPressed() {
        if (
            ::hostView.isInitialized && hostView.dispatchBackWithOrigin(crow.ui.ChangeOrigin.Person)
        )
            return
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        if (
            ::androidHost.isInitialized &&
                androidHost.dispatchPermissionResult(requestCode, permissions, grantResults)
        ) {
            flush()
            return
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    @Deprecated("Platform Activity result forwarding for process-death-safe activityResult()")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (
            ::resultRegistry.isInitialized &&
                resultRegistry.dispatchResult(requestCode, resultCode, data)
        ) {
            flush()
            return
        }
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Pre-API 31 devices lack PictureInPictureParams.Builder.setAutoEnterEnabled(true).
        if (Build.VERSION.SDK_INT < 31 && !isInPictureInPictureMode) {
            val cfg = currentPipConfig
            if (cfg != null && cfg.enabled && cfg.autoEnterEnabled) {
                enterPictureInPictureInternal(cfg)
            }
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (::androidHost.isInitialized) {
            androidHost.setInPictureInPicture(isInPictureInPictureMode)
            androidHost.updateConfiguration(newConfig)
            flush()
        }
    }

    @Deprecated(
        "Platform callback forwarded to isInPictureInPicture signal on pre-API 26/test callers"
    )
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        @Suppress("DEPRECATION") super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        if (::androidHost.isInitialized) {
            androidHost.setInPictureInPicture(isInPictureInPictureMode)
            flush()
        }
    }

    override fun onDestroy() {
        cleanupSplashListeners()
        unregisterPipReceiver()
        windowObserver?.dispose()
        windowObserver = null
        rootOwner?.dispose()
        rootOwner = null
        if (isFinishing && ::hostView.isInitialized) {
            crow.ui.Vault.deleteHostVault(hostView)
        }
        super.onDestroy()
    }

    internal open fun resolveSplashThemeConfig(): SplashThemeConfig? = readSplashThemeConfig(this)

    private fun onSplashHeldChanged(held: Boolean) {
        val wasHeld = splashHeldCached
        splashHeldCached = held
        if (held) {
            if (!splashOverlayHandlesHold) {
                installSplashPreDrawListener()
            }
        } else if (wasHeld && ::hostView.isInitialized) {
            // Wake the next draw traversal once the hold releases so onPreDraw() can return true
            // (API 31+) and the first post-release frame draws promptly.
            hostView.invalidate()
        }
    }

    private fun attachApi26SplashOverlay(themeConfig: SplashThemeConfig) {
        val env = hostView.uiEnv ?: return
        val iconDrawable =
            if (themeConfig.iconResId != 0) {
                runCatching { getDrawable(themeConfig.iconResId)?.mutate() }.getOrNull()
            } else {
                null
            }
        val controller =
            SplashOverlayController(
                host = hostView,
                env = env,
                appHost = androidHost,
                config =
                    SplashOverlayConfig(
                        backgroundColor = themeConfig.backgroundColor,
                        icon = iconDrawable,
                        iconBackgroundColor = themeConfig.iconBackgroundColor,
                        iconVisiblePx = null,
                        onFirstFrameDrawn = {
                            scheduleApi26WindowBackgroundSwap(themeConfig.backgroundColor)
                        },
                    ),
                startInHandover = false,
            )
        hostView.attachSplashController(controller)
    }

    private fun scheduleApi26WindowBackgroundSwap(backgroundColor: Int) {
        if (splashWindowBgSwapped || splashWindowBgSwapRunnable != null || isDestroyed) return
        val runnable = Runnable {
            splashWindowBgSwapRunnable = null
            if (!isDestroyed) swapWindowBackgroundToPlainColor(backgroundColor)
        }
        splashWindowBgSwapRunnable = runnable
        mainHandler.postAtFrontOfQueue(runnable)
    }

    private fun swapWindowBackgroundToPlainColor(backgroundColor: Int) {
        splashWindowBgSwapped = true
        window?.setBackgroundDrawable(ColorDrawable(backgroundColor))
    }

    @android.annotation.TargetApi(31)
    private fun installApi31SplashExitListener(themeConfig: SplashThemeConfig) {
        runCatching {
            splashScreen.setOnExitAnimationListener { splashScreenView ->
                handleApi31SplashExit(AndroidPlatformSplashView(splashScreenView), themeConfig)
            }
            api31SplashListenerInstalled = true
        }
    }

    internal fun handleApi31SplashExit(
        splashView: PlatformSplashView,
        themeConfig: SplashThemeConfig,
    ) {
        if (isDestroyed || isFinishing || !::hostView.isInitialized) {
            runCatching { splashView.remove() }
            return
        }
        val iconView = splashView.iconView
        val animDuration = splashView.iconAnimationDuration
        val hasAnimDuration =
            animDuration != null && !animDuration.isZero && !animDuration.isNegative
        val viewIconDrawable = iconView?.background ?: (iconView as? ImageView)?.drawable
        val isAnimatedIcon =
            iconView != null &&
                (hasAnimDuration ||
                    iconView is SurfaceView ||
                    viewIconDrawable is AndroidAnimatable)

        if (isAnimatedIcon) {
            handleApi31AnimatedSplashExit(splashView, animDuration)
            return
        }

        val env = hostView.uiEnv
        if (env == null) {
            runCatching { splashView.remove() }
            return
        }

        val hasVisibleIcon =
            iconView != null &&
                iconView.visibility == View.VISIBLE &&
                iconView.width > 0 &&
                iconView.height > 0 &&
                viewIconDrawable != null

        val iconVisiblePx: Rect?
        val iconDrawable: android.graphics.drawable.Drawable?
        val iconBgColor: Int?
        if (hasVisibleIcon) {
            iconView.getLocationInWindow(splashIconLocScratch)
            hostView.getLocationInWindow(splashHostLocScratch)
            val left = splashIconLocScratch[0] - splashHostLocScratch[0]
            val top = splashIconLocScratch[1] - splashHostLocScratch[1]
            iconVisiblePx = Rect(left, top, left + iconView.width, top + iconView.height)
            iconDrawable =
                if (themeConfig.iconResId != 0) {
                    runCatching { getDrawable(themeConfig.iconResId)?.mutate() }.getOrNull()
                } else {
                    null
                } ?: viewIconDrawable.constantState?.newDrawable(resources)?.mutate()
            iconBgColor = if (iconDrawable != null) themeConfig.iconBackgroundColor else null
        } else {
            // Solid-color splash (missing or empty iconView): fade background only, never add an
            // icon.
            iconVisiblePx = null
            iconDrawable = null
            iconBgColor = null
        }

        val controller =
            SplashOverlayController(
                host = hostView,
                env = env,
                appHost = androidHost,
                config =
                    SplashOverlayConfig(
                        backgroundColor = themeConfig.backgroundColor,
                        icon = iconDrawable,
                        iconBackgroundColor = iconBgColor,
                        iconVisiblePx = iconVisiblePx,
                    ),
                startInHandover = true,
            )
        hostView.attachSplashController(controller)
        splashHandoverView = splashView
        flush()
        hostView.invalidate()

        // Remove SplashScreenView only after CrowView has drawn one frame with our identical
        // overlay underneath at t = 0, guaranteeing zero blank frames (SPLASH.md §3).
        var drawn = false
        val listener =
            object : ViewTreeObserver.OnDrawListener {
                override fun onDraw() {
                    if (drawn) return
                    drawn = true
                    val complete = Runnable {
                        splashHandoverRunnable = null
                        removeSplashHandoverDrawListener()
                        val view = splashHandoverView
                        splashHandoverView = null
                        if (view != null) runCatching { view.remove() }
                        if (!isDestroyed) controller.completeHandover()
                    }
                    splashHandoverRunnable = complete
                    if (hostView.isAttachedToWindow) {
                        hostView.postOnAnimation(complete)
                    } else {
                        mainHandler.postAtFrontOfQueue(complete)
                    }
                }
            }
        splashHandoverDrawListener = listener
        hostView.viewTreeObserver.addOnDrawListener(listener)
    }

    private fun handleApi31AnimatedSplashExit(
        splashView: PlatformSplashView,
        animDuration: JavaDuration?,
    ) {
        val reducedMotion = androidHost.config.reducedMotion.peek() || Motion.timeScale <= 0f
        val remainingMs =
            if (
                reducedMotion ||
                    animDuration == null ||
                    animDuration.isZero ||
                    animDuration.isNegative
            ) {
                0L
            } else {
                val totalMs = animDuration.toMillis().coerceAtLeast(0L)
                val start = splashView.iconAnimationStart
                if (start != null) {
                    val elapsedMs = JavaDuration.between(start, Instant.now()).toMillis()
                    (totalMs - elapsedMs).coerceIn(0L, totalMs)
                } else {
                    totalMs
                }
            }
        val fadeDurationMs = if (reducedMotion) SPLASH_AVD_REDUCED_FADE_MS else SPLASH_AVD_FADE_MS
        splashAvdView = splashView
        val startFade = Runnable {
            splashAvdDelayRunnable = null
            val view = splashAvdView ?: return@Runnable
            if (isDestroyed || isFinishing) {
                finishActiveAvdSplashImmediately()
                return@Runnable
            }
            view.fadeOut(fadeDurationMs) { finishActiveAvdSplashImmediately() }
        }
        if (remainingMs > 0L) {
            splashAvdDelayRunnable = startFade
            mainHandler.postDelayed(startFade, remainingMs)
        } else {
            startFade.run()
        }
    }

    private fun finishActiveAvdSplashImmediately() {
        splashAvdDelayRunnable?.let { runnable ->
            mainHandler.removeCallbacks(runnable)
            splashAvdDelayRunnable = null
        }
        val view = splashAvdView ?: return
        splashAvdView = null
        view.cancelFade()
        runCatching { view.remove() }
    }

    private fun finishPendingHandoverImmediately() {
        removeSplashHandoverDrawListener()
        splashHandoverRunnable?.let { runnable ->
            if (::hostView.isInitialized) hostView.removeCallbacks(runnable)
            mainHandler.removeCallbacks(runnable)
            splashHandoverRunnable = null
        }
        val view = splashHandoverView ?: return
        splashHandoverView = null
        runCatching { view.remove() }
    }

    private fun removeSplashHandoverDrawListener() {
        val listener = splashHandoverDrawListener ?: return
        splashHandoverDrawListener = null
        if (::hostView.isInitialized) {
            val vto = hostView.viewTreeObserver
            if (vto.isAlive) vto.removeOnDrawListener(listener)
        }
    }

    private fun finishSplashExitOnConfigChange() {
        finishPendingHandoverImmediately()
        finishActiveAvdSplashImmediately()
        if (::hostView.isInitialized) {
            hostView.splashController?.onConfigurationChanged()
        }
    }

    private fun installSplashPreDrawListener() {
        if (splashPreDrawListener != null || !::hostView.isInitialized) return
        // Checks only the cached boolean each frame while `until` itself is signal-tracked in
        // WindowStateModel (zero per-frame allocation).
        val listener =
            object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (splashHeldCached) return false
                    val currentVto = hostView.viewTreeObserver
                    if (currentVto.isAlive) currentVto.removeOnPreDrawListener(this)
                    if (splashPreDrawListener === this) splashPreDrawListener = null
                    return true
                }
            }
        splashPreDrawListener = listener
        hostView.viewTreeObserver.addOnPreDrawListener(listener)
    }

    private fun armSplashPostDrawListener() {
        if (splashPostDrawListener != null || !::hostView.isInitialized) return
        var triggered = false
        val listener =
            object : ViewTreeObserver.OnDrawListener {
                override fun onDraw() {
                    if (triggered || splashHeldCached) return
                    triggered = true
                    // Cannot remove an OnDrawListener synchronously inside onDraw(); post at front
                    // of
                    // queue so removal and reportFullyDrawn() run immediately after this frame
                    // draws.
                    val runnable = Runnable {
                        splashPostDrawRunnable = null
                        removeSplashPostDrawListener()
                        if (!isDestroyed && ::androidHost.isInitialized) {
                            androidHost.releaseSplash()
                            val window = androidHost.window
                            // A ReportFullyDrawn condition reports in its own time.
                            if (window.hasSplashHold && !window.hasFullyDrawnCondition) {
                                reportFullyDrawnOnce()
                            }
                        }
                    }
                    splashPostDrawRunnable = runnable
                    mainHandler.postAtFrontOfQueue(runnable)
                }
            }
        splashPostDrawListener = listener
        hostView.viewTreeObserver.addOnDrawListener(listener)
    }

    private fun reportFullyDrawnOnce() {
        if (fullyDrawnReported) return
        fullyDrawnReported = true
        runCatching { reportFullyDrawn() }
    }

    /**
     * Reports right after the first frame that is drawn from now on and not hidden by the splash.
     */
    private fun reportFullyDrawnAfterNextFrame() {
        if (fullyDrawnReported || fullyDrawnListener != null || !::hostView.isInitialized) return
        var drawn = false
        val listener =
            object : ViewTreeObserver.OnDrawListener {
                override fun onDraw() {
                    if (drawn || splashHeldCached) return
                    drawn = true
                    // An OnDrawListener can't be removed from inside onDraw.
                    mainHandler.postAtFrontOfQueue {
                        removeFullyDrawnListener()
                        // The condition may have been withdrawn or turned false since.
                        if (!isDestroyed && androidHost.window.isFullyDrawn.peek())
                            reportFullyDrawnOnce()
                    }
                }
            }
        fullyDrawnListener = listener
        hostView.viewTreeObserver.addOnDrawListener(listener)
        hostView.invalidate()
    }

    private fun removeFullyDrawnListener() {
        val listener = fullyDrawnListener ?: return
        fullyDrawnListener = null
        if (::hostView.isInitialized) {
            val vto = hostView.viewTreeObserver
            if (vto.isAlive) vto.removeOnDrawListener(listener)
        }
    }

    private fun removeSplashPostDrawListener() {
        val listener = splashPostDrawListener ?: return
        splashPostDrawListener = null
        if (::hostView.isInitialized) {
            val currentVto = hostView.viewTreeObserver
            if (currentVto.isAlive) currentVto.removeOnDrawListener(listener)
        }
    }

    private fun cleanupSplashListeners() {
        removeFullyDrawnListener()
        finishPendingHandoverImmediately()
        finishActiveAvdSplashImmediately()
        splashWindowBgSwapRunnable?.let { runnable ->
            mainHandler.removeCallbacks(runnable)
            splashWindowBgSwapRunnable = null
        }
        if (::hostView.isInitialized) {
            hostView.splashController?.finishExit()
        }
        splashPreDrawListener?.let { listener ->
            if (::hostView.isInitialized) {
                val currentVto = hostView.viewTreeObserver
                if (currentVto.isAlive) currentVto.removeOnPreDrawListener(listener)
            }
            splashPreDrawListener = null
        }
        removeSplashPostDrawListener()
        splashPostDrawRunnable?.let { runnable ->
            mainHandler.removeCallbacks(runnable)
            splashPostDrawRunnable = null
        }
        for (runnable in pendingSplashTimeouts) {
            mainHandler.removeCallbacks(runnable)
        }
        pendingSplashTimeouts.clear()
    }

    private fun applyPipConfig(config: PipConfig?) {
        currentPipConfig = config
        if (config != null && config.enabled && config.actions.isNotEmpty()) {
            ensurePipReceiverRegistered()
        } else {
            unregisterPipReceiver()
        }
        val key = config?.let(::PipParamsKey)
        if (key == lastAppliedPipKey) return
        lastAppliedPipKey = key
        val params = buildPipParams(config) ?: return
        runCatching { setPictureInPictureParams(params) }
    }

    private fun enterPictureInPictureInternal(config: PipConfig?): Boolean {
        if (config == null || !config.enabled) return false
        currentPipConfig = config
        if (config.actions.isNotEmpty()) ensurePipReceiverRegistered()
        val params = buildPipParams(config) ?: return false
        return runCatching { enterPictureInPictureMode(params) }.getOrDefault(false)
    }

    private fun buildPipParams(config: PipConfig?): PictureInPictureParams? {
        if (
            !runCatching {
                    packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
                }
                .getOrDefault(false)
        ) {
            return null
        }
        val builder = PictureInPictureParams.Builder()
        if (config == null || !config.enabled) {
            builder.setActions(emptyList())
            if (Build.VERSION.SDK_INT >= 31) {
                builder.setAutoEnterEnabled(false)
            }
            return builder.build()
        }
        builder.setAspectRatio(
            clampPipAspectRatio(config.aspectRatioNumerator, config.aspectRatioDenominator)
        )
        config.sourceRect
            ?.takeIf { it.isValid }
            ?.let { r ->
                builder.setSourceRectHint(Rect(r.left, r.top, r.right, r.bottom))
            }
        val remoteActions =
            config.actions.mapIndexed { index, action ->
                val intent =
                    Intent(pipBroadcastAction)
                        .setPackage(packageName)
                        .putExtra(EXTRA_PIP_ACTION_ID, action.id)
                val pending =
                    PendingIntent.getBroadcast(
                        this,
                        index,
                        intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                RemoteAction(
                        Icon.createWithResource(this, resolvePipIconRes(action.iconName)),
                        action.title,
                        action.contentDescription,
                        pending,
                    )
                    .apply {
                        isEnabled = action.enabled
                    }
            }
        builder.setActions(remoteActions)
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setAutoEnterEnabled(config.autoEnterEnabled)
            builder.setSeamlessResizeEnabled(config.seamlessResizeEnabled)
        }
        return builder.build()
    }

    private fun ensurePipReceiverRegistered() {
        if (pipReceiver != null) return
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val actionId = intent?.getStringExtra(EXTRA_PIP_ACTION_ID) ?: return
                    val action =
                        currentPipConfig?.actions?.firstOrNull { it.id == actionId } ?: return
                    if (action.enabled) {
                        action.onTrigger()
                        flush()
                    }
                }
            }
        val filter = IntentFilter(pipBroadcastAction)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(receiver, filter)
        }
        pipReceiver = receiver
    }

    private fun unregisterPipReceiver() {
        val receiver = pipReceiver ?: return
        pipReceiver = null
        runCatching { unregisterReceiver(receiver) }
    }

    private data class PipActionKey(
        val id: String,
        val title: String,
        val contentDescription: String,
        val iconName: String?,
        val enabled: Boolean,
    )

    private data class PipParamsKey(
        val enabled: Boolean,
        val aspectRatioNumerator: Int,
        val aspectRatioDenominator: Int,
        val sourceRect: crow.runtime.PipRect?,
        val autoEnterEnabled: Boolean,
        val seamlessResizeEnabled: Boolean,
        val actions: List<PipActionKey>,
    ) {
        constructor(
            config: PipConfig
        ) : this(
            enabled = config.enabled,
            aspectRatioNumerator = config.aspectRatioNumerator,
            aspectRatioDenominator = config.aspectRatioDenominator,
            sourceRect = config.sourceRect,
            autoEnterEnabled = config.autoEnterEnabled,
            seamlessResizeEnabled = config.seamlessResizeEnabled,
            actions =
                config.actions.map {
                    PipActionKey(it.id, it.title, it.contentDescription, it.iconName, it.enabled)
                },
        )
    }

    private fun reportShortcutUsage(processHost: ProcessHost?, shortcutId: String) {
        val handled = processHost?.reportShortcutUsed(shortcutId) == true
        if (!handled) {
            try {
                getSystemService(ShortcutManager::class.java)?.reportShortcutUsed(shortcutId)
            } catch (_: Throwable) {
                // Best-effort reporting; shortcut launch delivery must never fail.
            }
        }
    }

    private fun markNotificationTapTokenConsumed(token: String): Boolean {
        if (!consumedNotificationTapTokens.add(token)) return false
        while (consumedNotificationTapTokens.size > MAX_CONSUMED_TAP_TOKENS) {
            val oldest = consumedNotificationTapTokens.iterator().next()
            consumedNotificationTapTokens.remove(oldest)
        }
        return true
    }

    private companion object {
        const val EXTRA_PIP_ACTION_ID = "crow.ui.node.pip.action_id"
        // Shared extra key with crow-system's AndroidNotifications (SYSTEM.md §1).
        const val EXTRA_NOTIFICATION_TAP_TOKEN = "crow.system.NOTIFICATION_TAP_TOKEN"
        const val STATE_CONSUMED_TAP_TOKENS = "crow.ui.node.consumed_notification_tap_tokens"
        const val MAX_CONSUMED_TAP_TOKENS = 32
        const val SPLASH_AVD_FADE_MS = 220L
        const val SPLASH_AVD_REDUCED_FADE_MS = 120L

        fun clampPipAspectRatio(numerator: Int, denominator: Int): Rational {
            if (numerator <= 0 || denominator <= 0) return Rational(16, 9)
            val ratio = numerator.toFloat() / denominator.toFloat()
            // Android rejects aspect ratios outside [1/2.39, 2.39/1].
            return when {
                ratio < 0.42f -> Rational(42, 100)
                ratio > 2.38f -> Rational(238, 100)
                else -> Rational(numerator, denominator)
            }
        }

        fun resolvePipIconRes(iconName: String?): Int =
            when (iconName) {
                "play" -> android.R.drawable.ic_media_play
                "pause" -> android.R.drawable.ic_media_pause
                "skip_previous",
                "previous" -> android.R.drawable.ic_media_previous
                "skip_next",
                "next" -> android.R.drawable.ic_media_next
                "rewind",
                "replay" -> android.R.drawable.ic_media_rew
                "fast_forward",
                "forward" -> android.R.drawable.ic_media_ff
                else -> android.R.drawable.ic_media_play
            }
    }

    private fun applyWindowState(next: ResolvedWindowState, prev: ResolvedWindowState?) {
        val w = window ?: return
        if (prev == null || next.keepScreenOn != prev.keepScreenOn) {
            if (next.keepScreenOn) w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        if (prev == null || next.secure != prev.secure) {
            if (next.secure) w.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            else w.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        if (prev == null || next.orientation != prev.orientation) {
            requestedOrientation =
                when (next.orientation) {
                    OrientationLock.Unspecified -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    OrientationLock.Portrait -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    OrientationLock.Landscape -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    OrientationLock.Sensor -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                }
        }
        if (
            prev == null ||
                next.statusBar != prev.statusBar ||
                next.navigationBar != prev.navigationBar
        ) {
            applySystemBars(next)
        }
    }

    private fun applySystemBars(state: ResolvedWindowState) {
        val w = window ?: return
        // With no SystemBars registration, follow the theme: Crow.Theme sets windowLightStatusBar
        // and windowLightNavigationBar from its background's luminance (and per night mode). A
        // theme that sets neither falls back to the system light/dark mode. Without this, the
        // splash's own bar style, once released, left dark icons over a dark first screen.
        val systemDefault = !androidHost.config.isDarkTheme.peek()
        val themeStatusDark = themeBoolean(android.R.attr.windowLightStatusBar)
        val themeNavDark =
            if (Build.VERSION.SDK_INT >= 27) themeBoolean(android.R.attr.windowLightNavigationBar)
            else null
        val statusDark = state.statusBar.darkIcons ?: themeStatusDark ?: systemDefault
        val navDark =
            state.navigationBar.darkIcons ?: themeNavDark ?: themeStatusDark ?: systemDefault
        if (Build.VERSION.SDK_INT >= 30) {
            val c = w.insetsController ?: return
            val statusFlag = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
            val navFlag = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            val value = (if (statusDark) statusFlag else 0) or (if (navDark) navFlag else 0)
            c.setSystemBarsAppearance(value, statusFlag or navFlag)
            if (state.statusBar.visible) c.show(WindowInsets.Type.statusBars())
            else c.hide(WindowInsets.Type.statusBars())
            if (state.navigationBar.visible) c.show(WindowInsets.Type.navigationBars())
            else c.hide(WindowInsets.Type.navigationBars())
        } else {
            @Suppress("DEPRECATION") var vis = w.decorView.systemUiVisibility
            @Suppress("DEPRECATION")
            vis =
                if (statusDark) vis or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                else vis and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            @Suppress("DEPRECATION")
            vis =
                if (navDark) vis or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                else vis and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            @Suppress("DEPRECATION")
            vis =
                if (!state.statusBar.visible) vis or View.SYSTEM_UI_FLAG_FULLSCREEN
                else vis and View.SYSTEM_UI_FLAG_FULLSCREEN.inv()
            @Suppress("DEPRECATION")
            vis =
                if (!state.navigationBar.visible) vis or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                else vis and View.SYSTEM_UI_FLAG_HIDE_NAVIGATION.inv()
            @Suppress("DEPRECATION")
            w.decorView.systemUiVisibility = vis
        }
    }

    /** The current theme's boolean [attr], or `null` when the theme doesn't set it. */
    private fun themeBoolean(attr: Int): Boolean? {
        val value = android.util.TypedValue()
        if (!theme.resolveAttribute(attr, value, true)) return null
        return if (value.type == android.util.TypedValue.TYPE_INT_BOOLEAN) value.data != 0 else null
    }

    private fun warnIfMissingConfigChanges() {
        val isDebug =
            (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!isDebug) return
        val info =
            runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    packageManager.getActivityInfo(
                        componentName,
                        PackageManager.ComponentInfoFlags.of(0),
                    )
                } else {
                    @Suppress("DEPRECATION") packageManager.getActivityInfo(componentName, 0)
                }
            }
                .getOrNull() ?: return
        val required =
            ActivityInfo.CONFIG_ORIENTATION or
                ActivityInfo.CONFIG_SCREEN_SIZE or
                ActivityInfo.CONFIG_UI_MODE
        val missing = required and info.configChanges.inv()
        if (missing != 0) {
            Log.w(
                "CrowActivity",
                "${javaClass.simpleName} is missing android:configChanges flags (orientation|screenSize|uiMode); " +
                    "rotation or dark mode changes will recreate the Activity instead of updating signals live.",
            )
        }
    }
}

/** Minimal adapter around Android 12+'s `SplashScreenView` for clean handover and unit testing. */
internal interface PlatformSplashView {
    val iconView: View?
    val iconAnimationStart: Instant?
    val iconAnimationDuration: JavaDuration?

    fun fadeOut(durationMs: Long, onEnd: () -> Unit)

    fun cancelFade()

    fun remove()
}

@android.annotation.TargetApi(31)
private class AndroidPlatformSplashView(private val view: SplashScreenView) : PlatformSplashView {
    override val iconView: View?
        get() = view.iconView

    override val iconAnimationStart: Instant?
        get() = view.iconAnimationStart

    override val iconAnimationDuration: JavaDuration?
        get() = view.iconAnimationDuration

    override fun fadeOut(durationMs: Long, onEnd: () -> Unit) {
        view.animate().alpha(0f).setDuration(durationMs).withEndAction(onEnd).start()
    }

    override fun cancelFade() {
        view.animate().cancel()
    }

    override fun remove() {
        view.remove()
    }
}

/** [AppHost] implementation backed by an Android [Activity]. */
internal class AndroidAppHost(
    private val activity: Activity,
    onEnterPip: (PipConfig?) -> Boolean = { false },
    private val processHost: ProcessHost? = null,
    scheduleSplashTimeout: (delayMillis: Long, onTimeout: () -> Unit) -> () -> Unit = { _, _ ->
        {}
    },
    onSplashTimeout: (Duration) -> Unit = {},
) : AppHost {
    private val lifecycleSignal = externalSignal(HostLifecycle.Inactive)
    private val deepLinkListeners = ArrayList<(String) -> Unit>()
    private val memoryListeners = ArrayList<(MemoryPressure) -> Unit>()
    private var pendingColdDeepLink: String? = null
    private var nextPermissionCode = 0x4400
    private val pendingPermissions =
        LinkedHashMap<Int, Pair<List<String>, (Map<String, PermissionStatus>) -> Unit>>()

    private val darkSignal = externalSignal(isNight(activity.resources.configuration))
    private val fontScaleSignal = externalSignal(activity.resources.configuration.fontScale)
    private val densitySignal = externalSignal(activity.resources.displayMetrics.density)
    private val layoutDirSignal = externalSignal(layoutDirOf(activity.resources.configuration))
    private val reducedMotionSignal = externalSignal(readReducedMotion())
    private val localeSignal = externalSignal(localeOf(activity.resources.configuration))
    private val displayCornersSignal = externalSignal(crow.runtime.DisplayCorners.Zero)
    private val windowModel =
        WindowStateModel(
            onEnterPictureInPicture = onEnterPip,
            scheduleSplashTimeout = scheduleSplashTimeout,
            onSplashTimeout = onSplashTimeout,
        )

    override val lifecycle: Read<HostLifecycle>
        get() = lifecycleSignal

    override val window: WindowController
        get() = windowModel

    fun releaseSplash() {
        windowModel.releaseSplash()
    }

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

            override val displayCorners: Read<crow.runtime.DisplayCorners>
                get() = displayCornersSignal
        }

    fun updateDisplayCorners(insets: android.view.WindowInsets) {
        displayCornersSignal.value =
            extractDisplayCorners(insets, layoutDirSignal.peek() == LayoutDirection.Rtl)
    }

    fun setLifecycle(next: HostLifecycle) {
        lifecycleSignal.value = next
    }

    fun setInPictureInPicture(inPip: Boolean) {
        windowModel.setInPictureInPicture(inPip)
    }

    fun setInitialDeepLink(uri: String) {
        bufferDeepLink(uri)
    }

    fun dispatchDeepLink(uri: String) {
        if (deepLinkListeners.isEmpty()) {
            bufferDeepLink(uri)
            return
        }
        for (listener in deepLinkListeners.toList()) listener(uri)
    }

    /**
     * Holds [uri] for every handler that subscribes before the main looper's next turn, which
     * covers the whole first mount: an app may register several handlers (a release one and a debug
     * one, say), and each must see the launch link, not only the first.
     */
    private fun bufferDeepLink(uri: String) {
        pendingColdDeepLink = uri
        Handler(Looper.getMainLooper()).post {
            if (pendingColdDeepLink == uri) pendingColdDeepLink = null
        }
    }

    fun dispatchMemoryPressure(pressure: MemoryPressure) {
        for (listener in memoryListeners.toList()) listener(pressure)
    }

    fun updateConfiguration(config: Configuration) {
        darkSignal.value = isNight(config)
        fontScaleSignal.value = config.fontScale
        densitySignal.value = activity.resources.displayMetrics.density
        layoutDirSignal.value = layoutDirOf(config)
        localeSignal.value = localeOf(config)
        refreshReducedMotion()
    }

    fun refreshReducedMotion() {
        reducedMotionSignal.value = readReducedMotion()
    }

    override fun onDeepLink(handler: (uri: String) -> Unit): () -> Unit {
        deepLinkListeners += handler
        pendingColdDeepLink?.let(handler)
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

    override fun checkPermission(permission: String): PermissionStatus {
        val granted = activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        return if (granted) PermissionStatus.Granted else PermissionStatus.Denied
    }

    override fun requestPermission(permission: String, onResult: (PermissionStatus) -> Unit) {
        if (checkPermission(permission) == PermissionStatus.Granted) {
            onResult(PermissionStatus.Granted)
            return
        }
        requestPermissions(listOf(permission)) { map ->
            onResult(map[permission] ?: PermissionStatus.Denied)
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
        val results = LinkedHashMap<String, PermissionStatus>(unique.size)
        val missing = ArrayList<String>(unique.size)
        for (perm in unique) {
            if (checkPermission(perm) == PermissionStatus.Granted) {
                results[perm] = PermissionStatus.Granted
            } else {
                missing += perm
            }
        }
        if (missing.isEmpty()) {
            onResult(results)
            return
        }
        val code = nextPermissionCode++
        pendingPermissions[code] =
            missing to
                { prompted ->
                    for (perm in missing) {
                        results[perm] = prompted[perm] ?: PermissionStatus.Denied
                    }
                    onResult(results)
                }
        activity.requestPermissions(missing.toTypedArray(), code)
    }

    fun dispatchPermissionResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ): Boolean {
        val entry = pendingPermissions.remove(requestCode) ?: return false
        val (requested, callback) = entry
        val resolved = LinkedHashMap<String, PermissionStatus>(requested.size)
        if (permissions.isEmpty() || grantResults.isEmpty()) {
            // System interrupted/cancelled the prompt: report Denied so awaiting coroutines resume
            // cleanly.
            for (perm in requested) resolved[perm] = PermissionStatus.Denied
        } else {
            val byName = HashMap<String, Int>(permissions.size)
            for (i in permissions.indices) {
                if (i < grantResults.size) byName[permissions[i]] = grantResults[i]
            }
            for (perm in requested) {
                val granted = byName[perm] == PackageManager.PERMISSION_GRANTED
                resolved[perm] =
                    when {
                        granted -> PermissionStatus.Granted
                        !activity.shouldShowRequestPermissionRationale(perm) ->
                            PermissionStatus.PermanentlyDenied
                        else -> PermissionStatus.Denied
                    }
            }
        }
        processHost?.reportPermissionResult(resolved)
        callback(resolved)
        return true
    }

    private fun readReducedMotion(): Boolean = runCatching {
        Settings.Global.getFloat(
            activity.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) <= 0f
    }
        .getOrDefault(false)

    private companion object {
        fun isNight(c: Configuration): Boolean =
            c.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

        fun layoutDirOf(c: Configuration): LayoutDirection =
            if (c.layoutDirection == View.LAYOUT_DIRECTION_RTL) LayoutDirection.Rtl
            else LayoutDirection.Ltr

        fun localeOf(c: Configuration): String =
            if (!c.locales.isEmpty) c.locales[0].toLanguageTag() else "en-US"
    }
}

/**
 * Lightweight fallback [AppHost] installed when a [CrowView] is embedded outside [CrowActivity].
 */
internal class EmbeddedAppHost(private val env: crow.ui.UiEnv) : AppHost {
    private val lifecycleSignal = externalSignal(HostLifecycle.Active)
    private val fontScaleSignal = externalSignal(env.context.resources.configuration.fontScale)
    private val densitySignal = externalSignal(env.density)
    private val reducedMotionSignal = externalSignal(false)
    private val localeSignal =
        externalSignal(
            env.context.resources.configuration.locales.let {
                if (!it.isEmpty) it[0].toLanguageTag() else "en-US"
            }
        )
    private val displayCornersSignal = externalSignal(crow.runtime.DisplayCorners.Zero)
    private val deepLinkListeners = ArrayList<(String) -> Unit>()
    private val memoryListeners = ArrayList<(MemoryPressure) -> Unit>()

    override val lifecycle: Read<HostLifecycle>
        get() = lifecycleSignal

    override val window: WindowController = WindowStateModel()

    override val config: SystemConfig =
        object : SystemConfig {
            override val isDarkTheme: Read<Boolean>
                get() = env.systemDark

            override val fontScale: Read<Float>
                get() = fontScaleSignal

            override val density: Read<Float>
                get() = densitySignal

            override val layoutDirection: Read<LayoutDirection>
                get() = env.hostLayoutDirection

            override val reducedMotion: Read<Boolean>
                get() = reducedMotionSignal

            override val localeTag: Read<String>
                get() = localeSignal

            override val displayCorners: Read<crow.runtime.DisplayCorners>
                get() = displayCornersSignal
        }

    fun updateDisplayCorners(insets: android.view.WindowInsets) {
        displayCornersSignal.value =
            extractDisplayCorners(insets, env.hostLayoutDirection.peek() == LayoutDirection.Rtl)
    }

    override fun onDeepLink(handler: (uri: String) -> Unit): () -> Unit {
        deepLinkListeners += handler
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
}

/**
 * Extracts physical display rounded corner radii from [insets] on Android 12+ (API 31+), mapped
 * into logical start/end order according to [isRtl] (NAVIGATION-MOTION.md §3).
 */
internal fun extractDisplayCorners(
    insets: android.view.WindowInsets,
    isRtl: Boolean,
): crow.runtime.DisplayCorners {
    if (Build.VERSION.SDK_INT < 31) return crow.runtime.DisplayCorners.Zero
    val tl =
        insets.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT)?.radius?.toFloat()
            ?: 0f
    val tr =
        insets.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_RIGHT)?.radius?.toFloat()
            ?: 0f
    val br =
        insets.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius?.toFloat()
            ?: 0f
    val bl =
        insets.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_LEFT)?.radius?.toFloat()
            ?: 0f
    return if (isRtl) {
        crow.runtime.DisplayCorners(topStart = tr, topEnd = tl, bottomEnd = bl, bottomStart = br)
    } else {
        crow.runtime.DisplayCorners(topStart = tl, topEnd = tr, bottomEnd = br, bottomStart = bl)
    }
}
