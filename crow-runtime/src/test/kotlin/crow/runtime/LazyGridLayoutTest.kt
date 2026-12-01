package crow.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A fake item source recording mounts, measured column widths, and visibility notifications. */
private class FakeGridItems(
    var keys: MutableList<String>,
    var sizes: MutableMap<String, Int> = HashMap(),
    val defaultSize: Int = 100,
) : LazyItems {
    val mounted = LinkedHashSet<String>()
    val mounts = ArrayList<String>()
    val measuredWidths = HashMap<String, Int>()
    val visible = HashMap<Any?, Boolean>()

    override val count: Int
        get() = keys.size

    override fun key(index: Int): Any? = keys[index]

    override fun indexOf(key: Any?): Int = keys.indexOf(key)

    override fun measure(index: Int, crossSize: Int): Int {
        val k = keys[index]
        if (mounted.add(k)) mounts += k
        measuredWidths[k] = crossSize
        return sizes[k] ?: defaultSize
    }

    override fun isMounted(index: Int): Boolean = keys[index] in mounted

    override fun retainOnly(keep: Set<Any?>) {
        mounted.retainAll { it in keep }
    }

    override fun setVisible(key: Any?, visible: Boolean) {
        this.visible[key] = visible
    }
}

private fun gridItems(n: Int) = FakeGridItems((0 until n).map { "k$it" }.toMutableList())

private fun LazyGridLayout.shown() =
    placed.joinToString(" ") { "${it.key}@${it.crossOffset},${it.offset}" }

class LazyGridLayoutTest {
    @Test
    fun fillsTheViewportFromTheTop() {
        val list = gridItems(100)
        val layout = LazyGridLayout(columns = 2)
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals("k0@0,0 k1@200,0 k2@0,100 k3@200,100 k4@0,200 k5@200,200", layout.shown())
        assertEquals(setOf("k0", "k1", "k2", "k3", "k4", "k5"), list.mounted)
        for (p in layout.placed) assertEquals(200, p.crossSize)
        assertTrue(layout.atStart)
        assertFalse(layout.atEnd)
    }

    @Test
    fun horizontalAndVerticalSpacingDivideAvailableWidthEqually() {
        val list = gridItems(7) // 3 lines of 3, 3, 1
        val layout = LazyGridLayout(columns = 3, horizontalSpacing = 10, verticalSpacing = 12)
        // Available width: 320 - 2 * 10 = 300 -> 100 px per column.
        layout.layout(list, viewport = 500, crossSize = 320)
        assertEquals(
            "k0@0,0 k1@110,0 k2@220,0 k3@0,112 k4@110,112 k5@220,112 k6@0,224",
            layout.shown(),
        )
        for (p in layout.placed) {
            assertEquals(100, p.crossSize)
            assertEquals(100, list.measuredWidths[p.key])
        }
        assertTrue(layout.atStart && layout.atEnd)
    }

    @Test
    fun scrollingMountsWhatComesInAndUnmountsWhatLeaves() {
        val list = gridItems(100)
        val layout = LazyGridLayout(columns = 2)
        layout.layout(list, viewport = 250, crossSize = 400)
        layout.scrollBy(150)
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals("k2@0,-50 k3@200,-50 k4@0,50 k5@200,50 k6@0,150 k7@200,150", layout.shown())
        assertEquals(2, layout.firstVisibleIndex)
        assertEquals(50, layout.firstVisibleOffset)
        assertEquals(setOf("k2", "k3", "k4", "k5", "k6", "k7"), list.mounted)
    }

    @Test
    fun prefetchMountsBeyondTheViewport() {
        val list = gridItems(100)
        val layout = LazyGridLayout(columns = 2, prefetch = 150)
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals(
            "k0@0,0 k1@200,0 k2@0,100 k3@200,100 k4@0,200 k5@200,200 k6@0,300 k7@200,300",
            layout.shown(),
        )
        layout.scrollBy(300)
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals(
            "k2@0,-200 k3@200,-200 k4@0,-100 k5@200,-100 k6@0,0 k7@200,0 k8@0,100 k9@200,100 k10@0,200 k11@200,200 k12@0,300 k13@200,300",
            layout.shown(),
        )
    }

