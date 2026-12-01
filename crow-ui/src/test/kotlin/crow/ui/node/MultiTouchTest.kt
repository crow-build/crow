package crow.ui.node

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import crow.runtime.TextState
import crow.signals.renderEffect
import crow.style.Interaction
import crow.ui.Box
import crow.ui.Column
import crow.ui.DraggableState
import crow.ui.HorizontalScroll
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.Orientation
import crow.ui.Text
import crow.ui.TextField
import crow.ui.VerticalScroll
import crow.ui.clickable
import crow.ui.combinedClickable
import crow.ui.dp
import crow.ui.draggable
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.interaction
import crow.ui.size
import crow.ui.test.headless
import crow.ui.width
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Multi-touch pointer tracking tests for [CrowView]: active pointer ID tracking, handover and
 * rebasing on [MotionEvent.ACTION_POINTER_UP], ignoring secondary presses on
 * [MotionEvent.ACTION_POINTER_DOWN], and per-pointer fling velocity.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [OverscrollTest.StretchEdgeEffectShadow::class])
class MultiTouchTest {

    private data class Pointer(val id: Int, val x: Float, val y: Float)

    private fun dispatchMulti(
        host: CrowView,
        downTime: Long,
        eventTime: Long,
        actionMasked: Int,
        actionIndex: Int = 0,
        vararg pointers: Pointer,
    ): Boolean {
        val action =
            when (actionMasked) {
                MotionEvent.ACTION_POINTER_DOWN,
                MotionEvent.ACTION_POINTER_UP ->
                    actionMasked or (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                else -> actionMasked
            }
        val props =
            Array(pointers.size) { i ->
                MotionEvent.PointerProperties().apply {
                    id = pointers[i].id
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            }
        val coords =
            Array(pointers.size) { i ->
                MotionEvent.PointerCoords().apply {
                    x = pointers[i].x
                    y = pointers[i].y
                    pressure = 1f
                    size = 1f
                }
            }
        val event =
            MotionEvent.obtain(
                downTime,
                eventTime,
                action,
                pointers.size,
                props,
                coords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
        return try {
            host.onTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun findFirst(node: LNode, predicate: (LNode) -> Boolean): LNode {
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            findFirstOrNull(node.child(i), predicate)?.let {
                return it
            }
        }
        error("Node not found")
    }

    private fun findFirstOrNull(node: LNode, predicate: (LNode) -> Boolean): LNode? {
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            findFirstOrNull(node.child(i), predicate)?.let {
                return it
            }
        }
        return null
    }

    @Test
    fun liftingFirstFingerMidVerticalScrollHasZeroJump() {
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().height(2000.dp))
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }
                val slop = ViewConfiguration.get(app.host.context).scaledTouchSlop.toFloat()
                val t0 = SystemClock.uptimeMillis()

                // Finger 0 goes down and crosses touch slop to start dragging upward.
                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 150f, 350f)),
                )
                val afterSlopY = 350f - slop - 10f
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 16,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, afterSlopY)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 32,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, afterSlopY - 80f)),
                )
                assertEquals(
                    80,
                    scroll.scrollY,
                    "Finger 0 should have scrolled 80px after crossing slop",
                )

                // Finger 1 lands far away (at y=380 vs finger 0's y=~252).
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 48,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 150f, afterSlopY - 80f),
                    Pointer(1, 150f, 380f),
                )
                assertEquals(80, scroll.scrollY, "Secondary pointer down must not jump scroll")

                // Finger 0 moves -20px while finger 1 jumps wildly to y=40: scroll must track ONLY
                // finger 0.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 64,
                    MotionEvent.ACTION_MOVE,
                    pointers =
                        arrayOf(
                            Pointer(0, 150f, afterSlopY - 100f),
                            Pointer(1, 150f, 40f),
                        ),
                )
                assertEquals(
                    100,
                    scroll.scrollY,
                    "Scroll must follow active pointer 0, ignoring pointer 1 movement",
                )

                // Lift finger 0 while finger 1 is far away at y=360.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 80,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, 150f, afterSlopY - 100f),
                    Pointer(1, 150f, 360f),
                )
                assertEquals(
                    100,
                    scroll.scrollY,
                    "Handover on ACTION_POINTER_UP must produce zero jump",
                )

                // Next MOVE with finger 1 stationary at y=360: still zero jump.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 96,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 150f, 360f)),
                )
                assertEquals(
                    100,
                    scroll.scrollY,
                    "First move after handover at same position must produce zero jump",
                )

                // Finger 1 drags up by 45px: scroll advances by exactly 45px from 100 -> 145.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 112,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 150f, 315f)),
                )
                assertEquals(
                    145,
                    scroll.scrollY,
                    "Scroll should continue smoothly from rebased finger 1",
                )

                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 128,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(1, 150f, 315f)),
                )
            }
    }

    @Test
    fun liftingFirstFingerMidHorizontalScrollHasZeroJump() {
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                HorizontalScroll(Modifier.fillMaxSize()) {
                    Box(Modifier.width(2000.dp).height(200.dp))
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.HSCROLL }
                val slop = ViewConfiguration.get(app.host.context).scaledTouchSlop.toFloat()
                val t0 = SystemClock.uptimeMillis()

                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 260f, 100f)),
                )
                val afterSlopX = 260f - slop - 10f
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 16,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, afterSlopX, 100f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 32,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, afterSlopX - 60f, 100f)),
                )
                assertEquals(60, scroll.scrollX)

                // Second finger lands at x=280, then finger 0 lifts.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 48,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, afterSlopX - 60f, 100f),
                    Pointer(1, 280f, 100f),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 64,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, afterSlopX - 60f, 100f),
                    Pointer(1, 280f, 100f),
                )
                assertEquals(60, scroll.scrollX, "Horizontal handover must produce zero jump")

                // Finger 1 moves left by 50px -> scrollX moves 60 -> 110.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 80,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 230f, 100f)),
                )
                assertEquals(110, scroll.scrollX)

                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 96,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(1, 230f, 100f)),
                )
            }
    }

    @Test
    fun liftingFirstFingerMidLazyColumnScrollHasZeroJump() {
        val items = (0 until 50).toList()
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                LazyColumn(items = items, modifier = Modifier.fillMaxSize()) { item ->
                    Box(Modifier.fillMaxWidth().height(80.dp)) { Text("Item $item") }
                }
            }
            .use { app ->
                val lazy = findFirst(app.root) { it is LazyListNode } as LazyListNode
                val slop = ViewConfiguration.get(app.host.context).scaledTouchSlop.toFloat()
                val t0 = SystemClock.uptimeMillis()

                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 150f, 350f)),
                )
                val afterSlopY = 350f - slop - 10f
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 16,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, afterSlopY)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 32,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, afterSlopY - 120f)),
                )
                app.frame(16L)
                val offsetBeforeHandover = lazy.scrollOffsetFromStart()
                assertEquals(120, offsetBeforeHandover)

                // Finger 1 lands at y=390, finger 0 lifts.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 48,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 150f, afterSlopY - 120f),
                    Pointer(1, 150f, 390f),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 64,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, 150f, afterSlopY - 120f),
                    Pointer(1, 150f, 390f),
                )
                app.frame(16L)
                assertEquals(
                    offsetBeforeHandover,
                    lazy.scrollOffsetFromStart(),
                    "LazyColumn handover must have zero jump",
                )

                // Finger 1 drags up 50px.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 80,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 150f, 340f)),
                )
                app.frame(16L)
                assertEquals(offsetBeforeHandover + 50, lazy.scrollOffsetFromStart())

                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 96,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(1, 150f, 340f)),
                )
            }
    }

    @Test
    fun secondFingerOnButtonDuringScrollDoesNotPressOrClick() {
        var headerClicks = 0
        var itemClicks = 0
        val headerInteraction = Interaction()
        val itemInteraction = Interaction()
        var headerEverPressed = false
        var itemEverPressed = false

        headless(widthDp = 300, heightDp = 500, density = 1f) {
                renderEffect({ headerInteraction.has(Interaction.PRESSED) }) { pressed, _ ->
                    if (pressed) headerEverPressed = true
                }
                renderEffect({ itemInteraction.has(Interaction.PRESSED) }) { pressed, _ ->
                    if (pressed) itemEverPressed = true
                }
                Column(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.fillMaxWidth()
                            .height(80.dp)
                            .interaction(headerInteraction)
                            .clickable { headerClicks++ }
                    ) {
                        Text("Header Button")
                    }
                    VerticalScroll(Modifier.fillMaxWidth().height(420.dp)) {
                        Column(Modifier.fillMaxWidth()) {
                            for (i in 0 until 20) {
                                Box(
                                    Modifier.fillMaxWidth()
                                        .height(80.dp)
                                        .interaction(itemInteraction)
                                        .clickable { itemClicks++ }
                                ) {
                                    Text("Row $i")
                                }
                            }
                        }
                    }
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }
                val slop = ViewConfiguration.get(app.host.context).scaledTouchSlop.toFloat()
                val t0 = SystemClock.uptimeMillis()

                // Start scrolling with finger 0 inside the VerticalScroll (y=380).
                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 150f, 380f)),
                )
                val afterSlopY = 380f - slop - 10f
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 16,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, afterSlopY)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 32,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, afterSlopY - 50f)),
                )
                assertEquals(50, scroll.scrollY)

                // Case 1: Second finger lands on Header Button (y=40) mid-scroll and lifts while
                // finger 0 stays down.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 48,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 150f, afterSlopY - 50f),
                    Pointer(1, 150f, 40f),
                )
                app.frame(150L) // past tap timeout: still must not show pressed
                assertFalse(
                    headerEverPressed,
                    "Second finger on header button during scroll must not press it",
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 200,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 1,
                    Pointer(0, 150f, afterSlopY - 50f),
                    Pointer(1, 150f, 40f),
                )
                assertEquals(
                    0,
                    headerClicks,
                    "Second finger lifting off header button mid-scroll must not click it",
                )

                // Case 2: Second finger lands on a button inside the scroll (y=150), finger 0 lifts
                // (handover),
                // then finger 1 lifts directly on that button.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 220,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 150f, afterSlopY - 50f),
                    Pointer(1, 150f, 150f),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 240,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, 150f, afterSlopY - 50f),
                    Pointer(1, 150f, 150f),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 260,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(1, 150f, 150f)),
                )
                app.frame(16L)

                assertEquals(
                    0,
                    itemClicks,
                    "Second finger releasing on list button after handover must not click it",
                )
                assertFalse(
                    itemEverPressed,
                    "List button must not have entered pressed state during scroll",
                )
                assertEquals(0, headerClicks)
            }
    }

    @Test
    fun flingVelocityAfterHandoverComesFromRemainingPointerOnly() {
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().height(4000.dp))
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }
                val slop = ViewConfiguration.get(app.host.context).scaledTouchSlop.toFloat()

                // Subcase A: Finger 0 drags slowly, hands over to finger 1, finger 1 flings fast
                // upward.
                val t0 = SystemClock.uptimeMillis()
                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 150f, 350f)),
                )
                val afterSlopY = 350f - slop - 10f
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 16,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, afterSlopY)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 32,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, afterSlopY - 20f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 48,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 150f, afterSlopY - 20f),
                    Pointer(1, 150f, 360f),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 64,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, 150f, afterSlopY - 20f),
                    Pointer(1, 150f, 360f),
                )
                // Finger 1 swipes fast upward: -240px over 64ms (~ -3750 px/s).
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 80,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 150f, 300f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 96,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 150f, 240f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 112,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 150f, 180f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 128,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 150f, 120f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 128,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(1, 150f, 120f)),
                )

                val scrollAtReleaseA = scroll.scrollY
                assertEquals(
                    260,
                    scrollAtReleaseA,
                    "Scroll should be 20px (finger 0) + 240px (finger 1)",
                )
                repeat(10) { app.frame(16L) }
                assertTrue(
                    scroll.scrollY > scrollAtReleaseA + 100,
                    "Expected finger 1's fast upward swipe after handover to fling; released=$scrollAtReleaseA, after=${scroll.scrollY}",
                )

                // Wait for fling to settle before subcase B.
                app.settle()
                scroll.scrollY = 500

                // Subcase B: Finger 0 swipes FAST upward while finger 1 stays stationary; finger 0
                // lifts,
                // then stationary finger 1 lifts -> must NOT fling with finger 0's velocity.
                val t1 = SystemClock.uptimeMillis()
                dispatchMulti(
                    app.host,
                    t1,
                    t1,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 150f, 380f)),
                )
                dispatchMulti(
                    app.host,
                    t1,
                    t1 + 16,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, 320f)),
                )
                dispatchMulti(
                    app.host,
                    t1,
                    t1 + 16,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 150f, 320f),
                    Pointer(1, 150f, 350f),
                )
                dispatchMulti(
                    app.host,
                    t1,
                    t1 + 32,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, 220f), Pointer(1, 150f, 350f)),
                )
                dispatchMulti(
                    app.host,
                    t1,
                    t1 + 48,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, 120f), Pointer(1, 150f, 350f)),
                )
                dispatchMulti(
                    app.host,
                    t1,
                    t1 + 48,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, 150f, 120f),
                    Pointer(1, 150f, 350f),
                )
                dispatchMulti(
                    app.host,
                    t1,
                    t1 + 64,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(1, 150f, 350f)),
                )

                val scrollAtReleaseB = scroll.scrollY
                repeat(10) { app.frame(16L) }
                assertEquals(
                    scrollAtReleaseB,
                    scroll.scrollY,
                    "Stationary remaining finger must not inherit lifted finger 0's fling velocity",
                )

                // Subcase C: Active finger 0 swipes fast upward while secondary finger 1 swipes
                // fast DOWNWARD
                // and lifts first -> finger 0's release must fling UPWARD (increasing scrollY),
                // unaffected by finger 1.
                scroll.scrollY = 500
                val t2 = SystemClock.uptimeMillis()
                dispatchMulti(
                    app.host,
                    t2,
                    t2,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 100f, 360f)),
                )
                dispatchMulti(
                    app.host,
                    t2,
                    t2 + 16,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 100f, 300f)),
                )
                dispatchMulti(
                    app.host,
                    t2,
                    t2 + 16,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 100f, 300f),
                    Pointer(1, 200f, 40f),
                )
                dispatchMulti(
                    app.host,
                    t2,
                    t2 + 32,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 100f, 220f), Pointer(1, 200f, 160f)),
                )
                dispatchMulti(
                    app.host,
                    t2,
                    t2 + 48,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 100f, 140f), Pointer(1, 200f, 300f)),
                )
                // Secondary finger 1 lifts first (active finger 0 stays active).
                dispatchMulti(
                    app.host,
                    t2,
                    t2 + 48,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 1,
                    Pointer(0, 100f, 140f),
                    Pointer(1, 200f, 300f),
                )
                dispatchMulti(
                    app.host,
                    t2,
                    t2 + 64,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 100f, 60f)),
                )
                dispatchMulti(
                    app.host,
                    t2,
                    t2 + 64,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(0, 100f, 60f)),
                )

                val scrollAtReleaseC = scroll.scrollY
                repeat(10) { app.frame(16L) }
                assertTrue(
                    scroll.scrollY > scrollAtReleaseC + 100,
                    "Active pointer 0's fling must use pointer 0's velocity, ignoring pointer 1's opposite swipe; released=$scrollAtReleaseC, after=${scroll.scrollY}",
                )
            }
    }

    @Test
    fun draggableRebasesOnHandoverAndReportsActivePointerVelocity() {
        var totalDelta = 0f
        var stoppedVelocity = Float.NaN
        val dragState = DraggableState { d -> totalDelta += d }

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Box(
                    Modifier.size(300.dp, 200.dp)
                        .draggable(
                            state = dragState,
                            orientation = Orientation.Horizontal,
                            startDragImmediately = true,
                            onDragStopped = { v -> stoppedVelocity = v },
                        )
                ) {
                    Text("Drag me")
                }
            }
            .use { app ->
                val t0 = SystemClock.uptimeMillis()
                // Finger 0 goes down at x=100 (startDragImmediately -> dragging right away) and
                // moves to x=150 (+50).
                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 100f, 100f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 16,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, 100f)),
                )
                assertEquals(50f, totalDelta, 0.01f)

                // Finger 1 lands far to the left at x=20, finger 0 lifts.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 32,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 150f, 100f),
                    Pointer(1, 20f, 100f),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 48,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, 150f, 100f),
                    Pointer(1, 20f, 100f),
                )
                assertEquals(50f, totalDelta, 0.01f, "Handover must not jump draggable offset")

                // Finger 1 swipes rightward: 20 -> 70 -> 120 -> 170 (+150px over 48ms).
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 64,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 70f, 100f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 80,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 120f, 100f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 96,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 170f, 100f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 96,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(1, 170f, 100f)),
                )

                assertEquals(
                    200f,
                    totalDelta,
                    0.01f,
                    "Expected 50px from finger 0 + 150px from finger 1",
                )
                assertTrue(
                    stoppedVelocity > 1000f,
                    "Expected positive release velocity from finger 1, got $stoppedVelocity",
                )
            }
    }

    @Test
    fun threePointerChainHandoverKeepsScrollContinuous() {
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().height(2000.dp))
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }
                val slop = ViewConfiguration.get(app.host.context).scaledTouchSlop.toFloat()
                val t0 = SystemClock.uptimeMillis()

                // Finger 0 drags 40px past slop.
                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 100f, 350f)),
                )
                val afterSlopY = 350f - slop - 10f
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 16,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 100f, afterSlopY)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 32,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 100f, afterSlopY - 40f)),
                )
                assertEquals(40, scroll.scrollY)

                // Finger 1 and Finger 2 both land at very different Y coordinates.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 48,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 100f, afterSlopY - 40f),
                    Pointer(1, 150f, 380f),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 64,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 2,
                    Pointer(0, 100f, afterSlopY - 40f),
                    Pointer(1, 150f, 380f),
                    Pointer(2, 200f, 120f),
                )
                assertEquals(40, scroll.scrollY)

                // Lift finger 0 -> hands over to finger 1 (at y=380).
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 80,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, 100f, afterSlopY - 40f),
                    Pointer(1, 150f, 380f),
                    Pointer(2, 200f, 120f),
                )
                assertEquals(40, scroll.scrollY)

                // Finger 1 moves up 30px (380 -> 350) while finger 2 stays at 120.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 96,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 150f, 350f), Pointer(2, 200f, 120f)),
                )
                assertEquals(70, scroll.scrollY)

                // Lift finger 1 -> hands over to finger 2 (at y=120).
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 112,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(1, 150f, 350f),
                    Pointer(2, 200f, 120f),
                )
                assertEquals(70, scroll.scrollY)

                // Finger 2 moves up 25px (120 -> 95).
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 128,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(2, 200f, 95f)),
                )
                assertEquals(95, scroll.scrollY)

                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 144,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(2, 200f, 95f)),
                )
            }
    }

    @Test
    fun handoverBeforeSlopEndsTheLiftedFingersTapAndRebasesSlopOrigin() {
        var button1Clicks = 0
        var button2Clicks = 0
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxWidth()) {
                        Box(Modifier.fillMaxWidth().height(100.dp).clickable { button1Clicks++ }) {
                            Text("B1")
                        }
                        Box(Modifier.fillMaxWidth().height(100.dp).clickable { button2Clicks++ }) {
                            Text("B2")
                        }
                        Box(Modifier.fillMaxWidth().height(1200.dp))
                    }
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }
                val slop = ViewConfiguration.get(app.host.context).scaledTouchSlop.toFloat()
                val t0 = SystemClock.uptimeMillis()

                // Finger 0 goes down on B1 (y=50), does NOT move past slop.
                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 150f, 50f)),
                )
                // Finger 1 goes down on B2 (y=150).
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 16,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 150f, 50f),
                    Pointer(1, 150f, 150f),
                )
                // Finger 0 lifts before dragging: it ends its own tap (B1 clicks, as Android's
                // split touches
                // would), and finger 1 takes over with no press of its own.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 32,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, 150f, 50f),
                    Pointer(1, 150f, 150f),
                )
                assertEquals(1, button1Clicks, "Finger 0's own lift completes its tap on B1")
                // Moves within slop of finger 1's own down (not finger 0's) must not start a drag:
                // if the
                // slop origin stayed at finger 0, the first move would start one and the second
                // would scroll.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 48,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 150f, 148f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 56,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 150f, 150f - slop + 1f)),
                )
                assertEquals(0, scroll.scrollY)

                // Lifting finger 1 over B2 must not click either B1 or B2.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 64,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(1, 150f, 148f)),
                )
                assertEquals(1, button1Clicks, "B1 clicks once, on finger 0's lift only")
                assertEquals(0, button2Clicks, "Secondary pointer must not click B2")

                // Repeat handover before slop, then drag finger 1 past slop -> scrolls smoothly
                // from rebased origin.
                val t1 = t0 + 200
                dispatchMulti(
                    app.host,
                    t1,
                    t1,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 150f, 50f)),
                )
                dispatchMulti(
                    app.host,
                    t1,
                    t1 + 16,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 150f, 50f),
                    Pointer(1, 150f, 300f),
                )
                dispatchMulti(
                    app.host,
                    t1,
                    t1 + 32,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, 150f, 50f),
                    Pointer(1, 150f, 300f),
                )
                val afterSlopY = 300f - slop - 10f
                dispatchMulti(
                    app.host,
                    t1,
                    t1 + 48,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 150f, afterSlopY)),
                )
                dispatchMulti(
                    app.host,
                    t1,
                    t1 + 64,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 150f, afterSlopY - 60f)),
                )
                assertEquals(60, scroll.scrollY)
                dispatchMulti(
                    app.host,
                    t1,
                    t1 + 80,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(1, 150f, afterSlopY - 60f)),
                )
            }
    }

    @Test
    fun nonActivePointerDownAndUpDoesNotCancelActiveButtonClick() {
        var clicks = 0
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.size(120.dp, 120.dp).clickable { clicks++ }) { Text("Btn") }
                }
            }
            .use { app ->
                val t0 = SystemClock.uptimeMillis()
                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 60f, 60f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 16,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 60f, 60f),
                    Pointer(1, 200f, 200f),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 32,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 1,
                    Pointer(0, 60f, 60f),
                    Pointer(1, 200f, 200f),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 48,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(0, 60f, 60f)),
                )
                assertEquals(
                    1,
                    clicks,
                    "Secondary finger tapping elsewhere should not break active pointer click",
                )
            }
    }

    @Test
    fun nonZeroPointerIdsTrackHandoverAndFlingCorrectly() {
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().height(3000.dp))
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }
                val slop = ViewConfiguration.get(app.host.context).scaledTouchSlop.toFloat()
                val t0 = SystemClock.uptimeMillis()

                // Use arbitrary Android pointer IDs (5 and 12) rather than 0 and 1.
                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(5, 150f, 350f)),
                )
                val afterSlopY = 350f - slop - 10f
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 16,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(5, 150f, afterSlopY)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 32,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(5, 150f, afterSlopY - 50f)),
                )
                assertEquals(50, scroll.scrollY)

                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 48,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(5, 150f, afterSlopY - 50f),
                    Pointer(12, 150f, 380f),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 64,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(5, 150f, afterSlopY - 50f),
                    Pointer(12, 150f, 380f),
                )
                assertEquals(
                    50,
                    scroll.scrollY,
                    "Handover between pointer IDs 5 -> 12 must not jump",
                )

                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 80,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(12, 150f, 320f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 96,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(12, 150f, 260f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 112,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(12, 150f, 200f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 112,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(12, 150f, 200f)),
                )

                val released = scroll.scrollY
                assertEquals(230, released)
                repeat(10) { app.frame(16L) }
                assertTrue(
                    scroll.scrollY > released + 100,
                    "Pointer ID 12 should fling cleanly after handover",
                )
            }
    }

    @Test
    fun overscrollStretchHandoverHasZeroJumpAndReleasesOnFinalUp() {
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().height(2000.dp))
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }
                val slop = ViewConfiguration.get(app.host.context).scaledTouchSlop.toFloat()
                val t0 = SystemClock.uptimeMillis()

                // Pull down at scrollY=0 to stretch start edge.
                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 150f, 100f)),
                )
                val afterSlopY = 100f + slop + 10f
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 16,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, afterSlopY)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 32,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, afterSlopY + 120f)),
                )
                val os = assertNotNull(scroll.overscroll)
                val stretchBeforeHandover = os.startEdge.distance
                assertTrue(stretchBeforeHandover > 0f, "Expected positive stretch before handover")

                // Finger 1 lands at y=50 (far above finger 0), finger 0 lifts.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 48,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 150f, afterSlopY + 120f),
                    Pointer(1, 150f, 50f),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 64,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, 150f, afterSlopY + 120f),
                    Pointer(1, 150f, 50f),
                )
                // Stationary move on finger 1 must not jump stretch distance or scrollY.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 80,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(1, 150f, 50f)),
                )
                assertEquals(
                    stretchBeforeHandover,
                    os.startEdge.distance,
                    1e-4f,
                    "Overscroll stretch must not jump on handover",
                )
                assertEquals(0, scroll.scrollY)

                // Final UP releases the overscroll stretch.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 96,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(1, 150f, 50f)),
                )
                assertEquals(0, scroll.scrollY)
            }
    }

    @Test
    fun liftingTheActivePointerBeforeTheTimeoutClicksInsteadOfLongPressing() {
        var longClicks = 0
        var clicks = 0
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.size(150.dp, 150.dp)
                            .combinedClickable(
                                onClick = { clicks++ },
                                onLongClick = { longClicks++ },
                            )
                    ) {
                        Text("Long")
                    }
                }
            }
            .use { app ->
                val t0 = SystemClock.uptimeMillis()
                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 75f, 75f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 50,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 75f, 75f),
                    Pointer(1, 200f, 200f),
                )
                // Finger 0 lifts before the long-press timeout: its tap ends as a click, and no
                // long press follows.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 100,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, 75f, 75f),
                    Pointer(1, 200f, 200f),
                )
                app.frame(ViewConfiguration.getLongPressTimeout().toLong() + 100L)
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 900,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(1, 200f, 200f)),
                )
                assertEquals(
                    0,
                    longClicks,
                    "Long press must not fire after the original finger lifted",
                )
                assertEquals(
                    1,
                    clicks,
                    "Finger 0 lifted on the box within slop: one click, from that lift",
                )
            }
    }

    @Test
    fun multiPointerEventsAfterCancelTouchesAreIgnoredSafely() {
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().height(2000.dp))
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }
                val slop = ViewConfiguration.get(app.host.context).scaledTouchSlop.toFloat()
                val t0 = SystemClock.uptimeMillis()

                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 150f, 350f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 16,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, 350f - slop - 20f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 32,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, 350f - slop - 60f)),
                )
                val beforeCancel = scroll.scrollY
                assertEquals(40, beforeCancel)

                app.host.cancelTouches()

                // Remaining events of the cancelled gesture must be ignored without crashing or
                // scrolling.
                assertFalse(
                    dispatchMulti(
                        app.host,
                        t0,
                        t0 + 48,
                        MotionEvent.ACTION_POINTER_DOWN,
                        actionIndex = 1,
                        Pointer(0, 150f, 250f),
                        Pointer(1, 150f, 350f),
                    )
                )
                assertFalse(
                    dispatchMulti(
                        app.host,
                        t0,
                        t0 + 64,
                        MotionEvent.ACTION_MOVE,
                        pointers = arrayOf(Pointer(0, 150f, 150f), Pointer(1, 150f, 250f)),
                    )
                )
                assertFalse(
                    dispatchMulti(
                        app.host,
                        t0,
                        t0 + 80,
                        MotionEvent.ACTION_POINTER_UP,
                        actionIndex = 0,
                        Pointer(0, 150f, 150f),
                        Pointer(1, 150f, 250f),
                    )
                )
                assertFalse(
                    dispatchMulti(
                        app.host,
                        t0,
                        t0 + 96,
                        MotionEvent.ACTION_UP,
                        pointers = arrayOf(Pointer(1, 150f, 250f)),
                    )
                )
                assertEquals(beforeCancel, scroll.scrollY)
            }
    }

    /**
     * After a handover, Android reuses the lowest free pointer id, so a new finger can sit at index
     * 0 ahead of the active one. The active pointer must be found by id, not read at index 0.
     */
    @Test
    fun activePointerIsReadByIdWhenANewFingerTakesIndexZero() {
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().height(2000.dp))
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }
                val slop = ViewConfiguration.get(app.host.context).scaledTouchSlop.toFloat()
                val t0 = SystemClock.uptimeMillis()
                val afterSlopY = 350f - slop - 10f

                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 150f, 350f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 16,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, afterSlopY)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 32,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, afterSlopY - 80f)),
                )
                assertEquals(80, scroll.scrollY)
                // Finger B (id 1) lands, finger A (id 0) lifts: B is active.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 48,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 150f, afterSlopY - 80f),
                    Pointer(1, 150f, 380f),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 64,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, 150f, afterSlopY - 80f),
                    Pointer(1, 150f, 380f),
                )
                // Finger C reuses id 0 and lands at index 0, ahead of B.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 80,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 0,
                    Pointer(0, 150f, 100f),
                    Pointer(1, 150f, 380f),
                )
                // C jumps around; B moves up 20 px: only B scrolls.
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 96,
                    MotionEvent.ACTION_MOVE,
                    pointers = arrayOf(Pointer(0, 150f, 20f), Pointer(1, 150f, 360f)),
                )
                assertEquals(
                    100,
                    scroll.scrollY,
                    "The scroll must follow B (id 1), not C at index 0",
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 112,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, 150f, 20f),
                    Pointer(1, 150f, 360f),
                )
                assertEquals(
                    100,
                    scroll.scrollY,
                    "A non-active finger lifting must not move the scroll",
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 128,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(1, 150f, 360f)),
                )
            }
    }

    /**
     * After a handover, a draggable's release velocity is the remaining finger's, not the one that
     * flicked and lifted.
     */
    @Test
    fun draggableReleaseVelocityIsTheRemainingFingersAfterAHandover() {
        var stoppedVelocity = Float.NaN
        val dragState = DraggableState {}
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Box(
                    Modifier.size(300.dp, 200.dp)
                        .draggable(
                            state = dragState,
                            orientation = Orientation.Horizontal,
                            startDragImmediately = true,
                            onDragStopped = { v -> stoppedVelocity = v },
                        )
                ) {
                    Text("Drag me")
                }
            }
            .use { app ->
                val t0 = SystemClock.uptimeMillis()
                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 20f, 100f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 8,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 20f, 100f),
                    Pointer(1, 150f, 150f),
                )
                // Finger 0 flicks right fast while finger 1 rests, then lifts: finger 1 takes over.
                for ((i, x) in listOf(80f, 160f, 240f).withIndex()) {
                    dispatchMulti(
                        app.host,
                        t0,
                        t0 + 24 + 16L * i,
                        MotionEvent.ACTION_MOVE,
                        pointers = arrayOf(Pointer(0, x, 100f), Pointer(1, 150f, 150f)),
                    )
                }
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 72,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, 240f, 100f),
                    Pointer(1, 150f, 150f),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 88,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(1, 150f, 150f)),
                )
                assertTrue(
                    kotlin.math.abs(stoppedVelocity) < 100f,
                    "Finger 1 was resting; got $stoppedVelocity",
                )
            }
    }

    /**
     * Two fingers on one button: the first finger's lift clicks it, and the second finger's lift
     * doesn't again.
     */
    @Test
    fun twoFingersOnOneButtonClickItOnce() {
        var clicks = 0
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.size(200.dp, 200.dp).clickable { clicks++ }) { Text("Button") }
                }
            }
            .use { app ->
                val t0 = SystemClock.uptimeMillis()
                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 60f, 60f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 16,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 60f, 60f),
                    Pointer(1, 140f, 140f),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 32,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, 60f, 60f),
                    Pointer(1, 140f, 140f),
                )
                assertEquals(
                    1,
                    clicks,
                    "The finger that pressed the button clicks it when it lifts",
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 48,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(1, 140f, 140f)),
                )
                assertEquals(1, clicks, "The second finger never pressed the button")
            }
    }

    /**
     * A finger that taps a field while another rests on the screen focuses it on its own lift: its
     * tap slop is measured from its own down, before the remaining finger takes over.
     */
    @Test
    fun aFieldTapEndsWithItsOwnFingersLiftWhileAnotherRests() {
        val state = TextState("")
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Column(Modifier.fillMaxSize()) {
                    TextField(state, modifier = Modifier.size(200.dp, 48.dp))
                    Box(Modifier.fillMaxWidth().height(200.dp))
                }
            }
            .use { app ->
                val t0 = SystemClock.uptimeMillis()
                dispatchMulti(
                    app.host,
                    t0,
                    t0,
                    MotionEvent.ACTION_DOWN,
                    pointers = arrayOf(Pointer(0, 50f, 20f)),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 16,
                    MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = 1,
                    Pointer(0, 50f, 20f),
                    Pointer(1, 150f, 200f),
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 32,
                    MotionEvent.ACTION_POINTER_UP,
                    actionIndex = 0,
                    Pointer(0, 50f, 20f),
                    Pointer(1, 150f, 200f),
                )
                assertTrue(
                    app.host.focus.focused is TextFieldNode,
                    "the field tap ended with finger 0's lift",
                )
                dispatchMulti(
                    app.host,
                    t0,
                    t0 + 48,
                    MotionEvent.ACTION_UP,
                    pointers = arrayOf(Pointer(1, 150f, 200f)),
                )
                assertTrue(
                    app.host.focus.focused is TextFieldNode,
                    "finger 1's lift on nothing must not dismiss it",
                )
            }
    }
}
