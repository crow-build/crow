package crow.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A fake list: items with keys and sizes, recording what is mounted. */
private class FakeItems(
    var keys: MutableList<String>,
    var sizes: MutableMap<String, Int> = HashMap(),
    val defaultSize: Int = 100,
) : LazyItems {
    val mounted = LinkedHashSet<String>()
    val mounts = ArrayList<String>()
    override val count: Int
        get() = keys.size

    override fun key(index: Int): Any? = keys[index]

    override fun indexOf(key: Any?): Int = keys.indexOf(key)

    override fun measure(index: Int, crossSize: Int): Int {
        val k = keys[index]
        if (mounted.add(k)) mounts += k
        return sizes[k] ?: defaultSize
    }

    override fun isMounted(index: Int): Boolean = keys[index] in mounted

    override fun retainOnly(keep: Set<Any?>) {
        mounted.retainAll { it in keep }
    }

    val visible = HashMap<Any?, Boolean>()

    override fun setVisible(key: Any?, visible: Boolean) {
        this.visible[key] = visible
    }
}

private fun items(n: Int) = FakeItems((0 until n).map { "k$it" }.toMutableList())

private fun LazyListLayout.shown() = placed.joinToString(" ") { "${it.key}@${it.offset}" }

class LazyLayoutTest {
    @Test
    fun fillsTheViewportFromTheTop() {
        val list = items(100)
        val layout = LazyListLayout()
        layout.layout(list, viewport = 450, crossSize = 0)
        assertEquals("k0@0 k1@100 k2@200 k3@300 k4@400", layout.shown())
        assertEquals(setOf("k0", "k1", "k2", "k3", "k4"), list.mounted)
        assertTrue(layout.atStart)
        assertFalse(layout.atEnd)
    }

    @Test
    fun scrollingMountsWhatComesInAndUnmountsWhatLeaves() {
        val list = items(100)
        val layout = LazyListLayout()
        layout.layout(list, 450, 0)
        layout.scrollBy(250)
        layout.layout(list, 450, 0)
        assertEquals("k2@-50 k3@50 k4@150 k5@250 k6@350", layout.shown())
        assertEquals(2, layout.firstVisibleIndex)
        assertEquals(50, layout.firstVisibleOffset)
        assertEquals(setOf("k2", "k3", "k4", "k5", "k6"), list.mounted)
    }

    @Test
    fun prefetchMountsBeyondTheViewport() {
        val list = items(100)
        val layout = LazyListLayout(prefetch = 150)
        layout.layout(list, 450, 0)
        assertEquals("k0@0 k1@100 k2@200 k3@300 k4@400 k5@500", layout.shown())
        layout.scrollBy(400)
        layout.layout(list, 450, 0)
        assertEquals("k2@-200 k3@-100 k4@0 k5@100 k6@200 k7@300 k8@400 k9@500", layout.shown())
    }

    @Test
    fun clampsAtBothEnds() {
        val list = items(10)
        val layout = LazyListLayout()
        layout.layout(list, 450, 0)
        layout.scrollBy(-500)
        layout.layout(list, 450, 0)
        assertEquals("k0@0 k1@100 k2@200 k3@300 k4@400", layout.shown())
        assertTrue(layout.atStart)
        layout.scrollBy(10_000)
        layout.layout(list, 450, 0)
        assertEquals("k5@-50 k6@50 k7@150 k8@250 k9@350", layout.shown())
        assertTrue(layout.atEnd)
        assertFalse(layout.atStart)
    }

    @Test
    fun aShortListStaysAtTheTop() {
        val list = items(3)
        val layout = LazyListLayout()
        layout.layout(list, 450, 0)
        layout.scrollBy(200)
        layout.layout(list, 450, 0)
        assertEquals("k0@0 k1@100 k2@200", layout.shown())
        assertTrue(layout.atStart && layout.atEnd)
    }

    @Test
    fun theAnchorFollowsItsKeyWhenItemsAreInsertedAbove() {
        val list = items(100)
        val layout = LazyListLayout()
        layout.layout(list, 450, 0)
        layout.scrollBy(550)
        layout.layout(list, 450, 0)
        assertEquals("k5@-50 k6@50 k7@150 k8@250 k9@350", layout.shown())
        list.keys.addAll(0, listOf("new1", "new2")) // a timeline prepends
        layout.layout(list, 450, 0)
        assertEquals("k5@-50 k6@50 k7@150 k8@250 k9@350", layout.shown()) // nothing moved on screen
        assertEquals(7, layout.firstVisibleIndex)
    }

