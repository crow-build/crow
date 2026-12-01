package crow.ui.node

import android.view.MotionEvent
import crow.motion.Motion
import crow.signals.renderEffect
import crow.ui.Box
import crow.ui.Dp
import crow.ui.LazyColumn
import crow.ui.LazyGridState
import crow.ui.LazyListState
import crow.ui.LazyRow
import crow.ui.LazyVerticalGrid
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.Text
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.padding
import crow.ui.plus
import crow.ui.size
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric tests on the headless harness for [LazyListState], [LazyGridState], `contentPadding`
 * on [LazyColumn]/[LazyRow]/[LazyVerticalGrid], reactive state reads in the layer phase with zero
 * sibling re-measures, and `animateScrollToItem` exact landing and touch interruption.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LazyStateTest {

    @Test
    fun lazyColumnContentPaddingRestsAtBothEndsAndItemsScrollThroughIt() {
        val state = LazyListState()
        val items = List(20) { "Row $it" }
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                LazyColumn(
                    items = items,
                    state = state,
                    contentPadding =
                        PaddingValues(start = 16.dp, top = 40.dp, end = 12.dp, bottom = 30.dp),
                    modifier = Modifier.fillMaxSize(),
                ) { label ->
                    Box(Modifier.fillMaxWidth().height(100.dp)) {
                        Text(label)
                    }
                }
            }
            .use { app ->
                val listNode = assertNotNull(state.node)
                val first = assertNotNull(listNode.nodes[0])
                // First item rests inside top & cross-axis contentPadding.
                assertEquals(16, first.x)
                assertEquals(40, first.y)
                assertEquals(300 - 16 - 12, first.measuredWidth)
                assertEquals(0, state.firstVisibleItemIndex)
                assertEquals(0, state.firstVisibleItemScrollOffset)
                assertFalse(state.canScrollBackward)
                assertTrue(state.canScrollForward)
                assertEquals(40, state.layoutInfo.beforeContentPadding)
                assertEquals(30, state.layoutInfo.afterContentPadding)

                // Scroll 25 px: item 0 moves into the top padding [15, 115) instead of clipping at
                // y = 40.
                listNode.scrollBy(25)
                app.frame()
                assertEquals(15, first.y)
                assertEquals(0, state.firstVisibleItemIndex)
                assertEquals(25, state.firstVisibleItemScrollOffset)
                assertTrue(state.canScrollBackward)

                // Scroll to the end: last item's bottom rests at viewport - padBottom = 270.
                listNode.scrollBy(10_000)
                app.frame()
                val last = assertNotNull(listNode.nodes[19])
                assertEquals(270, last.y + last.measuredHeight)
                assertFalse(state.canScrollForward)
                assertTrue(state.canScrollBackward)
            }
    }

    @Test
    fun lazyRowContentPaddingRestsAtBothEndsAndItemsScrollThroughIt() {
        val state = LazyListState()
        val items = List(15) { "Card $it" }
        headless(widthDp = 300, heightDp = 120, density = 1f) {
                LazyRow(
                    items = items,
                    state = state,
                    contentPadding =
                        PaddingValues(start = 24.dp, top = 10.dp, end = 20.dp, bottom = 10.dp),
                    modifier = Modifier.fillMaxSize(),
                ) { label ->
                    Box(Modifier.size(100.dp, 80.dp)) {
                        Text(label)
                    }
                }
            }
            .use { app ->
                val listNode = assertNotNull(state.node)
                val first = assertNotNull(listNode.nodes[0])
                assertEquals(24, first.x)
                assertEquals(10, first.y)
                assertEquals(0, state.firstVisibleItemIndex)
                assertEquals(0, state.firstVisibleItemScrollOffset)
                assertFalse(state.canScrollBackward)
                assertTrue(state.canScrollForward)

                // Scroll 15 px: first card enters the start padding [9, 109).
                listNode.scrollBy(15)
                app.frame()
                assertEquals(9, first.x)
                assertEquals(0, state.firstVisibleItemIndex)
                assertEquals(15, state.firstVisibleItemScrollOffset)

                // Scroll to the end: last card's right edge rests at viewport - padEnd = 280.
                listNode.scrollBy(10_000)
                app.frame()
                val last = assertNotNull(listNode.nodes[14])
                assertEquals(280, last.x + last.measuredWidth)
                assertFalse(state.canScrollForward)
                assertTrue(state.canScrollBackward)
            }
    }

    @Test
    fun lazyVerticalGridContentPaddingAndModifierPaddingComposeCleanly() {
        val state = LazyGridState()
        val items = List(20) { "Tile $it" }
        val composedPadding =
            PaddingValues(horizontal = 10.dp, vertical = 12.dp) +
                PaddingValues(start = 6.dp, top = 20.dp, end = 4.dp, bottom = 18.dp)
        headless(widthDp = 340, heightDp = 300, density = 1f) {
                LazyVerticalGrid(
                    items = items,
                    columns = 2,
                    state = state,
                    horizontalSpacing = 10.dp,
                    verticalSpacing = 10.dp,
                    contentPadding = composedPadding,
                    // Outer modifier padding (simulating insets padding) composes with
                    // contentPadding.
                    modifier =
                        Modifier.fillMaxSize()
                            .padding(start = 4.dp, top = 8.dp, end = 6.dp, bottom = 2.dp),
                ) { label ->
                    Box(Modifier.fillMaxWidth().height(100.dp)) {
                        Text(label)
                    }
                }
            }
            .use { app ->
                val gridNode = assertNotNull(state.node)
                // Outer padding: left=4, top=8, right=6, bottom=2 -> inner viewport = 330 x 290.
                // contentPadding: start=16, top=32, end=14, bottom=30.
                // Column width = (330 - 16 - 14 - 10) / 2 = 145.
                val item0 = assertNotNull(gridNode.nodes[0])
                val item1 = assertNotNull(gridNode.nodes[1])
                assertEquals(4 + 16, item0.x)
                assertEquals(8 + 32, item0.y)
                assertEquals(145, item0.measuredWidth)
                assertEquals(4 + 16 + 145 + 10, item1.x)
                assertEquals(8 + 32, item1.y)
                assertEquals(32, state.layoutInfo.beforeContentPadding)
                assertEquals(30, state.layoutInfo.afterContentPadding)
                assertEquals(290, state.layoutInfo.viewportEndOffset)
                assertFalse(state.canScrollBackward)
                assertTrue(state.canScrollForward)

                // Scroll 20 px: line 0 moves into the top contentPadding [8 + 12, ...).
                gridNode.scrollBy(20)
                app.frame()
                assertEquals(8 + 12, item0.y)
                assertEquals(0, state.firstVisibleItemIndex)
                assertEquals(20, state.firstVisibleItemScrollOffset)

                // Scroll to the end: last line rests padBottom (30) above inner viewport bottom (8
                // + 290).
                gridNode.scrollBy(10_000)
                app.frame()
                val last = assertNotNull(gridNode.nodes[19])
                assertEquals(8 + 290 - 30, last.y + last.measuredHeight)
                assertFalse(state.canScrollForward)
                assertTrue(state.canScrollBackward)
            }
    }

    @Test
    fun reactiveIndexUpdatesSiblingInLayerPhaseWithZeroSiblingMeasures() {
        val state = LazyListState()
        val items = List(30) { "Item $it" }
        var observedIndex = -1
        var observedOffset = -1
        var observedVisibleCount = -1
        var layerAlpha = -1f
        var siblingMeasureCount = 0

        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    LazyColumn(
                        items = items,
                        state = state,
                        modifier = Modifier.fillMaxSize(),
                    ) { label ->
                        Box(Modifier.fillMaxWidth().height(100.dp)) {
                            Text(label)
                        }
                    }
                    // Sibling reads reactive index in graphicsLayer (layer phase only).
                    Box(
                        Modifier.size(48.dp).graphicsLayer {
                            val a = if (state.firstVisibleItemIndex > 0) 1f else 0f
                            alpha = a
                            layerAlpha = a
                        }
                    ) {
                        Text("Top")
                    }
                }
                renderEffect({ state.firstVisibleItemIndex }) { idx, _ -> observedIndex = idx }
                renderEffect({ state.firstVisibleItemScrollOffset }) { off, _ ->
                    observedOffset = off
                }
                renderEffect({ state.layoutInfo.visibleItems.size }) { count, _ ->
                    observedVisibleCount = count
                }
            }
            .use { app ->
                // Attach a measure hook on the sibling's child: LNode.measure() invokes
                // measureHooks
                // before its clean-cache early return, so the child's hook fires only if siblingBox
                // actually re-measures.
                val rootBox = app.root.child(0)
                val siblingChild = rootBox.child(1).child(0)
                siblingChild.addMeasureHook { siblingMeasureCount++ }

                assertEquals(0, observedIndex)
                assertEquals(0, observedOffset)
                assertEquals(3, observedVisibleCount)
                assertEquals(0f, layerAlpha)
                assertEquals(listOf(0, 1, 2), state.layoutInfo.visibleItems.map { it.index })
                assertEquals(30, state.layoutInfo.totalItemsCount)

                // Drag upward by 250 px (past item 0 and item 1 -> firstVisibleItemIndex becomes
                // 2).
                val measuresBeforeScroll = siblingMeasureCount
                app.drag(150f, 260f, 150f, 10f)
                app.frame()

                assertTrue(
                    state.firstVisibleItemIndex >= 2,
                    "expected index >= 2, got ${state.firstVisibleItemIndex}",
                )
                assertEquals(state.firstVisibleItemIndex, observedIndex)
                assertEquals(state.firstVisibleItemScrollOffset, observedOffset)
                assertEquals(
                    1f,
                    layerAlpha,
                    "graphicsLayer alpha should update to 1f in the same frame",
                )
                assertEquals(
                    measuresBeforeScroll,
                    siblingMeasureCount,
                    "scrolling must not re-measure sibling",
                )
                // Retained off-screen items must NOT leak into layoutInfo.visibleItems.
                assertTrue(
                    state.layoutInfo.visibleItems.all {
                        it.offset + it.size > 0 && it.offset < 300
                    },
                    "layoutInfo.visibleItems must only contain visible items: ${state.layoutInfo.visibleItems}",
                )
            }
    }

    @Test
    fun animateScrollToItemLandsExactlyNearFarVariableHeightsAndWithPadding() {
        val state = LazyListState()
        val heights = List(60) { i -> 60 + (i % 5) * 25 } // 60, 85, 110, 135, 160 repeating
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                LazyColumn(
                    items = heights.indices.toList(),
                    state = state,
                    contentPadding = PaddingValues(top = 24.dp, bottom = 20.dp),
                    modifier = Modifier.fillMaxSize(),
                ) { idx ->
                    Box(Modifier.fillMaxWidth().height(Dp(heights[idx].toFloat()))) {
                        Text("Row $idx")
                    }
                }
            }
            .use { app ->
                // 1. Near target with offset.
                state.animateScrollToItem(4, offset = 15)
                app.frame()
                // Mid-flight: hasn't jumped instantly.
                assertTrue(
                    state.firstVisibleItemIndex < 4 || state.firstVisibleItemScrollOffset < 15
                )
                app.settle()
                assertEquals(4, state.firstVisibleItemIndex)
                assertEquals(15, state.firstVisibleItemScrollOffset)
                assertEquals(24 - 15, state.node?.nodes?.get(4)?.y)

                // 2. Far target (> 3 viewports away) with variable heights.
                state.animateScrollToItem(45, offset = 10)
                app.settle()
                assertEquals(45, state.firstVisibleItemIndex)
                assertEquals(10, state.firstVisibleItemScrollOffset)
                assertEquals(24 - 10, state.node?.nodes?.get(45)?.y)

                // 3. Back to top (index 0, offset 0).
                state.animateScrollToItem(0, offset = 0)
                app.settle()
                assertEquals(0, state.firstVisibleItemIndex)
                assertEquals(0, state.firstVisibleItemScrollOffset)
                assertEquals(24, state.node?.nodes?.get(0)?.y)
                assertFalse(state.canScrollBackward)
            }
    }

    @Test
    fun animateScrollToItemYieldsToTouchInterruption() {
        val state = LazyListState()
        val items = List(50) { "Row $it" }
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                LazyColumn(
                    items = items,
                    state = state,
                    modifier = Modifier.fillMaxSize(),
                ) { label ->
                    Box(Modifier.fillMaxWidth().height(100.dp)) {
                        Text(label)
                    }
                }
            }
            .use { app ->
                state.animateScrollToItem(10)
                app.frames(4)
                val midIndex = state.firstVisibleItemIndex
                val midOffset = state.firstVisibleItemScrollOffset
                assertTrue(midIndex > 0 || midOffset > 0, "animation should have started")
                assertTrue(midIndex < 10, "animation should still be mid-flight (index=$midIndex)")

                // Touch down cancels the animation without snapping to item 10.
                val down = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 150f, 150f, 0)
                val up = MotionEvent.obtain(0L, 16L, MotionEvent.ACTION_UP, 150f, 150f, 0)
                app.host.dispatchTouchEvent(down)
                app.host.dispatchTouchEvent(up)
                down.recycle()
                up.recycle()

                app.settle()
                assertEquals(midIndex, state.firstVisibleItemIndex)
                assertEquals(midOffset, state.firstVisibleItemScrollOffset)
            }
    }

    @Test
    fun animateScrollToItemLandsImmediatelyUnderReducedMotion() {
        val state = LazyListState()
        val items = List(40) { "Row $it" }
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                LazyColumn(
                    items = items,
                    state = state,
                    modifier = Modifier.fillMaxSize(),
                ) { label ->
                    Box(Modifier.fillMaxWidth().height(100.dp)) {
                        Text(label)
                    }
                }
            }
            .use { app ->
                Motion.timeScale = 0f
                state.animateScrollToItem(12, offset = 30)
                app.frame()
                assertEquals(12, state.firstVisibleItemIndex)
                assertEquals(30, state.firstVisibleItemScrollOffset)
            }
    }

    @Test
    fun lazyGridStateIsReactiveAndAnimateScrollToItemLandsExactly() {
        val state = LazyGridState()
        val items = List(60) { "Card $it" }
        var observedIndex = -1
        var layerAlpha = -1f
        var siblingMeasureCount = 0

        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    LazyVerticalGrid(
                        items = items,
                        columns = 2,
                        state = state,
                        horizontalSpacing = 10.dp,
                        verticalSpacing = 10.dp,
                        contentPadding = PaddingValues(top = 16.dp, bottom = 16.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) { label ->
                        Box(Modifier.fillMaxWidth().height(100.dp)) {
                            Text(label)
                        }
                    }
                    Box(
                        Modifier.size(40.dp).graphicsLayer {
                            val a = if (state.firstVisibleItemIndex > 0) 1f else 0f
                            alpha = a
                            layerAlpha = a
                        }
                    ) {
                        Text("Top")
                    }
                }
                renderEffect({ state.firstVisibleItemIndex }) { idx, _ -> observedIndex = idx }
            }
            .use { app ->
                val siblingChild = app.root.child(0).child(1).child(0)
                siblingChild.addMeasureHook { siblingMeasureCount++ }

                assertEquals(0, observedIndex)
                assertEquals(0f, layerAlpha)

                // Animate to item 15 (line 7 -> first item of line 7 is index 14).
                val measuresBefore = siblingMeasureCount
                state.animateScrollToItem(15, offset = 12)
                app.settle()
                assertEquals(14, state.firstVisibleItemIndex)
                assertEquals(12, state.firstVisibleItemScrollOffset)
                assertEquals(14, observedIndex)
                assertEquals(1f, layerAlpha)
                assertEquals(
                    measuresBefore,
                    siblingMeasureCount,
                    "scrolling grid must not re-measure sibling",
                )
                assertEquals(16 - 12, state.node?.nodes?.get(14)?.y)

                // Back to top.
                state.animateScrollToItem(0)
                app.settle()
                assertEquals(0, state.firstVisibleItemIndex)
                assertEquals(0, state.firstVisibleItemScrollOffset)
                assertEquals(0f, layerAlpha)
                assertEquals(16, state.node?.nodes?.get(0)?.y)
            }
    }

    @Test
    fun scrollToItemBeforeFirstLayoutPositionsListAtTarget() {
        val state = LazyListState()
        state.scrollToItem(8, offset = 25)
        val items = List(30) { "Row $it" }
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                LazyColumn(
                    items = items,
                    state = state,
                    contentPadding = PaddingValues(top = 20.dp),
                    modifier = Modifier.fillMaxSize(),
                ) { label ->
                    Box(Modifier.fillMaxWidth().height(100.dp)) {
                        Text(label)
                    }
                }
            }
            .use {
                assertEquals(8, state.firstVisibleItemIndex)
                assertEquals(25, state.firstVisibleItemScrollOffset)
                assertEquals(20 - 25, state.node?.nodes?.get(8)?.y)
                assertTrue(state.canScrollBackward)
                assertTrue(state.canScrollForward)
            }
    }
}
