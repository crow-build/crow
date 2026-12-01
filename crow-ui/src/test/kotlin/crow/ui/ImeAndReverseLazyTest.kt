@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unit and headless tests for 1:1 IME animation state ([WindowInsetsState], [windowInsets]) and
 * chat-grade [LazyColumn]/[LazyRow] (`reverseLayout`, [LazyListState.isAtEnd],
 * [LazyListState.scrollToEnd]).
 */
@RunWith(RobolectricTestRunner::class)
class ImeAndReverseLazyTest {

    private fun collectTextYPositions(
        node: LNode,
        out: MutableMap<String, Int>,
        ox: Int = 0,
        oy: Int = 0,
    ) {
        val nx = ox + node.x
        val ny = oy + node.y
        if (node is TextNode) {
            out[node.text.toString()] = ny
        }
        for (child in node.children.orEmpty()) {
            collectTextYPositions(child, out, nx, ny)
        }
    }

    private fun collectTextXPositions(
        node: LNode,
        out: MutableMap<String, Int>,
        ox: Int = 0,
        oy: Int = 0,
    ) {
        val nx = ox + node.x
        val ny = oy + node.y
        if (node is TextNode) {
            out[node.text.toString()] = nx
        }
        for (child in node.children.orEmpty()) {
            collectTextXPositions(child, out, nx, ny)
        }
    }

