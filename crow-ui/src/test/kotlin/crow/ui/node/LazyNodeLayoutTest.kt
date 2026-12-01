package crow.ui.node

import crow.runtime.LazyItems
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Direct [LazyListNode] and [LazyGridNode] layout and placement tests on the JVM via Robolectric:
 * viewport-only initial mounting, scrolling, half-viewport retention and eviction, visibility
 * callbacks, end clamping, padding offsets, `scrollTo`, variable item heights, and prepend anchor
 * preservation.
 */
@RunWith(RobolectricTestRunner::class)
class LazyNodeLayoutTest {
    private data class Entry(val key: String, val height: Int)

    /** Minimal [LazyItems] mirroring `LazyAdapter`: mounts one wrapper `LNode` per key. */
    private class TestLazyItems(
        private val container: LNode,
        private val nodes: HashMap<Any?, LNode>,
        private val measureItem: (LNode, Int) -> Int,
        initial: List<Entry>,
    ) : LazyItems {
        var entries: List<Entry> = initial
        val visible: HashMap<Any?, Boolean> = HashMap()
        var mountCount: Int = 0

        override val count: Int
            get() = entries.size

        override fun key(index: Int): Any? = entries[index].key

        override fun indexOf(key: Any?): Int = entries.indexOfFirst { it.key == key }

        override fun isMounted(index: Int): Boolean = entries[index].key in nodes

        override fun measure(index: Int, crossSize: Int): Int {
            val e = entries[index]
            val wrapper =
                nodes[e.key]
                    ?: run {
                        mountCount++
                        LNode(LNode.BOX)
                            .apply {
                                width = LNode.FILL
                                append(
                                    LNode(LNode.BOX).apply {
                                        width = LNode.FILL
                                        height = e.height
                                    }
                                )
                            }
                            .also {
                                container.append(it)
                                nodes[e.key] = it
                            }
                    }
            return measureItem(wrapper, crossSize)
        }

        override fun setVisible(key: Any?, visible: Boolean) {
            this.visible[key] = visible
        }

        override fun retainOnly(keep: Set<Any?>) {
            val it = nodes.entries.iterator()
            while (it.hasNext()) {
                val (k, node) = it.next()
                if (k in keep) continue
                container.remove(node)
                visible.remove(k)
                it.remove()
            }
        }
    }

    private fun layout(node: LNode, maxWidth: Int, maxHeight: Int) {
        node.measure(maxWidth, maxHeight)
        node.place()
    }

    private fun uniformEntries(count: Int, height: Int): List<Entry> =
        List(count) { Entry("item-$it", height) }

    private fun keySet(vararg keys: String): Set<Any?> = keys.toSet()

    // --- LazyListNode ------------------------------------------------------------------------

    @Test
    fun lazyListRequiresBoundedHeight() {
        val list = LazyListNode()
        assertFailsWith<IllegalStateException> {
            list.measure(300, LNode.INFINITE)
        }
    }

    @Test
    fun lazyListMountsOnlyVisibleItemsAndPlacesAtFullWidth() {
        val list = LazyListNode().apply { height = 250 }
        val items = TestLazyItems(list, list.nodes, list::measureItem, uniformEntries(20, 100))
        list.items = items

        layout(list, 300, 250)

        assertEquals(300, list.measuredWidth)
        assertEquals(250, list.measuredHeight)
        // 0% synchronous prefetch: only items intersecting [0, 250) are mounted.
        assertEquals(keySet("item-0", "item-1", "item-2"), list.nodes.keys)
        assertEquals(3, list.childCount)
        assertEquals(0, list.nodes["item-0"]?.y)
        assertEquals(100, list.nodes["item-1"]?.y)
        assertEquals(200, list.nodes["item-2"]?.y)
        for (i in 0..2) {
            val n = assertNotNull(list.nodes["item-$i"])
            assertEquals(0, n.x)
            assertEquals(300, n.measuredWidth)
            assertEquals(100, n.measuredHeight)
            assertEquals(true, items.visible["item-$i"])
        }
        assertFalse(list.canScroll(-1))
        assertTrue(list.canScroll(1))
    }