    @Test
    fun clampsAtBothEndsIncludingPartialLastLineAndSpacing() {
        val list = gridItems(9) // 5 lines (last line has k8 alone); total = 5*100 + 4*10 = 540
        val layout = LazyGridLayout(columns = 2, verticalSpacing = 10)
        layout.layout(list, viewport = 250, crossSize = 400)
        layout.scrollBy(-500)
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals("k0@0,0 k1@200,0 k2@0,110 k3@200,110 k4@0,220 k5@200,220", layout.shown())
        assertTrue(layout.atStart)
        layout.scrollBy(10_000)
        layout.layout(list, viewport = 250, crossSize = 400)
        // Last line k8 sits flush with viewport bottom (150..250); line 3 at 40..140; line 2 at
        // -70..30.
        assertEquals("k4@0,-70 k5@200,-70 k6@0,40 k7@200,40 k8@0,150", layout.shown())
        assertTrue(layout.atEnd)
        assertFalse(layout.atStart)
    }

    @Test
    fun aShortGridStaysAtTheTop() {
        val list = gridItems(5) // 3 lines = 300 px < 450
        val layout = LazyGridLayout(columns = 2)
        layout.layout(list, viewport = 450, crossSize = 400)
        layout.scrollBy(200)
        layout.layout(list, viewport = 450, crossSize = 400)
        assertEquals("k0@0,0 k1@200,0 k2@0,100 k3@200,100 k4@0,200", layout.shown())
        assertTrue(layout.atStart && layout.atEnd)
    }

    @Test
    fun theAnchorFollowsItsKeyOnInsertAbove() {
        val list = gridItems(40)
        val layout = LazyGridLayout(columns = 2)
        layout.layout(list, viewport = 250, crossSize = 400)
        layout.scrollBy(250)
        layout.layout(list, viewport = 250, crossSize = 400)
        // Anchor is k4 (index 4, line 2) at offset -50.
        assertEquals("k4@0,-50 k5@200,-50 k6@0,50 k7@200,50 k8@0,150 k9@200,150", layout.shown())

        // Whole number of lines (2 items) inserted above: nothing moves on screen.
        list.keys.addAll(0, listOf("new1", "new2"))
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals("k4@0,-50 k5@200,-50 k6@0,50 k7@200,50 k8@0,150 k9@200,150", layout.shown())
        assertEquals(6, layout.firstVisibleIndex)

        // Single item (not a whole line) inserted above: k4 moves to index 7 (line 3, col 1) and
        // stays at offset -50; k3 shares its line at col 0, and k5 wraps down by one line.
        list.keys.add(0, "new3")
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals("k3@0,-50 k4@200,-50 k5@0,50 k6@200,50 k7@0,150 k8@200,150", layout.shown())
        assertEquals(6, layout.firstVisibleIndex) // normalized to first item of line 3 (k3)
    }

    @Test
    fun aRemovedAnchorKeepsItsPosition() {
        val list = gridItems(40)
        val layout = LazyGridLayout(columns = 2)
        layout.scrollTo(4) // line 2: k4, k5
        layout.layout(list, viewport = 250, crossSize = 400)
        list.keys.remove("k4")
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals("k5@0,0 k6@200,0 k7@0,100 k8@200,100 k9@0,200 k10@200,200", layout.shown())
    }

    @Test
    fun variableAndChangingSizesUseTheTallestItemPerLine() {
        val list = gridItems(20)
        list.sizes["k1"] = 180 // taller than k0 (100) -> line 0 is 180 px tall
        val layout = LazyGridLayout(columns = 2, verticalSpacing = 10)
        layout.layout(list, viewport = 300, crossSize = 400)
        assertEquals("k0@0,0 k1@200,0 k2@0,190 k3@200,190", layout.shown())
        assertEquals(listOf("k0", "k1", "k2", "k3"), layout.placed.map { it.key })
        assertEquals(180, layout.placed[0].lineSize)
        assertEquals(100, layout.placed[0].size)
        assertEquals(180, layout.placed[1].lineSize)
        assertEquals(180, layout.placed[1].size)

        // k0 grows even taller -> line 1 shifts down and scrolls out of the 300 px viewport.
        list.sizes["k0"] = 310
        layout.layout(list, viewport = 300, crossSize = 400)
        assertEquals("k0@0,0 k1@200,0", layout.shown())
        assertEquals(setOf("k0", "k1"), list.mounted)
    }

