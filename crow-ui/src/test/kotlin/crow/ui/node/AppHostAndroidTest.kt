package crow.ui.node

import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Looper
import android.os.Bundle
import android.view.WindowInsetsController
import android.view.WindowManager
import crow.runtime.HostLifecycle
import crow.runtime.LocalAppHost
import crow.runtime.MemoryPressure
import crow.runtime.OrientationLock
import crow.runtime.SystemBarStyle
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.ActivityContracts
import crow.ui.Box
import crow.ui.KeepScreenOn
import crow.ui.Modifier
import crow.ui.ScreenOrientation
import crow.ui.SecureWindow
import crow.ui.SystemBars
import crow.ui.activityResult
import crow.ui.dp
import crow.ui.size
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AppHostAndroidTest {
    /** Declares no [SystemBars]: its bar icons are the host default. */
    class PlainCrowActivity : CrowActivity() {
        @Ui
        override fun Content() {
            Box(Modifier.size(100.dp))
        }
    }

    @Test
    fun undeclaredBarIconsFollowALiveLightDarkSwitch() {
        val activity = Robolectric.buildActivity(PlainCrowActivity::class.java).setup().get()
        val bars = checkNotNull(activity.window.insetsController)
        val lightBars =
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        fun night(on: Boolean) =
            Configuration(activity.resources.configuration).apply {
                uiMode =
                    (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                        (if (on) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
            }

        activity.onConfigurationChanged(night(false))
        assertEquals(lightBars, bars.systemBarsAppearance and lightBars, "dark icons on light")
        activity.onConfigurationChanged(night(true))
        assertEquals(0, bars.systemBarsAppearance and lightBars, "light icons on dark")
        activity.onConfigurationChanged(night(false))
        assertEquals(lightBars, bars.systemBarsAppearance and lightBars, "dark icons again")
    }

    class TestCrowActivity : CrowActivity() {
        var keepOn by signal(false)
        var secure by signal(false)
        var landscape by signal(false)
        var darkBars by signal(true)
        val deepLinks = ArrayList<String>()
        val secondDeepLinks = ArrayList<String>()
        val memoryEvents = ArrayList<MemoryPressure>()
        val pickedUris = ArrayList<Uri?>()
        var launchPicker: ((String) -> Unit)? = null

        fun deliverActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
            @Suppress("DEPRECATION") onActivityResult(requestCode, resultCode, data)
        }

        @Ui
        override fun Content() {
            val host = LocalAppHost.current!!
            host.onDeepLink { deepLinks += it }
            host.onDeepLink { secondDeepLinks += it }
            host.onMemoryPressure { memoryEvents += it }
            SystemBars(
                statusBar = { SystemBarStyle(darkIcons = darkBars) },
                navigationBar = { SystemBarStyle(darkIcons = darkBars) },
            )
            KeepScreenOn { keepOn }
            SecureWindow { secure }
            ScreenOrientation {
                if (landscape) OrientationLock.Landscape else OrientationLock.Unspecified
            }
            launchPicker = activityResult("avatar", ActivityContracts.PickFile) { pickedUris += it }
            Box(Modifier.size(100.dp))
        }
    }

    @Test
    fun crowActivityWiresLifecycleConfigDeepLinksMemoryWindowFlagsAndProcessDeathResults() {
        val launchIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://crow.dev/item/42"))
        val controller =
            Robolectric.buildActivity(TestCrowActivity::class.java, launchIntent).setup()
        val activity = controller.get()

        // Cold launch deep link delivered once on fresh start, to every handler the first mount
        // registers; a handler subscribing later never sees it. Lifecycle is Active.
        assertEquals(listOf("https://crow.dev/item/42"), activity.deepLinks)
        assertEquals(listOf("https://crow.dev/item/42"), activity.secondDeepLinks)
        shadowOf(Looper.getMainLooper()).idle()
        val late = ArrayList<String>()
        activity.appHost.onDeepLink { late += it }
        assertEquals(emptyList(), late)
        assertEquals(HostLifecycle.Active, activity.appHost.lifecycle.peek())

        // Declarative KeepScreenOn, SecureWindow, and ScreenOrientation update real Window flags.
        assertEquals(
            0,
            activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
        )
        assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)

        activity.keepOn = true
        activity.secure = true
        activity.landscape = true
        crow.signals.flush()
        assertTrue(
            (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) !=
                0
        )
        assertTrue(
            (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        )
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, activity.requestedOrientation)

        activity.keepOn = false
        activity.secure = false
        activity.landscape = false
        crow.signals.flush()
        assertEquals(
            0,
            activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
        )
        assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, activity.requestedOrientation)

        // Live configuration change updates SystemConfig without recreating the Activity.
        val nightConfig =
            Configuration(activity.resources.configuration).apply {
                uiMode =
                    (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                        Configuration.UI_MODE_NIGHT_YES
                fontScale = 1.4f
            }
        activity.onConfigurationChanged(nightConfig)
        assertTrue(activity.appHost.config.isDarkTheme.peek())
        assertEquals(1.4f, activity.appHost.config.fontScale.peek(), 1e-4f)

        // Warm deep link via onNewIntent.
        controller.newIntent(Intent(Intent.ACTION_VIEW, Uri.parse("https://crow.dev/item/99")))
        assertEquals(
            listOf("https://crow.dev/item/42", "https://crow.dev/item/99"),
            activity.deepLinks,
        )

        // Memory pressure forwarding.
        @Suppress("DEPRECATION") activity.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        assertEquals(listOf(MemoryPressure.Critical), activity.memoryEvents)

        // Lifecycle transitions to Background on stop and back to Active on resume.
        controller.pause().stop()
        assertEquals(HostLifecycle.Background, activity.appHost.lifecycle.peek())

        // Process-death save/restore: cold launch deep link must NOT replay on restore,
        // and pending activityResult request code survives saveInstanceState.
        activity.launchPicker!!.invoke("image/png")
        val saved = Bundle()
        controller.saveInstanceState(saved)
        controller.destroy()

        val restoredController =
            Robolectric.buildActivity(TestCrowActivity::class.java, launchIntent).setup(saved)
        val restored = restoredController.get()
        assertTrue(
            restored.deepLinks.isEmpty(),
            "Cold deep link must not replay on savedInstanceState restore",
        )

        // Deliver the external Activity result after process death using the preserved request code
        // (0x4300).
        val resultUri = Uri.parse("content://crow/picked.png")
        restored.deliverActivityResult(0x4300, Activity.RESULT_OK, Intent().setData(resultUri))
        assertEquals(listOf(resultUri), restored.pickedUris)
        restoredController.destroy()
    }

    @Test
    fun crowActivityDeliversNotificationTapAcrossSavedStateWithoutReplayingOrdinaryOrConsumedLinks() {
        val launchIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://crow.dev/home"))
        val ctrl1 = Robolectric.buildActivity(TestCrowActivity::class.java, launchIntent).setup()
        assertEquals(listOf("https://crow.dev/home"), ctrl1.get().deepLinks)

        // Warm notification tap via onNewIntent delivers once and records its token.
        val warmTapIntent =
            Intent(Intent.ACTION_VIEW, Uri.parse("raven://agent/warm")).apply {
                putExtra("crow.system.NOTIFICATION_TAP_TOKEN", "tok-warm")
            }
        ctrl1.newIntent(warmTapIntent)
        assertEquals(listOf("https://crow.dev/home", "raven://agent/warm"), ctrl1.get().deepLinks)
        // Duplicate delivery of the same one-time token is ignored.
        ctrl1.newIntent(warmTapIntent)
        assertEquals(listOf("https://crow.dev/home", "raven://agent/warm"), ctrl1.get().deepLinks)

        val savedAfterWarm = Bundle()
        ctrl1.saveInstanceState(savedAfterWarm)
        ctrl1.destroy()

        // Restoring from Recents with the already-consumed warm tap intent does NOT replay it.
        val ctrlRecents =
            Robolectric.buildActivity(TestCrowActivity::class.java, warmTapIntent)
                .setup(savedAfterWarm)
        assertTrue(
            ctrlRecents.get().deepLinks.isEmpty(),
            "Consumed tap token must not replay on Recents restore",
        )

        val savedBeforeColdTap = Bundle()
        ctrlRecents.saveInstanceState(savedBeforeColdTap)
        ctrlRecents.destroy()

        // Recreating with savedInstanceState != null and a FRESH notification tap token delivers
        // the deep link.
        val freshTapIntent =
            Intent(Intent.ACTION_VIEW, Uri.parse("raven://agent/after-death")).apply {
                putExtra("crow.system.NOTIFICATION_TAP_TOKEN", "tok-after-death")
            }
        val ctrlAfterDeath =
            Robolectric.buildActivity(TestCrowActivity::class.java, freshTapIntent)
                .setup(savedBeforeColdTap)
        assertEquals(listOf("raven://agent/after-death"), ctrlAfterDeath.get().deepLinks)

        // Subsequent restore with that same intent does NOT replay it again.
        val savedAfterColdTap = Bundle()
        ctrlAfterDeath.saveInstanceState(savedAfterColdTap)
        ctrlAfterDeath.destroy()
        val ctrlReplayCheck =
            Robolectric.buildActivity(TestCrowActivity::class.java, freshTapIntent)
                .setup(savedAfterColdTap)
        assertTrue(
            ctrlReplayCheck.get().deepLinks.isEmpty(),
            "Cold tap token must be consumed after first delivery",
        )
        ctrlReplayCheck.destroy()
    }

    class LifecycleOwnerActivity : CrowActivity() {
        var contentOwner: crow.signals.Owner? = null
        val targetSignal = crow.signals.signal(0f)
        lateinit var phase: crow.signals.Read<Float>
        lateinit var anim: crow.signals.Read<Float>
        var backCalls = 0
        val viewForTest: CrowView
            get() = hostView

        @Ui
        override fun Content() {
            contentOwner = crow.signals.currentOwner()
            phase = crow.ui.loopingPhase(period = kotlin.time.Duration.parse("1s"))
            anim = crow.motion.animateFloat(crow.motion.Spring.Calm) { targetSignal.value }
            crow.runtime.onBack { backCalls++ }
            Box(Modifier.size(80.dp))
        }
    }

    @Test
    fun crowActivityOnStopDeactivatesRootOwnerPausingLoopingPhaseAndAnimateFloat() {
        val pendingFrames = ArrayList<(Long) -> Unit>()
        var nowNanos = 0L
        val manualClock =
            crow.motion.FrameClock { cb ->
                pendingFrames += cb
            }
        fun stepFrames(count: Int = 1) {
            repeat(count) {
                nowNanos += 16_666_667L
                if (pendingFrames.isEmpty()) return
                val batch = ArrayList(pendingFrames)
                pendingFrames.clear()
                for (cb in batch) cb(nowNanos)
            }
        }

        val previousClock = crow.motion.Motion.clock
        val previousTimeScale = crow.motion.Motion.timeScale
        val controller = Robolectric.buildActivity(LifecycleOwnerActivity::class.java)
        try {
            controller.create().start().resume()
            val activity = controller.get()
            // Install a deterministic manual clock after CrowActivity's host attaches so frames
            // step predictably under Robolectric.
            crow.motion.Motion.clock = manualClock
            crow.motion.Motion.timeScale = 1f
            crow.signals.flush()

            val owner = kotlin.test.assertNotNull(activity.contentOwner)
            assertTrue(owner.isActive, "Root owner must be active after onStart/onResume")

            // Kick both loopingPhase (re-armed via start on active) and animateFloat.
            activity.targetSignal.value = 100f
            crow.signals.flush()
            stepFrames(2)
            val activePhase = activity.phase.peek()
            val midAnim = activity.anim.peek()
            assertTrue(midAnim > 0f && midAnim < 100f, "animateFloat should be mid-flight ($midAnim)")

            // onPause() (HostLifecycle.Inactive) MUST NOT deactivate rootOwner (split-screen/PiP).
            controller.pause()
            assertEquals(HostLifecycle.Inactive, activity.appHost.lifecycle.peek())
            assertTrue(owner.isActive, "onPause must keep rootOwner active")
            stepFrames(1)
            val pausedAnim = activity.anim.peek()
            assertTrue(pausedAnim > midAnim, "animateFloat should keep advancing during onPause")

            // onStop() (HostLifecycle.Background) MUST deactivate rootOwner, snapping animateFloat
            // and pausing loopingPhase & BackDispatcher.
            controller.stop()
            assertEquals(HostLifecycle.Background, activity.appHost.lifecycle.peek())
            kotlin.test.assertFalse(owner.isActive, "onStop must deactivate rootOwner")
            kotlin.test.assertFalse(owner.active.peek())
            assertEquals(100f, activity.anim.peek(), "animateFloat must snap when activity stops")
            // Drain any already-scheduled frame callback; no new frames should be requested.
            stepFrames(1)
            val stoppedPhase = activity.phase.peek()
            stepFrames(5)
            assertEquals(stoppedPhase, activity.phase.peek(), "loopingPhase must pause on onStop")
            kotlin.test.assertFalse(
                activity.viewForTest.backDispatcher?.hasHandler ?: true,
                "BackDispatcher must report no live handler while stopped",
            )

            // Returning to foreground (onStart -> onResume) reactivates rootOwner: loopingPhase,
            // animateFloat, and back dispatch all resume cleanly.
            controller.start().resume()
            crow.motion.Motion.clock = manualClock
            assertTrue(owner.isActive, "onStart must reactivate rootOwner")
            assertTrue(owner.active.peek())
            assertTrue(
                activity.viewForTest.backDispatcher?.hasHandler ?: false,
                "BackDispatcher must restore live handler after onStart",
            )
            assertTrue(activity.viewForTest.backDispatcher?.dispatch() == true)
            assertEquals(1, activity.backCalls)

            activity.targetSignal.value = 20f
            crow.signals.flush()
            stepFrames(3)
            assertTrue(
                activity.anim.peek() < 100f && activity.anim.peek() > 20f,
                "animateFloat should resume animating smoothly after onStart (was ${activity.anim.peek()})",
            )
            assertTrue(
                activity.phase.peek() != stoppedPhase,
                "loopingPhase should resume advancing after onStart",
            )
        } finally {
            controller.destroy()
            crow.motion.Motion.clock = previousClock
            crow.motion.Motion.timeScale = previousTimeScale
        }
    }
}
