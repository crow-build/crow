@file:OptIn(crow.signals.SignalInspection::class, crow.ui.node.InternalUiTestApi::class)

package crow.ui.node

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.Bundle
import android.view.SurfaceView
import android.view.View
import crow.runtime.Ui
import crow.signals.flush
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.SplashExitMode
import crow.ui.SplashHold
import crow.ui.SplashPhase
import crow.ui.SplashThemeConfig
import crow.ui.SystemBars
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.size
import java.time.Duration as JavaDuration
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27, 28, 30, 31, 34, 35])
class SplashLaunchActivityTest {

    private companion object {
        var nextSplashTheme: SplashThemeConfig? =
            SplashThemeConfig(
                backgroundColor = 0xFF09090B.toInt(),
                iconResId = android.R.drawable.sym_def_app_icon,
                iconBackgroundColor = null,
            )
        var nextTaskRoot: Boolean = true
        var nextHoldReady = signal(true)
        var nextWithHold: Boolean = false
        var nextInitialLayerWindowBg: Boolean = false
    }

    class LaunchRuleActivity : CrowActivity() {
        val ready = nextHoldReady
        val withHold = nextWithHold
        var fullyDrawnCalls = 0
            private set

        val viewForTest: CrowView
            get() = hostView

        override fun isTaskRoot(): Boolean = nextTaskRoot

        override fun resolveSplashThemeConfig(): SplashThemeConfig? = nextSplashTheme

        override fun onCreate(savedInstanceState: Bundle?) {
            if (nextInitialLayerWindowBg) {
                window?.setBackgroundDrawable(
                    LayerDrawable(
                        arrayOf(
                            ColorDrawable(0xFF09090B.toInt()),
                            ColorDrawable(0xFFFF0000.toInt()),
                        )
                    )
                )
            }
            super.onCreate(savedInstanceState)
        }

        override fun reportFullyDrawn() {
            fullyDrawnCalls++
            super.reportFullyDrawn()
        }