    @Test
    fun lazyListPlacementAfterScrollRetainsHalfViewportAndEvictsBeyond() {
        val list = LazyListNode().apply { height = 250 }
        val items = TestLazyItems(list, list.nodes, list::measureItem, uniformEntries(20, 100))
        list.items = items
        layout(list, 300, 250)

        // Scroll down 60 px: item-0..item-3 intersect [0, 250).
        assertEquals(60, list.scrollBy(60))
        layout(list, 300, 250)
        assertEquals(keySet("item-0", "item-1", "item-2", "item-3"), list.nodes.keys)
        assertEquals(-60, list.nodes["item-0"]?.y)
        assertEquals(40, list.nodes["item-1"]?.y)
        assertEquals(140, list.nodes["item-2"]?.y)
        assertEquals(240, list.nodes["item-3"]?.y)

        // Scroll down another 340 px (total 400 px): item-4..item-6 are visible at 0, 100, 200.
        // retain = maxHeight / 2 = 125: item-3 [-100, 0) and item-2 [-200, -100) stay mounted as
        // inactive (bottom > -125), while item-0 and item-1 (bottom <= -200) are evicted.
        assertEquals(340, list.scrollBy(340))
        layout(list, 300, 250)

        assertNull(list.nodes["item-0"])
        assertNull(list.nodes["item-1"])
        assertEquals(keySet("item-2", "item-3", "item-4", "item-5", "item-6"), list.nodes.keys)
        assertEquals(5, list.childCount)
        assertEquals(-200, list.nodes["item-2"]?.y)
        assertEquals(-100, list.nodes["item-3"]?.y)
        assertEquals(0, list.nodes["item-4"]?.y)
        assertEquals(100, list.nodes["item-5"]?.y)
        assertEquals(200, list.nodes["item-6"]?.y)
        assertEquals(false, items.visible["item-2"])
        assertEquals(false, items.visible["item-3"])
        assertEquals(true, items.visible["item-4"])
        assertEquals(true, items.visible["item-5"])
        assertEquals(true, items.visible["item-6"])
        assertTrue(list.canScroll(-1))
        assertTrue(list.canScroll(1))
    }

    @Test
    fun lazyListClampsAtEndAndStartAfterLargeScrolls() {
        val list = LazyListNode().apply { height = 250 }
        val items = TestLazyItems(list, list.nodes, list::measureItem, uniformEntries(20, 100))
        list.items = items
        layout(list, 300, 250)

        list.scrollBy(10_000)
        layout(list, 300, 250)
        val last = assertNotNull(list.nodes["item-19"])
        assertEquals(250, last.y + last.measuredHeight)
        assertEquals(50, list.nodes["item-18"]?.y)
        assertEquals(-50, list.nodes["item-17"]?.y)
        assertFalse(list.canScroll(1))
        assertTrue(list.canScroll(-1))
        assertEquals(0, list.scrollBy(50))

        list.scrollBy(-10_000)
        layout(list, 300, 250)
        assertEquals(0, list.nodes["item-0"]?.y)
        assertEquals(100, list.nodes["item-1"]?.y)
        assertFalse(list.canScroll(-1))
        assertTrue(list.canScroll(1))
    }

    @Test
    fun lazyListScrollToAndPaddingOffsetPlacedChildren() {
        val list =
            LazyListNode().apply {
                height = 270
                paddingLeft = 12
                paddingTop = 16
                paddingRight = 8
                paddingBottom = 4
            }
        val items = TestLazyItems(list, list.nodes, list::measureItem, uniformEntries(20, 100))
        list.items = items
        list.layout.scrollTo(5, 30)
        layout(list, 320, 270)

        // innerW = 320 - 12 - 8 = 300, left = 12, top = 16
        val item5 = assertNotNull(list.nodes["item-5"])
        val item6 = assertNotNull(list.nodes["item-6"])
        assertEquals(12, item5.x)
        assertEquals(16 - 30, item5.y)
        assertEquals(300, item5.measuredWidth)
        assertEquals(12, item6.x)
        assertEquals(16 + 70, item6.y)
    }