    @Test
    fun appendingToAnOddCountKeepsTheExistingLastItemMounted() {
        val list = gridItems(5) // line 2 has k4 alone
        val layout = LazyGridLayout(columns = 2)
        layout.layout(list, viewport = 400, crossSize = 400)
        assertEquals(listOf("k0", "k1", "k2", "k3", "k4"), list.mounts)
        list.keys.add("k5") // line 2 becomes [k4, k5]
        layout.layout(list, viewport = 400, crossSize = 400)
        assertEquals("k0@0,0 k1@200,0 k2@0,100 k3@200,100 k4@0,200 k5@200,200", layout.shown())
        // k4 was never unmounted or remounted; only k5 was newly mounted.
        assertEquals(listOf("k0", "k1", "k2", "k3", "k4", "k5"), list.mounts)
    }

    @Test
    fun anEmptyGridUnmountsEverything() {
        val list = gridItems(5)
        val layout = LazyGridLayout(columns = 2)
        layout.layout(list, viewport = 450, crossSize = 400)
        list.keys.clear()
        layout.layout(list, viewport = 450, crossSize = 400)
        assertEquals("", layout.shown())
        assertEquals(emptySet(), list.mounted)
        assertTrue(layout.atStart && layout.atEnd)
    }

    @Test
    fun scrollToPositionsALineAndClamps() {
        val list = gridItems(10) // 5 lines of 2
        val layout = LazyGridLayout(columns = 2)
        layout.scrollTo(7) // index 7 is in line 3 (k6, k7); clamped to show bottom
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals("k4@0,-50 k5@200,-50 k6@0,50 k7@200,50 k8@0,150 k9@200,150", layout.shown())
    }

    @Test
    fun retainKeepsMountedLinesNearTheViewportWithoutMountingNewOnes() {
        val list = gridItems(40)
        val layout = LazyGridLayout(columns = 2, retain = 150)
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals("k0@0,0 k1@200,0 k2@0,100 k3@200,100 k4@0,200 k5@200,200", layout.shown())
        layout.scrollBy(120)
        layout.layout(list, viewport = 250, crossSize = 400)
        // Line 0 (k0, k1) scrolled out but stays mounted within 150 px; line 3 (k6, k7) is new and
        // visible.
        assertEquals(
            "k0@0,-120 k1@200,-120 k2@0,-20 k3@200,-20 k4@0,80 k5@200,80 k6@0,180 k7@200,180",
            layout.shown(),
        )
        assertEquals(false, list.visible["k0"])
        assertEquals(false, list.visible["k1"])
        assertEquals(true, list.visible["k2"])
        assertEquals(true, list.visible["k3"])
        layout.scrollBy(-120) // back: line 0 needs no new mount
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals(listOf("k0", "k1", "k2", "k3", "k4", "k5", "k6", "k7"), list.mounts)
        layout.scrollBy(400)
        layout.layout(list, viewport = 250, crossSize = 400)
        assertFalse("k0" in list.mounted)
        assertFalse("k1" in list.mounted)
    }

    @Test
    fun giantLineTallerThanViewportIsNotPrematurelyEvicted() {
        val list = gridItems(6)
        list.sizes["k0"] = 600
        list.sizes["k1"] = 100
        val layout = LazyGridLayout(columns = 2)
        layout.layout(list, viewport = 250, crossSize = 400)
        layout.scrollBy(300) // line 0 is at -300..300: still covers the entire viewport
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals("k0@0,-300 k1@200,-300", layout.shown())
        assertEquals(true, list.visible["k0"])
        assertEquals(false, list.visible["k1"]) // k1 (height 100) ends at -200, above viewport
    }

    @Test
    fun invalidParametersFailLoudly() {
        assertFailsWith<IllegalArgumentException> { LazyGridLayout(columns = 0) }
        assertFailsWith<IllegalArgumentException> { LazyGridLayout(columns = -2) }
        assertFailsWith<IllegalArgumentException> {
            LazyGridLayout(columns = 2, horizontalSpacing = -1)
        }
        assertFailsWith<IllegalArgumentException> {
            LazyGridLayout(columns = 2, verticalSpacing = -1)
        }
    }