    @Test
    fun aRemovedAnchorKeepsItsPosition() {
        val list = items(100)
        val layout = LazyListLayout()
        layout.scrollTo(5)
        layout.layout(list, 450, 0)
        list.keys.remove("k5")
        layout.layout(list, 450, 0)
        assertEquals("k6@0 k7@100 k8@200 k9@300 k10@400", layout.shown())
    }

    @Test
    fun variableAndChangingSizes() {
        val list = items(100)
        list.sizes["k1"] = 300
        val layout = LazyListLayout()
        layout.layout(list, 450, 0)
        assertEquals("k0@0 k1@100 k2@400", layout.shown())
        list.sizes["k0"] = 150 // the first item grows (an image loaded): the rest moves down
        layout.layout(list, 450, 0)
        assertEquals("k0@0 k1@150", layout.shown())
        assertEquals(setOf("k0", "k1"), list.mounted)
    }

    @Test
    fun anEmptyListUnmountsEverything() {
        val list = items(5)
        val layout = LazyListLayout()
        layout.layout(list, 450, 0)
        list.keys.clear()
        layout.layout(list, 450, 0)
        assertEquals("", layout.shown())
        assertEquals(emptySet(), list.mounted)
        assertTrue(layout.atStart && layout.atEnd)
    }

    @Test
    fun scrollToPositionsAnItemAndClamps() {
        val list = items(10)
        val layout = LazyListLayout()
        layout.scrollTo(8)
        layout.layout(list, 450, 0)
        assertEquals("k5@-50 k6@50 k7@150 k8@250 k9@350", layout.shown())
    }

    @Test
    fun retainKeepsMountedItemsNearTheViewportWithoutMountingNewOnes() {
        val list = items(100)
        val layout = LazyListLayout(retain = 150)
        layout.layout(list, 450, 0)
        assertEquals("k0@0 k1@100 k2@200 k3@300 k4@400", layout.shown()) // nothing mounted ahead
        layout.scrollBy(120)
        layout.layout(list, 450, 0)
        // k0 scrolled out but stays (mounted, within 150 px); k5 is new and visible.
        assertEquals("k0@-120 k1@-20 k2@80 k3@180 k4@280 k5@380", layout.shown())
        assertEquals(false, list.visible["k0"])
        assertEquals(true, list.visible["k1"])
        layout.scrollBy(-120) // back: k0 needs no new mount
        layout.layout(list, 450, 0)
        assertEquals(listOf("k0", "k1", "k2", "k3", "k4", "k5"), list.mounts)
        layout.scrollBy(400)
        layout.layout(list, 450, 0)
        assertFalse("k0" in list.mounted) // now beyond the retain band: unmounted
    }

    @Test
    fun randomOperationsKeepTheLayoutConsistent() {
        repeat(1_000) { seed ->
            val random = kotlin.random.Random(seed)
            val list = FakeItems(MutableList(random.nextInt(0, 40)) { "k$it" })
            var nextKey = 1_000
            for (k in list.keys) list.sizes[k] = random.nextInt(1, 300)
            val layout =
                LazyListLayout(prefetch = random.nextInt(0, 200), retain = random.nextInt(0, 400))
            var viewport = random.nextInt(50, 900)
            repeat(40) { step ->
                when (random.nextInt(8)) {
                    0,
                    1,
                    2 -> layout.scrollBy(random.nextInt(-2_000, 2_000))
                    3 ->
                        if (list.keys.isNotEmpty())
                            list.keys.removeAt(random.nextInt(list.keys.size))
                    4 ->
                        list.keys.add(random.nextInt(list.keys.size + 1), "k${nextKey++}").also {
                            list.sizes[list.keys.last()] = random.nextInt(1, 300)
                        }
                    5 ->
                        if (list.keys.isNotEmpty())
                            list.sizes[list.keys.random(random)] = random.nextInt(1, 300)
                    6 ->
                        layout.scrollTo(
                            random.nextInt(-5, list.keys.size + 5),
                            random.nextInt(-100, 100),
                        )
                    7 -> viewport = random.nextInt(50, 900)
                }
                for (k in list.keys) if (k !in list.sizes) list.sizes[k] = random.nextInt(1, 300)
                layout.layout(list, viewport, 0)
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
                assertTrue(placed.isNotEmpty(), where)
                for (j in 1 until placed.size) {
                    assertEquals(placed[j - 1].index + 1, placed[j].index, "consecutive, $where")
                    assertEquals(
                        placed[j - 1].offset + placed[j - 1].size,
                        placed[j].offset,
                        "contiguous, $where",
                    )
                }
                for (p in placed) assertEquals(
                    list.keys[p.index],
                    p.key,
                    "keys match indices, $where",
                )
                val first = placed.first()
                val last = placed.last()
                val total = list.keys.sumOf { list.sizes.getValue(it) }
                if (first.index == 0)
                    assertTrue(first.offset <= 0, "no gap above the first item, $where")
                if (first.index > 0)
                    assertTrue(first.offset <= 0, "the viewport start is covered, $where")
                if (total >= viewport) {
                    assertTrue(
                        last.offset + last.size >= viewport,
                        "the viewport end is covered, $where",
                    )
                } else {
                    assertEquals(0, first.offset, "a short list sits at the top, $where")
                    assertEquals(0, first.index, where)
                }
            }
        }
    }