    @Test
    fun lazyListPreservesVisiblePositionWhenPrependingAboveAnchor() {
        val list = LazyListNode().apply { height = 250 }
        val items = TestLazyItems(list, list.nodes, list::measureItem, uniformEntries(20, 100))
        list.items = items
        list.layout.scrollTo(5, 20)
        layout(list, 300, 250)

        val anchorNode = assertNotNull(list.nodes["item-5"])
        assertEquals(-20, anchorNode.y)
        val mountsBefore = items.mountCount

        val prepended = List(10) { Entry("new-$it", 75) }
        items.entries = prepended + items.entries
        list.invalidateLayout()
        layout(list, 300, 250)

        // Anchor followed its key: same node instance, exact same pixel offset, no remounts.
        assertSame(anchorNode, list.nodes["item-5"])
        assertEquals(-20, anchorNode.y)
        assertEquals(15, list.layout.firstVisibleIndex)
        assertEquals(mountsBefore, items.mountCount)
    }

    // --- LazyGridNode ------------------------------------------------------------------------

    @Test
    fun lazyGridRequiresBoundedHeight() {
        val grid = LazyGridNode(columns = 2)
        assertFailsWith<IllegalStateException> {
            grid.measure(300, LNode.INFINITE)
        }
    }

    @Test
    fun lazyGridPlacesColumnsWithHorizontalAndVerticalSpacing() {
        val grid =
            LazyGridNode(columns = 2, horizontalSpacingPx = 12, verticalSpacingPx = 16).apply {
                height = 250
            }
        val items = TestLazyItems(grid, grid.nodes, grid::measureItem, uniformEntries(20, 100))
        grid.items = items
        layout(grid, 312, 250)

        // Column width = (312 - 12) / 2 = 150; col 1 at x = 162.
        // Line 0: y = 0, Line 1: y = 116, Line 2: y = 232 (still visible < 250), Line 3 not
        // mounted.
        assertEquals(
            keySet("item-0", "item-1", "item-2", "item-3", "item-4", "item-5"),
            grid.nodes.keys,
        )
        assertEquals(0 to 0, grid.nodes["item-0"]?.let { it.x to it.y })
        assertEquals(162 to 0, grid.nodes["item-1"]?.let { it.x to it.y })
        assertEquals(0 to 116, grid.nodes["item-2"]?.let { it.x to it.y })
        assertEquals(162 to 116, grid.nodes["item-3"]?.let { it.x to it.y })
        assertEquals(0 to 232, grid.nodes["item-4"]?.let { it.x to it.y })
        assertEquals(162 to 232, grid.nodes["item-5"]?.let { it.x to it.y })
        for (i in 0..5) {
            assertEquals(150, grid.nodes["item-$i"]?.measuredWidth)
        }
    }

    @Test
    fun lazyGridLineHeightFollowsTallestItemInLine() {
        val grid =
            LazyGridNode(columns = 2, horizontalSpacingPx = 10, verticalSpacingPx = 10).apply {
                height = 250
            }
        val entries =
            listOf(
                Entry("a", 60),
                Entry("b", 110),
                Entry("c", 50),
                Entry("d", 50),
            )
        grid.items = TestLazyItems(grid, grid.nodes, grid::measureItem, entries)
        layout(grid, 210, 250)

        assertEquals(0, grid.nodes["a"]?.y)
        assertEquals(0, grid.nodes["b"]?.y)
        assertEquals(120, grid.nodes["c"]?.y)
        assertEquals(120, grid.nodes["d"]?.y)
    }