    @Test
    fun randomOperationsKeepTheLayoutConsistent() {
        repeat(1_000) { seed ->
            val random = kotlin.random.Random(seed)
            val list = FakeGridItems(MutableList(random.nextInt(0, 50)) { "k$it" })
            var nextKey = 1_000
            for (k in list.keys) list.sizes[k] = random.nextInt(1, 250)
            val layout =
                LazyGridLayout(
                    columns = random.nextInt(1, 6),
                    horizontalSpacing = random.nextInt(0, 25),
                    verticalSpacing = random.nextInt(0, 30),
                    prefetch = random.nextInt(0, 200),
                    retain = random.nextInt(0, 400),
                )
            var viewport = random.nextInt(50, 900)
            var crossSize = random.nextInt(0, 1_200)
            repeat(40) { step ->
                when (random.nextInt(10)) {
                    0,
                    1,
                    2 -> layout.scrollBy(random.nextInt(-2_000, 2_000))
                    3 ->
                        if (list.keys.isNotEmpty())
                            list.keys.removeAt(random.nextInt(list.keys.size))
                    4 -> {
                        val key = "k${nextKey++}"
                        list.keys.add(random.nextInt(list.keys.size + 1), key)
                        list.sizes[key] = random.nextInt(1, 250)
                    }
                    5 ->
                        if (list.keys.isNotEmpty())
                            list.sizes[list.keys.random(random)] = random.nextInt(1, 250)
                    6 ->
                        layout.scrollTo(
                            random.nextInt(-5, list.keys.size + 5),
                            random.nextInt(-100, 100),
                        )
                    7 -> viewport = random.nextInt(50, 900)
                    8 -> crossSize = random.nextInt(0, 1_200)
                    9 -> layout.columns = random.nextInt(1, 6)
                }
                layout.layout(list, viewport, crossSize)
                val where = "seed $seed step $step"
                val placed = layout.placed
                assertEquals(
                    placed.map { it.key }.toSet(),
                    list.mounted,
                    "mounted = placed, $where",
                )
                if (list.keys.isEmpty()) {
                    assertTrue(placed.isEmpty(), where)
                    assertTrue(layout.atStart && layout.atEnd, where)
                    return@repeat
                }
                assertTrue(placed.isNotEmpty(), where)

                val cols = layout.columns
                val hSpacing = layout.horizontalSpacing
                val vSpacing = layout.verticalSpacing
                val expectedColWidth = maxOf(0, crossSize - hSpacing * (cols - 1)) / cols
                val lineCount = (list.keys.size + cols - 1) / cols

                // Placed items are consecutive indices, matching keys, columns, widths, and
                // visibility.
                assertEquals(0, placed.first().column, "starts at column 0, $where")
                for (j in placed.indices) {
                    val p = placed[j]
                    if (j > 0)
                        assertEquals(
                            placed[j - 1].index + 1,
                            p.index,
                            "consecutive indices, $where",
                        )
                    assertEquals(list.keys[p.index], p.key, "keys match indices, $where")
                    assertEquals(p.index / cols, p.line, "line index, $where")
                    assertEquals(p.index % cols, p.column, "column index, $where")
                    assertEquals(expectedColWidth, p.crossSize, "equal column width, $where")
                    assertEquals(
                        p.column * (expectedColWidth + hSpacing),
                        p.crossOffset,
                        "column offset, $where",
                    )
                    assertEquals(
                        list.sizes.getValue(list.keys[p.index]),
                        p.size,
                        "item size, $where",
                    )
                    assertEquals(
                        p.offset + p.size > 0 && p.offset < viewport,
                        list.visible[p.key],
                        "visibility, $where",
                    )
                }
                val lastItem = placed.last()
                assertTrue(
                    lastItem.column == cols - 1 || lastItem.index == list.keys.size - 1,
                    "ends at full line or list end, $where",
                )

                // Group by line: items in a line share its top and lineSize; no overlaps or gaps
                // between lines.
                val lines = placed.groupBy { it.line }.entries.sortedBy { it.key }
                for (i in lines.indices) {
                    val (lineIndex, lineItems) = lines[i]
                    val top = lineItems.first().offset
                    val maxSize = lineItems.maxOf { it.size }
                    for (p in lineItems) {
                        assertEquals(top, p.offset, "items in line $lineIndex share top, $where")
                        assertEquals(
                            maxSize,
                            p.lineSize,
                            "items in line $lineIndex share lineSize, $where",
                        )
                    }
                    if (i > 0) {
                        val (prevIndex, prevItems) = lines[i - 1]
                        assertEquals(prevIndex + 1, lineIndex, "consecutive lines, $where")
                        val prevBottom = prevItems.first().offset + prevItems.first().lineSize
                        assertEquals(
                            prevBottom + vSpacing,
                            top,
                            "exact vertical spacing between lines, $where",
                        )
                    }
                }

                // Total height of the entire grid.
                var total = 0
                for (l in 0 until lineCount) {
                    val from = l * cols
                    val to = minOf(from + cols, list.keys.size)
                    var lineMax = 0
                    for (idx in from until to) lineMax =
                        maxOf(lineMax, list.sizes.getValue(list.keys[idx]))
                    total += lineMax
                    if (l < lineCount - 1) total += vSpacing
                }

                val firstLineIndex = lines.first().key
                val firstLineTop = lines.first().value.first().offset
                val lastLineIndex = lines.last().key
                val lastLineTop = lines.last().value.first().offset
                val lastLineSize = lines.last().value.first().lineSize
                val lastLineSlotEnd =
                    lastLineTop + lastLineSize + if (lastLineIndex < lineCount - 1) vSpacing else 0

                assertTrue(firstLineTop <= 0, "viewport start covered or clamped, $where")
                if (total >= viewport) {
                    assertTrue(lastLineSlotEnd >= viewport, "viewport end covered, $where")
                    if (lastLineIndex == lineCount - 1) {
                        assertTrue(
                            lastLineTop + lastLineSize >= viewport,
                            "last line clamped at viewport end, $where",
                        )
                    }
                } else {
                    assertEquals(0, firstLineIndex, "short grid starts at line 0, $where")
                    assertEquals(0, firstLineTop, "short grid sits at the top, $where")
                    assertEquals(
                        lineCount - 1,
                        lastLineIndex,
                        "short grid places all lines, $where",
                    )
                    assertTrue(layout.atStart && layout.atEnd, "short grid at both ends, $where")
                }
            }
        }
    }