    @Test
    fun zeroViewportDoesNotCrashAndClearsPlaced() {
        val list = FakeItems(MutableList(5) { "k$it" })
        for (k in list.keys) list.sizes[k] = 50
        val layout = LazyListLayout()
        layout.layout(list, viewport = 0, crossSize = 100)
        assertTrue(layout.placed.isEmpty())
        assertTrue(list.mounted.isEmpty())
        assertTrue(layout.atStart && layout.atEnd)
    }

    @Test
    fun upwardScrollTrimsTrailingItemsOutsideWindow() {
        val list = FakeItems(MutableList(40) { "k$it" })
        for (k in list.keys) list.sizes[k] = 50
        val layout = LazyListLayout(prefetch = 0, retain = 0)
        layout.scrollTo(30)
        layout.layout(list, viewport = 200, crossSize = 100)
        // Jump far upward past the top: trailing items from index 30+ must be trimmed.
        layout.scrollBy(-5_000)
        layout.layout(list, viewport = 200, crossSize = 100)
        assertEquals(0, layout.placed.first().index)
        assertTrue(
            layout.placed.last().offset < 200,
            "trailing items should be trimmed: ${layout.placed.map { it.index to it.offset }}",
        )
        assertTrue(layout.placed.size <= 5, "unexpected retained items: ${layout.placed.size}")
    }

    @Test
    fun contentPaddingRestsAtBothEndsAndItemsScrollThroughIt() {
        val list = items(10) // 10 * 100 = 1000 px
        val layout =
            LazyListLayout().apply {
                padStart = 60
                padEnd = 40
            }
        // Viewport = 300: first item rests at y = 60; items fill to viewport = 300.
        layout.layout(list, viewport = 300, crossSize = 0)
        assertEquals("k0@60 k1@160 k2@260", layout.shown())
        assertEquals(0, layout.firstVisibleIndex)
        assertEquals(0, layout.firstVisibleOffset)
        assertEquals(0, layout.exactScrollOffset)
        assertTrue(layout.atStart)
        assertFalse(layout.atEnd)

        // Scroll 50 px: k0 moves into the top padding [10, 110) and is still visible.
        layout.scrollBy(50)
        layout.layout(list, viewport = 300, crossSize = 0)
        assertEquals("k0@10 k1@110 k2@210", layout.shown())
        assertEquals(0, layout.firstVisibleIndex)
        assertEquals(50, layout.firstVisibleOffset)
        assertEquals(50, layout.exactScrollOffset)
        assertFalse(layout.atStart)
        assertFalse(layout.atEnd)

        // scrollTo(5, 20) puts k5 at padStart - 20 = 40 and reports index 5, offset 20, while k4
        // sits in top padding.
        layout.scrollTo(5, 20)
        layout.layout(list, viewport = 300, crossSize = 0)
        assertEquals("k4@-60 k5@40 k6@140 k7@240", layout.shown())
        assertEquals(5, layout.firstVisibleIndex)
        assertEquals(20, layout.firstVisibleOffset)

        // Scroll to the end: last item's bottom rests at viewport - padEnd = 260.
        layout.scrollBy(10_000)
        layout.layout(list, viewport = 300, crossSize = 0)
        assertEquals("k7@-40 k8@60 k9@160", layout.shown())
        assertTrue(layout.atEnd)
        assertFalse(layout.atStart)

        // Scroll back 20 px from end: k9 scrolls through bottom padding to [180, 280).
        layout.scrollBy(-20)
        layout.layout(list, viewport = 300, crossSize = 0)
        assertEquals("k7@-20 k8@80 k9@180", layout.shown())
        assertFalse(layout.atEnd)
    }

