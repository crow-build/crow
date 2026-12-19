package crow.ui.node

import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.DraggableState
import crow.ui.FocusRequester
import crow.ui.Modifier
import crow.ui.Offset
import crow.ui.Orientation
import crow.ui.SliderBase
import crow.ui.Text
import crow.ui.VerticalScroll
import crow.ui.clickable
import crow.ui.dp
import crow.ui.draggable
import crow.ui.fillMaxWidth
import crow.ui.focusRequester
import crow.ui.focusable
import crow.ui.height
import crow.ui.interaction
import crow.ui.onKeyEvent
import crow.ui.semantics
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.tooltipTrigger
import crow.ui.width
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * The core input and semantics APIs needed by design-system controls (lens-controls, tooltip-base,
 * m3-bottom-sheet): focusable nodes and key events, hover and long press on nodes that aren't
 * clickable, drags that start at the touch down, adjustable ranges and custom accessibility
 * actions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InputSemanticsTest {

    private fun touch(
        app: HeadlessApp,
        action: Int,
        x: Float,
        y: Float,
        down: Long,
        at: Long = SystemClock.uptimeMillis(),
    ) {
        val e = MotionEvent.obtain(down, at, action, x, y, 0)
        app.host.onTouchEvent(e)
        e.recycle()
    }

    private fun hover(app: HeadlessApp, action: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val e = MotionEvent.obtain(now, now, action, x, y, 0)
        e.source = InputDevice.SOURCE_MOUSE
        app.host.onHoverEvent(e)
        e.recycle()
    }

    private fun info(app: HeadlessApp, node: LNode): AccessibilityNodeInfo {
        val provider = assertNotNull(app.host.accessibilityNodeProvider)
        provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
        return assertNotNull(provider.createAccessibilityNodeInfo(node.accessibilityId()))
    }

    private fun perform(app: HeadlessApp, node: LNode, action: Int, args: Bundle? = null): Boolean {
        val provider = assertNotNull(app.host.accessibilityNodeProvider)
        provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
        return provider.performAction(node.accessibilityId(), action, args)
    }

    @crow.runtime.Ui
    private fun TestSlider(
        value: Float,
        @crow.runtime.Once set: (Float) -> Unit,
        @crow.runtime.Once steps: Int = 0,
        @crow.runtime.Once finished: () -> Unit = {},
    ) {
        SliderBase(
            value = value,
            onValueChange = set,
            modifier = Modifier.width(228.dp).height(40.dp),
            valueRange = 0f..1f,
            steps = steps,
            onValueChangeFinished = finished,
            track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
            thumb = { Box(Modifier.size(28.dp)) },
        )
    }

    // lens-controls gap 1: a tap on the track seeks.
    @Test
    fun tappingTheTrackMovesTheSliderThere() {
        var value by signal(0f)
        var finished = 0
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                TestSlider(value, { value = it }, finished = { finished++ })
            }
            .use { app ->
                app.settle()
                app.tap(114f, 20f) // the track's middle: thumb centre 14 + 100 of 200 px travel
                assertEquals(0.5f, value, 0.01f)
                assertEquals(1, finished)
            }
    }

    @Test
    fun aSliderInAVerticalListSeeksOnATapButLetsTheListScroll() {
        var value by signal(0f)
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                VerticalScroll(Modifier.fillMaxWidth().height(200.dp)) {
                    Column {
                        TestSlider(value, { value = it })
                        Box(Modifier.fillMaxWidth().height(600.dp))
                    }
                }
            }
            .use { app ->
                app.settle()
                val scroll = app.root.child(0)
                // A vertical drag starting on the slider scrolls the list and leaves the value
                // alone.
                app.drag(114f, 30f, 114f, -60f)
                assertEquals(0f, value)
                assertTrue(scroll.scrollY > 0, "the list scrolled")
                scroll.scrollY = 0
                app.settle()
                app.tap(114f, 20f)
                assertEquals(0.5f, value, 0.01f)
            }
    }

    // A lagging system can deliver a swipe as a down and an up with nothing between: not a tap.
    @Test
    fun aDownAndAnUpFarApartIsNotATapOnASliderInAList() {
        var value by signal(0f)
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                VerticalScroll(Modifier.fillMaxWidth().height(200.dp)) {
                    Column {
                        TestSlider(value, { value = it })
                        Box(Modifier.fillMaxWidth().height(600.dp))
                    }
                }
            }
            .use { app ->
                app.settle()
                val down = SystemClock.uptimeMillis()
                touch(app, MotionEvent.ACTION_DOWN, 114f, 20f, down)
                touch(app, MotionEvent.ACTION_UP, 114f, 180f, down)
                app.frame(0)
                assertEquals(0f, value)
            }
    }

    @Test
    fun startDragImmediatelyReportsWhereTheDragStartedInTheNodesCoordinates() {
        val started = ArrayList<Offset>()
        var dragged = 0f
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Column {
                    Box(Modifier.fillMaxWidth().height(50.dp))
                    Box(
                        Modifier.width(200.dp)
                            .height(40.dp)
                            .draggable(
                                DraggableState { dragged += it },
                                Orientation.Horizontal,
                                startDragImmediately = true,
                                onDragStarted = { started += it },
                            )
                    )
                }
            }
            .use { app ->
                app.settle()
                val down = SystemClock.uptimeMillis()
                touch(app, MotionEvent.ACTION_DOWN, 30f, 60f, down)
                assertEquals(1, started.size, "the drag starts at the touch down")
                assertEquals(30f, started[0].x, 0.5f)
                assertEquals(10f, started[0].y, 0.5f)
                touch(
                    app,
                    MotionEvent.ACTION_MOVE,
                    34f,
                    60f,
                    down,
                ) // within the touch slop: still feeds the drag
                touch(app, MotionEvent.ACTION_UP, 34f, 60f, down)
                assertEquals(4f, dragged, 0.5f)
            }
    }

    // lens-controls gap 2: TalkBack reads a slider and steps it; Switch Access sets it.
    @Test
    fun aSliderIsAnAdjustableSeekBarForAccessibility() {
        var value by signal(0.5f)
        var finished = 0
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                TestSlider(value, { value = it }, finished = { finished++ })
            }
            .use { app ->
                app.settle()
                val node = app.root.child(0)
                val i = info(app, node)
                assertEquals("android.widget.SeekBar", i.className)
                val ids = i.actionList.map { it.id }
                assertTrue(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in ids)
                assertTrue(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in ids)
                assertTrue(android.R.id.accessibilityActionSetProgress in ids)

                assertTrue(perform(app, node, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
                assertEquals(0.55f, value, 1e-4f)
                assertTrue(perform(app, node, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
                assertTrue(perform(app, node, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
                assertEquals(0.45f, value, 1e-4f)
                val args =
                    Bundle().apply {
                        putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 2f)
                    }
                assertTrue(perform(app, node, android.R.id.accessibilityActionSetProgress, args))
                assertEquals(1f, value, 1e-4f, "clamped to the range")
                app.settle()
                assertFalse(
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in
                        info(app, node).actionList.map { it.id },
                    "nothing past the end",
                )
                assertEquals(4, finished, "each step is a finished change")
            }
    }

    // lens-controls gap 3: the arrow keys step a focused slider.
    @Test
    fun arrowKeysStepAFocusedSliderSnappedToItsStops() {
        var value by signal(0.5f)
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                TestSlider(value, { value = it }, steps = 3)
            }
            .use { app ->
                app.settle()
                assertTrue(
                    app.host.focus.moveFocus(forward = true),
                    "a slider takes keyboard focus",
                )
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals(0.75f, value, 1e-4f)
                app.key(KeyEvent.KEYCODE_DPAD_LEFT)
                app.key(KeyEvent.KEYCODE_DPAD_LEFT)
                assertEquals(0.25f, value, 1e-4f)
                app.key(KeyEvent.KEYCODE_MOVE_END)
                assertEquals(1f, value)
            }
    }

    @Test
    fun keyEventsGoToTheFocusedNodeThenItsAncestors() {
        val heard = ArrayList<String>()
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Box(
                    Modifier.onKeyEvent { e ->
                        if (e.action == KeyEvent.ACTION_DOWN) heard += "outer ${e.keyCode}"
                        e.keyCode == KeyEvent.KEYCODE_A
                    }
                ) {
                    Box(
                        Modifier.size(40.dp).focusable().onKeyEvent { e ->
                            if (e.action == KeyEvent.ACTION_DOWN) heard += "inner ${e.keyCode}"
                            e.keyCode == KeyEvent.KEYCODE_B
                        }
                    )
                }
            }
            .use { app ->
                app.settle()
                assertTrue(app.host.focus.moveFocus(forward = true))
                app.key(KeyEvent.KEYCODE_B)
                app.key(KeyEvent.KEYCODE_A)
                assertEquals(
                    listOf(
                        "inner ${KeyEvent.KEYCODE_B}",
                        "inner ${KeyEvent.KEYCODE_A}",
                        "outer ${KeyEvent.KEYCODE_A}",
                    ),
                    heard,
                )
            }
    }

    @Test
    fun tabMovesFocusAndEnterClicksAFocusedButton() {
        var clicks = 0
        val interaction = Interaction()
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Column {
                    ButtonBase(
                        onClick = { clicks++ },
                        modifier = Modifier.size(80.dp, 40.dp),
                        interaction = interaction,
                    ) {
                        Text("One")
                    }
                    ButtonBase(onClick = {}, modifier = Modifier.size(80.dp, 40.dp)) { Text("Two") }
                }
            }
            .use { app ->
                app.settle()
                app.key(KeyEvent.KEYCODE_TAB)
                assertTrue(
                    interaction.has(Interaction.FOCUS_VISIBLE),
                    "Tab focuses the first button, visibly",
                )
                app.key(KeyEvent.KEYCODE_ENTER)
                assertEquals(1, clicks)
                app.key(KeyEvent.KEYCODE_SPACE)
                assertEquals(2, clicks)
                app.key(KeyEvent.KEYCODE_TAB)
                assertFalse(interaction.has(Interaction.FOCUSED))
            }
    }

    @Test
    fun aFocusRequesterFocusesItsNode() {
        val requester = FocusRequester()
        val interaction = Interaction()
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Box(
                    Modifier.size(40.dp)
                        .focusable(interaction = interaction)
                        .focusRequester(requester)
                )
            }
            .use { app ->
                app.settle()
                assertTrue(requester.requestFocus())
                assertTrue(interaction.has(Interaction.FOCUSED))
                assertFalse(
                    interaction.has(Interaction.FOCUS_VISIBLE),
                    "focus from code isn't keyboard focus",
                )
                requester.freeFocus()
                assertFalse(interaction.has(Interaction.FOCUSED))
                assertNull(app.host.focus.focused)
            }
    }

    // tooltip-base gap 1: several listeners on one node (a control's interaction and a tooltip).
    @Test
    fun hoverAndFocusReachEveryListenerOnANode() {
        val a = Interaction()
        val b = Interaction()
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Box(Modifier.size(80.dp).interaction(a).interaction(b).clickable {})
            }
            .use { app ->
                app.settle()
                hover(app, MotionEvent.ACTION_HOVER_ENTER, 10f, 10f)
                assertTrue(a.has(Interaction.HOVERED) && b.has(Interaction.HOVERED))
                hover(app, MotionEvent.ACTION_HOVER_EXIT, 10f, 10f)
                assertFalse(a.has(Interaction.HOVERED) || b.has(Interaction.HOVERED))
                app.key(KeyEvent.KEYCODE_TAB)
                assertTrue(a.has(Interaction.FOCUS_VISIBLE) && b.has(Interaction.FOCUS_VISIBLE))
            }
    }

    @Test
    fun mouseTrackpadAndStylusHoverFeedInteractionAndClearWhenDisabled() {
        val interaction = Interaction()
        var enabled by signal(true)
        val hoverStyle =
            crow.style.style {
                background(0xFF222222.toInt())
                hovered { background(0xFF00AAFF.toInt()) }
            }
        headless(widthDp = 200, heightDp = 120, density = 1f) {
                crow.ui.ButtonBase(
                    onClick = {},
                    modifier = Modifier.size(80.dp),
                    style = hoverStyle,
                    enabled = enabled,
                    interaction = interaction,
                ) {}
            }
            .use { app ->
                app.settle()
                val sources =
                    intArrayOf(
                        android.view.InputDevice.SOURCE_MOUSE,
                        android.view.InputDevice.SOURCE_MOUSE or
                            android.view.InputDevice.SOURCE_TOUCHPAD,
                        android.view.InputDevice.SOURCE_STYLUS,
                    )
                for (source in sources) {
                    val now = SystemClock.uptimeMillis()
                    val enter =
                        MotionEvent.obtain(now, now, MotionEvent.ACTION_HOVER_ENTER, 20f, 20f, 0)
                            .apply {
                                this.source = source
                            }
                    app.host.dispatchGenericMotionEvent(enter)
                    enter.recycle()
                    app.settle()
                    assertTrue(
                        interaction.has(Interaction.HOVERED),
                        "source=$source should set HOVERED",
                    )
                    assertEquals(
                        0xFF00AAFF.toInt(),
                        app.root.child(0).background,
                        "hovered style should apply for source=$source",
                    )

                    val exit =
                        MotionEvent.obtain(
                                now,
                                now + 10,
                                MotionEvent.ACTION_HOVER_EXIT,
                                20f,
                                20f,
                                0,
                            )
                            .apply {
                                this.source = source
                            }
                    app.host.dispatchGenericMotionEvent(exit)
                    exit.recycle()
                    app.settle()
                    assertFalse(
                        interaction.has(Interaction.HOVERED),
                        "source=$source exit should clear HOVERED",
                    )
                    assertEquals(0xFF222222.toInt(), app.root.child(0).background)
                }

                // Disabling while hovered clears HOVERED immediately.
                hover(app, MotionEvent.ACTION_HOVER_ENTER, 20f, 20f)
                assertTrue(interaction.has(Interaction.HOVERED))
                enabled = false
                app.settle()
                assertFalse(
                    interaction.has(Interaction.HOVERED),
                    "disabling a hovered button must clear HOVERED",
                )
            }
    }

    // tooltip-base gap 2: hover and long press on a node that isn't clickable.
    @Test
    fun aPlainNodeInsideAClickableCardTakesHoverAndLongPress() {
        val card = Interaction()
        val icon = Interaction()
        var cardClicks = 0
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Box(Modifier.size(200.dp, 100.dp).interaction(card).clickable { cardClicks++ }) {
                    Box(Modifier.size(40.dp).interaction(icon))
                }
            }
            .use { app ->
                app.settle()
                hover(app, MotionEvent.ACTION_HOVER_ENTER, 10f, 10f)
                assertTrue(icon.has(Interaction.HOVERED), "the icon is hovered")
                assertTrue(card.has(Interaction.HOVERED), "and so is the card it's in")
                hover(app, MotionEvent.ACTION_HOVER_MOVE, 150f, 50f)
                assertFalse(icon.has(Interaction.HOVERED))
                assertTrue(card.has(Interaction.HOVERED))
                hover(app, MotionEvent.ACTION_HOVER_EXIT, 150f, 50f)
                assertFalse(card.has(Interaction.HOVERED))

                // A tap on the icon still clicks the card.
                app.tap(10f, 10f)
                assertEquals(1, cardClicks)
            }
    }

    @Test
    fun aLongPressGoesToTheDeepestLongClickableNodeEvenIfItIsntClickable() {
        var cardClicks = 0
        var tooltip = 0
        val state = crow.ui.TooltipState()
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Box(Modifier.size(200.dp, 100.dp).clickable { cardClicks++ }) {
                    Box(Modifier.size(40.dp).tooltipTrigger(state))
                }
            }
            .use { app ->
                app.settle()
                val down = SystemClock.uptimeMillis()
                touch(app, MotionEvent.ACTION_DOWN, 10f, 10f, down, down)
                ShadowLooper.idleMainLooper(
                    android.view.ViewConfiguration.getLongPressTimeout().toLong() + 50,
                    TimeUnit.MILLISECONDS,
                )
                touch(app, MotionEvent.ACTION_UP, 10f, 10f, down)
                app.frame(0)
                if (state.isVisible) tooltip++
                assertEquals(1, tooltip, "the long press showed the icon's tooltip")
                assertEquals(0, cardClicks, "and didn't click the card")
                // Keyboard users reach it too: a plain icon with a tooltip takes focus.
                state.dismiss()
                app.key(KeyEvent.KEYCODE_TAB)
                app.key(KeyEvent.KEYCODE_TAB)
                assertTrue(state.isVisible)
            }
    }

    // m3-bottom-sheet gap: custom and standard actions, offered only while available.
    @Test
    fun semanticsActionsAreOfferedWhileAvailableAndPerformed() {
        var expanded by signal(false)
        var archived = 0
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Box(
                    Modifier.size(80.dp).semantics {
                        contentDescription = "Drag handle"
                        expand(available = { !expanded }) {
                            expanded = true
                            true
                        }
                        collapse(available = { expanded }) {
                            expanded = false
                            true
                        }
                        action("Archive") {
                            archived++
                            true
                        }
                    }
                )
            }
            .use { app ->
                app.settle()
                val node = app.root.child(0)
                fun ids() = info(app, node).actionList.map { it.id }
                assertTrue(AccessibilityNodeInfo.ACTION_EXPAND in ids())
                assertFalse(AccessibilityNodeInfo.ACTION_COLLAPSE in ids())
                val archive = info(app, node).actionList.first { it.label == "Archive" }
                assertTrue(perform(app, node, AccessibilityNodeInfo.ACTION_EXPAND))
                app.settle()
                assertTrue(expanded)
                assertFalse(AccessibilityNodeInfo.ACTION_EXPAND in ids())
                assertTrue(AccessibilityNodeInfo.ACTION_COLLAPSE in ids())
                assertFalse(
                    perform(app, node, AccessibilityNodeInfo.ACTION_EXPAND),
                    "not available now",
                )
                assertTrue(perform(app, node, archive.id))
                assertEquals(1, archived)
            }
    }

    @Test
    fun scratchSemanticsScopeRecoversFromExceptionAndHandlesReentrancyAndSiblingActions() {
        var ranA = 0
        var ranB = 0
        // Trigger an exception inside Modifier.semantics after setting fields & actions, then
        // verify the next sibling does not inherit any leaked state from scratchSemanticsScope.
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Column {
                    var threw = false
                    try {
                        Box(
                            Modifier.size(40.dp).semantics {
                                contentDescription = "Leaked"
                                heading()
                                role = LNode.ROLE_SWITCH
                                checked = true
                                expanded = true
                                action("Ghost") { true }
                                error("boom")
                            }
                        )
                    } catch (_: IllegalStateException) {
                        threw = true
                    }
                    assertTrue(threw)
                    Box(Modifier.size(40.dp).semantics { contentDescription = "Clean" })
                    Box(
                        Modifier.size(40.dp).semantics {
                            contentDescription = "First"
                            action("Alpha") {
                                ranA++
                                true
                            }
                        }
                    )
                    Box(
                        Modifier.size(40.dp).semantics {
                            contentDescription = "Second"
                            action("Beta") {
                                ranB++
                                true
                            }
                        }
                    )
                    // Re-entrant semantics block: nested Modifier.semantics applied while outer
                    // scratchSemanticsScope is in use must fall back without clobbering outer.
                    val innerTarget = LNode(LNode.BOX)
                    val uiEnv = (crow.runtime.currentUiScope() as crow.ui.UiNodeScope).env
                    Box(
                        Modifier.size(40.dp).semantics {
                            contentDescription = "Outer"
                            role = LNode.ROLE_TAB
                            Modifier.semantics {
                                contentDescription = "Inner"
                                role = LNode.ROLE_BUTTON
                            }
                                .applyTo(innerTarget, uiEnv)
                            assertEquals("Inner", innerTarget.contentDescription)
                            assertEquals(LNode.ROLE_BUTTON, innerTarget.role)
                        }
                    )
                }
            }
            .use { app ->
                app.settle()
                val col = app.root.child(0)
                // child(0) is the partially-attached Box whose semantics threw; child(1) is Clean.
                val clean = col.child(1)
                assertEquals("Clean", clean.contentDescription)
                assertFalse(clean.isHeading)
                assertEquals(LNode.ROLE_NONE, clean.role)
                assertEquals(LNode.NOT_CHECKABLE, clean.checked)
                assertEquals(LNode.NOT_EXPANDABLE, clean.expanded)
                assertTrue(clean.semanticsActions.isNullOrEmpty())

                val first = col.child(2)
                val second = col.child(3)
                assertEquals(listOf("Alpha"), first.semanticsActions?.map { it.label })
                assertEquals(listOf("Beta"), second.semanticsActions?.map { it.label })
                assertTrue(first.semanticsActions!![0].perform())
                assertTrue(second.semanticsActions!![0].perform())
                assertEquals(1, ranA)
                assertEquals(1, ranB)

                val outer = col.child(4)
                assertEquals("Outer", outer.contentDescription)
                assertEquals(LNode.ROLE_TAB, outer.role)
            }
    }

    @Test
    fun clickableNodeDoesNotAllocateNodeSemanticsExtForRole() {
        headless(widthDp = 200, heightDp = 100, density = 1f) {
                Box(Modifier.size(48.dp).clickable {})
            }
            .use { app ->
                app.settle()
                val node = app.root.child(0)
                assertEquals(LNode.ROLE_BUTTON, node.role)
                assertNull(
                    node.extOrNull?.semantics,
                    "clickable role must live in NodeExt padding without allocating NodeSemanticsExt",
                )
            }
    }
}