    @Test
    fun contentPaddingRestsAtBothEndsAndLinesScrollThroughIt() {
        val list = gridItems(10) // 5 lines * 100 + 4 * 10 = 540 px
        val layout =
            LazyGridLayout(columns = 2, verticalSpacing = 10).apply {
                padStart = 50
                padEnd = 30
            }
        // Viewport = 250: line 0 rests at y = 50, line 1 at 160; line 2 at 270 is off-screen.
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals("k0@0,50 k1@200,50 k2@0,160 k3@200,160", layout.shown())
        assertEquals(0, layout.firstVisibleIndex)
        assertEquals(0, layout.firstVisibleOffset)
        assertEquals(0, layout.exactScrollOffset)
        assertTrue(layout.atStart)
        assertFalse(layout.atEnd)

        // Scroll 40 px: line 0 moves into the top padding [10, 110), line 2 enters at 230.
        layout.scrollBy(40)
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals("k0@0,10 k1@200,10 k2@0,120 k3@200,120 k4@0,230 k5@200,230", layout.shown())
        assertEquals(0, layout.firstVisibleIndex)
        assertEquals(40, layout.firstVisibleOffset)
        assertEquals(40, layout.exactScrollOffset)
        assertFalse(layout.atStart)
        assertFalse(layout.atEnd)

        // scrollTo(4, 15) places line 2 (k4, k5) at padStart - 15 = 35 and reports index 4, offset
        // 15.
        layout.scrollTo(4, 15)
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals("k2@0,-75 k3@200,-75 k4@0,35 k5@200,35 k6@0,145 k7@200,145", layout.shown())
        assertEquals(4, layout.firstVisibleIndex)
        assertEquals(15, layout.firstVisibleOffset)

        // Scroll to the end: last line (k8, k9) bottom rests at viewport - padEnd = 220 (top =
        // 120).
        layout.scrollBy(10_000)
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals("k4@0,-100 k5@200,-100 k6@0,10 k7@200,10 k8@0,120 k9@200,120", layout.shown())
        assertTrue(layout.atEnd)
        assertFalse(layout.atStart)

        // Scroll back 20 px from end: last line scrolls through bottom padding to [140, 240).
        layout.scrollBy(-20)
        layout.layout(list, viewport = 250, crossSize = 400)
        assertEquals("k4@0,-80 k5@200,-80 k6@0,30 k7@200,30 k8@0,140 k9@200,140", layout.shown())
        assertFalse(layout.atEnd)
    }

