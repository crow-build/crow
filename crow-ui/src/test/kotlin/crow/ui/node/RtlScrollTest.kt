package crow.ui.node

import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import crow.runtime.LayoutDirection
import crow.signals.untrack
import crow.ui.Box
import crow.ui.BringIntoViewRequester
import crow.ui.Column
import crow.ui.HorizontalPager
import crow.ui.HorizontalScroll
import crow.ui.LazyGridState
import crow.ui.LazyListState
import crow.ui.LazyRow
import crow.ui.LazyVerticalGrid
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.PagerState
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.Text
import crow.ui.WithLayoutDirection
import crow.ui.bringIntoViewRequester
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.horizontalScroll
import crow.ui.size
import crow.ui.test.Bounds
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.util.concurrent.TimeUnit
import kotlin.random.Random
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
 * Comprehensive headless and property-style tests for horizontal scroll mirroring in RTL layouts:
 * - [LazyRow] (item placement, drag/fling direction, `reverseLayout` XOR composition, content
 *   padding, `isAtEnd`/`scrollToEnd`, horizontal `stickyHeader`/`pinnedHeader`,
 *   `WithLayoutDirection` islands)
 * - [LazyVerticalGrid] (right-to-left columns, unchanged vertical scrolling, content padding)
 * - [HorizontalPager] (page placement, drag/fling/snap,
 *   `initialPage`/`animateScrollToPage`/`currentPage`, D-pad keys,
 *   `pagerParallax`/`pagerDepth`/`pagerTilt`, hit-testing)
 * - [HorizontalScroll] and [Modifier.horizontalScroll] (start at right edge, narrower-than-viewport
 *   right alignment, drag/fling, hit-testing, [BringIntoViewRequester])
 * - Stretch overscroll on the correct physical edge in RTL
 * - Same-axis nested-scroll handoff (scroll-in-scroll, scroll-in-pager, pager-in-scroll) in RTL
 * - TalkBack scroll actions (`ACTION_SCROLL_FORWARD`/`BACKWARD`/`LEFT`/`RIGHT`) in RTL
 * - Reactive live direction flips (`HeadlessApp.setLayoutDirection`) preserving scroll position
 * - Property-style mirror invariants across random sizes, counts, padding, and scroll offsets
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [OverscrollTest.StretchEdgeEffectShadow::class])
class RtlScrollTest {

    private fun findNode(root: LNode, predicate: (LNode) -> Boolean): LNode {
        fun walk(n: LNode): LNode? {
            if (predicate(n)) return n
            for (i in 0 until n.childCount) walk(n.child(i))?.let {
                return it
            }
            return null
        }
        return requireNotNull(walk(root)) { "No node matched predicate" }
    }

    private fun findAllNodes(root: LNode, predicate: (LNode) -> Boolean): List<LNode> {
        val out = ArrayList<LNode>()
        fun walk(n: LNode) {
            if (predicate(n)) out += n
            for (i in 0 until n.childCount) walk(n.child(i))
        }
        walk(root)
        return out
    }

    private fun layerOf(app: HeadlessApp, desc: String): FloatArray =
        findNode(app.root) { it.contentDescription == desc }.layerProperties()

    private fun a11yInfo(app: HeadlessApp, node: LNode): AccessibilityNodeInfo {
        val provider = app.host.accessibilityNodeProvider as NodeAccessibilityProvider
        // Trigger snapshot build so virtual IDs exist.
        provider.createAccessibilityNodeInfo(
            android.view.accessibility.AccessibilityNodeProvider.HOST_VIEW_ID
        )
        return requireNotNull(provider.createAccessibilityNodeInfo(node.accessibilityId())) {
            "No AccessibilityNodeInfo for $node (id=${node.accessibilityId()})"
        }
    }

    private fun performA11y(app: HeadlessApp, node: LNode, actionId: Int): Boolean {
        val provider = app.host.accessibilityNodeProvider as NodeAccessibilityProvider
        provider.createAccessibilityNodeInfo(
            android.view.accessibility.AccessibilityNodeProvider.HOST_VIEW_ID
        )
        return provider.performAction(node.accessibilityId(), actionId, null)
    }

    // --- 1. LazyRow --------------------------------------------------------------------------

    @Test
    fun lazyRowMirrorsPlacementDragFlingAndScrollToEndInRtl() {
        val state = LazyListState()
        val items = (0 until 20).map { "Item $it" }

        headless(
                widthDp = 300,
                heightDp = 80,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                LazyRow(
                    items = items,
                    key = { it },
                    modifier = Modifier.size(300.dp, 80.dp),
                    state = state,
                ) { label ->
                    Box(Modifier.size(80.dp, 80.dp).contentDescription("box-$label")) {
                        Text(label)
                    }
                }
            }
            .use { app ->
                app.settle()
                val b0 = app.find("box-Item 0")
                val b1 = app.find("box-Item 1")
                val b2 = app.find("box-Item 2")
                // Item 0 sits at the right edge; items continue leftward.
                assertEquals(300f, b0.right, 1f, "Item 0 must sit flush at right edge in RTL: $b0")
                assertEquals(220f, b0.left, 1f)
                assertEquals(220f, b1.right, 1f)
                assertEquals(140f, b2.right, 1f)
                assertFalse(state.isAtEnd)
                assertFalse(state.canScrollBackward)
                assertTrue(state.canScrollForward)

                // Dragging finger to the RIGHT reveals later items in RTL.
                app.drag(fromXDp = 60f, fromYDp = 40f, toXDp = 240f, toYDp = 40f, steps = 8)
                app.settle()
                val afterDragIdx = state.firstVisibleItemIndex
                val afterDragOff = state.firstVisibleItemScrollOffset
                assertTrue(
                    afterDragIdx > 0 || afterDragOff > 80,
                    "Dragging right in RTL LazyRow must advance toward later items: idx=$afterDragIdx off=$afterDragOff",
                )
                assertTrue(state.canScrollBackward)

                // Flinging finger to the RIGHT advances even further.
                app.fling(fromXDp = 40f, fromYDp = 40f, toXDp = 260f, toYDp = 40f, durationMs = 50L)
                app.settle()
                assertTrue(
                    state.firstVisibleItemIndex > afterDragIdx,
                    "Flinging right in RTL LazyRow must advance further: before=$afterDragIdx after=${state.firstVisibleItemIndex}",
                )

                // Flinging finger to the LEFT scrolls back toward earlier items.
                val beforeBack = state.firstVisibleItemIndex
                app.fling(fromXDp = 260f, fromYDp = 40f, toXDp = 40f, toYDp = 40f, durationMs = 50L)
                app.settle()
                assertTrue(
                    state.firstVisibleItemIndex < beforeBack,
                    "Flinging left in RTL LazyRow must scroll back: before=$beforeBack after=${state.firstVisibleItemIndex}",
                )

                // scrollToEnd (animated and immediate) reaches the last item at the physical LEFT
                // edge.
                state.scrollToEnd(animate = true)
                app.settle()
                assertTrue(state.isAtEnd, "isAtEnd must be true after animated scrollToEnd in RTL")
                assertFalse(state.canScrollForward)
                val last = app.find("box-Item 19")
                assertEquals(
                    0f,
                    last.left,
                    1f,
                    "Last item must align with physical left edge at end in RTL: $last",
                )

                state.scrollToItem(0)
                app.settle()
                assertFalse(state.isAtEnd)
                state.scrollToEnd(animate = false)
                app.settle()
                assertTrue(state.isAtEnd)
                assertEquals(0f, app.find("box-Item 19").left, 1f)
            }
    }

