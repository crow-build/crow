package crow.ui.node

import android.util.DisplayMetrics
import androidx.test.core.app.ApplicationProvider
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.UiEnv
import crow.ui.VerticalScroll
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.height
import crow.ui.onGloballyPositioned
import crow.ui.onPlaced
import crow.ui.padding
import crow.ui.size
import crow.ui.test.headless
import crow.ui.width
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Tests for `Modifier.onPlaced` and `Modifier.onGloballyPositioned`: parent and host coordinates,
 * deduplication, incremental column moves, zero-measure scroll reporting, modifier chain stages,
 * placement offsets, post-layout dispatch guarantees, and headless fused-modifier usage.
 */
@RunWith(RobolectricTestRunner::class)
class LayoutCallbacksTest {
    private data class Rect4(val x: Int, val y: Int, val width: Int, val height: Int)

    private fun env(density: Float = 1f): UiEnv {
        val metrics = DisplayMetrics().apply { this.density = density }
        return UiEnv(metrics, ApplicationProvider.getApplicationContext())
    }

    private fun layout(root: LNode, maxWidth: Int, maxHeight: Int, exactWidth: Boolean = false) {
        root.measure(maxWidth, maxHeight, exactWidth)
        root.place()
    }

    private class CountingNode(kind: Int = BOX) : LNode(kind) {
        var measureCount: Int = 0

        override fun measured() {
            measureCount++
        }
    }

    @Test
    fun onPlacedAndOnGloballyPositionedReportInitialLayout() {
        val rootPlaced = mutableListOf<Rect4>()
        val rootGlobal = mutableListOf<Rect4>()
        val childPlaced = mutableListOf<Rect4>()
        val childGlobal = mutableListOf<Rect4>()

        val root =
            LNode(LNode.COLUMN).apply {
                paddingLeft = 12
                paddingTop = 8
                onPlaced { x, y, w, h -> rootPlaced += Rect4(x, y, w, h) }
                onGloballyPositioned { rx, ry, w, h -> rootGlobal += Rect4(rx, ry, w, h) }
            }
        val spacer =
            LNode(LNode.BOX).apply {
                width = 50
                height = 30
            }
        val wrapper =
            LNode(LNode.BOX).apply {
                paddingLeft = 5
                paddingTop = 7
            }
        val child =
            LNode(LNode.BOX).apply {
                width = 60
                height = 20
                onPlaced { x, y, w, h -> childPlaced += Rect4(x, y, w, h) }
                onGloballyPositioned { rx, ry, w, h -> childGlobal += Rect4(rx, ry, w, h) }
            }
        wrapper.append(child)
        root.append(spacer)
        root.append(wrapper)

        layout(root, 200, 200)

        assertEquals(listOf(Rect4(0, 0, 77, 65)), rootPlaced)
        assertEquals(listOf(Rect4(0, 0, 77, 65)), rootGlobal)
        // child is at (5, 7) inside wrapper; wrapper is at (12, 8 + 30 = 38) inside root.
        assertEquals(listOf(Rect4(5, 7, 60, 20)), childPlaced)
        assertEquals(listOf(Rect4(17, 45, 60, 20)), childGlobal)
    }

    @Test
    fun unchangedPositionsDoNotReinvokeCallbacks() {
        var placedCalls = 0
        var globalCalls = 0

        val root = LNode(LNode.COLUMN)
        val child =
            LNode(LNode.BOX).apply {
                width = 40
                height = 20
                onPlaced { _, _, _, _ -> placedCalls++ }
                onGloballyPositioned { _, _, _, _ -> globalCalls++ }
            }
        root.append(child)

        layout(root, 200, 200)
        assertEquals(1, placedCalls)
        assertEquals(1, globalCalls)

        // Repeat layout with no changes.
        layout(root, 200, 200)
        assertEquals(1, placedCalls)
        assertEquals(1, globalCalls)

        // Force a re-measure that yields the exact same position and size.
        child.invalidateLayout()
        layout(root, 200, 200)
        assertEquals(1, placedCalls)
        assertEquals(1, globalCalls)
    }

