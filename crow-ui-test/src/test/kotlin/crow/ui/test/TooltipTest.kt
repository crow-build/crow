package crow.ui.test

import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import crow.runtime.TextState
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.TextField
import crow.ui.TooltipBase
import crow.ui.TooltipState
import crow.ui.anchor
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.TextFieldNode
import crow.ui.padding
import crow.ui.size
import crow.ui.tooltipState
import crow.ui.tooltipTrigger
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Headless host tests for [TooltipState], [Modifier.tooltipTrigger], and [TooltipBase]. */
@RunWith(RobolectricTestRunner::class)
class TooltipTest {

    @Test
    fun longPressShowsTooltipAndTimeoutHidesIt() {
        val anchor = AnchorRef()
        val state = TooltipState(timeout = 1500.milliseconds, timeoutScaler = { d, _ -> d })
        var clicks = 0
        headless(widthDp = 400, heightDp = 600) {
                Column(Modifier.fillMaxSize().padding(top = 200.dp, start = 100.dp)) {
                    Box(
                        Modifier.size(100.dp, 48.dp)
                            .anchor(anchor)
                            .clickable { clicks++ }
                            .tooltipTrigger(state)
                    ) {
                        Text("Action")
                    }
                }
                TooltipBase(state, anchor) {
                    Box(Modifier.size(120.dp, 32.dp)) { Text("Save draft") }
                }
            }
            .use { app ->
                app.settle()
                assertFalse(state.isVisible)
                assertNull(app.findOrNull("Save draft"))

                val trigger = app.find("Action")
                longPress(app, trigger.centerX, trigger.centerY)
                app.settle()

                assertTrue(state.isVisible, "long press should show the tooltip")
                assertNotNull(app.findOrNull("Save draft"))
                assertEquals(0, clicks, "long press must not also fire onClick")

                // Just before the timeout expires, the tooltip is still visible.
                app.frame(dtMillis = 1000L)
                assertTrue(state.isVisible)

                // Past the timeout, it auto-dismisses and unmounts after its exit transition.
                app.frame(dtMillis = 600L)
                assertFalse(state.isVisible)
                app.settle()
                assertNull(app.findOrNull("Save draft"))
            }
    }

    @Test
    @Config(sdk = [34])
    fun timeoutUsesAccessibilityTimeoutScalerAndInfiniteStaysOpen() {
        lateinit var defaultState: TooltipState
        val anchor = AnchorRef()
        headless(widthDp = 400, heightDp = 600) {
                defaultState = tooltipState()
                Box(Modifier.size(80.dp, 40.dp).anchor(anchor)) { Text("Anchor") }
                TooltipBase(defaultState, anchor) { Text("Tip") }
            }
            .use { app ->
                app.settle()
                assertNotNull(
                    defaultState.timeoutScaler,
                    "tooltipState() must attach androidTimeoutScaler",
                )
            }

        // Custom scaler doubling the timeout: still visible past 1x, hidden past 2x.
        val scaledAnchor = AnchorRef()
        var scaledHasControls: Boolean? = null
        val scaled =
            TooltipState(
                timeout = 1000.milliseconds,
                hasControls = true,
                timeoutScaler = { d, controls ->
                    scaledHasControls = controls
                    d * 2
                },
            )
        headless(widthDp = 400, heightDp = 600) {
                Box(Modifier.size(80.dp, 40.dp).anchor(scaledAnchor)) { Text("Anchor") }
                TooltipBase(scaled, scaledAnchor) { Text("Scaled tip") }
            }
            .use { app ->
                app.settle()
                scaled.show()
                app.frame(dtMillis = 0L)
                assertEquals(true, scaledHasControls)
                assertTrue(scaled.isVisible)

                app.frame(dtMillis = 1500L)
                assertTrue(scaled.isVisible, "scaled timeout (2000ms) has not elapsed yet")

                app.frame(dtMillis = 600L)
                assertFalse(scaled.isVisible, "scaled timeout should dismiss after 2000ms")
            }

        // Infinite timeout scaler never auto-dismisses.
        val infiniteAnchor = AnchorRef()
        val infinite =
            TooltipState(
                timeout = 500.milliseconds,
                timeoutScaler = { _, _ -> Duration.INFINITE },
            )
        headless(widthDp = 400, heightDp = 600) {
                Box(Modifier.size(80.dp, 40.dp).anchor(infiniteAnchor)) { Text("Anchor") }
                TooltipBase(infinite, infiniteAnchor) { Text("Persistent tip") }
            }
            .use { app ->
                app.settle()
                infinite.show()
                app.settle()
                app.frame(dtMillis = 60_000L)
                assertTrue(infinite.isVisible, "infinite timeout must not auto-dismiss")
            }
    }