    @Test
    fun lazyRowReverseLayoutComposesWithRtlViaXor() {
        val state = LazyListState()
        val items = (0 until 15).map { "R$it" }

        // RTL + reverseLayout = true -> item 0 sits at the LEFT edge and items continue rightward!
        headless(
                widthDp = 300,
                heightDp = 80,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                LazyRow(
                    items = items,
                    key = { it },
                    modifier = Modifier.size(300.dp, 80.dp),
                    state = state,
                    reverseLayout = true,
                    contentPadding = PaddingValues(start = 10.dp, end = 24.dp),
                ) { label ->
                    Box(Modifier.size(80.dp, 80.dp).contentDescription("box-$label")) {
                        Text(label)
                    }
                }
            }
            .use { app ->
                app.settle()
                val r0 = app.find("box-R0")
                val r1 = app.find("box-R1")
                // End padding (24dp) leads item 0 at the physical left edge.
                assertEquals(
                    24f,
                    r0.left,
                    1f,
                    "RTL reverseLayout LazyRow puts item 0 at left edge + end padding: $r0",
                )
                assertEquals(104f, r1.left, 1f, "Item 1 sits to the right of item 0: $r1")

                // Dragging LEFT reveals later items when reverseLayout + RTL cancel out.
                app.drag(fromXDp = 240f, fromYDp = 40f, toXDp = 60f, toYDp = 40f, steps = 8)
                app.settle()
                assertTrue(
                    state.firstVisibleItemIndex > 0,
                    "Dragging left in RTL reverseLayout LazyRow must advance toward later items: idx=${state.firstVisibleItemIndex}",
                )
            }
    }

    /**
     * Like Compose: an item larger than the viewport that already covers it stays put on
     * bring-into-view, in both directions (it used to jump to the item's leading edge).
     */
    @Test
    fun bringIntoViewLeavesAnOversizedItemThatCoversTheViewportAlone() {
        for (dir in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            val state = ScrollState()
            val requester = BringIntoViewRequester()
            headless(widthDp = 300, heightDp = 80, density = 1f, layoutDirection = dir) {
                    Row(Modifier.fillMaxWidth().height(80.dp).horizontalScroll(state)) {
                        Box(Modifier.size(100.dp, 80.dp)) { Text("a") }
                        Box(Modifier.size(500.dp, 80.dp).bringIntoViewRequester(requester)) {
                            Text("big")
                        }
                        Box(Modifier.size(100.dp, 80.dp)) { Text("b") }
                    }
                }
                .use { app ->
                    app.settle()
                    state.scrollTo(250)
                    app.settle()
                    requester.bringIntoView()
                    app.settle()
                    assertEquals(
                        250,
                        untrack { state.value },
                        "$dir: the 500dp item already covers the 300dp viewport",
                    )
                }
        }
    }

    @Test
    fun lazyColumnItemsSitAgainstTheStartEdgeInRtlWhateverTheirWidth() {
        headless(
                widthDp = 300,
                heightDp = 200,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                crow.ui.LazyColumn(
                    items = listOf("narrow", "full"),
                    key = { it },
                    modifier = Modifier.size(300.dp, 200.dp),
                    contentPadding = PaddingValues(start = 10.dp, end = 30.dp),
                ) { label ->
                    val m =
                        if (label == "narrow") Modifier.size(40.dp, 40.dp)
                        else Modifier.fillMaxWidth().height(40.dp)
                    Box(m.contentDescription("col-$label")) { Text(label) }
                }
            }
            .use { app ->
                app.settle()
                val narrow = app.find("col-narrow")
                val full = app.find("col-full")
                // Start padding (10dp) is on the right in RTL; a narrow item hugs it.
                assertEquals(
                    290f,
                    narrow.right,
                    1f,
                    "Narrow item ends at the start edge minus start padding: $narrow",
                )
                assertEquals(
                    290f,
                    full.right,
                    1f,
                    "Full-width item ends at the start edge minus start padding: $full",
                )
                assertEquals(
                    30f,
                    full.left,
                    1f,
                    "Full-width item starts after the end padding: $full",
                )
            }
    }

    @Test
    fun lazyRowHorizontalStickyAndPinnedHeadersMirrorAndPushRightwardInRtl() {
        val state = LazyListState()

        headless(
                widthDp = 300,
                heightDp = 80,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                LazyRow(
                    modifier = Modifier.size(300.dp, 80.dp),
                    state = state,
                ) {
                    pinnedHeader("pin") {
                        Box(Modifier.size(40.dp, 80.dp).contentDescription("pin-box")) {
                            Text("PIN")
                        }
                    }
                    stickyHeader("sec-a") {
                        Box(
                            Modifier.size(60.dp, 80.dp)
                                .contentDescription(
                                    if (isPinned) "sticky-a-pinned" else "sticky-a-inline"
                                )
                        ) {
                            Text(if (isPinned) "A[P]" else "A[I]")
                        }
                    }
                    items(3, key = { "a-$it" }) { i ->
                        Box(Modifier.size(60.dp, 80.dp)) { Text("A$i") }
                    }
                    stickyHeader("sec-b") {
                        Box(Modifier.size(60.dp, 80.dp)) {
                            Text(if (isPinned) "B[P]" else "B[I]")
                        }
                    }
                    items(5, key = { "b-$it" }) { i ->
                        Box(Modifier.size(60.dp, 80.dp)) { Text("B$i") }
                    }
                }
            }
            .use { app ->
                app.settle()
                // Pinned header sits at the physical RIGHT edge [260..300].
                val pin = app.find("pin-box")
                assertEquals(300f, pin.right, 1f, "RTL pinnedHeader must sit at right edge: $pin")
                assertEquals(260f, pin.left, 1f)
                // Inline sticky header A sits immediately to the left of PIN [200..260].
                val aInline = app.find("sticky-a-inline")
                assertEquals(
                    260f,
                    aInline.right,
                    1f,
                    "Inline sticky header A must start right of items: $aInline",
                )

                // Scroll into section A: sticky header A pins at the right edge of the scrollable
                // viewport [200..260].
                state.scrollToItem(1, offset = 20)
                app.settle()
                val aPinned = app.find("sticky-a-pinned")
                assertEquals(
                    260f,
                    aPinned.right,
                    1f,
                    "Pinned sticky header A must pin at right edge of viewport: $aPinned",
                )
                val stickyOverlayNode =
                    findNode(app.root) { it.contentDescription == "sticky-a-pinned" }.parent!!
                assertEquals(
                    0f,
                    stickyOverlayNode.layerProperties()[1],
                    0.5f,
                    "Unpushed sticky header has 0 translationX",
                )

                // Scroll so sec-b (index 4) is 25px from viewport start (less than sticky width
                // 60px):
                // sec-a must push RIGHTWARD (+35px), off the right edge!
                state.scrollToItem(
                    3,
                    offset = 35,
                ) // item 3 (60px) has 25px left -> sec-b starts at offset 25
                app.settle()
                val tx = stickyOverlayNode.layerProperties()[1]
                assertTrue(
                    tx > 20f,
                    "In RTL, approaching next stickyHeader must push pinned header RIGHTWARD (tx > 0), got $tx",
                )

                // Flip live to LTR while half-pushed: pinned header moves to left edge and pushes
                // LEFTWARD (tx < 0).
                app.setLayoutDirection(LayoutDirection.Ltr)
                app.settle()
                val txLtr = stickyOverlayNode.layerProperties()[1]
                assertTrue(
                    txLtr < -20f,
                    "In LTR, approaching next stickyHeader must push pinned header LEFTWARD (tx < 0), got $txLtr",
                )
            }
    }