    @Test
    fun movesInsideAColumnUpdatePlacedAndDescendantGlobalPositions() {
        val wrapperPlaced = mutableListOf<Rect4>()
        val wrapperGlobal = mutableListOf<Rect4>()
        val grandchildPlaced = mutableListOf<Rect4>()
        val grandchildGlobal = mutableListOf<Rect4>()

        val root = CountingNode(LNode.COLUMN)
        val top =
            CountingNode(LNode.BOX).apply {
                width = 100
                height = 40
            }
        val wrapper =
            CountingNode(LNode.BOX).apply {
                paddingLeft = 10
                paddingTop = 15
                onPlaced { x, y, w, h -> wrapperPlaced += Rect4(x, y, w, h) }
                onGloballyPositioned { rx, ry, w, h -> wrapperGlobal += Rect4(rx, ry, w, h) }
            }
        val grandchild =
            CountingNode(LNode.BOX).apply {
                width = 30
                height = 20
                onPlaced { x, y, w, h -> grandchildPlaced += Rect4(x, y, w, h) }
                onGloballyPositioned { rx, ry, w, h -> grandchildGlobal += Rect4(rx, ry, w, h) }
            }
        wrapper.append(grandchild)
        root.append(top)
        root.append(wrapper)

        layout(root, 200, 400)
        assertEquals(listOf(Rect4(0, 40, 40, 35)), wrapperPlaced)
        assertEquals(listOf(Rect4(0, 40, 40, 35)), wrapperGlobal)
        assertEquals(listOf(Rect4(10, 15, 30, 20)), grandchildPlaced)
        assertEquals(listOf(Rect4(10, 55, 30, 20)), grandchildGlobal)

        val wrapperMeasuresBefore = wrapper.measureCount
        val grandchildMeasuresBefore = grandchild.measureCount

        // Growing top moves wrapper and grandchild down without re-measuring either of them.
        top.height = 90
        top.invalidateLayout()
        layout(root, 200, 400)

        assertEquals(wrapperMeasuresBefore, wrapper.measureCount)
        assertEquals(grandchildMeasuresBefore, grandchild.measureCount)
        assertEquals(listOf(Rect4(0, 40, 40, 35), Rect4(0, 90, 40, 35)), wrapperPlaced)
        assertEquals(listOf(Rect4(0, 40, 40, 35), Rect4(0, 90, 40, 35)), wrapperGlobal)
        // grandchild did not move relative to wrapper, so onPlaced must not fire again.
        assertEquals(listOf(Rect4(10, 15, 30, 20)), grandchildPlaced)
        // grandchild's global position moved by +50 in Y.
        assertEquals(listOf(Rect4(10, 55, 30, 20), Rect4(10, 105, 30, 20)), grandchildGlobal)
    }

    @Test
    fun scrollingReportsNewGlobalPositionsWithZeroMeasures() {
        val targetPlaced = mutableListOf<Rect4>()
        val targetGlobal = mutableListOf<Rect4>()

        val hScroll =
            CountingNode(LNode.HSCROLL).apply {
                width = 100
                height = 100
            }
        val vScroll =
            CountingNode(LNode.SCROLL).apply {
                width = 300
                height = 100
            }
        val content =
            CountingNode(LNode.COLUMN).apply {
                paddingLeft = 20
            }
        val header =
            CountingNode(LNode.BOX).apply {
                width = 200
                height = 50
            }
        val target =
            CountingNode(LNode.BOX).apply {
                width = 80
                height = 30
                onPlaced { x, y, w, h -> targetPlaced += Rect4(x, y, w, h) }
                onGloballyPositioned { rx, ry, w, h -> targetGlobal += Rect4(rx, ry, w, h) }
            }
        val tail =
            CountingNode(LNode.BOX).apply {
                width = 200
                height = 300
            }

        content.append(header)
        content.append(target)
        content.append(tail)
        vScroll.append(content)
        hScroll.append(vScroll)

        layout(hScroll, 100, 100)
        assertEquals(listOf(Rect4(20, 50, 80, 30)), targetPlaced)
        assertEquals(listOf(Rect4(20, 50, 80, 30)), targetGlobal)

        val measures =
            listOf(hScroll, vScroll, content, header, target, tail).map { it.measureCount }

        // Vertical scroll: target moves up to rootY = 10, then past top to rootY = -20.
        vScroll.scrollY = 40
        assertEquals(listOf(Rect4(20, 50, 80, 30), Rect4(20, 10, 80, 30)), targetGlobal)
        vScroll.scrollBy(30)
        assertEquals(
            listOf(Rect4(20, 50, 80, 30), Rect4(20, 10, 80, 30), Rect4(20, -20, 80, 30)),
            targetGlobal,
        )

        // Horizontal scroll: target moves left by 25.
        hScroll.scrollX = 25
        assertEquals(Rect4(-5, -20, 80, 30), targetGlobal.last())
        assertEquals(4, targetGlobal.size)

        // Clamped scroll to the same value does not re-invoke.
        vScroll.scrollY = 70
        hScroll.scrollX = 25
        assertEquals(4, targetGlobal.size)

        // onPlaced never fired again during scrolls.
        assertEquals(1, targetPlaced.size)

        // Zero re-measures anywhere in the tree.
        assertEquals(
            measures,
            listOf(hScroll, vScroll, content, header, target, tail).map { it.measureCount },
        )
    }

