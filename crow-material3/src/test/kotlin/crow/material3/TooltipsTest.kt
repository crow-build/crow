package crow.material3

import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeProvider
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
import crow.ui.TooltipState
import crow.ui.anchor
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.TextFieldNode
import crow.ui.padding
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.tooltipState
import crow.ui.tooltipTrigger
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TooltipsTest {

    @Test
    fun longPressOnIconButtonShowsPlainTooltipAndTimesOut() {
        val anchor = AnchorRef()
        val state = TooltipState(timeout = 1500.milliseconds, timeoutScaler = { d, _ -> d })
        val expectedBg = lightColorScheme().inverseSurface
        var clicks = 0
        headless(widthDp = 400, heightDp = 600, density = 2f) {
                MaterialTheme {
                    Column(Modifier.fillMaxSize().padding(top = 200.dp, start = 150.dp)) {
                        ButtonBase(
                            onClick = { clicks++ },
                            modifier =
                                Modifier.size(48.dp)
                                    .contentDescription("Add to favorites")
                                    .anchor(anchor)
                                    .tooltipTrigger(state),
                        ) {
                            Text("★")
                        }
                    }
                    PlainTooltip(state = state, anchor = anchor) {
                        Text("Favorite")
                    }
                }
            }
            .use { app ->
                app.settle()
                assertFalse(state.isVisible)
                assertNull(app.findOrNull("Favorite"))

                val iconButton = app.find("Add to favorites")
                longPress(app, iconButton.centerX, iconButton.centerY)
                app.settle()

                assertTrue(
                    state.isVisible,
                    "long press on IconButton-shaped ButtonBase should show PlainTooltip",
                )
                assertEquals(0, clicks, "long press must not fire onClick")
                assertNotNull(app.findOrNull("Favorite"))

                val surfaces = app.findAll { it.background == expectedBg }
                assertEquals(
                    1,
                    surfaces.size,
                    "PlainTooltip should render its inverseSurface container",
                )
                val tipSurface = surfaces.single()
                assertTrue(
                    tipSurface.height >= 24f - 0.5f,
                    "PlainTooltip min height is 24 dp, got ${tipSurface.height} dp",
                )
                assertTrue(
                    abs((iconButton.top - 4f) - tipSurface.bottom) < 2f,
                    "PlainTooltip should sit 4 dp above anchor (anchor.top=${iconButton.top}, tip.bottom=${tipSurface.bottom})",
                )

                // Still visible before timeout expires.
                app.frame(dtMillis = 1000L)
                assertTrue(state.isVisible)

                // Auto-dismisses past the 1500 ms timeout.
                app.frame(dtMillis = 600L)
                assertFalse(state.isVisible, "PlainTooltip should time out after 1500 ms")
                app.settle()
                assertNull(app.findOrNull("Favorite"))
            }
    }

    @Test
    fun tabFocusShowsPlainTooltipUntilFocusLeavesAndTooltipNeverTakesFocus() {
        val anchor = AnchorRef()
        val state = TooltipState(timeout = 500.milliseconds, timeoutScaler = { d, _ -> d })
        headless(widthDp = 400, heightDp = 600, density = 2f) {
                MaterialTheme {
                    Column(Modifier.fillMaxSize().padding(top = 150.dp, start = 40.dp)) {
                        ButtonBase(onClick = {}, modifier = Modifier.size(100.dp, 48.dp)) {
                            Text("First")
                        }
                        ButtonBase(
                            onClick = {},
                            modifier =
                                Modifier.size(48.dp)
                                    .contentDescription("Share")
                                    .anchor(anchor)
                                    .tooltipTrigger(state),
                        ) {
                            Text("↗")
                        }
                        ButtonBase(onClick = {}, modifier = Modifier.size(100.dp, 48.dp)) {
                            Text("Third")
                        }
                    }
                    PlainTooltip(state = state, anchor = anchor) {
                        Text("Share link")
                    }
                }
            }
            .use { app ->
                app.settle()
                assertFalse(state.isVisible)

                // First Tab focuses "First": tooltip stays hidden.
                app.key(KeyEvent.KEYCODE_TAB)
                app.settle()
                assertFalse(state.isVisible)

                // Second Tab focuses the IconButton-shaped trigger: tooltip appears.
                app.key(KeyEvent.KEYCODE_TAB)
                app.settle()
                val focusedTrigger = app.host.focus.focused
                assertNotNull(focusedTrigger)
                assertTrue(state.isVisible, "Tab onto trigger should show PlainTooltip")
                assertNotNull(app.findOrNull("Share link"))

                // Stays open past the auto-dismiss timeout while focused, and never steals focus.
                app.frame(dtMillis = 2000L)
                assertTrue(
                    state.isVisible,
                    "PlainTooltip must remain visible while trigger keeps focus",
                )
                assertTrue(
                    app.host.focus.focused === focusedTrigger,
                    "Tooltip must never take focus",
                )

                // Third Tab moves focus to "Third": tooltip hides.
                app.key(KeyEvent.KEYCODE_TAB)
                app.settle()
                assertFalse(state.isVisible, "PlainTooltip must hide when focus leaves trigger")
                assertNull(app.findOrNull("Share link"))
            }
    }

    @Test
    fun richTooltipWithActionStaysUntilActionOrOutsideTap() {
        val anchor = AnchorRef()
        var actionClicks = 0
        var outsideClicks = 0
        lateinit var state: TooltipState
        headless(widthDp = 400, heightDp = 600, density = 2f) {
                MaterialTheme {
                    state = tooltipState()
                    Column(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxWidth().height(80.dp).clickable { outsideClicks++ }) {
                            Text("Outside target")
                        }
                        Box(Modifier.height(160.dp))
                        Box(Modifier.padding(start = 150.dp)) {
                            ButtonBase(
                                onClick = {},
                                modifier =
                                    Modifier.size(48.dp)
                                        .contentDescription("Permissions")
                                        .anchor(anchor)
                                        .tooltipTrigger(state),
                            ) {
                                Text("i")
                            }
                        }
                    }
                    RichTooltip(
                        state = state,
                        anchor = anchor,
                        title = { Text("Permissions") },
                        action = {
                            TextButton(
                                onClick = {
                                    actionClicks++
                                    state.dismiss()
                                }
                            ) {
                                Text("Learn more")
                            }
                        },
                    ) {
                        Text("Manage who can edit this document.")
                    }
                }
            }
            .use { app ->
                app.settle()
                assertFalse(state.isVisible)

                // Long press opens the rich tooltip.
                val trigger = app.find("Permissions")
                longPress(app, trigger.centerX, trigger.centerY)
                app.settle()
                assertTrue(state.isVisible)
                assertNotNull(app.findOrNull("Manage who can edit this document."))
                assertNotNull(app.findOrNull("Learn more"))

                // With an action, it is persistent and does not auto-dismiss after a long delay.
                app.frame(dtMillis = 10_000L)
                assertTrue(
                    state.isVisible,
                    "RichTooltip with action must stay open until dismissed",
                )

                // Tapping the action invokes it and dismisses the tooltip.
                app.tap("Learn more")
                app.settle()
                assertEquals(1, actionClicks)
                assertFalse(state.isVisible, "Action button should dismiss RichTooltip")
                assertNull(app.findOrNull("Manage who can edit this document."))

                // Re-open via long press, verify persistence again, then dismiss via outside tap.
                longPress(app, trigger.centerX, trigger.centerY)
                app.settle()
                app.frame(dtMillis = 5_000L)
                assertTrue(state.isVisible)

                app.tap("Outside target")
                app.settle()
                assertFalse(state.isVisible, "Outside tap should dismiss RichTooltip")
                assertEquals(
                    1,
                    outsideClicks,
                    "Outside tap should pass through to underlying content",
                )
                assertNull(app.findOrNull("Manage who can edit this document."))
            }
    }

    @Test
    fun richTooltipWithActionReportsHasControlsToTimeoutScaler() {
        val anchor = AnchorRef()
        var observedHasControls: Boolean? = null
        val state =
            TooltipState(
                timeout = 1000.milliseconds,
                hasControls = false,
                timeoutScaler = { duration, hasControls ->
                    observedHasControls = hasControls
                    if (hasControls) duration * 2 else duration
                },
            )
        headless(widthDp = 400, heightDp = 600, density = 2f) {
                MaterialTheme {
                    Box(Modifier.padding(top = 200.dp, start = 100.dp)) {
                        ButtonBase(
                            onClick = {},
                            modifier = Modifier.size(48.dp).anchor(anchor).tooltipTrigger(state),
                        ) {
                            Text("?")
                        }
                    }
                    RichTooltip(
                        state = state,
                        anchor = anchor,
                        persistent = false,
                        action = { TextButton(onClick = { state.dismiss() }) { Text("Got it") } },
                    ) {
                        Text("Uses accessibility timeout for controls.")
                    }
                }
            }
            .use { app ->
                app.settle()
                state.show(persistent = false)
                app.frame(dtMillis = 0L)
                assertEquals(
                    true,
                    observedHasControls,
                    "RichTooltip with action must pass hasControls = true",
                )
                assertTrue(state.isVisible)

                app.frame(dtMillis = 1500L)
                assertTrue(
                    state.isVisible,
                    "Scaled timeout (2000 ms) should still be active at 1500 ms",
                )

                app.frame(dtMillis = 600L)
                assertFalse(state.isVisible, "Scaled timeout should dismiss after 2000 ms")
            }
    }

    @Test
    fun wideTextWrapsAtMaxWidthForPlainAndRichTooltips() {
        val plainAnchor = AnchorRef()
        val richAnchor = AnchorRef()
        val plainState = TooltipState(initialVisible = true, timeoutScaler = { d, _ -> d })
        val richState = TooltipState(initialVisible = false, timeoutScaler = { d, _ -> d })
        val plainBg = lightColorScheme().inverseSurface
        val richBg = lightColorScheme().surfaceContainer
        val longText =
            "This is a deliberately very long tooltip message that should wrap across multiple lines instead of expanding past its Material 3 maximum width."

        headless(widthDp = 480, heightDp = 640, density = 2f) {
                MaterialTheme {
                    Column(Modifier.fillMaxSize().padding(top = 240.dp, start = 200.dp)) {
                        Box(Modifier.size(48.dp).anchor(plainAnchor)) { Text("P") }
                        Box(Modifier.size(48.dp).anchor(richAnchor)) { Text("R") }
                    }
                    PlainTooltip(state = plainState, anchor = plainAnchor) {
                        Text(longText)
                    }
                    RichTooltip(
                        state = richState,
                        anchor = richAnchor,
                        title = { Text("Wrapping rich tooltip") },
                    ) {
                        Text(longText)
                    }
                }
            }
            .use { app ->
                app.settle()
                val plainText = app.find(longText)
                val plainSurface = app.findAll { it.background == plainBg }.single()
                assertTrue(
                    plainSurface.width <= TooltipDefaults.PlainTooltipMaxWidth.value + 0.5f,
                    "PlainTooltip must not exceed 200 dp wide, got ${plainSurface.width} dp",
                )
                assertTrue(
                    plainText.height > 24f,
                    "Wide plain tooltip text should wrap onto multiple lines, got height ${plainText.height} dp",
                )

                plainState.dismiss()
                richState.show(persistent = true)
                app.settle()

                val richText = app.find(longText)
                val richSurface = app.findAll { it.background == richBg }.single()
                assertTrue(
                    richSurface.width <= TooltipDefaults.RichTooltipMaxWidth.value + 0.5f,
                    "RichTooltip must not exceed 320 dp wide, got ${richSurface.width} dp",
                )
                assertTrue(
                    richText.height > 24f,
                    "Wide rich tooltip text should wrap onto multiple lines, got height ${richText.height} dp",
                )
            }
    }

    @Test
    fun setsPaneTitleForTalkBackAndLeavesTextFieldFocusAlone() {
        val anchor = AnchorRef()
        val state = TooltipState(timeoutScaler = { d, _ -> d })
        val textState = TextState("draft")
        headless(widthDp = 400, heightDp = 600, density = 2f) {
                MaterialTheme {
                    Column(
                        Modifier.fillMaxSize().padding(top = 140.dp, start = 24.dp, end = 24.dp)
                    ) {
                        TextField(textState, Modifier.fillMaxWidth())
                        Box(Modifier.size(48.dp).anchor(anchor).tooltipTrigger(state)) {
                            Text("Info")
                        }
                    }
                    PlainTooltip(state = state, anchor = anchor, paneTitle = "Format hint") {
                        Text("Use ISO dates")
                    }
                }
            }
            .use { app ->
                app.settle()
                app.tap("draft")
                val field = app.host.focus.focused
                assertTrue(field is TextFieldNode)

                state.show(persistent = true)
                app.settle()

                assertTrue(
                    app.host.focus.focused === field,
                    "Tooltip must not steal focus from TextField",
                )
                val provider = app.host.accessibilityNodeProvider
                assertNotNull(provider)
                provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
                val panes =
                    (1..200).mapNotNull { id ->
                        provider.createAccessibilityNodeInfo(id)?.paneTitle?.toString()
                    }
                assertTrue(
                    "Format hint" in panes,
                    "Expected paneTitle 'Format hint' in accessibility tree, found $panes",
                )
            }
    }

    @Test
    fun themeSwitchUpdatesOpenTooltipColorsInPlace() {
        val anchor = AnchorRef()
        val state = TooltipState(initialVisible = true, timeoutScaler = { d, _ -> d })
        var dark by signal(false)
        val lightBg = lightColorScheme().inverseSurface
        val darkBg = darkColorScheme().inverseSurface
        headless(widthDp = 400, heightDp = 600, density = 2f) {
                MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                    Box(Modifier.padding(top = 200.dp, start = 150.dp).size(48.dp).anchor(anchor)) {
                        Text("Anchor")
                    }
                    PlainTooltip(state = state, anchor = anchor) {
                        Text("Themed tip")
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(
                    app.findAll { it.background == lightBg }.isNotEmpty(),
                    "Open PlainTooltip should use light inverseSurface",
                )

                dark = true
                app.settle()
                assertTrue(
                    app.findAll { it.background == darkBg }.isNotEmpty(),
                    "Open PlainTooltip should recolor to dark inverseSurface in place",
                )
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
}