    @Test
    fun tapOutsideHidesTooltipAndStillReachesContentBelow() {
        val anchor = AnchorRef()
        val state = TooltipState(timeout = 5000.milliseconds, timeoutScaler = { d, _ -> d })
        var belowClicks = 0
        headless(widthDp = 400, heightDp = 600) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().height(80.dp).clickable { belowClicks++ }) {
                        Text("Below")
                    }
                    Box(Modifier.height(120.dp))
                    Box(
                        Modifier.size(100.dp, 48.dp)
                            .anchor(anchor)
                            .clickable {}
                            .tooltipTrigger(state)
                    ) {
                        Text("Anchor")
                    }
                }
                TooltipBase(state, anchor) {
                    Box(Modifier.size(140.dp, 40.dp)) { Text("Hint") }
                }
            }
            .use { app ->
                app.settle()
                state.show(persistent = true)
                app.settle()

                // Tapping the tooltip's own surface does not dismiss it.
                val tip = app.find("Hint")
                app.tap(tip.centerX, tip.centerY)
                app.settle()
                assertTrue(state.isVisible, "tap inside tooltip should not dismiss it")
                assertEquals(0, belowClicks)

                // Tapping outside dismisses the tooltip AND delivers the click to "Below".
                app.tap("Below")
                assertFalse(state.isVisible, "tap outside should dismiss the tooltip")
                assertEquals(1, belowClicks, "non-modal tooltip must pass outside touches through")
                app.settle()
                assertNull(app.findOrNull("Hint"))
            }
    }

    @Test
    fun keyboardFocusShowsAndHidesTooltip() {
        val anchor = AnchorRef()
        val state = TooltipState(timeout = 500.milliseconds, timeoutScaler = { d, _ -> d })
        headless(widthDp = 400, heightDp = 600) {
                Column(Modifier.fillMaxSize().padding(top = 150.dp)) {
                    Box(Modifier.size(100.dp, 48.dp).clickable {}) { Text("First") }
                    Box(
                        Modifier.size(100.dp, 48.dp)
                            .anchor(anchor)
                            .clickable {}
                            .tooltipTrigger(state)
                    ) {
                        Text("Trigger")
                    }
                    Box(Modifier.size(100.dp, 48.dp).clickable {}) { Text("Third") }
                }
                TooltipBase(state, anchor) {
                    Box(Modifier.size(120.dp, 32.dp)) { Text("Focus tip") }
                }
            }
            .use { app ->
                app.settle()
                assertFalse(state.isVisible)

                // Move keyboard focus to "First": tooltip stays hidden.
                assertTrue(app.host.focus.moveFocus(forward = true))
                app.settle()
                assertFalse(state.isVisible)

                // Move keyboard focus to "Trigger": tooltip shows persistently.
                assertTrue(app.host.focus.moveFocus(forward = true))
                app.settle()
                assertTrue(state.isVisible, "keyboard focus should show the tooltip")
                assertNotNull(app.findOrNull("Focus tip"))

                // Does not auto-dismiss while still keyboard-focused.
                app.frame(dtMillis = 2000L)
                assertTrue(state.isVisible, "tooltip should stay visible while keyboard-focused")

                // Moving focus to "Third" hides the tooltip.
                assertTrue(app.host.focus.moveFocus(forward = true))
                app.settle()
                assertFalse(state.isVisible, "losing focus should hide the tooltip")
                assertNull(app.findOrNull("Focus tip"))
            }
    }

    @Test
    fun hoverEnterShowsAndHoverExitHidesTooltip() {
        val anchor = AnchorRef()
        val state = TooltipState(timeout = 500.milliseconds, timeoutScaler = { d, _ -> d })
        headless(widthDp = 400, heightDp = 600) {
                Column(Modifier.fillMaxSize().padding(top = 150.dp, start = 100.dp)) {
                    Box(
                        Modifier.size(100.dp, 48.dp)
                            .anchor(anchor)
                            .clickable {}
                            .tooltipTrigger(state)
                    ) {
                        Text("Hover me")
                    }
                }
                TooltipBase(state, anchor) {
                    Box(Modifier.size(120.dp, 32.dp)) { Text("Hover tip") }
                }
            }
            .use { app ->
                app.settle()
                val target = app.find("Hover me")

                dispatchHover(app, MotionEvent.ACTION_HOVER_ENTER, target.centerX, target.centerY)
                app.settle()
                assertTrue(state.isVisible, "hover enter should show the tooltip")
                assertNotNull(app.findOrNull("Hover tip"))

                // Stays open while hovered past the auto-dismiss timeout.
                app.frame(dtMillis = 2000L)
                assertTrue(state.isVisible)

                // Hovering AND keyboard-focusing: exiting hover while focused keeps it visible.
                assertTrue(app.host.focus.moveFocus(forward = true))
                app.settle()
                dispatchHover(app, MotionEvent.ACTION_HOVER_EXIT, target.centerX, target.centerY)
                app.settle()
                assertTrue(state.isVisible, "tooltip stays visible while still keyboard-focused")

                // Clearing focus now hides it.
                app.host.focus.clearFocus()
                app.settle()
                assertFalse(state.isVisible)
                assertNull(app.findOrNull("Hover tip"))
            }
    }

    @Test
    fun defaultPlacementIsAboveCenteredAndFlipsBelowNearTop() {
        val anchor = AnchorRef()
        val state =
            TooltipState(initialVisible = true, timeoutScaler = { _, _ -> Duration.INFINITE })
        var topSpace by signal(200)
        headless(widthDp = 400, heightDp = 600) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().height({ topSpace.dp }))
                    Box(Modifier.padding(start = 150.dp)) {
                        Text("Anchor", modifier = Modifier.size(100.dp, 40.dp).anchor(anchor))
                    }
                }
                TooltipBase(state, anchor, gap = 4.dp) {
                    Text("Tip", modifier = Modifier.size(140.dp, 36.dp))
                }
            }
            .use { app ->
                app.settle()
                val a = app.find("Anchor")
                val tip = app.find("Tip")
                assertNear(a.top - 4f, tip.bottom, "above the anchor by 4dp gap")
                assertNear(a.centerX, tip.centerX, "horizontally centered on the anchor")

                // Move anchor to the very top: not enough room above, so it flips below.
                topSpace = 4
                app.settle()
                val high = app.find("Anchor")
                val flipped = app.find("Tip")
                assertNear(
                    high.bottom + 4f,
                    flipped.top,
                    "flipped below the anchor when near the top",
                )
            }
    }

    @Test
    fun tooltipLeavesFocusAloneAndDismissesOnEscapeAndBack() {
        val anchor = AnchorRef()
        val state = TooltipState(timeoutScaler = { _, _ -> Duration.INFINITE })
        val text = TextState("hello")
        headless(widthDp = 400, heightDp = 600) {
                Column(Modifier.fillMaxSize().padding(top = 120.dp)) {
                    TextField(text, Modifier.fillMaxWidth())
                    Box(
                        Modifier.size(100.dp, 48.dp)
                            .anchor(anchor)
                            .clickable {}
                            .tooltipTrigger(state)
                    ) {
                        Text("Anchor")
                    }
                }
                TooltipBase(state, anchor) {
                    Box(Modifier.size(120.dp, 32.dp)) { Text("Info") }
                }
            }
            .use { app ->
                app.settle()
                app.tap("hello")
                val field = app.host.focus.focused
                assertTrue(field is TextFieldNode)

                state.show(persistent = true)
                app.settle()
                assertTrue(
                    app.host.focus.focused === field,
                    "FocusPolicy.None must leave existing focus alone",
                )

                app.key(KeyEvent.KEYCODE_ESCAPE)
                assertFalse(state.isVisible, "Escape should dismiss the tooltip")

                state.show(persistent = true)
                app.settle()
                assertTrue(app.back(), "Back should dismiss the tooltip")
                assertFalse(state.isVisible)
            }
    }

    @Test
    fun reShowingResetsTimeoutAndUnmountCancelsPendingTimer() {
        val anchor = AnchorRef()
        val state = TooltipState(timeout = 1000.milliseconds, timeoutScaler = { d, _ -> d })
        var mounted by signal(true)
        headless(widthDp = 400, heightDp = 600) {
                if (mounted) {
                    Box(Modifier.size(100.dp, 48.dp).anchor(anchor)) { Text("Anchor") }
                    TooltipBase(state, anchor) { Text("Timer tip") }
                }
            }
            .use { app ->
                app.settle()
                state.show()
                app.frame(dtMillis = 700L)
                assertTrue(state.isVisible)

                // Re-showing resets the 1000ms timer.
                state.show()
                app.frame(dtMillis = 700L)
                assertTrue(state.isVisible, "timer should have been reset by second show()")

                // Unmounting cancels the pending timer cleanly.
                mounted = false
                app.settle()
                app.frame(dtMillis = 2000L)
                assertTrue(state.isVisible, "cancelled timer must not fire after unmount")
            }
    }

    private fun longPress(app: HeadlessApp, xDp: Float, yDp: Float) {
        val x = xDp * app.density
        val y = yDp * app.density
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
        try {
            app.host.dispatchTouchEvent(down)
        } finally {
            down.recycle()
        }
        app.frame(dtMillis = ViewConfiguration.getLongPressTimeout().toLong() + 50L)
        val upTime = SystemClock.uptimeMillis()
        val up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x, y, 0)
        try {
            app.host.dispatchTouchEvent(up)
        } finally {
            up.recycle()
        }
        app.frame(dtMillis = 0L)
    }

    private fun dispatchHover(app: HeadlessApp, action: Int, xDp: Float, yDp: Float) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, xDp * app.density, yDp * app.density, 0)
        try {
            app.host.dispatchGenericMotionEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun assertNear(expected: Float, actual: Float, what: String) {
        assertTrue(abs(expected - actual) < 1.5f, "$what: expected $expected dp, got $actual dp")
    }

    // The handoff's gap 1: a control's own interaction used to replace the trigger's listeners.
    @Test
    fun keyboardFocusOnAButtonShowsItsTooltip() {
        val anchor = AnchorRef()
        val state = TooltipState()
        headless {
            ButtonBase(
                onClick = {},
                modifier = Modifier.size(100.dp, 48.dp).anchor(anchor).tooltipTrigger(state),
            ) {
                Text("Share")
            }
            TooltipBase(state, anchor) { Text("Share link") }
        }
            .use { app ->
                app.settle()
                app.host.focus.moveFocus(forward = true)
                app.settle()
                assertTrue(state.isVisible)
                assertNotNull(app.findOrNull("Share link"))
            }
    }

    // The handoff's gap 2: an info icon that isn't clickable takes focus, hover and long press.
    @Test
    fun aPlainIconWithATooltipTakesFocusAndLongPress() {
        val anchor = AnchorRef()
        val state = TooltipState()
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Box(Modifier.padding(100.dp)) {
                    Box(Modifier.size(48.dp).anchor(anchor).tooltipTrigger(state)) { Text("i") }
                }
                TooltipBase(state, anchor) { Text("More info") }
            }
            .use { app ->
                app.settle()
                assertTrue(app.host.focus.moveFocus(forward = true))
                app.settle()
                assertTrue(state.isVisible)
                app.host.focus.clearFocus()
                app.settle()
                assertFalse(state.isVisible)

                val down = SystemClock.uptimeMillis()
                app.host.onTouchEvent(
                    MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, 120f, 120f, 0)
                )
                org.robolectric.shadows.ShadowLooper.idleMainLooper(
                    ViewConfiguration.getLongPressTimeout().toLong() + 50,
                    java.util.concurrent.TimeUnit.MILLISECONDS,
                )
                app.host.onTouchEvent(
                    MotionEvent.obtain(
                        down,
                        SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_UP,
                        120f,
                        120f,
                        0,
                    )
                )
                app.settle()
                assertTrue(state.isVisible)
            }
    }

    @Test
    fun tooltipBasePersistentAndHasControlsConfigureStateWithoutWrappingScaler() {
        val anchor = AnchorRef()
        var seenHasControls: Boolean? = null
        val state =
            TooltipState(
                timeout = 500.milliseconds,
                timeoutScaler = { d, hasControls ->
                    seenHasControls = hasControls
                    d
                },
            )
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Box(Modifier.padding(100.dp)) {
                    Box(Modifier.size(48.dp).anchor(anchor)) { Text("Anchor") }
                }
                TooltipBase(state, anchor, persistent = true, hasControls = true) {
                    Text("Rich tip")
                }
            }
            .use { app ->
                app.settle()
                assertTrue(state.isPersistent)
                assertTrue(state.hasControls)
                // Non-persistent show() stays open while persistent = true on TooltipBase.
                state.show(persistent = false)
                app.settle()
                app.frame(dtMillis = 3000L)
                assertTrue(state.isVisible, "persistent TooltipBase must not auto-dismiss")

                // Turning persistence off forwards hasControls = true to the original scaler.
                state.isPersistent = false
                state.show(persistent = false)
                assertEquals(true, seenHasControls)
            }
        // Cleanup restores prior flags.
        assertFalse(state.isPersistent)
        assertFalse(state.hasControls)
    }
}