    @Test
    fun callbacksNeverRunDuringMeasureOrPlacement() {
        var placedCalls = 0
        var globalCalls = 0
        var observedDuringMeasure = false
        var observedDuringPlace = false

        val parent =
            object : LNode(BOX) {
                override val placesOwnChildren: Boolean
                    get() = true

                override fun measured() {
                    if (placedCalls > 0 || globalCalls > 0) observedDuringMeasure = true
                }

                override fun placeCustomChildren(left: Int, top: Int) {
                    children?.forEach { c ->
                        c.moveTo(left + 10, top + 20)
                        c.place()
                    }
                    // Still inside parent's place(): callbacks must not have run yet.
                    if (placedCalls > 0 || globalCalls > 0) observedDuringPlace = true
                }
            }
        val child =
            LNode(LNode.BOX).apply {
                width = 50
                height = 40
                onPlaced { _, _, _, _ -> placedCalls++ }
                onGloballyPositioned { _, _, _, _ -> globalCalls++ }
            }
        parent.append(child)

        parent.measure(200, 200)
        assertEquals(0, placedCalls, "onPlaced must not run during measure")
        assertEquals(0, globalCalls, "onGloballyPositioned must not run during measure")

        parent.place()
        assertFalse(observedDuringMeasure, "callbacks must not run during measure")
        assertFalse(observedDuringPlace, "callbacks must not run during placement")
        assertEquals(1, placedCalls)
        assertEquals(1, globalCalls)
    }

    @Test
    fun scrollClampDuringPlacementDefersGlobalCallbackUntilAfterPlace() {
        val globalReports = mutableListOf<Rect4>()
        var reportedDuringPlace = false

        val scroll =
            LNode(LNode.SCROLL).apply {
                width = 100
                height = 100
            }
        val tall =
            LNode(LNode.BOX).apply {
                width = 100
                height = 300
                onGloballyPositioned { rx, ry, w, h -> globalReports += Rect4(rx, ry, w, h) }
            }
        scroll.append(tall)
        layout(scroll, 100, 100)
        scroll.scrollY = 150
        assertEquals(Rect4(0, -150, 100, 300), globalReports.last())

        // Wrap in a parent that checks callbacks haven't fired during placement when scroll clamps.
        val root =
            object : LNode(BOX) {
                override val placesOwnChildren: Boolean
                    get() = true

                override fun placeCustomChildren(left: Int, top: Int) {
                    val before = globalReports.size
                    scroll.moveTo(left, top)
                    scroll.place()
                    if (globalReports.size != before) reportedDuringPlace = true
                }
            }
        root.append(scroll)
        tall.height =
            120 // maxScrollY shrinks from 200 to 20 -> scrollY clamps from 150 to 20 inside place()
        tall.invalidateLayout()
        layout(root, 100, 100)

        assertFalse(reportedDuringPlace, "clamped scroll during placement must defer callback")
        assertEquals(Rect4(0, -20, 100, 120), globalReports.last())
    }

    @Test
    fun callbacksRespectModifierChainStageOrder() {
        val e = env(1f)

        // size(100) -> padding(10) -> onPlaced / onGloballyPositioned reports the 80x80 inner box
        // at (10, 10).
        var innerPlaced: Rect4? = null
        var innerGlobal: Rect4? = null
        val inner = LNode(LNode.BOX)
        Modifier.size(100.dp)
            .padding(10.dp)
            .onPlaced { x, y, w, h -> innerPlaced = Rect4(x, y, w, h) }
            .onGloballyPositioned { rx, ry, w, h -> innerGlobal = Rect4(rx, ry, w, h) }
            .applyTo(inner, e)
        val root1 =
            LNode(LNode.BOX).apply {
                paddingLeft = 5
                paddingTop = 7
            }
        root1.append(inner)
        layout(root1, 200, 200)
        assertEquals(Rect4(15, 17, 80, 80), innerPlaced)
        assertEquals(Rect4(15, 17, 80, 80), innerGlobal)

        // padding(10) -> size(40) -> onPlaced stays on the fast path (no layout chain).
        var fastPlaced: Rect4? = null
        val fast = LNode(LNode.BOX)
        Modifier.padding(10.dp)
            .size(40.dp)
            .onPlaced { x, y, w, h -> fastPlaced = Rect4(x, y, w, h) }
            .applyTo(fast, e)
        assertFalse(fast.hasLayoutChain)
        layout(fast, 200, 200)
        assertEquals(Rect4(10, 10, 40, 40), fastPlaced)

        // onPlaced before padding(10) -> size(40) reports the outer 60x60 box at (0, 0).
        var outerPlaced: Rect4? = null
        val outer = LNode(LNode.BOX)
        Modifier.onPlaced { x, y, w, h -> outerPlaced = Rect4(x, y, w, h) }
            .padding(10.dp)
            .size(40.dp)
            .applyTo(outer, e)
        layout(outer, 200, 200)
        assertEquals(Rect4(0, 0, 60, 60), outerPlaced)
    }