    @Test
    fun lazyRowPropertyMirrorInvariantMatchesLtrAcrossRandomSizesAndCounts() {
        val rng = Random(20261130)
        repeat(20) { seedIdx ->
            val viewportW = rng.nextInt(180, 420)
            val count = rng.nextInt(2, 18)
            val widths = List(count) { rng.nextInt(32, 110) }
            val padStart = rng.nextInt(0, 28)
            val padEnd = rng.nextInt(0, 28)
            val reverse = rng.nextBoolean()
            val scrollIdx = rng.nextInt(0, count)
            val scrollOff = rng.nextInt(0, 40)

            fun measurePositions(dir: LayoutDirection): Map<Int, Bounds> {
                val state = LazyListState(scrollIdx, scrollOff)
                val result = LinkedHashMap<Int, Bounds>()
                headless(widthDp = viewportW, heightDp = 60, density = 1f, layoutDirection = dir) {
                        LazyRow(
                            items = widths.indices.toList(),
                            key = { it },
                            modifier = Modifier.size(viewportW.dp, 60.dp),
                            state = state,
                            contentPadding = PaddingValues(start = padStart.dp, end = padEnd.dp),
                            reverseLayout = reverse,
                        ) { i ->
                            Box(Modifier.size(widths[i].dp, 60.dp).contentDescription("item-$i"))
                        }
                    }
                    .use { app ->
                        app.settle()
                        for (info in state.layoutInfo.visibleItems) {
                            val b = app.findOrNull("item-${info.index}")
                            if (b != null) result[info.index] = b
                        }
                    }
                return result
            }

            val ltr = measurePositions(LayoutDirection.Ltr)
            val rtl = measurePositions(LayoutDirection.Rtl)
            assertEquals(
                ltr.keys,
                rtl.keys,
                "Seed $seedIdx: visible item sets must match in LTR and RTL",
            )
            assertTrue(ltr.isNotEmpty(), "Seed $seedIdx: must have visible items")
            for ((idx, lb) in ltr) {
                val rb = requireNotNull(rtl[idx])
                assertEquals(
                    viewportW.toFloat(),
                    rb.left + lb.right,
                    1f,
                    "Seed $seedIdx item $idx: rtl.left + ltr.right must equal viewportW=$viewportW (ltr=$lb rtl=$rb)",
                )
                assertEquals(
                    viewportW.toFloat(),
                    rb.right + lb.left,
                    1f,
                    "Seed $seedIdx item $idx: rtl.right + ltr.left must equal viewportW=$viewportW (ltr=$lb rtl=$rb)",
                )
            }
        }
    }

    // --- 2. LazyVerticalGrid -----------------------------------------------------------------

    @Test
    fun lazyVerticalGridFillsColumnsRightToLeftAndKeepsVerticalScrollingUnchanged() {
        val state = LazyGridState()
        val items = (0 until 20).map { "Cell $it" }

        headless(
                widthDp = 320,
                heightDp = 200,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                LazyVerticalGrid(
                    items = items,
                    columns = 3,
                    key = { it },
                    modifier = Modifier.size(320.dp, 200.dp),
                    horizontalSpacing = 10.dp,
                    verticalSpacing = 8.dp,
                    state = state,
                    contentPadding = PaddingValues(start = 20.dp, end = 10.dp),
                ) { label ->
                    Box(Modifier.fillMaxWidth().height(60.dp).contentDescription("box-$label")) {
                        Text(label)
                    }
                }
            }
            .use { app ->
                app.settle()
                // Available cross width = 320 - 20 - 10 = 290; spacing = 2*10 = 20; colW = 90.
                // Row 0 in RTL: Cell 0 on right [210..300], Cell 1 middle [110..200], Cell 2 left
                // [10..100].
                val c0 = app.find("box-Cell 0")
                val c1 = app.find("box-Cell 1")
                val c2 = app.find("box-Cell 2")
                assertEquals(
                    300f,
                    c0.right,
                    1f,
                    "RTL grid col 0 must sit inside start padding on right: $c0",
                )
                assertEquals(210f, c0.left, 1f)
                assertEquals(200f, c1.right, 1f)
                assertEquals(110f, c1.left, 1f)
                assertEquals(100f, c2.right, 1f)
                assertEquals(10f, c2.left, 1f)
                assertEquals(c0.top, c1.top, 0.5f)
                assertEquals(c0.top, c2.top, 0.5f)

                // Vertical scrolling is unchanged: drag UP scrolls toward later rows.
                app.drag(fromXDp = 160f, fromYDp = 170f, toXDp = 160f, toYDp = 30f, steps = 8)
                app.settle()
                assertTrue(
                    state.firstVisibleItemIndex >= 3,
                    "Vertical drag up must scroll RTL LazyVerticalGrid down: idx=${state.firstVisibleItemIndex}",
                )
            }
    }

