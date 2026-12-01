package crow.ui.node

import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import crow.motion.Spring
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.ui.AnchoredDraggableState
import crow.ui.Box
import crow.ui.Column
import crow.ui.DraggableAnchors
import crow.ui.DraggableState
import crow.ui.Modifier
import crow.ui.NestedScrollConnection
import crow.ui.NestedScrollSource
import crow.ui.Offset
import crow.ui.Orientation
import crow.ui.Text
import crow.ui.VerticalScroll
import crow.ui.anchoredDraggable
import crow.ui.combinedClickable
import crow.ui.dp
import crow.ui.draggable
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.nestedScroll
import crow.ui.semantics
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DragGesturesTest {

    private enum class SwipeState {
        Settled,
        Dismissed,
    }

    private enum class SheetDetent {
        Expanded,
        Partial,
        Hidden,
    }

    private fun dispatchTouch(
        host: CrowView,
        action: Int,
        xPx: Float,
        yPx: Float,
        downTime: Long,
        eventTime: Long,
    ) {
        val event = MotionEvent.obtain(downTime, eventTime, action, xPx, yPx, 0)
        try {
            host.onTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun swipePx(
        app: HeadlessApp,
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        steps: Int = 8,
        durationMs: Long = 200L,
    ) {
        val downTime = SystemClock.uptimeMillis()
        dispatchTouch(app.host, MotionEvent.ACTION_DOWN, fromX, fromY, downTime, downTime)
        val stepDt = maxOf(1L, durationMs / steps)
        for (i in 1..steps) {
            val t = i.toFloat() / steps
            val x = fromX + (toX - fromX) * t
            val y = fromY + (toY - fromY) * t
            val eventTime = downTime + stepDt * i
            app.frame(stepDt)
            dispatchTouch(app.host, MotionEvent.ACTION_MOVE, x, y, downTime, eventTime)
        }
        dispatchTouch(
            app.host,
            MotionEvent.ACTION_UP,
            toX,
            toY,
            downTime,
            downTime + stepDt * steps,
        )
        app.frame(0L)
    }

    // --- combinedClickable ------------------------------------------------------------------

    @Test
    fun longPressFiresOnceAndDoesNotFireClick() {
        var clicks = 0
        var longClicks = 0
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Box(
                    Modifier.size(120.dp, 60.dp)
                        .combinedClickable(
                            onClick = { clicks++ },
                            onLongClick = { longClicks++ },
                        )
                ) {
                    Text("Target")
                }
            }
            .use { app ->
                val downTime = SystemClock.uptimeMillis()
                dispatchTouch(app.host, MotionEvent.ACTION_DOWN, 40f, 30f, downTime, downTime)
                val longTimeout = ViewConfiguration.getLongPressTimeout().toLong()
                app.frame(longTimeout + 50L)
                assertEquals(1, longClicks, "Long press should fire after longPressTimeout")
                assertEquals(0, clicks, "Click should not fire while held")

                // Waiting longer must not fire a second time.
                app.frame(longTimeout + 50L)
                assertEquals(1, longClicks, "Long press must fire only once")

                // Releasing after long press must not trigger onClick.
                dispatchTouch(
                    app.host,
                    MotionEvent.ACTION_UP,
                    40f,
                    30f,
                    downTime,
                    downTime + longTimeout * 2,
                )
                app.frame(16L)
                assertEquals(1, longClicks)
                assertEquals(0, clicks, "Click must not fire on release after long press")
            }
    }

    @Test
    fun longPressCancelsOnDrag() {
        var clicks = 0
        var longClicks = 0
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Box(
                    Modifier.size(200.dp, 100.dp)
                        .combinedClickable(
                            onClick = { clicks++ },
                            onLongClick = { longClicks++ },
                        )
                ) {
                    Text("Target")
                }
            }
            .use { app ->
                val slop = ViewConfiguration.get(app.host.context).scaledTouchSlop.toFloat()
                val downTime = SystemClock.uptimeMillis()
                dispatchTouch(app.host, MotionEvent.ACTION_DOWN, 30f, 30f, downTime, downTime)
                app.frame(50L)
                // Move past touch slop before longPressTimeout elapses.
                dispatchTouch(
                    app.host,
                    MotionEvent.ACTION_MOVE,
                    30f + slop + 20f,
                    30f,
                    downTime,
                    downTime + 50L,
                )
                app.frame(ViewConfiguration.getLongPressTimeout().toLong() + 100L)
                dispatchTouch(
                    app.host,
                    MotionEvent.ACTION_UP,
                    30f + slop + 20f,
                    30f,
                    downTime,
                    downTime + 800L,
                )
                app.frame(16L)
                assertEquals(0, longClicks, "Dragging past touch slop must cancel long press")
            }
    }

    @Test
    fun doubleClickFiresOnTwoQuickTapsAndSuppressesSingleClick() {
        var clicks = 0
        var doubleClicks = 0
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Box(
                    Modifier.size(120.dp, 60.dp)
                        .combinedClickable(
                            onClick = { clicks++ },
                            onDoubleClick = { doubleClicks++ },
                        )
                ) {
                    Text("Double")
                }
            }
            .use { app ->
                val t0 = SystemClock.uptimeMillis()
                dispatchTouch(app.host, MotionEvent.ACTION_DOWN, 40f, 30f, t0, t0)
                dispatchTouch(app.host, MotionEvent.ACTION_UP, 40f, 30f, t0, t0 + 20L)
                app.frame(50L)
                assertEquals(0, clicks, "First tap should wait for doubleTapTimeout")
                assertEquals(0, doubleClicks)

                val t1 = t0 + 70L
                dispatchTouch(app.host, MotionEvent.ACTION_DOWN, 42f, 31f, t1, t1)
                dispatchTouch(app.host, MotionEvent.ACTION_UP, 42f, 31f, t1, t1 + 20L)
                app.frame(ViewConfiguration.getDoubleTapTimeout().toLong() + 50L)
                assertEquals(1, doubleClicks, "Second quick tap should fire onDoubleClick")
                assertEquals(0, clicks, "Single click must not fire after a double click")
            }
    }

    @Test
    fun singleClickFiresAfterDoubleTapTimeoutWhenNoSecondTap() {
        var clicks = 0
        var doubleClicks = 0
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Box(
                    Modifier.size(120.dp, 60.dp)
                        .combinedClickable(
                            onClick = { clicks++ },
                            onDoubleClick = { doubleClicks++ },
                        )
                ) {
                    Text("SingleOrDouble")
                }
            }
            .use { app ->
                val t0 = SystemClock.uptimeMillis()
                dispatchTouch(app.host, MotionEvent.ACTION_DOWN, 40f, 30f, t0, t0)
                dispatchTouch(app.host, MotionEvent.ACTION_UP, 40f, 30f, t0, t0 + 20L)
                assertEquals(0, clicks)
                app.frame(ViewConfiguration.getDoubleTapTimeout().toLong() + 50L)
                assertEquals(1, clicks, "Single click should fire after doubleTapTimeout elapses")
                assertEquals(0, doubleClicks)
            }
    }

    @Test
    fun combinedClickableExposesAccessibilityActionsForEach() {
        var clicks = 0
        var longClicks = 0
        var doubleClicks = 0
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Box(
                    Modifier.size(120.dp, 60.dp)
                        .combinedClickable(
                            onClickLabel = "Open item",
                            onLongClickLabel = "Show menu",
                            onDoubleClickLabel = "Favorite",
                            onClick = { clicks++ },
                            onLongClick = { longClicks++ },
                            onDoubleClick = { doubleClicks++ },
                        )
                ) {
                    Text("Card")
                }
            }
            .use { app ->
                val provider = app.host.accessibilityNodeProvider
                val rootInfo = provider.createAccessibilityNodeInfo(android.view.View.NO_ID)
                assertNotNull(rootInfo)
                assertTrue(rootInfo.childCount > 0)
                // Find the virtual node id for our combinedClickable Box.
                val targetNode = app.root.children!!.first()
                val virtualId = targetNode.accessibilityId()
                val info = provider.createAccessibilityNodeInfo(virtualId)
                assertNotNull(info)
                assertTrue(info.isClickable)
                assertTrue(info.isLongClickable)

                val clickAction =
                    info.actionList.firstOrNull { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                val longClickAction =
                    info.actionList.firstOrNull { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }
                val doubleClickAction =
                    info.actionList.firstOrNull {
                        it.id == NodeAccessibilityProvider.ACTION_DOUBLE_CLICK
                    }
                assertEquals("Open item", clickAction?.label?.toString())
                assertEquals("Show menu", longClickAction?.label?.toString())
                assertEquals("Favorite", doubleClickAction?.label?.toString())

                assertTrue(
                    provider.performAction(virtualId, AccessibilityNodeInfo.ACTION_CLICK, null)
                )
                assertTrue(
                    provider.performAction(virtualId, AccessibilityNodeInfo.ACTION_LONG_CLICK, null)
                )
                assertTrue(
                    provider.performAction(
                        virtualId,
                        NodeAccessibilityProvider.ACTION_DOUBLE_CLICK,
                        null,
                    )
                )
                assertEquals(1, clicks)
                assertEquals(1, longClicks)
                assertEquals(1, doubleClicks)
            }
    }

    @Test
    fun semanticsOnlyLongClickDoesNotTriggerTouchLongPress() {
        var a11yLongClicks = 0
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Box(
                    Modifier.size(120.dp, 60.dp).semantics {
                        onLongClick("Menu") { a11yLongClicks++ }
                    }
                ) {
                    Text("A11yOnly")
                }
            }
            .use { app ->
                val downTime = SystemClock.uptimeMillis()
                dispatchTouch(app.host, MotionEvent.ACTION_DOWN, 40f, 30f, downTime, downTime)
                app.frame(ViewConfiguration.getLongPressTimeout().toLong() + 100L)
                dispatchTouch(app.host, MotionEvent.ACTION_UP, 40f, 30f, downTime, downTime + 800L)
                app.frame(16L)
                assertEquals(
                    0,
                    a11yLongClicks,
                    "Modifier.semantics { onLongClick } must stay accessibility-only",
                )
            }
    }

    // --- draggable --------------------------------------------------------------------------

    @Test
    fun horizontalDragInsideVerticalScrollLocksToRightAxis() {
        var totalHorizontalDelta = 0f
        var startedCount = 0
        var stoppedCount = 0
        var lastVelocity = Float.NaN
        val interaction = Interaction()
        var draggedDuringMove = false

        val dragState = DraggableState { delta ->
            totalHorizontalDelta += delta
            if (interaction.has(Interaction.DRAGGED)) draggedDuringMove = true
        }

        headless(widthDp = 300, heightDp = 300, density = 1f) {
                VerticalScroll(Modifier.size(300.dp, 300.dp)) {
                    Column(Modifier.fillMaxWidth()) {
                        Box(
                            Modifier.fillMaxWidth()
                                .height(100.dp)
                                .draggable(
                                    state = dragState,
                                    orientation = Orientation.Horizontal,
                                    interaction = interaction,
                                    onDragStarted = { startedCount++ },
                                    onDragStopped = { v ->
                                        stoppedCount++
                                        lastVelocity = v
                                    },
                                )
                        ) {
                            Text("Row 0")
                        }
                        for (i in 1..15) {
                            Box(Modifier.fillMaxWidth().height(80.dp)) { Text("Row $i") }
                        }
                    }
                }
            }
            .use { app ->
                val scroller = app.root.children!!.first()
                assertEquals(0, scroller.scrollY)

                // 1. Horizontal swipe on Row 0 -> goes to horizontal draggable, NOT vertical
                // scroll.
                swipePx(
                    app,
                    fromX = 240f,
                    fromY = 50f,
                    toX = 80f,
                    toY = 52f,
                    steps = 8,
                    durationMs = 120L,
                )
                assertEquals(1, startedCount)
                assertEquals(1, stoppedCount)
                assertTrue(
                    totalHorizontalDelta < -50f,
                    "Expected negative horizontal drag delta, got $totalHorizontalDelta",
                )
                assertTrue(
                    lastVelocity < 0f,
                    "Expected negative velocity on leftward swipe, got $lastVelocity",
                )
                assertTrue(
                    draggedDuringMove,
                    "Expected Interaction.DRAGGED to be set while dragging",
                )
                assertFalse(
                    interaction.has(Interaction.DRAGGED),
                    "Expected Interaction.DRAGGED cleared after release",
                )
                assertEquals(
                    0,
                    scroller.scrollY,
                    "Vertical scroll must not move during horizontal drag",
                )

                // 2. Vertical swipe on Row 0 -> goes to vertical scroll, NOT horizontal draggable.
                val deltaBeforeVertical = totalHorizontalDelta
                swipePx(
                    app,
                    fromX = 150f,
                    fromY = 90f,
                    toX = 152f,
                    toY = 10f,
                    steps = 8,
                    durationMs = 120L,
                )
                assertTrue(
                    scroller.scrollY > 0,
                    "Expected vertical list to scroll, scrollY=${scroller.scrollY}",
                )
                assertEquals(
                    deltaBeforeVertical,
                    totalHorizontalDelta,
                    "Horizontal draggable must not move during vertical scroll",
                )
                assertEquals(1, startedCount, "onDragStarted must not fire for vertical scroll")
            }
    }

    @Test
    fun draggableCooperatesWithNestedScrollPreAndPostScroll() {
        var preConsumedTotal = 0f
        var postAvailableTotal = 0f
        var consumedByDrag = 0f
        val maxDrag = 40f

        val connection =
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    val take = available.x * 0.25f
                    preConsumedTotal += take
                    return Offset(take, 0f)
                }

                override fun onPostScroll(
                    consumed: Offset,
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    postAvailableTotal += available.x
                    return available
                }
            }

        val clampedDragState =
            object : DraggableState {
                override fun dispatchRawDelta(delta: Float): Float {
                    val next = (consumedByDrag + delta).coerceIn(0f, maxDrag)
                    val used = next - consumedByDrag
                    consumedByDrag = next
                    return used
                }
            }

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Box(Modifier.size(300.dp, 200.dp).nestedScroll(connection)) {
                    Box(
                        Modifier.size(300.dp, 200.dp)
                            .draggable(
                                state = clampedDragState,
                                orientation = Orientation.Horizontal,
                            )
                    ) {
                        Text("Clamped")
                    }
                }
            }
            .use { app ->
                swipePx(
                    app,
                    fromX = 20f,
                    fromY = 100f,
                    toX = 220f,
                    toY = 100f,
                    steps = 10,
                    durationMs = 150L,
                )
                assertTrue(
                    preConsumedTotal > 10f,
                    "Expected parent onPreScroll to consume 25% of delta, got $preConsumedTotal",
                )
                assertEquals(maxDrag, consumedByDrag, 0.5f, "Draggable should cap at $maxDrag")
                assertTrue(
                    postAvailableTotal > 10f,
                    "Expected leftover past maxDrag to reach onPostScroll, got $postAvailableTotal",
                )
            }
    }

    // --- AnchoredDraggableState & Modifier.anchoredDraggable --------------------------------

    @Test
    fun anchoredSettlesByPositionThreshold() {
        val state =
            AnchoredDraggableState(
                initialValue = SwipeState.Settled,
                anchors =
                    DraggableAnchors {
                        SwipeState.Settled at 0f
                        SwipeState.Dismissed at -200f
                    },
                positionalThreshold = { it * 0.5f },
                velocityThreshold = { 1000f },
                spring = Spring.Snappy,
            )

        headless(widthDp = 300, heightDp = 120, density = 1f) {
                Box(Modifier.size(200.dp, 80.dp).anchoredDraggable(state, Orientation.Horizontal)) {
                    Text("Swipe me")
                }
            }
            .use { app ->
                // 1. Slow drag < 50% (-60px) -> springs back to Settled (0f).
                swipePx(
                    app,
                    fromX = 180f,
                    fromY = 40f,
                    toX = 110f,
                    toY = 40f,
                    steps = 10,
                    durationMs = 500L,
                )
                app.settle()
                assertEquals(SwipeState.Settled, state.settledValue)
                assertEquals(0f, state.offset, 1f)

                // 2. Slow drag > 50% (-140px) -> springs to Dismissed (-200f).
                swipePx(
                    app,
                    fromX = 190f,
                    fromY = 40f,
                    toX = 30f,
                    toY = 40f,
                    steps = 12,
                    durationMs = 600L,
                )
                app.settle()
                assertEquals(SwipeState.Dismissed, state.settledValue)
                assertEquals(SwipeState.Dismissed, state.currentValue)
                assertEquals(-200f, state.offset, 1f)
            }
    }

    @Test
    fun anchoredSettlesByVelocityThreshold() {
        val state =
            AnchoredDraggableState(
                initialValue = SwipeState.Settled,
                anchors =
                    DraggableAnchors {
                        SwipeState.Settled at 0f
                        SwipeState.Dismissed at -300f
                    },
                positionalThreshold = { it * 0.5f },
                velocityThreshold = { 300f },
                spring = Spring.Snappy,
            )

        headless(widthDp = 320, heightDp = 120, density = 1f) {
                Box(Modifier.size(300.dp, 80.dp).anchoredDraggable(state, Orientation.Horizontal)) {
                    Text("Fling me")
                }
            }
            .use { app ->
                // Short, fast leftward fling (only ~60px < 150px positional threshold, but high
                // velocity).
                swipePx(
                    app,
                    fromX = 250f,
                    fromY = 40f,
                    toX = 170f,
                    toY = 40f,
                    steps = 4,
                    durationMs = 40L,
                )
                app.settle()
                assertEquals(
                    SwipeState.Dismissed,
                    state.settledValue,
                    "Fast fling should settle to Dismissed despite short distance",
                )
                assertEquals(-300f, state.offset, 1f)
            }
    }

    @Test
    fun anchoredConfirmValueChangeVetoes() {
        var allowDismiss by signal(false)
        var vetoCount = 0
        val state =
            AnchoredDraggableState(
                initialValue = SwipeState.Settled,
                anchors =
                    DraggableAnchors {
                        SwipeState.Settled at 0f
                        SwipeState.Dismissed at -200f
                    },
                positionalThreshold = { it * 0.4f },
                velocityThreshold = { 300f },
                confirmValueChange = { next ->
                    if (next == SwipeState.Dismissed && !allowDismiss) {
                        vetoCount++
                        false
                    } else {
                        true
                    }
                },
            )

        headless(widthDp = 300, heightDp = 120, density = 1f) {
                Box(Modifier.size(200.dp, 80.dp).anchoredDraggable(state, Orientation.Horizontal)) {
                    Text("Protected")
                }
            }
            .use { app ->
                // Full swipe left while vetoed -> springs back to Settled.
                swipePx(
                    app,
                    fromX = 190f,
                    fromY = 40f,
                    toX = 10f,
                    toY = 40f,
                    steps = 8,
                    durationMs = 120L,
                )
                app.settle()
                assertEquals(1, vetoCount)
                assertEquals(SwipeState.Settled, state.settledValue)
                assertEquals(SwipeState.Settled, state.targetValue)
                assertEquals(0f, state.offset, 1f)

                // Allow dismissal and swipe again -> settles to Dismissed.
                allowDismiss = true
                swipePx(
                    app,
                    fromX = 190f,
                    fromY = 40f,
                    toX = 10f,
                    toY = 40f,
                    steps = 8,
                    durationMs = 120L,
                )
                app.settle()
                assertEquals(SwipeState.Dismissed, state.settledValue)
                assertEquals(-200f, state.offset, 1f)
            }
    }

    @Test
    fun anchoredAppliesTranslationInLayerPhaseAndMultiDetentWorks() {
        val state =
            AnchoredDraggableState(
                initialValue = SheetDetent.Expanded,
                anchors =
                    DraggableAnchors {
                        SheetDetent.Expanded at 0f
                        SheetDetent.Partial at 200f
                        SheetDetent.Hidden at 400f
                    },
                positionalThreshold = { it * 0.5f },
                velocityThreshold = { 500f },
            )

        headless(widthDp = 300, heightDp = 500, density = 1f) {
                Box(Modifier.size(300.dp, 400.dp).anchoredDraggable(state, Orientation.Vertical)) {
                    Text("Sheet")
                }
            }
            .use { app ->
                val sheetNode = app.root.children!!.first()
                assertEquals(0f, sheetNode.layerProperties()[2], 0.01f)

                // Drag down 140px (past 50% of Expanded->Partial) slowly -> settles at Partial
                // (200f).
                swipePx(
                    app,
                    fromX = 150f,
                    fromY = 50f,
                    toX = 150f,
                    toY = 205f,
                    steps = 12,
                    durationMs = 600L,
                )
                app.settle()
                assertEquals(SheetDetent.Partial, state.settledValue)
                assertEquals(200f, state.offset, 1f)
                assertTrue(
                    abs(sheetNode.layerProperties()[2] - 200f) < 1f,
                    "Expected layer translationY=200f, got ${sheetNode.layerProperties()[2]}",
                )
            }
    }
}
