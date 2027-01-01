@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui.node

import android.content.pm.ApplicationInfo
import android.os.SystemClock
import android.util.Log
import crow.runtime.Ui
import crow.signals.flush
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.ReportFullyDrawn
import crow.ui.SplashHold
import crow.ui.dp
import crow.ui.size
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34])
class SplashHoldActivityTest {
    private companion object {
        var nextReady = signal(false)
        var nextHoldEnabled = true
        var nextDrawnConditions = emptyList<crow.signals.Signal<Boolean>>()
        var nextTimeout: Duration = 3.seconds
        var nextThrowOnFullyDrawn = false
        var nextUntilEvalCount = 0
        var nextDebuggable = true
    }

    class TestSplashActivity : CrowActivity() {
        val ready = nextReady
        val holdEnabled = nextHoldEnabled
        val drawnConditions = nextDrawnConditions
        val timeout = nextTimeout
        val throwOnFullyDrawn = nextThrowOnFullyDrawn
        val mountLateHold = signal(false)
        val lateReady = signal(false)
        var fullyDrawnCalls = 0
            private set

        val viewForTest: CrowView
            get() = hostView

        override fun onCreate(savedInstanceState: android.os.Bundle?) {
            if (nextDebuggable) {
                applicationInfo.flags = applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
            } else {
                applicationInfo.flags =
                    applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
            }
            super.onCreate(savedInstanceState)
        }

        override fun reportFullyDrawn() {
            fullyDrawnCalls++
            if (throwOnFullyDrawn) {
                throw IllegalStateException("Simulated platform failure in reportFullyDrawn")
            }
            super.reportFullyDrawn()
        }

        @Ui
        override fun Content() {
            if (holdEnabled) {
                SplashHold(
                    until = {
                        nextUntilEvalCount++
                        ready.value
                    },
                    timeout = timeout,
                )
            }
            for (condition in drawnConditions) ReportFullyDrawn(until = { condition.value })
            if (mountLateHold.value) {
                SplashHold(until = { lateReady.value }, timeout = 3.seconds)
            }
            Box(Modifier.size(100.dp))
        }
    }

    @BeforeTest
    fun resetState() {
        ShadowLog.clear()
        nextReady = signal(false)
        nextHoldEnabled = true
        nextDrawnConditions = emptyList()
        nextTimeout = 3.seconds
        nextThrowOnFullyDrawn = false
        nextUntilEvalCount = 0
        nextDebuggable = true
    }