    @Test
    fun windowInsetsTracksImeVisibilityAndAnimationProgressInImmediateLane() {
        var hostInsets: WindowInsetsState? = null

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                val wInsets = windowInsets()
                hostInsets = wInsets
                Box(Modifier.fillMaxSize().imePadding()) {
                    Text(
                        "IME=${wInsets.bottom(WindowInsetsType.Ime)} anim=${wInsets.isImeAnimating} p=${wInsets.imeAnimationProgress}"
                    )
                }
            }
            .use { app ->
                app.settle()
                val insets = requireNotNull(hostInsets)
                assertFalse(insets.isImeVisible)
                assertFalse(insets.isImeAnimating)
                assertEquals(0f, insets.imeAnimationProgress, 1e-4f)

                fun setImeBottom(px: Int) {
                    val arr = IntArray(WindowInsetsType.KINDS * 4)
                    arr[2 * 4 + 3] = px
                    insets.applyValues(arr)
                }

                // Simulate frame-by-frame IME animation on WindowInsetsState.
                setImeBottom(150)
                insets.updateImeAnimation(animating = true, progress = 0.5f)
                app.frame(dtMillis = 0L)
                assertEquals(150, insets.bottom(WindowInsetsType.Ime))
                assertEquals(0.5f, insets.imeAnimationProgress, 1e-4f)
                assertTrue(insets.isImeVisible)
                assertTrue(insets.isImeAnimating)

                setImeBottom(300)
                insets.updateImeAnimation(animating = false, progress = 1f)
                app.frame(dtMillis = 0L)
                assertFalse(insets.isImeAnimating)
                assertEquals(1f, insets.imeAnimationProgress, 1e-4f)
                assertTrue(insets.isImeVisible)

                setImeBottom(0)
                insets.updateImeAnimation(animating = false, progress = 0f)
                app.frame(dtMillis = 0L)
                assertFalse(insets.isImeVisible)
                assertEquals(0f, insets.imeAnimationProgress, 1e-4f)
            }
    }

    @Test
    fun reverseLayoutLazyColumnPlacesNewestItemAtBottomAndScrollsUpward() {
        val messages = (0 until 30).map { "Msg $it" }
        val state = LazyListState()

        headless(widthDp = 360, heightDp = 300, density = 1f) {
                LazyColumn(
                    items = messages,
                    modifier = Modifier.fillMaxSize(),
                    state = state,
                    reverseLayout = true,
                ) { msg ->
                    Box(Modifier.fillMaxWidth().height(50.dp)) {
                        Text(msg)
                    }
                }
            }
            .use { app ->
                app.settle()
                val pos = LinkedHashMap<String, Int>()
                collectTextYPositions(app.root, pos)

                val y0 = requireNotNull(pos["Msg 0"]) { "Msg 0 should be mounted at bottom: $pos" }
                val y1 =
                    requireNotNull(pos["Msg 1"]) { "Msg 1 should be mounted above Msg 0: $pos" }
                assertEquals(250, y0, "Index 0 should sit at the bottom of the 300dp viewport")
                assertEquals(200, y1, "Index 1 should sit directly above Index 0")

                // Dragging DOWN in a reversed list scrolls toward older messages (higher indices).
                app.drag(fromXDp = 180f, fromYDp = 80f, toXDp = 180f, toYDp = 260f)
                app.settle()
                assertTrue(
                    state.firstVisibleItemIndex > 0 || state.firstVisibleItemScrollOffset > 0,
                    "Dragging down in reverseLayout must scroll toward higher indices (older messages)",
                )
            }
    }

    @Test
    fun dslLazyColumnReverseLayoutAndScrollToEndWorkCleanly() {
        val state = LazyListState()
        val normalState = LazyListState()
        val countSig = signal(25)

        headless(widthDp = 360, heightDp = 300, density = 1f) {
                Column(Modifier.fillMaxSize()) {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().height(150.dp),
                        state = state,
                        reverseLayout = true,
                    ) {
                        items(countSig.value) { i ->
                            Box(Modifier.fillMaxWidth().height(50.dp)) {
                                Text("Rev $i")
                            }
                        }
                    }
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().height(150.dp),
                        state = normalState,
                    ) {
                        items(countSig.value) { i ->
                            Box(Modifier.fillMaxWidth().height(50.dp)) {
                                Text("Norm $i")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val pos = LinkedHashMap<String, Int>()
                collectTextYPositions(app.root, pos)
                assertEquals(
                    100,
                    pos["Rev 0"],
                    "DSL reverseLayout index 0 should sit at bottom of 150dp viewport",
                )
                assertEquals(50, pos["Rev 1"], "DSL reverseLayout index 1 should sit above index 0")

                // Normal list starts at top (not at end); scrollToEnd jumps to the end.
                assertFalse(normalState.isAtEnd)
                normalState.scrollToEnd(animate = false)
                app.settle()
                assertTrue(normalState.isAtEnd, "scrollToEnd should reach the end of the list")
            }

        assertEquals(
            0,
            subscriberCount(countSig),
            "DSL LazyColumn must not leak subscribers on unmount",
        )
    }

    @Test
    fun reverseLayoutLazyRowPlacesIndexZeroAtEndEdge() {
        val items = (0 until 10).map { "Col $it" }
        headless(widthDp = 300, heightDp = 100, density = 1f) {
                LazyRow(
                    items = items,
                    modifier = Modifier.fillMaxSize(),
                    reverseLayout = true,
                ) { label ->
                    Box(Modifier.width(60.dp).fillMaxHeight()) {
                        Text(label)
                    }
                }
            }
            .use { app ->
                app.settle()
                val pos = LinkedHashMap<String, Int>()
                collectTextXPositions(app.root, pos)
                val x0 =
                    requireNotNull(pos["Col 0"]) { "Col 0 should be mounted at right edge: $pos" }
                val x1 =
                    requireNotNull(pos["Col 1"]) { "Col 1 should sit to the left of Col 0: $pos" }
                assertEquals(240, x0, "Index 0 should sit at the right edge of 300dp viewport")
                assertEquals(180, x1, "Index 1 should sit directly left of Index 0")
            }
    }

    @Test
    fun reverseLayoutAnimateScrollContentPaddingAndTallItemScrollToEndWork() {
        val revState = LazyListState()
        val tallState = LazyListState()
        val messages = (0 until 25).map { "Chat $it" }

        headless(widthDp = 360, heightDp = 240, density = 1f) {
                Column(Modifier.fillMaxSize()) {
                    LazyColumn(
                        items = messages,
                        modifier = Modifier.fillMaxWidth().height(120.dp).padding(10.dp),
                        state = revState,
                        contentPadding = PaddingValues(top = 6.dp, bottom = 14.dp),
                        reverseLayout = true,
                    ) { msg ->
                        Box(Modifier.fillMaxWidth().height(40.dp)) {
                            Text(msg)
                        }
                    }
                    LazyColumn(
                        items = listOf("Short", "TallLast"),
                        modifier = Modifier.fillMaxWidth().height(120.dp),
                        state = tallState,
                    ) { item ->
                        val h = if (item == "TallLast") 400.dp else 40.dp
                        Box(Modifier.fillMaxWidth().height(h)) {
                            Text(item)
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val pos = LinkedHashMap<String, Int>()
                collectTextYPositions(app.root, pos)
                // Viewport height is 120 - 20 (Modifier.padding 10dp top+bottom) = 100dp; top inset
                // is 10dp.
                // Bottom contentPadding is 14dp, item height is 40dp -> y = 10 + (100 - 14 - 40) =
                // 56dp.
                assertEquals(
                    56,
                    pos["Chat 0"],
                    "reverseLayout must apply bottom contentPadding at bottom and respect Modifier.padding",
                )

                // animateScrollToItem(10) in reverseLayout must scroll forward toward index 10 (not
                // backwards).
                revState.animateScrollToItem(10)
                app.settle()
                assertEquals(
                    10,
                    revState.firstVisibleItemIndex,
                    "animateScrollToItem(10) in reverseLayout must reach index 10",
                )

                // scrollToEnd(animate = true) on a tall last item (400dp in 120dp viewport) must
                // animate smoothly
                // (not teleport in a single 8ms frame) and settle cleanly to true isAtEnd.
                assertFalse(tallState.isAtEnd)
                tallState.scrollToEnd(animate = true)
                app.frame(dtMillis = 8L)
                assertFalse(
                    tallState.isAtEnd,
                    "Animated scrollToEnd must not teleport to end in a single 8ms frame",
                )
                app.settle()
                assertTrue(
                    tallState.isAtEnd,
                    "Animated scrollToEnd must settle all the way to the bottom of a tall last item",
                )
            }
    }
}