    @Test
    fun placementOffsetUpdatesPlacedAndDescendantGlobalPositionsWithoutMeasuring() {
        val parentPlaced = mutableListOf<Rect4>()
        val parentGlobal = mutableListOf<Rect4>()
        val childPlaced = mutableListOf<Rect4>()
        val childGlobal = mutableListOf<Rect4>()

        val root = CountingNode(LNode.BOX)
        val parent =
            CountingNode(LNode.BOX).apply {
                paddingLeft = 4
                paddingTop = 6
                onPlaced { x, y, w, h -> parentPlaced += Rect4(x, y, w, h) }
                onGloballyPositioned { rx, ry, w, h -> parentGlobal += Rect4(rx, ry, w, h) }
            }
        val child =
            CountingNode(LNode.BOX).apply {
                width = 20
                height = 10
                onPlaced { x, y, w, h -> childPlaced += Rect4(x, y, w, h) }
                onGloballyPositioned { rx, ry, w, h -> childGlobal += Rect4(rx, ry, w, h) }
            }
        parent.append(child)
        root.append(parent)
        layout(root, 100, 100)

        val measures = listOf(root, parent, child).map { it.measureCount }

        parent.setPlacementOffset(15, -5)

        assertEquals(Rect4(15, -5, 24, 16), parentPlaced.last())
        assertEquals(Rect4(15, -5, 24, 16), parentGlobal.last())
        // child did not move inside parent, only globally.
        assertEquals(1, childPlaced.size)
        assertEquals(Rect4(19, 1, 20, 10), childGlobal.last())
        assertEquals(measures, listOf(root, parent, child).map { it.measureCount })
    }

    @Test
    fun removedListenerSubtreeStopsReceivingScrollCallbacks() {
        var calls = 0
        val scroll =
            LNode(LNode.SCROLL).apply {
                width = 100
                height = 100
            }
        val content = LNode(LNode.COLUMN)
        val target =
            LNode(LNode.BOX).apply {
                width = 100
                height = 300
                onGloballyPositioned { _, _, _, _ -> calls++ }
            }
        val filler =
            LNode(LNode.BOX).apply {
                width = 100
                height = 300
            }
        content.append(target)
        content.append(filler)
        scroll.append(content)
        layout(scroll, 100, 100)
        assertEquals(1, calls)

        scroll.scrollY = 20
        assertEquals(2, calls)

        content.remove(target)
        scroll.scrollY = 40
        scroll.scrollY = 60
        assertEquals(2, calls)
    }

    @Test
    fun headlessFusedModifiersTrackTabsAndRealScrollDrag() {
        val tabBounds = Array<Rect4?>(3) { null }
        var indicatorX by signal(0)
        var indicatorWidth by signal(0)
        val scrolledGlobalYs = mutableListOf<Int>()

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Column(Modifier.fillMaxSize()) {
                    Row {
                        Box(
                            Modifier.width(40.dp).height(24.dp).onPlaced { x, y, w, h ->
                                tabBounds[0] = Rect4(x, y, w, h)
                            }
                        )
                        Box(
                            Modifier.width(90.dp).height(24.dp).onPlaced { x, y, w, h ->
                                tabBounds[1] = Rect4(x, y, w, h)
                                indicatorX = x
                                indicatorWidth = w
                            }
                        )
                        Box(
                            Modifier.width(60.dp).height(24.dp).onPlaced { x, y, w, h ->
                                tabBounds[2] = Rect4(x, y, w, h)
                            }
                        )
                    }
                    VerticalScroll(Modifier.width(300.dp).height(150.dp)) {
                        Column {
                            Box(Modifier.width(300.dp).height(100.dp))
                            Box(
                                Modifier.width(300.dp).height(40.dp).onGloballyPositioned {
                                    _,
                                    ry,
                                    _,
                                    _ ->
                                    scrolledGlobalYs += ry
                                }
                            )
                            Box(Modifier.width(300.dp).height(400.dp))
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(Rect4(0, 0, 40, 24), tabBounds[0])
                assertEquals(Rect4(40, 0, 90, 24), tabBounds[1])
                assertEquals(Rect4(130, 0, 60, 24), tabBounds[2])
                assertEquals(40, indicatorX)
                assertEquals(90, indicatorWidth)
                // Initial global Y: 24 (Row) + 100 (first Box in scroll) = 124.
                assertEquals(listOf(124), scrolledGlobalYs)

                // Drag upward inside the scroll container to scroll down.
                app.drag(fromXDp = 150f, fromYDp = 150f, toXDp = 150f, toYDp = 80f)
                app.settle()
                assertTrue(
                    scrolledGlobalYs.size > 1 && scrolledGlobalYs.last() < 124,
                    "expected global Y to decrease on upward drag, got $scrolledGlobalYs",
                )
            }
    }
}