    @Test
    fun lazyVerticalGridPropertyMirrorInvariantMatchesLtrAcrossRandomConfigs() {
        val rng = Random(20261131)
        repeat(15) { seedIdx ->
            val viewportW = rng.nextInt(180, 420)
            val cols = rng.nextInt(1, 5)
            val count = rng.nextInt(1, 18) // includes incomplete trailing rows
            val hSpace = rng.nextInt(0, 16)
            val padStart = rng.nextInt(0, 24)
            val padEnd = rng.nextInt(0, 24)
            val scrollIdx = rng.nextInt(0, count)

            fun measureCells(dir: LayoutDirection): Map<Int, Bounds> {
                val state = LazyGridState(scrollIdx, 0)
                val result = LinkedHashMap<Int, Bounds>()
                headless(widthDp = viewportW, heightDp = 220, density = 1f, layoutDirection = dir) {
                        LazyVerticalGrid(
                            items = (0 until count).toList(),
                            columns = cols,
                            key = { it },
                            modifier = Modifier.size(viewportW.dp, 220.dp),
                            horizontalSpacing = hSpace.dp,
                            verticalSpacing = 6.dp,
                            state = state,
                            contentPadding = PaddingValues(start = padStart.dp, end = padEnd.dp),
                        ) { i ->
                            Box(Modifier.fillMaxWidth().height(50.dp).contentDescription("cell-$i"))
                        }
                    }
                    .use { app ->
                        app.settle()
                        for (info in state.layoutInfo.visibleItems) {
                            val b = app.findOrNull("cell-${info.index}")
                            if (b != null) result[info.index] = b
                        }
                    }
                return result
            }

            val ltr = measureCells(LayoutDirection.Ltr)
            val rtl = measureCells(LayoutDirection.Rtl)
            assertEquals(ltr.keys, rtl.keys, "Seed $seedIdx: visible cells must match")
            for ((idx, lb) in ltr) {
                val rb = requireNotNull(rtl[idx])
                assertEquals(
                    lb.top,
                    rb.top,
                    0.5f,
                    "Seed $seedIdx cell $idx: vertical top must match",
                )
                assertEquals(
                    lb.bottom,
                    rb.bottom,
                    0.5f,
                    "Seed $seedIdx cell $idx: vertical bottom must match",
                )
                assertEquals(
                    viewportW.toFloat(),
                    rb.left + lb.right,
                    1f,
                    "Seed $seedIdx cell $idx: rtl.left + ltr.right must equal viewportW=$viewportW (ltr=$lb rtl=$rb)",
                )
            }
        }
    }

    // --- 3. HorizontalPager ------------------------------------------------------------------