        @Ui
        override fun Content() {
            SystemBars(darkIcons = true)
            if (withHold) {
                SplashHold(until = { ready.value }, timeout = 3.seconds)
            }
            Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
                Box(Modifier.size(64.dp))
            }
        }
    }

    /** An app whose theme asks for dark bar icons and that registers no SystemBars of its own. */
    class LightBarThemeActivity : CrowActivity() {
        override fun resolveSplashThemeConfig(): SplashThemeConfig? = null

        override fun onCreate(savedInstanceState: Bundle?) {
            // Sets android:windowLightStatusBar = true, as Crow.Theme does for a light background.
            setTheme(android.R.style.Theme_Material_Light_LightStatusBar)
            super.onCreate(savedInstanceState)
        }

        @Ui
        override fun Content() {
            Box(Modifier.fillMaxSize().background(0xFFF4F4F5L.toInt()))
        }
    }

    private fun lightStatusIcons(activity: CrowActivity): Boolean =
        if (Build.VERSION.SDK_INT >= 30) {
            val appearance = checkNotNull(activity.window.insetsController).systemBarsAppearance
            appearance and android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS != 0
        } else {
            @Suppress("DEPRECATION")
            activity.window.decorView.systemUiVisibility and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR !=
                0
        }

    @Test
    fun releasedBarsFollowTheThemeNotTheSystemMode() {
        // System dark mode, a theme asking for dark icons: once a bar style (the splash's) is
        // released, icons must follow the theme, not the system mode (which would pick light
        // icons).
        org.robolectric.RuntimeEnvironment.setQualifiers("+night")
        val controller =
            Robolectric.buildActivity(LightBarThemeActivity::class.java).create().start().resume()
        val activity = controller.get()
        val release =
            activity.appHost.window.registerSystemBars(
                owner = null,
                layer = Long.MAX_VALUE,
                statusBar = { crow.runtime.SystemBarStyle(darkIcons = false) },
                navigationBar = { crow.runtime.SystemBarStyle(darkIcons = false) },
            )
        flush()
        ShadowLooper.idleMainLooper()
        assertFalse(lightStatusIcons(activity), "a dark splash asks for light icons")
        release()
        flush()
        ShadowLooper.idleMainLooper()
        assertTrue(
            lightStatusIcons(activity),
            "released: the theme's dark icons, not the dark system mode's light ones",
        )
        controller.destroy()
    }

    private class FakePlatformSplashView(
        override val iconView: View?,
        override val iconAnimationStart: Instant? = null,
        override val iconAnimationDuration: JavaDuration? = null,
    ) : PlatformSplashView {
        var removeCount = 0
            private set

        var fadeStartedCount = 0
            private set

        var lastFadeDurationMs = -1L
            private set

        var fadeCancelledCount = 0
            private set

        private var pendingFadeEnd: (() -> Unit)? = null

        override fun fadeOut(durationMs: Long, onEnd: () -> Unit) {
            fadeStartedCount++
            lastFadeDurationMs = durationMs
            pendingFadeEnd = onEnd
        }

        override fun cancelFade() {
            fadeCancelledCount++
            pendingFadeEnd = null
        }

        override fun remove() {
            removeCount++
        }

        fun completeFade() {
            val cb = pendingFadeEnd
            pendingFadeEnd = null
            cb?.invoke()
        }
    }

    @BeforeTest
    fun resetDefaults() {
        nextSplashTheme =
            SplashThemeConfig(
                backgroundColor = 0xFF09090B.toInt(),
                iconResId = android.R.drawable.sym_def_app_icon,
                iconBackgroundColor = null,
            )
        nextTaskRoot = true
        nextHoldReady = signal(true)
        nextWithHold = false
        nextInitialLayerWindowBg = false
    }

    @AfterTest
    fun idleLooper() {
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun freshTaskRootLaunchFollowsApiVersionRulesAndSwapsWindowBackgroundOnPre31() {
        nextInitialLayerWindowBg = true
        val controller =
            Robolectric.buildActivity(LaunchRuleActivity::class.java).create().start().resume()
        val activity = controller.get()

        if (Build.VERSION.SDK_INT < 31) {
            // API 26–30: fresh task-root launch mounts Crow's splash overlay immediately.
            assertTrue(
                activity.viewForTest.isSplashOverlayActive,
                "API ${Build.VERSION.SDK_INT} fresh task-root must mount overlay",
            )
            // Window background stays the layer-list until frame 0 of the overlay paints.
            assertIs<LayerDrawable>(activity.window.decorView.background)

            // Draw frame 0 -> window background swaps to plain ColorDrawable(bgColor).
            activity.viewForTest.measure(
                View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
            )
            activity.viewForTest.layout(0, 0, 360, 640)
            val bmp =
                android.graphics.Bitmap.createBitmap(
                    360,
                    640,
                    android.graphics.Bitmap.Config.ARGB_8888,
                )
            try {
                activity.viewForTest.draw(android.graphics.Canvas(bmp))
            } finally {
                bmp.recycle()
            }
            ShadowLooper.idleMainLooper()
            val swapped =
                assertIs<ColorDrawable>(
                    activity.window.decorView.background,
                    "API 26–30 must swap windowBackground to a plain ColorDrawable once overlay is up",
                )
            assertEquals(0xFF09090B.toInt(), swapped.color)
        } else {
            // API 31+: strictly listener-driven; no overlay until onSplashScreenExit fires.
            assertTrue(
                activity.api31SplashListenerInstalled,
                "API ${Build.VERSION.SDK_INT} must install OnExitAnimationListener",
            )
            assertFalse(
                activity.viewForTest.isSplashOverlayActive,
                "API ${Build.VERSION.SDK_INT} must not mount overlay before onSplashScreenExit fires",
            )
        }

        // Hot start / onNewIntent never spawns a splash overlay on any API.
        activity.viewForTest.splashController?.finishExit()
        assertFalse(activity.viewForTest.isSplashOverlayActive)
        controller.newIntent(Intent(Intent.ACTION_VIEW))
        assertFalse(
            activity.viewForTest.isSplashOverlayActive,
            "onNewIntent must never show a splash overlay",
        )

        controller.destroy()
    }

    @Test
    fun restoredActivityNeverShowsSplashOrInstallsListenerAndSwapsLayerBgOnPre31() {
        nextInitialLayerWindowBg = true
        nextWithHold = true
        nextHoldReady = signal(false)

        val controller =
            Robolectric.buildActivity(LaunchRuleActivity::class.java)
                .create(Bundle())
                .start()
                .resume()
        val activity = controller.get()

        assertFalse(
            activity.viewForTest.isSplashOverlayActive,
            "Recents restore must never show splash overlay",
        )
        assertFalse(
            activity.api31SplashListenerInstalled,
            "Recents restore must not install API 31+ exit listener",
        )
        assertFalse(activity.appHost.window.isSplashHeld.value)
        assertEquals(0, subscriberCount(activity.ready))

        if (Build.VERSION.SDK_INT < 31) {
            val bg =
                assertIs<ColorDrawable>(
                    activity.window.decorView.background,
                    "API 26–30 restored activity must still swap layer-list windowBackground to plain color",
                )
            assertEquals(0xFF09090B.toInt(), bg.color)
        }
        controller.destroy()
    }

    @Test
    fun inTaskLaunchNeverShowsSplashOnPre31AndRemainsListenerDrivenOn31Plus() {
        nextTaskRoot = false
        nextInitialLayerWindowBg = true
        nextWithHold = true
        nextHoldReady = signal(false)

        val controller =
            Robolectric.buildActivity(LaunchRuleActivity::class.java).create().start().resume()
        val activity = controller.get()

        assertFalse(
            activity.viewForTest.isSplashOverlayActive,
            "In-task launch must never invent a splash overlay",
        )
        if (Build.VERSION.SDK_INT < 31) {
            assertFalse(
                activity.appHost.window.isSplashHeld.value,
                "In-task API 26–30 launch must not hold first frame",
            )
            assertEquals(0, subscriberCount(activity.ready))
            assertIs<ColorDrawable>(activity.window.decorView.background)
        }
        controller.destroy()
    }

    @Test
    fun customThemeWithoutCrowSplashAttributesNeverShowsOverlayOrListener() {
        nextSplashTheme = null
        val controller =
            Robolectric.buildActivity(LaunchRuleActivity::class.java).create().start().resume()
        val activity = controller.get()

        assertFalse(activity.viewForTest.isSplashOverlayActive)
        assertFalse(activity.api31SplashListenerInstalled)
        controller.destroy()
    }

    @Test
    fun api26To30OverlayHoldsUntilSignalReleasesAndCallsReportFullyDrawnOnce() {
        if (Build.VERSION.SDK_INT >= 31) return
        nextWithHold = true
        nextHoldReady = signal(false)
        nextInitialLayerWindowBg = true

        val controller =
            Robolectric.buildActivity(LaunchRuleActivity::class.java).create().start().resume()
        val activity = controller.get()
        val vto = activity.viewForTest.viewTreeObserver

        assertTrue(activity.viewForTest.isSplashOverlayActive)
        assertEquals(SplashPhase.Held, activity.viewForTest.splashController?.phase)
        assertTrue(activity.viewForTest.splashBlocksInput)
        // On API 26–30 with overlay, pre-draw does NOT block so frame 0 paints the overlay & swaps
        // bg.
        assertFalse(vto.dispatchOnPreDraw())
        // While held, onDraw must NOT trigger reportFullyDrawn yet.
        vto.dispatchOnDraw()
        ShadowLooper.idleMainLooper()
        assertEquals(0, activity.fullyDrawnCalls)

        // Release hold -> overlay starts exiting, touches unblock, next draw reports fully drawn
        // once.
        activity.ready.value = true
        flush()
        ShadowLooper.idleMainLooper()
        assertFalse(activity.appHost.window.isSplashHeld.value)
        assertFalse(activity.viewForTest.splashBlocksInput)
        assertEquals(0, subscriberCount(activity.ready))

        vto.dispatchOnDraw()
        ShadowLooper.idleMainLooper()
        assertEquals(1, activity.fullyDrawnCalls)

        controller.destroy()
    }

    @Test
    fun api31HandoverPaintsOneFrameUnderneathBeforeRemovingSplashScreenView() {
        if (Build.VERSION.SDK_INT < 31) return
        val controller = Robolectric.buildActivity(LaunchRuleActivity::class.java).setup()
        val activity = controller.get()
        val theme = assertNotNull(nextSplashTheme)
        assertTrue(activity.viewForTest.isAttachedToWindow)

        val iconView =
            View(activity).apply {
                background = ColorDrawable(Color.RED)
                layout(100, 200, 388, 488)
            }
        val fakeSplash = FakePlatformSplashView(iconView = iconView)

        activity.handleApi31SplashExit(fakeSplash, theme)

        // Step 2: overlay is mounted in Handover at t=0, SplashScreenView is NOT removed yet!
        assertTrue(activity.viewForTest.isSplashOverlayActive)
        assertEquals(SplashPhase.Handover, activity.viewForTest.splashController?.phase)
        assertEquals(
            0,
            fakeSplash.removeCount,
            "SplashScreenView must stay until one frame draws underneath",
        )

        // Step 3: first draw fires OnDrawListener -> postOnAnimation removes SplashScreenView &
        // starts exit.
        activity.viewForTest.viewTreeObserver.dispatchOnDraw()
        assertEquals(
            0,
            fakeSplash.removeCount,
            "Removal must defer past onDraw via postOnAnimation",
        )
        ShadowLooper.idleMainLooper(20L, TimeUnit.MILLISECONDS)

        assertEquals(
            1,
            fakeSplash.removeCount,
            "SplashScreenView must be removed once handover frame drew",
        )
        val ctrl = activity.viewForTest.splashController
        if (ctrl != null) {
            assertEquals(SplashPhase.Exiting, ctrl.phase)
            assertEquals(SplashExitMode.DefaultSpring, ctrl.exitMode)
        }
        controller.destroy()
    }

    @Test
    fun api31HandoverDrawsTheIconWhereAndAsBigAsThePlatformShowedIt() {
        if (Build.VERSION.SDK_INT < 31) return
        val controller = Robolectric.buildActivity(LaunchRuleActivity::class.java).setup()
        val activity = controller.get()
        val theme = assertNotNull(nextSplashTheme)
        // SplashScreenView.iconView is the visible icon (192 dp on a phone without an icon
        // background), not the canvas the icon is cut from.
        val iconView =
            View(activity).apply {
                background = ColorDrawable(Color.RED)
                layout(100, 200, 388, 488)
            }
        activity.handleApi31SplashExit(FakePlatformSplashView(iconView = iconView), theme)
        val ctrl = assertNotNull(activity.viewForTest.splashController)
        // Draw the handover frame, the one painted underneath the platform's splash.
        val host = activity.viewForTest
        val frame = Bitmap.createBitmap(host.width, host.height, Bitmap.Config.ARGB_8888)
        host.draw(Canvas(frame))
        frame.recycle()
        val icon = IntArray(2).also { iconView.getLocationInWindow(it) }
        val at = IntArray(2).also { host.getLocationInWindow(it) }
        assertEquals(
            listOf((icon[0] - at[0]).toFloat(), (icon[1] - at[1]).toFloat(), 288f, 288f),
            ctrl.startCircle.toList(),
            "The handover frame must show the icon exactly where the platform did, same size",
        )
        controller.destroy()
    }

    @Test
    fun api31SolidColorSplashWithMissingIconViewFadesBackgroundOnly() {
        if (Build.VERSION.SDK_INT < 31) return
        val controller = Robolectric.buildActivity(LaunchRuleActivity::class.java).setup()
        val activity = controller.get()
        val theme = assertNotNull(nextSplashTheme)

        val fakeSplash = FakePlatformSplashView(iconView = null)
        activity.handleApi31SplashExit(fakeSplash, theme)
        assertTrue(activity.viewForTest.isSplashOverlayActive)

        activity.viewForTest.viewTreeObserver.dispatchOnDraw()
        ShadowLooper.idleMainLooper(20L, TimeUnit.MILLISECONDS)
        assertEquals(1, fakeSplash.removeCount)
        activity.viewForTest.splashController?.let { ctrl ->
            assertEquals(SplashExitMode.SolidColorFade, ctrl.exitMode)
        }
        controller.destroy()
    }

    @Test
    fun api31AnimatedIconKeepsPlatformViewForRemainingDurationThenFadesWithoutTakeover() {
        if (Build.VERSION.SDK_INT < 31) return
        val controller =
            Robolectric.buildActivity(LaunchRuleActivity::class.java).create().start().resume()
        val activity = controller.get()
        val theme = assertNotNull(nextSplashTheme)

        val avdIconView = SurfaceView(activity).apply { layout(100, 200, 388, 488) }
        val fakeSplash =
            FakePlatformSplashView(
                iconView = avdIconView,
                iconAnimationStart = Instant.now(),
                iconAnimationDuration = JavaDuration.ofMillis(400),
            )

        activity.handleApi31SplashExit(fakeSplash, theme)

        // Must NOT mount Crow overlay on AVD path!
        assertFalse(
            activity.viewForTest.isSplashOverlayActive,
            "AVD path must never take over into Crow overlay",
        )
        assertNull(activity.viewForTest.splashController)
        assertEquals(
            0,
            fakeSplash.fadeStartedCount,
            "Must wait for remaining AVD duration before fading",
        )
        assertEquals(0, fakeSplash.removeCount)

        // Before remaining duration elapses: still waiting.
        ShadowLooper.idleMainLooper(200L, TimeUnit.MILLISECONDS)
        assertEquals(0, fakeSplash.fadeStartedCount)

        // Once remaining duration elapses: fades platform view itself, then removes on end.
        ShadowLooper.idleMainLooper(250L, TimeUnit.MILLISECONDS)
        assertEquals(1, fakeSplash.fadeStartedCount)
        assertEquals(0, fakeSplash.removeCount)
        fakeSplash.completeFade()
        assertEquals(1, fakeSplash.removeCount)

        controller.destroy()
    }

    @Test
    fun api31AnimatedIconSkipsWaitWithReducedMotionAndCancelsOnConfigChange() {
        if (Build.VERSION.SDK_INT < 31) return
        val controller =
            Robolectric.buildActivity(LaunchRuleActivity::class.java).create().start().resume()
        val activity = controller.get()
        val theme = assertNotNull(nextSplashTheme)

        // Turn on reduced motion (ANIMATOR_DURATION_SCALE = 0) and refresh host signal.
        android.provider.Settings.Global.putFloat(
            activity.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            0f,
        )
        controller.pause().resume()

        val avdIconView = SurfaceView(activity).apply { layout(100, 200, 388, 488) }
        val fakeSplash =
            FakePlatformSplashView(
                iconView = avdIconView,
                iconAnimationStart = Instant.now(),
                iconAnimationDuration = JavaDuration.ofMillis(800),
            )

        activity.handleApi31SplashExit(fakeSplash, theme)
        // With reduced motion: 0ms remaining wait -> fade starts immediately!
        assertEquals(1, fakeSplash.fadeStartedCount, "Reduced motion must skip remaining AVD wait")
        assertEquals(0, fakeSplash.removeCount)

        // Config change mid-fade removes platform view immediately!
        activity.onConfigurationChanged(Configuration(activity.resources.configuration))
        assertEquals(1, fakeSplash.fadeCancelledCount)
        assertEquals(1, fakeSplash.removeCount)

        // Reset scale for subsequent tests.
        android.provider.Settings.Global.putFloat(
            activity.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        controller.destroy()
    }

    @Test
    fun configChangeMidHandoverRemovesPlatformSplashAndFinishesOverlayImmediately() {
        if (Build.VERSION.SDK_INT < 31) return
        val controller =
            Robolectric.buildActivity(LaunchRuleActivity::class.java).create().start().resume()
        val activity = controller.get()
        val theme = assertNotNull(nextSplashTheme)

        val iconView =
            View(activity).apply {
                background = ColorDrawable(Color.GREEN)
                layout(50, 100, 338, 388)
            }
        val fakeSplash = FakePlatformSplashView(iconView = iconView)

        activity.handleApi31SplashExit(fakeSplash, theme)
        assertTrue(activity.viewForTest.isSplashOverlayActive)
        assertEquals(0, fakeSplash.removeCount)

        // Rotation / config change before handover completes -> cleans up both at once!
        activity.onConfigurationChanged(Configuration(activity.resources.configuration))
        assertEquals(1, fakeSplash.removeCount)
        assertFalse(activity.viewForTest.isSplashOverlayActive)

        controller.destroy()
    }
}
