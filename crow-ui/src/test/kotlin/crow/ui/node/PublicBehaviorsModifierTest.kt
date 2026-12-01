package crow.ui.node

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.FocusRequester
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.TooltipState
import crow.ui.clickable
import crow.ui.combinedClickable
import crow.ui.dp
import crow.ui.focusRequester
import crow.ui.focusable
import crow.ui.interaction
import crow.ui.onFocusVisibleChanged
import crow.ui.onHoverChanged
import crow.ui.onLongPress
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.tooltipTrigger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit tests for additive public behavior modifiers: [Modifier.onLongPress],
 * [Modifier.onHoverChanged], and [Modifier.onFocusVisibleChanged].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PublicBehaviorsModifierTest {

    private fun info(app: HeadlessApp, node: LNode): AccessibilityNodeInfo {
        val provider = assertNotNull(app.host.accessibilityNodeProvider)
        provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
        return assertNotNull(provider.createAccessibilityNodeInfo(node.accessibilityId()))
    }

    private fun perform(app: HeadlessApp, node: LNode, action: Int): Boolean {
        val provider = assertNotNull(app.host.accessibilityNodeProvider)
        provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
        return provider.performAction(node.accessibilityId(), action, null)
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

    private fun hover(app: HeadlessApp, action: Int, xDp: Float, yDp: Float) {
        val now = SystemClock.uptimeMillis()
        val event =
            MotionEvent.obtain(now, now, action, xDp * app.density, yDp * app.density, 0).apply {
                source = InputDevice.SOURCE_MOUSE
            }
        try {
            app.host.dispatchGenericMotionEvent(event)
        } finally {
            event.recycle()
        }
    }

    @Test
    fun onLongPressOnPlainNodeDoesNotMakeItClickableAndLetsTapsReachParent() {
        var parentClicks = 0
        var childLongPresses = 0
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Box(Modifier.size(200.dp, 100.dp).clickable { parentClicks++ }) {
                    Box(
                        Modifier.size(48.dp).onLongPress(label = "Show details") {
                            childLongPresses++
                        }
                    ) {
                        Text("i")
                    }
                }
            }
            .use { app ->
                app.settle()
                val parent = app.root.child(0)
                val child = parent.child(0)

                assertNull(child.onClick, "onLongPress must not attach an onClick handler")
                assertEquals(
                    LNode.ROLE_NONE,
                    child.role,
                    "onLongPress must not change the node role",
                )
                assertTrue(child.hapticOnLongClick, "haptic defaults to true")

                val childInfo = info(app, child)
                assertFalse(
                    childInfo.isClickable,
                    "plain node with onLongPress must not become clickable",
                )
                assertTrue(
                    childInfo.isLongClickable,
                    "node with onLongPress must be long-clickable",
                )
                val longClickAction =
                    childInfo.actionList.firstOrNull {
                        it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK
                    }
                assertEquals("Show details", longClickAction?.label?.toString())
                assertNull(
                    childInfo.actionList.firstOrNull { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                )

                // Tapping the child still clicks the clickable parent.
                app.tap(24f, 24f)
                app.settle()
                assertEquals(
                    1,
                    parentClicks,
                    "tap on non-clickable child must reach clickable parent",
                )
                assertEquals(0, childLongPresses)

                // Long-pressing the child invokes onLongPress and does not click the parent.
                longPress(app, 24f, 24f)
                app.settle()
                assertEquals(1, childLongPresses)
                assertEquals(1, parentClicks, "long press on child must not click parent")

                // TalkBack ACTION_LONG_CLICK runs the long press handler.
                assertTrue(perform(app, child, AccessibilityNodeInfo.ACTION_LONG_CLICK))
                assertEquals(2, childLongPresses)
            }
    }

    @Test
    fun onLongPressChainsWithExistingLongPressAndPreservesOnClickLabelsAndHaptic() {
        val order = ArrayList<String>()
        var clicks = 0
        var doubleClicks = 0
        headless(widthDp = 300, heightDp = 240, density = 1f) {
                Column {
                    Box(
                        Modifier.size(120.dp, 48.dp)
                            .combinedClickable(
                                onClickLabel = "Open item",
                                onLongClickLabel = "Item menu",
                                onDoubleClickLabel = "Star item",
                                onLongClick = { order += "first" },
                                onDoubleClick = { doubleClicks++ },
                                onClick = { clicks++ },
                            )
                            .onLongPress { order += "second" }
                    ) {
                        Text("Chained")
                    }

                    Box(
                        Modifier.size(120.dp, 48.dp).onLongPress(label = "Quiet", haptic = false) {
                            order += "quiet"
                        }
                    ) {
                        Text("Quiet")
                    }

                    Box(
                        Modifier.size(120.dp, 48.dp)
                            .onLongPress(label = "First label") { order += "a" }
                            .onLongPress(label = "Second label") { order += "b" }
                    ) {
                        Text("Relabeled")
                    }
                }
            }
            .use { app ->
                app.settle()
                val col = app.root.child(0)
                val chained = col.child(0)
                val quiet = col.child(1)
                val relabeled = col.child(2)

                val chainedInfo = info(app, chained)
                assertTrue(chainedInfo.isClickable)
                assertTrue(chainedInfo.isLongClickable)
                assertEquals(
                    "Open item",
                    chainedInfo.actionList
                        .firstOrNull { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                        ?.label
                        ?.toString(),
                )
                assertEquals(
                    "Item menu",
                    chainedInfo.actionList
                        .firstOrNull { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }
                        ?.label
                        ?.toString(),
                )
                assertEquals(
                    "Star item",
                    chainedInfo.actionList
                        .firstOrNull { it.id == NodeAccessibilityProvider.ACTION_DOUBLE_CLICK }
                        ?.label
                        ?.toString(),
                )

                // Long-press fires earlier handler first, then the added one, without firing
                // onClick.
                longPress(app, 60f, 24f)
                app.settle()
                assertEquals(listOf("first", "second"), order)
                assertEquals(0, clicks)

                // Single tap still invokes preserved onClick after double-tap timeout.
                app.tap(60f, 24f)
                app.frame(ViewConfiguration.getDoubleTapTimeout().toLong() + 50L)
                assertEquals(1, clicks)

                // Double-click action still works.
                assertTrue(perform(app, chained, NodeAccessibilityProvider.ACTION_DOUBLE_CLICK))
                assertEquals(1, doubleClicks)

                // haptic = false is respected.
                assertFalse(
                    quiet.hapticOnLongClick,
                    "haptic = false must disable long-press haptic feedback",
                )

                // Explicit non-null label overrides prior label while still chaining handlers.
                val relabeledInfo = info(app, relabeled)
                assertEquals(
                    "Second label",
                    relabeledInfo.actionList
                        .firstOrNull { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }
                        ?.label
                        ?.toString(),
                )
                order.clear()
                longPress(app, 60f, 120f)
                assertEquals(listOf("a", "b"), order)
            }
    }

    @Test
    fun onLongPressDoesNotFreezeDynamicInteractionDisabledState() {
        var enabled by signal(false)
        var longPresses = 0
        headless(widthDp = 300, heightDp = 120, density = 1f) {
                ButtonBase(
                    onClick = {},
                    enabled = enabled,
                    modifier = Modifier.size(120.dp, 48.dp).onLongPress { longPresses++ },
                ) {
                    Text("Action")
                }
            }
            .use { app ->
                app.settle()
                // Disabled at mount: long press does not fire.
                longPress(app, 60f, 24f)
                assertEquals(0, longPresses)

                // Re-enabling dynamically must allow long press to fire.
                enabled = true
                app.settle()
                longPress(app, 60f, 24f)
                assertEquals(
                    1,
                    longPresses,
                    "onLongPress must not freeze initial Interaction.DISABLED into F_DISABLED",
                )
            }
    }

    @Test
    fun onHoverChangedIsAdditiveAndDoesNotDetachNodeInteraction() {
        val controlInteraction = Interaction()
        val observerA = ArrayList<Boolean>()
        val observerB = ArrayList<Boolean>()
        val plainObserver = ArrayList<Boolean>()

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Column {
                    ButtonBase(
                        onClick = {},
                        interaction = controlInteraction,
                        modifier =
                            Modifier.size(100.dp, 48.dp)
                                .onHoverChanged { observerA += it }
                                .onHoverChanged { observerB += it },
                    ) {
                        Text("Btn")
                    }

                    Box(Modifier.size(100.dp, 48.dp).onHoverChanged { plainObserver += it }) {
                        Text("Plain")
                    }
                }
            }
            .use { app ->
                app.settle()

                hover(app, MotionEvent.ACTION_HOVER_ENTER, 50f, 24f)
                assertTrue(
                    controlInteraction.has(Interaction.HOVERED),
                    "control's Interaction must stay attached",
                )
                assertEquals(listOf(true), observerA)
                assertEquals(listOf(true), observerB)

                hover(app, MotionEvent.ACTION_HOVER_EXIT, 50f, 24f)
                assertFalse(controlInteraction.has(Interaction.HOVERED))
                assertEquals(listOf(true, false), observerA)
                assertEquals(listOf(true, false), observerB)

                // Plain non-clickable node also receives hover enter/exit via onHoverChanged.
                hover(app, MotionEvent.ACTION_HOVER_ENTER, 50f, 72f)
                assertEquals(listOf(true), plainObserver)
                hover(app, MotionEvent.ACTION_HOVER_EXIT, 50f, 72f)
                assertEquals(listOf(true, false), plainObserver)
            }
    }

    @Test
    fun onFocusVisibleChangedIsAdditiveReportsOnlyKeyboardFocusAndPreservesInteraction() {
        val controlInteraction = Interaction()
        val requester = FocusRequester()
        val observerA = ArrayList<Boolean>()
        val observerB = ArrayList<Boolean>()

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Box(
                    Modifier.size(100.dp, 48.dp)
                        .interaction(controlInteraction)
                        .focusable(interaction = controlInteraction)
                        .focusRequester(requester)
                        .onFocusVisibleChanged { observerA += it }
                        .onFocusVisibleChanged { observerB += it }
                ) {
                    Text("Focusable")
                }
            }
            .use { app ->
                app.settle()

                // Programmatic focus is NOT focus-visible: observers must not fire.
                assertTrue(requester.requestFocus())
                assertTrue(controlInteraction.has(Interaction.FOCUSED))
                assertFalse(controlInteraction.has(Interaction.FOCUS_VISIBLE))
                assertEquals(emptyList(), observerA)
                assertEquals(emptyList(), observerB)

                requester.freeFocus()
                assertFalse(controlInteraction.has(Interaction.FOCUSED))
                assertEquals(emptyList(), observerA)
                assertEquals(emptyList(), observerB)

                // Keyboard focus IS focus-visible: both observers AND control's Interaction update.
                app.key(KeyEvent.KEYCODE_TAB)
                assertTrue(controlInteraction.has(Interaction.FOCUSED))
                assertTrue(
                    controlInteraction.has(Interaction.FOCUS_VISIBLE),
                    "control's Interaction must stay attached",
                )
                assertEquals(listOf(true), observerA)
                assertEquals(listOf(true), observerB)

                // Losing keyboard focus reports false to all observers.
                app.host.focus.clearFocus()
                assertFalse(controlInteraction.has(Interaction.FOCUS_VISIBLE))
                assertEquals(listOf(true, false), observerA)
                assertEquals(listOf(true, false), observerB)
            }
    }

    @Test
    fun tooltipTriggerDoesNotAttachTimeoutScalerAndPreservesControlInteractionAndLongClick() {
        val state = TooltipState()
        val interaction = Interaction()
        var existingLongClicks = 0
        var clicks = 0

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Box(
                    Modifier.size(120.dp, 48.dp)
                        .interaction(interaction)
                        .combinedClickable(
                            onClickLabel = "Open",
                            onLongClickLabel = "Menu",
                            onLongClick = { existingLongClicks++ },
                            onClick = { clicks++ },
                        )
                        .tooltipTrigger(state)
                ) {
                    Text("Target")
                }
            }
            .use { app ->
                app.settle()
                // 6c: trigger alone no longer attaches timeoutScaler.
                assertNull(
                    state.timeoutScaler,
                    "tooltipTrigger must not attach timeoutScaler (TooltipBase/tooltipState do)",
                )

                // Hover updates BOTH the control's own Interaction and the tooltip state.
                hover(app, MotionEvent.ACTION_HOVER_ENTER, 60f, 24f)
                assertTrue(
                    interaction.has(Interaction.HOVERED),
                    "tooltipTrigger must not detach control Interaction",
                )
                assertTrue(state.isVisible)
                hover(app, MotionEvent.ACTION_HOVER_EXIT, 60f, 24f)
                assertFalse(interaction.has(Interaction.HOVERED))
                assertFalse(state.isVisible)

                // Long press chains existing onLongClick and shows tooltip, preserving
                // click/labels.
                val node = app.root.child(0)
                val nodeInfo = info(app, node)
                assertEquals(
                    "Open",
                    nodeInfo.actionList
                        .firstOrNull { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                        ?.label
                        ?.toString(),
                )
                assertEquals(
                    "Menu",
                    nodeInfo.actionList
                        .firstOrNull { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }
                        ?.label
                        ?.toString(),
                )
                longPress(app, 60f, 24f)
                assertEquals(1, existingLongClicks, "existing onLongClick must still run")
                assertTrue(state.isVisible, "tooltipTrigger must show tooltip on long press")
                assertEquals(0, clicks)
            }
    }
}