    @Test
    fun lazyGridPlacementAfterScrollRetainsEvictsAndRespectsPadding() {
        val grid =
            LazyGridNode(columns = 3, horizontalSpacingPx = 10, verticalSpacingPx = 20).apply {
                height = 216
                paddingLeft = 10
                paddingRight = 10
                paddingTop = 8
                paddingBottom = 8
            }
        val items = TestLazyItems(grid, grid.nodes, grid::measureItem, uniformEntries(30, 100))
        grid.items = items

        // innerW = 340 - 20 = 320 -> colW = (320 - 20) / 3 = 100; cols at x = 10, 120, 230.
        // innerH = 216 - 16 = 200; retain = 100; line slot = 100 + 20 = 120.
        layout(grid, 340, 216)
        assertEquals(
            keySet("item-0", "item-1", "item-2", "item-3", "item-4", "item-5"),
            grid.nodes.keys,
        )

        // Scroll down 240 px (two lines): line 2 (items 6,7,8) starts at top = 8.
        // Line 1 is at [-120, -20) -> bottom -20 > -100 -> retained as inactive.
        // Line 0 is at [-240, -140) -> bottom -140 <= -100 -> evicted.
        assertEquals(240, grid.scrollBy(240))
        layout(grid, 340, 216)

        assertNull(grid.nodes["item-0"])
        assertNull(grid.nodes["item-1"])
        assertNull(grid.nodes["item-2"])
        assertEquals(false, items.visible["item-3"])
        assertEquals(false, items.visible["item-4"])
        assertEquals(false, items.visible["item-5"])
        assertEquals(10 to 8 - 120, grid.nodes["item-3"]?.let { it.x to it.y })
        assertEquals(10 to 8, grid.nodes["item-6"]?.let { it.x to it.y })
        assertEquals(120 to 8, grid.nodes["item-7"]?.let { it.x to it.y })
        assertEquals(230 to 8, grid.nodes["item-8"]?.let { it.x to it.y })
        assertEquals(10 to 128, grid.nodes["item-9"]?.let { it.x to it.y })
        assertEquals(100, grid.nodes["item-6"]?.measuredWidth)
        assertEquals(true, items.visible["item-6"])
    }

    @Test
    fun lazyGridClampsPartialLastLineAtEndAndScrollsBackToStart() {
        val grid =
            LazyGridNode(columns = 2, horizontalSpacingPx = 12, verticalSpacingPx = 16).apply {
                height = 250
            }
        // 15 items -> 8 lines, last line has only item-14 in column 0.
        val items = TestLazyItems(grid, grid.nodes, grid::measureItem, uniformEntries(15, 100))
        grid.items = items
        layout(grid, 312, 250)

        grid.scrollBy(10_000)
        layout(grid, 312, 250)
        val last = assertNotNull(grid.nodes["item-14"])
        assertEquals(0, last.x)
        assertEquals(150, last.y)
        assertEquals(250, last.y + last.measuredHeight)
        // Line 6 (items 12, 13) sits 116 px above line 7: y = 34.
        assertEquals(0 to 34, grid.nodes["item-12"]?.let { it.x to it.y })
        assertEquals(162 to 34, grid.nodes["item-13"]?.let { it.x to it.y })
        assertFalse(grid.canScroll(1))
        assertTrue(grid.canScroll(-1))

        grid.scrollBy(-10_000)
        layout(grid, 312, 250)
        assertEquals(0 to 0, grid.nodes["item-0"]?.let { it.x to it.y })
        assertEquals(162 to 0, grid.nodes["item-1"]?.let { it.x to it.y })
        assertFalse(grid.canScroll(-1))
        assertTrue(grid.canScroll(1))
    }

    @Test
    fun lazyGridScrollToPlacesTargetLine() {
        val grid =
            LazyGridNode(columns = 2, horizontalSpacingPx = 12, verticalSpacingPx = 16).apply {
                height = 250
            }
        grid.items = TestLazyItems(grid, grid.nodes, grid::measureItem, uniformEntries(20, 100))
        // Item 7 belongs to line 3 (items 6 and 7).
        grid.layout.scrollTo(7, 25)
        layout(grid, 312, 250)

        assertEquals(0 to -25, grid.nodes["item-6"]?.let { it.x to it.y })
        assertEquals(162 to -25, grid.nodes["item-7"]?.let { it.x to it.y })
        assertEquals(0 to 91, grid.nodes["item-8"]?.let { it.x to it.y })
        assertEquals(162 to 91, grid.nodes["item-9"]?.let { it.x to it.y })
    }
}