    @AfterTest
    fun idleLooper() {
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun reportFullyDrawnWaitsForEveryConditionAndHoldsNoFrame() {
        nextHoldEnabled = false
        val (a, b) = listOf(signal(false), signal(false)).also { nextDrawnConditions = it }
        val controller =
            Robolectric.buildActivity(TestSplashActivity::class.java).create().start().resume()
        val activity = controller.get()
        val vto = activity.viewForTest.viewTreeObserver
        fun frame() {
            flush()
            assertFalse(vto.dispatchOnPreDraw(), "Nothing may be held")
            vto.dispatchOnDraw()
            ShadowLooper.idleMainLooper()
        }
        frame()
        assertEquals(0, activity.fullyDrawnCalls)
        a.value = true
        frame()
        assertEquals(0, activity.fullyDrawnCalls, "the other condition is still false")
        b.value = true
        flush()
        assertEquals(0, activity.fullyDrawnCalls, "only after a frame shows it")
        frame()
        assertEquals(1, activity.fullyDrawnCalls)
        a.value = false
        frame()
        a.value = true
        frame()
        assertEquals(1, activity.fullyDrawnCalls, "a launch is reported once")
        controller.destroy()
    }

    @Test
    fun aConditionOutlastsTheSplashHold() {
        val images = signal(false)
        nextDrawnConditions = listOf(images)
        val controller =
            Robolectric.buildActivity(TestSplashActivity::class.java).create().start().resume()
        val activity = controller.get()
        val vto = activity.viewForTest.viewTreeObserver
        activity.ready.value = true
        flush()
        ShadowLooper.idleMainLooper()
        vto.dispatchOnPreDraw()
        vto.dispatchOnDraw()
        ShadowLooper.idleMainLooper()
        assertEquals(0, activity.fullyDrawnCalls, "the hold alone no longer reports")
        images.value = true
        flush()
        vto.dispatchOnDraw()
        ShadowLooper.idleMainLooper()
        assertEquals(1, activity.fullyDrawnCalls)
        controller.destroy()
    }

    @Test
    fun firstFrameIsHeldUntilSignalReleasesThenReportFullyDrawnFiresOncePostDraw() {
        val controller =
            Robolectric.buildActivity(TestSplashActivity::class.java).create().start().resume()
        val activity = controller.get()
        val vto = activity.viewForTest.viewTreeObserver

        // Pre-draw listener holds the first frame (dispatchOnPreDraw returns true = cancel draw)
        // and checks only the cached boolean without re-evaluating `until` per frame.
        val evalsAfterMount = nextUntilEvalCount
        assertEquals(1, evalsAfterMount)
        assertTrue(vto.dispatchOnPreDraw(), "First frame must be held while ready is false")
        assertTrue(vto.dispatchOnPreDraw(), "Subsequent frames stay held while ready is false")
        assertTrue(vto.dispatchOnPreDraw(), "Third frame stays held while ready is false")
        assertEquals(
            evalsAfterMount,
            nextUntilEvalCount,
            "onPreDraw must check one cached boolean and never poll `until` per frame",
        )
        assertEquals(0, activity.fullyDrawnCalls, "reportFullyDrawn must not fire before release")

        // Flip signal and flush -> hold releases, cached boolean clears, subscribers detach.
        activity.ready.value = true
        flush()
        ShadowLooper.idleMainLooper()

        assertFalse(activity.appHost.window.isSplashHeld.value)
        assertEquals(0, subscriberCount(activity.ready))
        assertEquals(
            0,
            activity.fullyDrawnCalls,
            "reportFullyDrawn waits for first post-release draw",
        )

        // Next pre-draw allows drawing (cancelDraw == false).
        assertFalse(vto.dispatchOnPreDraw(), "Pre-draw must allow drawing after release")

        // First draw schedules post-draw reportFullyDrawn() once.
        vto.dispatchOnDraw()
        ShadowLooper.idleMainLooper()
        assertEquals(1, activity.fullyDrawnCalls)

        // Additional draws never invoke reportFullyDrawn() a second time.
        vto.dispatchOnDraw()
        ShadowLooper.idleMainLooper()
        assertEquals(1, activity.fullyDrawnCalls)

        controller.destroy()
    }

    @Test
    fun timeoutReleasesFirstFrameLogsDebugWarningAndReportsFullyDrawnOnce() {
        nextTimeout = 1500.milliseconds
        nextDebuggable = true

        val controller =
            Robolectric.buildActivity(TestSplashActivity::class.java).create().start().resume()
        val activity = controller.get()
        val vto = activity.viewForTest.viewTreeObserver

        assertTrue(vto.dispatchOnPreDraw(), "Frame must be held before timeout")

        ShadowLooper.idleMainLooper(1400L, TimeUnit.MILLISECONDS)
        assertTrue(vto.dispatchOnPreDraw(), "Frame must remain held just before timeout")
        assertEquals(0, activity.fullyDrawnCalls)

        ShadowLooper.idleMainLooper(200L, TimeUnit.MILLISECONDS)
        assertFalse(activity.appHost.window.isSplashHeld.value)
        assertFalse(vto.dispatchOnPreDraw(), "Frame must release once timeout expires")
        assertEquals(0, subscriberCount(activity.ready))

        // Debug warning was logged on timeout.
        val warnings = ShadowLog.getLogsForTag("CrowActivity").filter { it.type == Log.WARN }
        assertTrue(
            warnings.any { it.msg.contains("SplashHold timed out") },
            "Expected debug timeout warning in Logcat, got: $warnings",
        )

        // First post-release draw invokes reportFullyDrawn() once.
        vto.dispatchOnDraw()
        ShadowLooper.idleMainLooper()
        assertEquals(1, activity.fullyDrawnCalls)

        controller.destroy()
    }

    @Test
    fun viewRootTraversalHoldsFramesAcrossVsyncsUntilTimeoutWithoutPollingUntil() {
        nextTimeout = 500.milliseconds
        val t0 = SystemClock.uptimeMillis()

        // .setup() attaches the window and runs real ViewRootImpl traversals; returning false from
        // OnPreDrawListener keeps rescheduling vsync frames until the 500ms timeout fires.
        val controller = Robolectric.buildActivity(TestSplashActivity::class.java).setup()
        val elapsedMs = SystemClock.uptimeMillis() - t0
        val activity = controller.get()

        assertTrue(
            elapsedMs >= 500L,
            "ViewRootImpl must hold frames until the 500ms timeout (elapsed=${elapsedMs}ms)",
        )
        assertFalse(activity.appHost.window.isSplashHeld.value)
        // Only 1 eval at mount + 1 final check on timeout (zero per-vsync polling).
        assertTrue(
            nextUntilEvalCount <= 2,
            "until must not be polled on every vsync traversal (evals=$nextUntilEvalCount)",
        )
        assertEquals(0, subscriberCount(activity.ready))

        controller.destroy()
    }

    @Test
    fun noHoldNeverHoldsFirstFrameAndNeverCallsReportFullyDrawn() {
        nextHoldEnabled = false

        val controller = Robolectric.buildActivity(TestSplashActivity::class.java).setup()
        val activity = controller.get()
        val vto = activity.viewForTest.viewTreeObserver

        assertFalse(activity.appHost.window.hasSplashHold)
        assertFalse(activity.appHost.window.isSplashHeld.value)
        assertFalse(vto.dispatchOnPreDraw(), "First frame must not be held when no hold exists")

        vto.dispatchOnDraw()
        ShadowLooper.idleMainLooper()
        assertEquals(
            0,
            activity.fullyDrawnCalls,
            "reportFullyDrawn must not be called when no hold existed",
        )

        // Mounting a SplashHold after the first frame has drawn is a one-shot no-op.
        activity.mountLateHold.value = true
        flush()
        ShadowLooper.idleMainLooper()
        assertFalse(activity.appHost.window.isSplashHeld.value)
        assertFalse(vto.dispatchOnPreDraw())
        assertEquals(0, subscriberCount(activity.lateReady))
        assertEquals(0, activity.fullyDrawnCalls)

        controller.destroy()
    }

    @Test
    fun aRestoredActivityNeverHoldsItsFirstFrame() {
        // Rotation or a return from Recents: no system splash, and the hold already ran once.
        val controller =
            Robolectric.buildActivity(TestSplashActivity::class.java)
                .create(android.os.Bundle())
                .start()
                .resume()
        val activity = controller.get()
        val vto = activity.viewForTest.viewTreeObserver

        assertFalse(activity.appHost.window.isSplashHeld.value)
        assertFalse(activity.appHost.window.hasSplashHold)
        assertFalse(
            vto.dispatchOnPreDraw(),
            "A restored activity must draw its first frame at once",
        )
        assertEquals(0, subscriberCount(activity.ready))

        vto.dispatchOnDraw()
        ShadowLooper.idleMainLooper()
        assertEquals(0, activity.fullyDrawnCalls, "reportFullyDrawn is for the launch that held")
        controller.destroy()
    }

    @Test
    fun reportFullyDrawnExceptionIsCaughtGracefully() {
        nextThrowOnFullyDrawn = true
        val controller =
            Robolectric.buildActivity(TestSplashActivity::class.java).create().start().resume()
        val activity = controller.get()
        val vto = activity.viewForTest.viewTreeObserver

        activity.ready.value = true
        flush()
        ShadowLooper.idleMainLooper()

        assertFalse(vto.dispatchOnPreDraw())
        vto.dispatchOnDraw()
        ShadowLooper.idleMainLooper()

        // Caught via runCatching without crashing the activity.
        assertEquals(1, activity.fullyDrawnCalls)
        controller.destroy()
    }
}