    @Test
    fun shortListWithContentPaddingStaysAtPadStartAndCannotScroll() {
        val list = items(2) // 200 px + 60 + 40 = 300 <= 400
        val layout =
            LazyListLayout().apply {
                padStart = 60
                padEnd = 40
            }
        layout.layout(list, viewport = 400, crossSize = 0)
        assertEquals("k0@60 k1@160", layout.shown())
        assertTrue(layout.atStart && layout.atEnd)

        layout.scrollBy(500)
        layout.layout(list, viewport = 400, crossSize = 0)
        assertEquals("k0@60 k1@160", layout.shown())
        assertTrue(layout.atStart && layout.atEnd)
    }

    @Test
    fun pinToEndLandsAtBottomInSinglePassAndTopAlignsShortLists() {
        val list = items(20) // 20 * 100 = 2000 px
        val layout =
            LazyListLayout().apply {
                padStart = 40
                padEnd = 20
                pinToEnd = true
            }
        // First layout pass lands straight at the bottom without ever mounting k0..k14.
        layout.layout(list, viewport = 360, crossSize = 0)
        assertTrue(layout.atEnd)
        assertEquals(340, layout.placed.last().offset + layout.placed.last().size)
        assertEquals("k19", layout.placed.last().key)
        assertFalse(
            "k0" in list.mounts,
            "pinToEnd must measure backwards from end without mounting top items",
        )

        // Growing the last item keeps its bottom pinned at viewport - padEnd in the same pass.
        list.sizes["k19"] = 250
        layout.layout(list, viewport = 360, crossSize = 0)
        assertEquals(340, layout.placed.last().offset + layout.placed.last().size)
        assertTrue(layout.atEnd)

        // Shrinking the viewport (IME opening) keeps the bottom pinned at the new viewport -
        // padEnd.
        layout.layout(list, viewport = 220, crossSize = 0)
        assertEquals(200, layout.placed.last().offset + layout.placed.last().size)
        assertTrue(layout.atEnd)

        // Short list still top-aligns at padStart.
        val shortList = items(2)
        layout.layout(shortList, viewport = 360, crossSize = 0)
        assertEquals("k0@40 k1@140", layout.shown())
        assertTrue(layout.atStart && layout.atEnd)
    }

    @Test
    fun preserveAnchorKeepsReadingItemStationaryAcrossUpperAndLowerHeightChanges() {
        val list = items(15) // each 100 px
        val layout =
            LazyListLayout().apply {
                preserveAnchor = true
            }
        layout.scrollTo(4, 0)
        layout.layout(list, viewport = 400, crossSize = 0)
        // Visible: k4@0, k5@100, k6@200, k7@300 (midpoint = 200 -> k6).
        assertEquals("k4@0 k5@100 k6@200 k7@300", layout.shown())

        // 1. Row inside upper viewport (k4) collapses 100 -> 40: k5, k6, k7 stay at exact offsets!
        list.sizes["k4"] = 40
        layout.layout(list, viewport = 400, crossSize = 0)
        assertEquals(100, layout.placed.first { it.key == "k5" }.offset)
        assertEquals(200, layout.placed.first { it.key == "k6" }.offset)
        assertEquals(300, layout.placed.first { it.key == "k7" }.offset)

        // 2. Row strictly above viewport (k2) grows 100 -> 220: k5, k6, k7 stay fixed!
        list.sizes["k2"] = 220
        layout.layout(list, viewport = 400, crossSize = 0)
        assertEquals(100, layout.placed.first { it.key == "k5" }.offset)
        assertEquals(200, layout.placed.first { it.key == "k6" }.offset)

        // 3. Bottom row (k7) grows 100 -> 300 (streaming below reading position): k5, k6 stay
        // fixed!
        list.sizes["k7"] = 300
        layout.layout(list, viewport = 400, crossSize = 0)
        assertEquals(100, layout.placed.first { it.key == "k5" }.offset)
        assertEquals(200, layout.placed.first { it.key == "k6" }.offset)

        // 4. Single tall item partially scrolled off top collapses at top: its bottom stays fixed!
        val tallList =
            FakeItems(
                mutableListOf("a", "tall", "after"),
                hashMapOf("a" to 200, "tall" to 600, "after" to 200),
            )
        val tallLayout = LazyListLayout().apply { preserveAnchor = true }
        tallLayout.scrollTo(1, 300) // tall@-300..300, after@300..500 in 400px viewport
        tallLayout.layout(tallList, viewport = 400, crossSize = 0)
        assertEquals(300, tallLayout.placed.first { it.key == "after" }.offset)
        tallList.sizes["tall"] = 480 // collapsed by 120px
        tallLayout.layout(tallList, viewport = 400, crossSize = 0)
        assertEquals(
            300,
            tallLayout.placed.first { it.key == "after" }.offset,
            "Collapsing a clipped tall item must preserve its bottom edge",
        )
    }
}