    @Test
    fun shortGridWithContentPaddingStaysAtPadStartAndCannotScroll() {
        val list = gridItems(3) // 2 lines: 100 + 10 + 100 = 210; 210 + 50 + 30 = 290 <= 350
        val layout =
            LazyGridLayout(columns = 2, verticalSpacing = 10).apply {
                padStart = 50
                padEnd = 30
            }
        layout.layout(list, viewport = 350, crossSize = 400)
        assertEquals("k0@0,50 k1@200,50 k2@0,160", layout.shown())
        assertTrue(layout.atStart && layout.atEnd)

        layout.scrollBy(500)
        layout.layout(list, viewport = 350, crossSize = 400)
        assertEquals("k0@0,50 k1@200,50 k2@0,160", layout.shown())
        assertTrue(layout.atStart && layout.atEnd)
    }

    @Test
    fun randomOperationsWithContentPaddingKeepGridConsistent() {
        repeat(500) { seed ->
            val random = kotlin.random.Random(seed + 10_000)
            val list = FakeGridItems(MutableList(random.nextInt(0, 40)) { "k$it" })
            var nextKey = 1_000
            for (k in list.keys) list.sizes[k] = random.nextInt(10, 200)
            val layout =
                LazyGridLayout(
                    columns = random.nextInt(1, 5),
                    horizontalSpacing = random.nextInt(0, 20),
                    verticalSpacing = random.nextInt(0, 20),
                    prefetch = random.nextInt(0, 150),
                    retain = random.nextInt(0, 300),
                )
            var viewport = random.nextInt(100, 800)
            layout.padStart = random.nextInt(0, viewport / 3)
            layout.padEnd = random.nextInt(0, viewport / 3)
            repeat(30) { step ->
                when (random.nextInt(8)) {
                    0,
                    1,
                    2 -> layout.scrollBy(random.nextInt(-1_500, 1_500))
                    3 ->
                        if (list.keys.isNotEmpty())
                            list.keys.removeAt(random.nextInt(list.keys.size))
                    4 -> {
                        val key = "k${nextKey++}"
                        list.keys.add(random.nextInt(list.keys.size + 1), key)
                        list.sizes[key] = random.nextInt(10, 200)
                    }
                    5 ->
                        layout.scrollTo(
                            random.nextInt(-3, list.keys.size + 3),
                            random.nextInt(-50, 50),
                        )
                    6 -> {
                        viewport = random.nextInt(100, 800)
                        layout.padStart = random.nextInt(0, viewport / 3)
                        layout.padEnd = random.nextInt(0, viewport / 3)
                    }
                    7 -> layout.columns = random.nextInt(1, 5)
                }
                layout.layout(list, viewport, 400)
                val where = "seed $seed step $step"
                val placed = layout.placed
                assertEquals(
                    placed.map { it.key }.toSet(),
                    list.mounted,
                    "mounted = placed, $where",
                )
                if (list.keys.isEmpty()) {
                    assertTrue(placed.isEmpty(), where)
                    return@repeat
                }
                val cols = layout.columns
                val vSpacing = layout.verticalSpacing
                val lineCount = (list.keys.size + cols - 1) / cols
                var total = 0
                for (l in 0 until lineCount) {
                    val from = l * cols
                    val to = minOf(from + cols, list.keys.size)
                    var lineMax = 0
                    for (idx in from until to) lineMax =
                        maxOf(lineMax, list.sizes.getValue(list.keys[idx]))
                    total += lineMax
                    if (l < lineCount - 1) total += vSpacing
                }
                val lines = placed.groupBy { it.line }.entries.sortedBy { it.key }
                val firstLineIndex = lines.first().key
                val firstLineTop = lines.first().value.first().offset
                val lastLineIndex = lines.last().key
                val lastLineTop = lines.last().value.first().offset
                val lastLineSize = lines.last().value.first().lineSize
                if (total + layout.padStart + layout.padEnd <= viewport) {
                    assertEquals(0, firstLineIndex, "short padded grid starts at 0, $where")
                    assertEquals(
                        layout.padStart,
                        firstLineTop,
                        "short padded grid rests at padStart, $where",
                    )
                    assertTrue(
                        layout.atStart && layout.atEnd,
                        "short padded grid at both ends, $where",
                    )
                } else {
                    if (firstLineIndex == 0)
                        assertTrue(firstLineTop <= layout.padStart, "clamped at padStart, $where")
                    if (lastLineIndex == lineCount - 1) {
                        assertTrue(
                            lastLineTop + lastLineSize >= viewport - layout.padEnd,
                            "clamped at padEnd, $where",
                        )
                    }
                }
            }
        }
    }
}
