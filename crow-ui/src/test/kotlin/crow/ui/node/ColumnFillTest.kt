package crow.ui.node

import crow.ui.Box
import crow.ui.Column
import crow.ui.LazyColumn
import crow.ui.LazyListState
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.VerticalScroll
import crow.ui.dp
import crow.ui.fillMaxHeight
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.size
import crow.ui.test.headless
import crow.ui.weight
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ColumnFillTest {

    private class CountingBox(kind: Int = BOX) : LNode(kind) {
        var measureCount: Int = 0
        var measureContentCount: Int = 0

        override fun measured() {
            measureCount++
        }

        override fun measureContent(maxWidth: Int, maxHeight: Int) {
            measureContentCount++
            super.measureContent(maxWidth, maxHeight)
        }
    }

    @Test
    fun boundedColumnFillMaxSizeChildFillsRemainingHeight() {
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().height(50.dp)) { Text("Header") }
                    Box(Modifier.fillMaxSize()) { Text("Body") }
                }
            }
            .use { app ->
                app.settle()
                val col = app.root.child(0)
                val header = col.child(0)
                val body = col.child(1)
                assertEquals(50, header.measuredHeight)
                assertEquals(
                    350,
                    body.measuredHeight,
                    "fillMaxSize() in bounded Column must fill remaining 350 px",
                )
                assertEquals(50, body.y)
                assertTrue(
                    col.hasWeightedChildren,
                    "bounded Column with filling child must set F_WEIGHTED_CHILDREN",
                )
            }
    }

    @Test
    fun boundedColumnFillMaxSizeLazyColumnMountsAndScrolls() {
        val listState = LazyListState()
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().height(50.dp)) { Text("Header") }
                    LazyColumn(Modifier.fillMaxSize(), state = listState) {
                        items(40, key = { it }) { i ->
                            Box(Modifier.fillMaxWidth().height(40.dp)) { Text("Row $i") }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val col = app.root.child(0)
                val listNode = col.child(1)
                assertEquals(350, listNode.measuredHeight)
                assertEquals(50, listNode.y)
                assertTrue(app.findOrNull("Row 0") != null)

                app.drag(150f, 350f, 150f, 100f, steps = 8)
                app.settle()
                assertTrue(
                    listState.firstVisibleItemIndex > 0 ||
                        listState.firstVisibleItemScrollOffset > 0,
                    "LazyColumn with fillMaxSize() inside bounded Column must scroll",
                )
            }
    }

    @Test
    fun boundedColumnFillMaxSizeWithLayoutChainPreservesTrailingFooter() {
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().height(50.dp)) { Text("Header") }
                    Box(Modifier.padding(8.dp).fillMaxSize()) { Text("Middle") }
                    Box(Modifier.fillMaxWidth().height(40.dp)) { Text("Footer") }
                }
            }
            .use { app ->
                app.settle()
                val col = app.root.child(0)
                val header = col.child(0)
                val middle = col.child(1)
                val footer = col.child(2)
                assertEquals(50, header.measuredHeight)
                assertEquals(
                    310,
                    middle.measuredHeight,
                    "layoutChain fillMaxSize child gets remaining 310 px",
                )
                assertEquals(40, footer.measuredHeight, "trailing Footer keeps its 40 px height")
                assertEquals(360, footer.y)
            }
    }

    @Test
    fun boundedColumnFillMaxHeightAndWeightSplitRemainingProportionally() {
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().height(40.dp))
                    Box(Modifier.fillMaxWidth().fillMaxHeight())
                    Box(Modifier.fillMaxWidth().weight(1f))
                }
            }
            .use { app ->
                app.settle()
                val col = app.root.child(0)
                assertEquals(40, col.child(0).measuredHeight)
                assertEquals(180, col.child(1).measuredHeight)
                assertEquals(180, col.child(2).measuredHeight)
            }
    }

    @Test
    fun boundedColumnOuterFixedHeightBeforeFillDoesNotClaimWeight() {
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.height(60.dp).fillMaxSize())
                    Box(Modifier.fillMaxHeight())
                }
            }
            .use { app ->
                app.settle()
                val col = app.root.child(0)
                assertEquals(60, col.child(0).measuredHeight)
                assertEquals(340, col.child(1).measuredHeight)
            }
    }

    @Test
    fun unboundedColumnInsideVerticalScrollWrapsContentUnchanged() {
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxWidth()) {
                        Box(Modifier.fillMaxSize()) {
                            Box(Modifier.size(80.dp, 30.dp))
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val scroll = app.root.child(0)
                val col = scroll.child(0)
                val child = col.child(0)
                assertEquals(
                    30,
                    child.measuredHeight,
                    "unbounded Column inside VerticalScroll must keep wrap behavior for fillMaxSize()",
                )
            }
    }

    @Test
    fun columnWithoutFillingChildKeepsIncrementalRelayoutPath() {
        val col =
            CountingBox(LNode.COLUMN).apply {
                width = 200
                height = 500
            }
        val rows =
            List(100) {
                CountingBox(LNode.BOX).apply {
                    width = 200
                    height = 20
                }
            }
        val grandchild =
            CountingBox(LNode.BOX).apply {
                width = 40
                height = 10
            }
        rows[42].append(grandchild)
        rows.forEach { col.append(it) }

        col.measure(200, 500)
        col.place()
        assertFalse(
            col.hasWeightedChildren,
            "unweighted Column without filling child must keep F_WEIGHTED_CHILDREN == false",
        )
        assertEquals(1, col.measureContentCount)
        assertTrue(rows.all { it.measureCount == 1 })

        // Invalidate one row without changing its size: O(k) incremental path must run.
        rows[42].contentAlignment = LNode.ALIGN_CENTER
        grandchild.invalidateLayout()
        col.measure(200, 500)
        col.place()

        assertEquals(
            1,
            col.measureContentCount,
            "unweighted Column without filling child must keep O(k) incremental relayout (skip measureContent)",
        )
        assertEquals(2, rows[42].measureCount, "dirty child must remeasure")
        for (i in rows.indices) {
            if (i != 42) {
                assertEquals(1, rows[i].measureCount, "clean sibling $i must not be remeasured")
            }
        }
    }

    @Test
    fun intrinsicColumnWidthUsesRemainingHeightShareForFillingChild() {
        val col = LNode(LNode.COLUMN)
        val header =
            LNode(LNode.BOX).apply {
                width = 80
                height = 100
            }
        // Aspect-ratio child (ratio = 2.0): at maxHeight = 100 its maxIntrinsicWidth is 200;
        // at maxHeight = INFINITE it falls back to inner content width (50).
        val filling =
            LNode(LNode.BOX).apply {
                addSize(LNode.WRAP, LNode.FILL, 1f)
                addAspectRatio(2f, matchHeightConstraintsFirst = false)
                append(
                    LNode(LNode.BOX).apply {
                        width = 50
                        height = 25
                    }
                )
            }
        col.append(header)
        col.append(filling)

        assertEquals(
            200,
            col.maxIntrinsicWidth(200),
            "intrinsicColumnWidth must pass remaining height (100) to filling child, giving 2:1 width 200",
        )
        assertEquals(
            80,
            col.maxIntrinsicWidth(LNode.INFINITE),
            "unbounded intrinsicColumnWidth must remain unchanged",
        )
    }

    @Test
    fun intrinsicColumnHeightTreatsFillingChildAsEffectiveWeightOne() {
        val col = LNode(LNode.COLUMN)
        val header =
            LNode(LNode.BOX).apply {
                width = 100
                height = 50
            }
        val filling =
            LNode(LNode.BOX).apply {
                width = LNode.FILL
                height = LNode.FILL
                append(
                    LNode(LNode.BOX).apply {
                        width = 100
                        height = 30
                    }
                )
            }
        val weighted =
            LNode(LNode.BOX).apply {
                width = LNode.FILL
                weight = 1f
                append(
                    LNode(LNode.BOX).apply {
                        width = 100
                        height = 60
                    }
                )
            }
        col.append(header)
        col.append(filling)
        col.append(weighted)

        // filling (effective weight 1f, intrinsic 30) + weighted (weight 1f, intrinsic 60):
        // weightUnitSpace = max(30/1, 60/1) = 60, totalWeight = 2f -> 50 + 60 * 2 = 170.
        assertEquals(
            170,
            col.maxIntrinsicHeight(100),
            "intrinsicColumnHeight must treat filling child as effective weight 1f",
        )
        assertEquals(170, col.minIntrinsicHeight(100))
    }
}