    @Test
    fun horizontalPagerMirrorsPlacementSwipeFlingSnapAnimateKeysAndTransformsInRtl() {
        val state = PagerState(initialPage = 1, pageCount = 5)
        val taps = ArrayList<Int>()

        headless(
                widthDp = 300,
                heightDp = 200,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                HorizontalPager(
                    state = state,
                    modifier = Modifier.size(300.dp, 200.dp),
                    pageSpacing = 12.dp,
                    beyondViewportPageCount = 1,
                ) { page ->
                    Box(Modifier.fillMaxSize().contentDescription("page-slot-$page")) {
                        Box(Modifier.size(80.dp).clickable { taps += page })
                        Box(
                            Modifier.fillMaxSize()
                                .pagerParallax(0.5f)
                                .contentDescription("parallax-$page")
                        )
                        Box(Modifier.fillMaxSize().pagerDepth().contentDescription("depth-$page"))
                        Box(Modifier.fillMaxSize().pagerTilt(20f).contentDescription("tilt-$page"))
                        Text("Page $page")
                    }
                }
            }
            .use { app ->
                app.settle()
                // initialPage = 1: page 1 centered (tx=0), page 0 to the RIGHT (+312), page 2 to
                // the LEFT (-312).
                assertEquals(1, state.currentPage)
                assertEquals(1, state.settledPage)
                val page0Tx =
                    findNode(app.root) { it.contentDescription == "page-slot-0" }
                        .parent!!
                        .layerProperties()[1]
                val page1Tx =
                    findNode(app.root) { it.contentDescription == "page-slot-1" }
                        .parent!!
                        .layerProperties()[1]
                val page2Tx =
                    findNode(app.root) { it.contentDescription == "page-slot-2" }
                        .parent!!
                        .layerProperties()[1]
                assertEquals(
                    312f,
                    page0Tx,
                    1f,
                    "In RTL, previous page 0 must sit to the RIGHT (+stride)",
                )
                assertEquals(0f, page1Tx, 1f, "Current page 1 must be centered")
                assertEquals(
                    -312f,
                    page2Tx,
                    1f,
                    "In RTL, next page 2 must sit to the LEFT (-stride)",
                )

                // Hit-testing reaches the visible page (in RTL, Box top-start 80x80 button is on
                // the right [220..300]).
                app.tap(260f, 40f)
                assertEquals(listOf(1), taps, "Tap must hit active page 1 in RTL")

                // Mid-drag layer transforms mirror horizontally in RTL:
                // At scrollPosition = 1.5 (halfway from page 1 to page 2, pageOffset(1) = +0.5):
                state.scrollToPage(1, pageOffsetFraction = 0.5f)
                app.settle()
                assertEquals(
                    -78f,
                    layerOf(app, "parallax-1")[1],
                    1f,
                    "RTL pagerParallax must shift LEFT (-shift)",
                )
                assertEquals(
                    -156f,
                    layerOf(app, "depth-1")[1],
                    1f,
                    "RTL pagerDepth counter-translation must be negative",
                )
                assertEquals(
                    10f,
                    layerOf(app, "tilt-1")[5],
                    0.5f,
                    "RTL pagerTilt rotation must mirror sign",
                )

                // Return to page 1.
                state.scrollToPage(1)
                app.settle()

                // Swiping LEFT-TO-RIGHT (>50%) goes to NEXT page (1 -> 2) in RTL!
                app.drag(fromXDp = 40f, fromYDp = 100f, toXDp = 260f, toYDp = 100f, steps = 8)
                app.settle()
                assertEquals(
                    2,
                    state.currentPage,
                    "Swiping left-to-right in RTL must advance to next page",
                )
                assertEquals(2, state.settledPage)

                // Small slow drag (<50%) snaps back to page 2.
                app.drag(fromXDp = 120f, fromYDp = 100f, toXDp = 170f, toYDp = 100f, steps = 10)
                app.settle()
                assertEquals(2, state.currentPage)
                assertEquals(2, state.settledPage)

                // Fast short fling LEFT-TO-RIGHT (<50% distance, high velocity) advances to page 3!
                app.fling(
                    fromXDp = 100f,
                    fromYDp = 100f,
                    toXDp = 190f,
                    toYDp = 100f,
                    steps = 4,
                    durationMs = 40L,
                )
                app.settle()
                assertEquals(
                    3,
                    state.currentPage,
                    "Fast left-to-right fling in RTL must advance to next page",
                )
                assertEquals(3, state.settledPage)

                // Swiping RIGHT-TO-LEFT returns to previous page (3 -> 2).
                app.drag(fromXDp = 260f, fromYDp = 100f, toXDp = 40f, toYDp = 100f, steps = 8)
                app.settle()
                assertEquals(
                    2,
                    state.currentPage,
                    "Swiping right-to-left in RTL must go to previous page",
                )
                assertEquals(2, state.settledPage)

                // animateScrollToPage to page 0 agrees with currentPage and settledPage.
                state.animateScrollToPage(0)
                app.settle()
                assertEquals(0, state.currentPage)
                assertEquals(0, state.settledPage)
                assertFalse(state.canScrollBackward)
                assertTrue(state.canScrollForward)

                // D-pad keys in RTL: DPAD_LEFT advances forward (0 -> 1), DPAD_RIGHT goes backward
                // (1 -> 0).
                val pagerNode = app.root.child(0)
                assertTrue(
                    pagerNode.dispatchKeyEvent(
                        KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)
                    )
                )
                app.settle()
                assertEquals(1, state.currentPage, "DPAD_LEFT must advance to next page in RTL")
                assertTrue(
                    pagerNode.dispatchKeyEvent(
                        KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)
                    )
                )
                app.settle()
                assertEquals(0, state.currentPage, "DPAD_RIGHT must go to previous page in RTL")
            }
    }

    // --- 4. HorizontalScroll & Modifier.horizontalScroll -------------------------------------

    @Test
    fun horizontalScrollAndModifierStartAtRightEdgeScrollRightAndSupportTapAndBringIntoViewInRtl() {
        val stateH = ScrollState()
        val stateRow = ScrollState()
        val stateNarrow = ScrollState()
        val requester = BringIntoViewRequester()
        var tapped = -1

        headless(
                widthDp = 300,
                heightDp = 240,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                Column(Modifier.fillMaxSize()) {
                    // 1. HorizontalScroll (kind == HSCROLL) wider than viewport (10 * 80 = 800dp in
                    // 300dp).
                    HorizontalScroll(Modifier.fillMaxWidth().height(80.dp), state = stateH) {
                        repeat(10) { i ->
                            Box(Modifier.size(80.dp, 80.dp).clickable { tapped = i }) {
                                Text("H$i")
                            }
                        }
                    }
                    // 2. Row with Modifier.horizontalScroll wider than viewport.
                    Row(Modifier.fillMaxWidth().height(80.dp).horizontalScroll(stateRow)) {
                        repeat(10) { i ->
                            val base = Modifier.size(80.dp, 80.dp).contentDescription("box-M$i")
                            val mod = if (i == 7) base.bringIntoViewRequester(requester) else base
                            Box(mod) { Text("M$i") }
                        }
                    }
                    // 3. Narrower-than-viewport HorizontalScroll (2 * 60 = 120dp in 300dp) must sit
                    // on the RIGHT edge!
                    HorizontalScroll(Modifier.fillMaxWidth().height(80.dp), state = stateNarrow) {
                        Box(Modifier.size(60.dp, 80.dp).contentDescription("box-N0")) { Text("N0") }
                        Box(Modifier.size(60.dp, 80.dp).contentDescription("box-N1")) { Text("N1") }
                    }
                }
            }
            .use { app ->
                app.settle()
                // Scroll position 0 is the start (right edge in RTL).
                assertEquals(0, untrack { stateH.value })
                assertEquals(500, untrack { stateH.maxValue })
                assertEquals(
                    300f,
                    app.find("H0").right,
                    1f,
                    "H0 must sit at right edge at scrollX=0 in RTL",
                )
                assertEquals(220f, app.find("H1").right, 1f)

                assertEquals(0, untrack { stateRow.value })
                assertEquals(500, untrack { stateRow.maxValue })
                assertEquals(
                    300f,
                    app.find("box-M0").right,
                    1f,
                    "Modifier.horizontalScroll M0 must sit at right edge in RTL",
                )

                // Narrower-than-viewport content rests on the right edge in RTL.
                assertEquals(0, untrack { stateNarrow.maxValue })
                assertEquals(
                    300f,
                    app.find("box-N0").right,
                    1f,
                    "Narrow HorizontalScroll content must align right in RTL",
                )
                assertEquals(240f, app.find("box-N1").right, 1f)

                // Dragging finger RIGHT increases ScrollState.value and reveals items further left.
                app.drag(fromXDp = 40f, fromYDp = 40f, toXDp = 260f, toYDp = 40f, steps = 8)
                app.settle()
                val afterDrag = untrack { stateH.value }
                assertTrue(
                    afterDrag > 150,
                    "Dragging right in RTL HorizontalScroll must increase value, got $afterDrag",
                )

                // Tap hit-testing reaches the visually positioned item after scrolling in RTL.
                val h4 = app.find("H4")
                app.tap(h4.centerX, h4.centerY)
                assertEquals(4, tapped, "Tap must hit scrolled item H4 in RTL")

                // Flinging finger RIGHT continues increasing ScrollState.value.
                app.fling(fromXDp = 40f, fromYDp = 40f, toXDp = 260f, toYDp = 40f, durationMs = 50L)
                app.settle()
                assertTrue(
                    untrack { stateH.value } > afterDrag,
                    "Flinging right in RTL HorizontalScroll must increase value",
                )

                // BringIntoViewRequester scrolls RTL Modifier.horizontalScroll to reveal off-screen
                // item M7 on the left.
                // M7 spans [800 - 640 .. 800 - 560] from left -> in 300px viewport needs scrollX =
                // 640 - 300 = 340.
                requester.bringIntoView()
                app.settle()
                assertEquals(
                    340,
                    untrack { stateRow.value },
                    "BringIntoView must scroll RTL horizontalScroll to reveal M7",
                )
                val m7 = app.find("box-M7")
                assertEquals(
                    0f,
                    m7.left,
                    1f,
                    "M7 should now sit at the left edge of the viewport: $m7",
                )
            }
    }

    @Test
    fun horizontalScrollPropertyMirrorInvariantMatchesLtrAcrossRandomSizesAndOffsets() {
        val rng = Random(20261132)
        repeat(15) { seedIdx ->
            val viewportW = rng.nextInt(180, 380)
            val count = rng.nextInt(2, 12)
            val widths = List(count) { rng.nextInt(30, 90) }
            val totalW = widths.sum()
            val maxScroll = maxOf(0, totalW - viewportW)
            val targetScroll = if (maxScroll > 0) rng.nextInt(0, maxScroll + 1) else 0
            val useModifier = seedIdx % 2 == 1

            fun measureChildren(dir: LayoutDirection): List<Bounds> {
                val state = ScrollState(initial = targetScroll)
                val out = ArrayList<Bounds>(count)
                headless(widthDp = viewportW, heightDp = 60, density = 1f, layoutDirection = dir) {
                        if (useModifier) {
                            Row(Modifier.size(viewportW.dp, 60.dp).horizontalScroll(state)) {
                                for (i in widths.indices) {
                                    Box(
                                        Modifier.size(widths[i].dp, 60.dp)
                                            .contentDescription("c-$i")
                                    )
                                }
                            }
                        } else {
                            HorizontalScroll(Modifier.size(viewportW.dp, 60.dp), state = state) {
                                for (i in widths.indices) {
                                    Box(
                                        Modifier.size(widths[i].dp, 60.dp)
                                            .contentDescription("c-$i")
                                    )
                                }
                            }
                        }
                    }
                    .use { app ->
                        app.settle()
                        val nodes =
                            findAllNodes(app.root) {
                                it.contentDescription?.startsWith("c-") == true
                            }
                        val pos = IntArray(2)
                        for (n in nodes) {
                            n.positionInRoot(pos)
                            out +=
                                Bounds(
                                    pos[0].toFloat(),
                                    pos[1].toFloat(),
                                    (pos[0] + n.measuredWidth).toFloat(),
                                    (pos[1] + n.measuredHeight).toFloat(),
                                )
                        }
                    }
                return out
            }

            val ltr = measureChildren(LayoutDirection.Ltr)
            val rtl = measureChildren(LayoutDirection.Rtl)
            assertEquals(ltr.size, rtl.size)
            for (i in ltr.indices) {
                assertEquals(
                    viewportW.toFloat(),
                    rtl[i].left + ltr[i].right,
                    1f,
                    "Seed $seedIdx child $i (mod=$useModifier): rtl.left + ltr.right must equal viewportW=$viewportW (ltr=${ltr[i]} rtl=${rtl[i]})",
                )
            }
        }
    }

    // --- 5. Overscroll on the correct physical edge in RTL -----------------------------------

    @Test
    fun overscrollPullsAndAbsorbsOnPhysicalRightAtStartAndPhysicalLeftAtEndInRtl() {
        fun dragNoRelease(app: HeadlessApp, fromX: Float, toX: Float, y: Float = 40f) {
            val t0 = SystemClock.uptimeMillis()
            app.host.dispatchTouchEvent(
                MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, fromX, y, 0)
            )
            app.host.dispatchTouchEvent(
                MotionEvent.obtain(t0, t0 + 16, MotionEvent.ACTION_MOVE, (fromX + toX) * 0.5f, y, 0)
            )
            app.host.dispatchTouchEvent(
                MotionEvent.obtain(t0, t0 + 32, MotionEvent.ACTION_MOVE, toX, y, 0)
            )
        }

        // Part A: HorizontalScroll in RTL.
        val hState = ScrollState()
        headless(
                widthDp = 300,
                heightDp = 80,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                HorizontalScroll(Modifier.fillMaxSize(), state = hState) {
                    Box(Modifier.size(900.dp, 80.dp))
                }
            }
            .use { app ->
                app.settle()
                val scroll = findNode(app.root) { it.kind == LNode.HSCROLL }
                assertEquals(0, scroll.scrollX)

                // At start (right edge), pulling finger LEFT stretches physical RIGHT edge
                // (endEdge).
                dragNoRelease(app, fromX = 240f, toX = 40f)
                val os =
                    assertNotNull(
                        scroll.overscroll,
                        "Pulling left at RTL start must activate overscroll",
                    )
                assertFalse(
                    os.endEdge.isFinished,
                    "Physical RIGHT edge (endEdge) must stretch at RTL start",
                )
                assertTrue(
                    os.startEdge.isFinished,
                    "Physical LEFT edge (startEdge) must remain idle at RTL start",
                )
                assertTrue(scroll.isOverscrollStretched)
                val tEnd = SystemClock.uptimeMillis() + 50L
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(tEnd, tEnd, MotionEvent.ACTION_UP, 40f, 40f, 0)
                )
                os.endEdge.finish()

                // At end (left edge), pulling finger RIGHT stretches physical LEFT edge
                // (startEdge).
                hState.scrollTo(hState.maxValue)
                app.settle()
                dragNoRelease(app, fromX = 40f, toX = 240f)
                assertFalse(
                    os.startEdge.isFinished,
                    "Physical LEFT edge (startEdge) must stretch at RTL end",
                )
                assertTrue(
                    os.endEdge.isFinished,
                    "Physical RIGHT edge (endEdge) must remain idle at RTL end",
                )
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(
                        tEnd + 100L,
                        tEnd + 100L,
                        MotionEvent.ACTION_UP,
                        240f,
                        40f,
                        0,
                    )
                )
                os.startEdge.finish()

                // Flinging LEFT into RTL start (physical right wall) absorbs on endEdge.
                hState.scrollTo(150)
                app.settle()
                app.fling(
                    fromXDp = 240f,
                    fromYDp = 40f,
                    toXDp = 140f,
                    toYDp = 40f,
                    steps = 4,
                    durationMs = 40L,
                )
                for (step in 1..30) {
                    ShadowLooper.idleMainLooper(16L, TimeUnit.MILLISECONDS)
                    app.host.computeScroll()
                    if (!os.endEdge.isFinished) break
                }
                assertEquals(0, scroll.scrollX)
                assertFalse(
                    os.endEdge.isFinished,
                    "Flinging left into RTL start must absorb on physical right edge (endEdge)",
                )
            }

        // Part B: LazyRow in RTL.
        val lazyState = LazyListState()
        headless(
                widthDp = 300,
                heightDp = 80,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                LazyRow(
                    (0 until 15).toList(),
                    key = { it },
                    modifier = Modifier.fillMaxSize(),
                    state = lazyState,
                ) {
                    Box(Modifier.size(80.dp, 80.dp))
                }
            }
            .use { app ->
                app.settle()
                val lazy = findNode(app.root) { it is LazyListNode } as LazyListNode
                dragNoRelease(app, fromX = 240f, toX = 40f)
                val os = assertNotNull(lazy.overscroll)
                assertFalse(
                    os.endEdge.isFinished,
                    "LazyRow RTL start must stretch physical right edge (endEdge)",
                )
                assertTrue(os.startEdge.isFinished)
                val tEnd = SystemClock.uptimeMillis() + 50L
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(tEnd, tEnd, MotionEvent.ACTION_UP, 40f, 40f, 0)
                )
                os.endEdge.finish()

                lazyState.scrollToEnd(animate = false)
                app.settle()
                dragNoRelease(app, fromX = 40f, toX = 240f)
                assertFalse(
                    os.startEdge.isFinished,
                    "LazyRow RTL end must stretch physical left edge (startEdge)",
                )
                assertTrue(os.endEdge.isFinished)
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(
                        tEnd + 100L,
                        tEnd + 100L,
                        MotionEvent.ACTION_UP,
                        240f,
                        40f,
                        0,
                    )
                )
            }
    }

    // --- 6. Nested-scroll handoff in RTL -----------------------------------------------------

    @Test
    fun nestedHorizontalScrollAndPagerHandOffCleanlyInRtl() {
        // Part A: HorizontalScroll inside HorizontalScroll in RTL.
        headless(
                widthDp = 300,
                heightDp = 120,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                HorizontalScroll(Modifier.fillMaxSize()) {
                    HorizontalScroll(Modifier.size(200.dp, 120.dp)) {
                        Box(Modifier.size(300.dp, 120.dp)) // inner maxScrollX = 100
                    }
                    Box(Modifier.size(400.dp, 120.dp)) // outer total = 600, maxScrollX = 300
                }
            }
            .use { app ->
                app.settle()
                val scrolls = findAllNodes(app.root) { it.kind == LNode.HSCROLL }
                val outer = scrolls[0]
                val inner = scrolls[1]
                // In RTL, inner (first child of outer) sits at [100..300]. Dragging RIGHT inside
                // inner
                // scrolls inner to maxScrollX=100, then hands leftover drag to outer!
                app.drag(fromXDp = 120f, fromYDp = 60f, toXDp = 290f, toYDp = 60f, steps = 10)
                app.settle()
                assertEquals(
                    100,
                    inner.scrollX,
                    "Inner RTL HorizontalScroll must reach its end first",
                )
                assertTrue(
                    outer.scrollX > 20,
                    "Outer RTL HorizontalScroll must consume leftover rightward drag, got ${outer.scrollX}",
                )
                assertNull(
                    inner.overscroll,
                    "Inner must not overscroll while outer can still scroll",
                )
            }

        // Part B: HorizontalScroll inside HorizontalPager in RTL.
        val pagerState = PagerState(initialPage = 1, pageCount = 3)
        val innerScroll = ScrollState()
        headless(
                widthDp = 300,
                heightDp = 200,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                HorizontalPager(state = pagerState, modifier = Modifier.size(300.dp, 200.dp)) { page
                    ->
                    if (page == 1) {
                        Box(Modifier.fillMaxSize()) {
                            HorizontalScroll(
                                Modifier.fillMaxWidth().height(120.dp),
                                state = innerScroll,
                            ) {
                                Box(Modifier.size(600.dp, 120.dp)) { Text("Wide RTL content") }
                            }
                        }
                    } else {
                        Box(Modifier.fillMaxSize()) { Text("Page $page") }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(1, pagerState.currentPage)
                assertEquals(0, untrack { innerScroll.value })

                // 1. At inner start (right edge), dragging LEFT hands straight to pager -> previous
                // page 0!
                app.drag(fromXDp = 260f, fromYDp = 60f, toXDp = 40f, toYDp = 60f, steps = 10)
                app.settle()
                assertEquals(
                    0,
                    pagerState.currentPage,
                    "At RTL inner start, dragging left must hand over to pager -> page 0",
                )
                assertEquals(0, untrack { innerScroll.value })

                pagerState.scrollToPage(1)
                app.settle()

                // 2. Dragging RIGHT (< inner maxValue) scrolls inner first while pager stays on
                // page 1.
                app.drag(fromXDp = 60f, fromYDp = 60f, toXDp = 200f, toYDp = 60f, steps = 10)
                app.settle()
                assertTrue(
                    untrack { innerScroll.value } > 50,
                    "Inner RTL scroller must consume rightward drag first",
                )
                assertEquals(
                    1,
                    pagerState.currentPage,
                    "Pager must stay on page 1 while inner has room",
                )

                // 3. Scroll inner to end (left edge), then drag RIGHT -> hands over to pager ->
                // next page 2!
                innerScroll.scrollTo(innerScroll.maxValue)
                app.settle()
                app.drag(fromXDp = 40f, fromYDp = 60f, toXDp = 260f, toYDp = 60f, steps = 10)
                app.settle()
                assertEquals(
                    2,
                    pagerState.currentPage,
                    "At RTL inner end, dragging right must hand over to pager -> page 2",
                )
            }

        // Part C: LazyRow inside HorizontalPager in RTL hands off at both edges.
        val pagerForLazy = PagerState(initialPage = 1, pageCount = 3)
        val lazyInPager = LazyListState()
        headless(
                widthDp = 300,
                heightDp = 200,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                HorizontalPager(state = pagerForLazy, modifier = Modifier.size(300.dp, 200.dp)) {
                    page ->
                    if (page == 1) {
                        Box(Modifier.fillMaxSize()) {
                            LazyRow(
                                (0 until 10).toList(),
                                key = { it },
                                modifier = Modifier.fillMaxWidth().height(120.dp),
                                state = lazyInPager,
                            ) {
                                Box(Modifier.size(80.dp, 120.dp)) { Text("LI$it") }
                            }
                        }
                    } else {
                        Box(Modifier.fillMaxSize()) { Text("P$page") }
                    }
                }
            }
            .use { app ->
                app.settle()
                // At LazyRow start (right edge), drag LEFT -> hands to pager -> page 0.
                app.drag(fromXDp = 260f, fromYDp = 60f, toXDp = 40f, toYDp = 60f, steps = 10)
                app.settle()
                assertEquals(
                    0,
                    pagerForLazy.currentPage,
                    "At RTL LazyRow start, drag left must hand over to pager -> page 0",
                )

                pagerForLazy.scrollToPage(1)
                lazyInPager.scrollToEnd(animate = false)
                app.settle()
                // At LazyRow end (left edge), drag RIGHT -> hands to pager -> page 2.
                app.drag(fromXDp = 40f, fromYDp = 60f, toXDp = 260f, toYDp = 60f, steps = 10)
                app.settle()
                assertEquals(
                    2,
                    pagerForLazy.currentPage,
                    "At RTL LazyRow end, drag right must hand over to pager -> page 2",
                )
            }
    }

    // --- 7. TalkBack scroll actions in RTL ---------------------------------------------------

    @Test
    fun talkBackScrollForwardMovesTowardLaterItemsVisuallyLeftInRtl() {
        val lazyState = LazyListState()
        val revLazyState = LazyListState()
        val hState = ScrollState()

        headless(
                widthDp = 300,
                heightDp = 240,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                Column(Modifier.fillMaxSize()) {
                    LazyRow(
                        (0 until 20).map { "L$it" },
                        key = { it },
                        modifier = Modifier.fillMaxWidth().height(80.dp),
                        state = lazyState,
                    ) {
                        Box(Modifier.size(80.dp, 80.dp)) { Text(it) }
                    }
                    LazyRow(
                        (0 until 20).map { "R$it" },
                        key = { it },
                        modifier = Modifier.fillMaxWidth().height(80.dp),
                        state = revLazyState,
                        reverseLayout = true,
                    ) {
                        Box(Modifier.size(80.dp, 80.dp)) { Text(it) }
                    }
                    HorizontalScroll(Modifier.fillMaxWidth().height(80.dp), state = hState) {
                        repeat(20) { Box(Modifier.size(80.dp, 80.dp)) { Text("H$it") } }
                    }
                }
            }
            .use { app ->
                app.settle()
                val lazyNodes = findAllNodes(app.root) { it is LazyListNode }
                val lazy = lazyNodes[0] as LazyListNode
                val revLazy = lazyNodes[1] as LazyListNode
                val hScroll = findNode(app.root) { it.kind == LNode.HSCROLL }

                // Normal RTL LazyRow at item 0 (right edge): forward == LEFT; backward/RIGHT
                // unavailable.
                val lazyInfo0 = a11yInfo(app, lazy)
                val lazyActions0 = lazyInfo0.actionList.map { it.id }.toSet()
                assertTrue(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in lazyActions0)
                assertTrue(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id in lazyActions0
                )
                assertFalse(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in lazyActions0)
                assertFalse(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id in lazyActions0
                )

                assertTrue(performA11y(app, lazy, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
                app.settle()
                assertTrue(
                    lazyState.firstVisibleItemIndex > 0,
                    "ACTION_SCROLL_FORWARD in RTL LazyRow must advance to later items",
                )

                val afterForward = lazyState.firstVisibleItemIndex
                assertTrue(performA11y(app, lazy, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
                app.settle()
                assertTrue(
                    lazyState.firstVisibleItemIndex < afterForward,
                    "ACTION_SCROLL_BACKWARD must return toward item 0",
                )

                // RTL + reverseLayout LazyRow at item 0 (left edge): forward == RIGHT.
                val revActions0 = a11yInfo(app, revLazy).actionList.map { it.id }.toSet()
                assertTrue(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in revActions0)
                assertTrue(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id in revActions0
                )
                assertFalse(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in revActions0)
                assertTrue(performA11y(app, revLazy, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
                app.settle()
                assertTrue(revLazyState.firstVisibleItemIndex > 0)

                // RTL HorizontalScroll at start (right edge): forward == LEFT.
                val hActions0 = a11yInfo(app, hScroll).actionList.map { it.id }.toSet()
                assertTrue(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in hActions0)
                assertTrue(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id in hActions0
                )
                assertFalse(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in hActions0)
                assertFalse(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id in hActions0
                )

                assertTrue(performA11y(app, hScroll, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
                app.settle()
                assertTrue(
                    untrack { hState.value } > 0,
                    "ACTION_SCROLL_FORWARD in RTL HorizontalScroll must increase scrollX",
                )
                assertTrue(performA11y(app, hScroll, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
                app.settle()
                assertEquals(0, untrack { hState.value })
            }
    }

    // --- 8. Reactive direction flips & WithLayoutDirection islands ---------------------------

    @Test
    fun liveDirectionFlipPreservesPositionAndMirrorsAllHorizontalContainersWithoutJumping() {
        val lazyState =
            LazyListState(
                initialFirstVisibleItemIndex = 4,
                initialFirstVisibleItemScrollOffset = 15,
            )
        val gridState =
            LazyGridState(
                initialFirstVisibleItemIndex = 6,
                initialFirstVisibleItemScrollOffset = 10,
            )
        val pagerState = PagerState(initialPage = 2, pageCount = 5)
        val scrollState = ScrollState(initial = 120)

        headless(
                widthDp = 300,
                heightDp = 360,
                density = 1f,
                layoutDirection = LayoutDirection.Ltr,
            ) {
                Column(Modifier.fillMaxSize()) {
                    LazyRow(
                        (0 until 15).map { "LR$it" },
                        key = { it },
                        modifier = Modifier.fillMaxWidth().height(70.dp),
                        state = lazyState,
                    ) {
                        Box(Modifier.size(80.dp, 70.dp)) { Text(it) }
                    }
                    LazyVerticalGrid(
                        (0 until 18).map { "G$it" },
                        columns = 3,
                        key = { it },
                        modifier = Modifier.fillMaxWidth().height(110.dp),
                        state = gridState,
                    ) {
                        Box(Modifier.fillMaxWidth().height(50.dp)) { Text(it) }
                    }
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxWidth().height(100.dp),
                    ) { page ->
                        Box(Modifier.fillMaxSize().contentDescription("live-page-$page")) {
                            Text("P$page")
                        }
                    }
                    Row(Modifier.fillMaxWidth().height(80.dp).horizontalScroll(scrollState)) {
                        repeat(10) { Box(Modifier.size(80.dp, 80.dp)) { Text("S$it") } }
                    }
                }
            }
            .use { app ->
                app.settle()
                val lr4Ltr = app.find("LR4")
                val g6Ltr = app.find("G6")
                val s2Ltr = app.find("S2")
                assertEquals(-15f, lr4Ltr.left, 1f)
                assertEquals(0f, g6Ltr.left, 1f)
                assertEquals(2, pagerState.currentPage)
                assertEquals(120, untrack { scrollState.value })

                // Flip live from LTR -> RTL!
                app.setLayoutDirection(LayoutDirection.Rtl)
                app.settle()

                // LazyRow kept index 4 & offset 15, mirrored to right edge!
                assertEquals(4, lazyState.firstVisibleItemIndex)
                assertEquals(15, lazyState.firstVisibleItemScrollOffset)
                val lr4Rtl = app.find("LR4")
                assertEquals(
                    300f,
                    lr4Rtl.left + lr4Ltr.right,
                    1f,
                    "LR4 must mirror without jumping: ltr=$lr4Ltr rtl=$lr4Rtl",
                )

                // LazyVerticalGrid kept index 6 & offset 10, mirrored column 0 to right!
                assertEquals(6, gridState.firstVisibleItemIndex)
                assertEquals(10, gridState.firstVisibleItemScrollOffset)
                val g6Rtl = app.find("G6")
                assertEquals(
                    300f,
                    g6Rtl.left + g6Ltr.right,
                    1f,
                    "G6 must mirror to right column: ltr=$g6Ltr rtl=$g6Rtl",
                )

                // HorizontalPager stayed on page 2, neighbors swapped sides!
                assertEquals(2, pagerState.currentPage)
                assertEquals(
                    300f,
                    findNode(app.root) { it.contentDescription == "live-page-1" }
                        .parent!!
                        .layerProperties()[1],
                    1f,
                )
                assertEquals(
                    -300f,
                    findNode(app.root) { it.contentDescription == "live-page-3" }
                        .parent!!
                        .layerProperties()[1],
                    1f,
                )

                // Modifier.horizontalScroll kept scrollState.value == 120, mirrored S2!
                assertEquals(120, untrack { scrollState.value })
                val s2Rtl = app.find("S2")
                assertEquals(
                    300f,
                    s2Rtl.left + s2Ltr.right,
                    1f,
                    "S2 must mirror without jumping: ltr=$s2Ltr rtl=$s2Rtl",
                )
            }
    }

    @Test
    fun withLayoutDirectionIslandsIsolateHorizontalScrollContainers() {
        headless(
                widthDp = 300,
                heightDp = 160,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                Column(Modifier.fillMaxSize()) {
                    WithLayoutDirection(LayoutDirection.Ltr) {
                        LazyRow(
                            listOf("IL0", "IL1", "IL2"),
                            key = { it },
                            modifier = Modifier.fillMaxWidth().height(80.dp),
                        ) {
                            Box(Modifier.size(60.dp, 80.dp)) { Text(it) }
                        }
                        HorizontalScroll(Modifier.fillMaxWidth().height(80.dp)) {
                            Box(Modifier.size(60.dp, 80.dp)) { Text("IH0") }
                            Box(Modifier.size(60.dp, 80.dp)) { Text("IH1") }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                // Inside LTR island in RTL host, both LazyRow and HorizontalScroll lay out LTR from
                // the left edge!
                assertEquals(0f, app.find("IL0").left, 1f)
                assertEquals(60f, app.find("IL1").left, 1f)
                assertEquals(0f, app.find("IH0").left, 1f)
                assertEquals(60f, app.find("IH1").left, 1f)
            }
    }
}
