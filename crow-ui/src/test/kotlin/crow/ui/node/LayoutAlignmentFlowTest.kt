package crow.ui.node

import android.util.DisplayMetrics
import android.view.View
import androidx.test.core.app.ApplicationProvider
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.FlowColumn
import crow.ui.FlowRow
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.UiEnv
import crow.ui.align
import crow.ui.aspectRatio
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.setContent
import crow.ui.size
import crow.ui.weight
import crow.ui.width
import crow.ui.wrapContentWidth
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unit and property tests for 9-position RTL-aware [Alignment], [Row] vertical alignment, [Column]
 * vertical arrangement and horizontal alignment, [Box] content alignment, [Modifier.align],
 * [Modifier.aspectRatio], and [FlowRow] / [FlowColumn].
 */
@RunWith(RobolectricTestRunner::class)
class LayoutAlignmentFlowTest {
    private fun env(density: Float = 1f): UiEnv {
        val metrics = DisplayMetrics().apply { this.density = density }
        return UiEnv(metrics, ApplicationProvider.getApplicationContext())
    }

    private fun layout(root: LNode, maxWidth: Int, maxHeight: Int, exactWidth: Boolean = false) {
        root.measure(maxWidth, maxHeight, exactWidth)
        root.place()
    }

    private fun fixedBox(w: Int, h: Int): LNode =
        LNode(LNode.BOX).apply {
            width = w
            height = h
        }

    private fun anchor(): LNode =
        LNode(LNode.BOX).apply {
            width = 0
            height = 0
            isAnchor = true
        }

    // --- Alignment & Box ---------------------------------------------------------------------

    @Test
    fun boxAllNineAlignmentsInLtrAndRtl() {
        val cases =
            listOf(
                // (Alignment, ltrX, rtlX, y) for 20x10 child in 100x60 box
                Triple(Alignment.TopStart, 0 to 80, 0),
                Triple(Alignment.TopCenter, 40 to 40, 0),
                Triple(Alignment.TopEnd, 80 to 0, 0),
                Triple(Alignment.CenterStart, 0 to 80, 25),
                Triple(Alignment.Center, 40 to 40, 25),
                Triple(Alignment.CenterEnd, 80 to 0, 25),
                Triple(Alignment.BottomStart, 0 to 80, 50),
                Triple(Alignment.BottomCenter, 40 to 40, 50),
                Triple(Alignment.BottomEnd, 80 to 0, 50),
            )
        for ((align, xs, expectedY) in cases) {
            val (ltrX, rtlX) = xs
            val box =
                LNode(LNode.BOX).apply {
                    width = 100
                    height = 60
                    contentAlignment = align.code
                }
            val child = fixedBox(20, 10)
            box.append(child)

            layout(box, 100, 60)
            assertEquals(ltrX, child.x, "LTR x for $align")
            assertEquals(expectedY, child.y, "LTR y for $align")

            box.isRtl = true
            layout(box, 100, 60)
            assertEquals(rtlX, child.x, "RTL x for $align")
            assertEquals(expectedY, child.y, "RTL y for $align")
        }
    }

    @Test
    fun boxChildAlignModifierOverridesContentAlignment() {
        val e = env(1f)
        val box =
            LNode(LNode.BOX).apply {
                width = 100
                height = 80
                contentAlignment = Alignment.Center.code
            }
        val defaultChild = fixedBox(20, 20)
        val topEndChild = fixedBox(20, 10)
        Modifier.align(Alignment.TopEnd).applyTo(topEndChild, e)
        val bottomStartChild = fixedBox(30, 10)
        Modifier.align(Alignment.BottomStart).applyTo(bottomStartChild, e)
        box.append(defaultChild)
        box.append(topEndChild)
        box.append(bottomStartChild)

        layout(box, 100, 80)
        assertEquals(40 to 30, defaultChild.x to defaultChild.y)
        assertEquals(80 to 0, topEndChild.x to topEndChild.y)
        assertEquals(0 to 70, bottomStartChild.x to bottomStartChild.y)

        box.isRtl = true
        layout(box, 100, 80)
        assertEquals(40 to 30, defaultChild.x to defaultChild.y)
        assertEquals(0 to 0, topEndChild.x to topEndChild.y)
        assertEquals(70 to 70, bottomStartChild.x to bottomStartChild.y)
    }

    // --- Row verticalAlignment, Modifier.align, and RTL arrangements -------------------------

    @Test
    fun rowVerticalAlignmentsAndPerChildOverride() {
        val e = env(1f)
        for ((align, expectedY) in
            listOf(
                Alignment.Top to 0,
                Alignment.CenterVertically to 20,
                Alignment.Bottom to 40,
            )) {
            val row =
                LNode(LNode.ROW).apply {
                    width = 200
                    height = 60
                    contentAlignment = align.code
                }
            val normal = fixedBox(30, 20)
            val overrideBottom = fixedBox(30, 10)
            Modifier.align(Alignment.Bottom).applyTo(overrideBottom, e)
            val overrideTop = fixedBox(30, 10)
            Modifier.align(Alignment.Top).applyTo(overrideTop, e)
            row.append(normal)
            row.append(overrideBottom)
            row.append(overrideTop)

            layout(row, 200, 60)
            assertEquals(expectedY, normal.y, "Row verticalAlignment $align")
            assertEquals(50, overrideBottom.y)
            assertEquals(0, overrideTop.y)
        }
    }

    @Test
    fun rowHorizontalArrangementsInRtl() {
        // Container width = 100, children A(20) and B(30) => used = 50, free = 50.
        val cases =
            listOf(
                // (arrangement, spacing, expectedA_x, expectedB_x) in RTL
                Triple(LNode.ARRANGE_START, 0, 80 to 50),
                Triple(LNode.ARRANGE_END, 0, 30 to 0),
                Triple(LNode.ARRANGE_CENTER, 0, 55 to 25),
                Triple(LNode.ARRANGE_SPACE_BETWEEN, 0, 80 to 0),
                Triple(
                    LNode.ARRANGE_SPACE_EVENLY,
                    0,
                    64 to 18,
                ), // free=50, lead=between=16 -> A: 100-16-20=64, B: 64-16-30=18
                Triple(
                    LNode.ARRANGE_SPACE_AROUND,
                    0,
                    68 to 13,
                ), // free=50, lead=12, between=25 -> A: 100-12-20=68, B: 68-25-30=13
                Triple(LNode.ARRANGE_START, 10, 80 to 40), // A: 80..100, gap 10, B: 40..70
            )
        for ((kind, spacing, expected) in cases) {
            val row =
                LNode(LNode.ROW).apply {
                    width = 100
                    height = 40
                    setArrangement(kind, spacing)
                    isRtl = true
                }
            val a = fixedBox(20, 20)
            val b = fixedBox(30, 20)
            row.append(a)
            row.append(b)
            layout(row, 100, 40)
            assertEquals(expected.first, a.x, "RTL Row A.x for kind=$kind spacing=$spacing")
            assertEquals(expected.second, b.x, "RTL Row B.x for kind=$kind spacing=$spacing")
        }
    }

    // --- Column verticalArrangement, horizontalAlignment, Modifier.align, anchors/hidden -----

    @Test
    fun columnVerticalArrangementsAndSpacedBy() {
        // Container height = 100, children A(20) and B(30) => used = 50, free = 50.
        val cases =
            listOf(
                Triple(LNode.ARRANGE_START, 0, 0 to 20), // Top
                Triple(LNode.ARRANGE_CENTER, 0, 25 to 45), // Center
                Triple(LNode.ARRANGE_END, 0, 50 to 70), // Bottom
                Triple(LNode.ARRANGE_SPACE_BETWEEN, 0, 0 to 70),
                Triple(
                    LNode.ARRANGE_SPACE_EVENLY,
                    0,
                    16 to 52,
                ), // lead=16, between=16 -> A:16, B:16+20+16=52
                Triple(
                    LNode.ARRANGE_SPACE_AROUND,
                    0,
                    12 to 57,
                ), // lead=12, between=25 -> A:12, B:12+20+25=57
                Triple(LNode.ARRANGE_START, 10, 0 to 30), // spacedBy(10) Top
                Triple(
                    LNode.ARRANGE_END,
                    10,
                    40 to 70,
                ), // spacedBy(10) Bottom: used=60, free=40 -> A:40, B:70
                Triple(
                    LNode.ARRANGE_CENTER,
                    10,
                    20 to 50,
                ), // spacedBy(10) Center: used=60, free=40, lead=20 -> A:20, B:50
            )
        for ((kind, spacing, expected) in cases) {
            val col =
                LNode(LNode.COLUMN).apply {
                    width = 100
                    height = 100
                    setArrangement(kind, spacing)
                }
            val a = fixedBox(40, 20)
            val b = fixedBox(40, 30)
            col.append(a)
            col.append(b)
            layout(col, 100, 100)
            assertEquals(expected.first, a.y, "Column A.y for kind=$kind spacing=$spacing")
            assertEquals(expected.second, b.y, "Column B.y for kind=$kind spacing=$spacing")
        }
    }

    @Test
    fun columnHorizontalAlignmentLtrRtlAndChildOverride() {
        val e = env(1f)
        val col =
            LNode(LNode.COLUMN).apply {
                width = 100
                height = 120
                contentAlignment = Alignment.CenterHorizontally.code
            }
        val centered = fixedBox(20, 20)
        val startChild = fixedBox(20, 20)
        Modifier.align(Alignment.Start).applyTo(startChild, e)
        val endChild = fixedBox(30, 20)
        Modifier.align(Alignment.End).applyTo(endChild, e)
        col.append(centered)
        col.append(startChild)
        col.append(endChild)

        layout(col, 100, 120)
        assertEquals(40, centered.x)
        assertEquals(0, startChild.x)
        assertEquals(70, endChild.x)

        col.isRtl = true
        layout(col, 100, 120)
        assertEquals(40, centered.x)
        assertEquals(80, startChild.x)
        assertEquals(0, endChild.x)
    }

    @Test
    fun columnAnchorsAndHiddenChildrenTakeNoSpaceOrGaps() {
        val col =
            LNode(LNode.COLUMN).apply {
                width = 100
                setArrangement(LNode.ARRANGE_START, 12)
            }
        val a1 = anchor()
        val first = fixedBox(40, 20)
        val hidden = fixedBox(40, 50).apply { isHidden = true }
        val a2 = anchor()
        val second = fixedBox(40, 30)
        col.append(a1)
        col.append(first)
        col.append(hidden)
        col.append(a2)
        col.append(second)

        layout(col, 100, LNode.INFINITE)
        assertEquals(20 + 12 + 30, col.measuredHeight)
        assertEquals(0, first.y)
        assertEquals(32, second.y)
    }

    @Test
    fun columnWeightedChildrenSubtractSpacedByGapsFirst() {
        val col =
            LNode(LNode.COLUMN).apply {
                width = 100
                height = 200
                setArrangement(LNode.ARRANGE_START, 10)
            }
        val header = fixedBox(100, 40)
        val body =
            LNode(LNode.BOX).apply {
                width = LNode.FILL
                height = LNode.FILL
                weight = 1f
            }
        val footer = fixedBox(100, 20)
        col.append(header)
        col.append(body)
        col.append(footer)

        layout(col, 100, 200)
        // 2 gaps of 10 = 20; header 40 + footer 20 = 60; remaining for body = 200 - 80 = 120.
        assertEquals(40, header.measuredHeight)
        assertEquals(120, body.measuredHeight)
        assertEquals(20, footer.measuredHeight)
        assertEquals(0, header.y)
        assertEquals(50, body.y)
        assertEquals(180, footer.y)
    }

    // --- Modifier.aspectRatio ----------------------------------------------------------------

    @Test
    fun aspectRatioUnderBoundedUnboundedAndHeightFirstConstraints() {
        val e = env(1f)

        // 1. Bounded width, unbounded height (2:3 poster in a Column).
        val poster = LNode(LNode.BOX)
        Modifier.fillMaxWidth().aspectRatio(2f / 3f).applyTo(poster, e)
        layout(poster, 200, LNode.INFINITE)
        assertEquals(200, poster.measuredWidth)
        assertEquals(300, poster.measuredHeight)

        // 2. Unbounded width, bounded height (16:9 thumbnail in a Row).
        val thumb = LNode(LNode.BOX)
        Modifier.height(90.dp).aspectRatio(16f / 9f).applyTo(thumb, e)
        layout(thumb, LNode.INFINITE, 90)
        assertEquals(160, thumb.measuredWidth)
        assertEquals(90, thumb.measuredHeight)

        // 3. Both bounded: width-first overflows height, so falls back to maxHeight.
        val fitHeight = LNode(LNode.BOX)
        Modifier.aspectRatio(2f).applyTo(fitHeight, e)
        layout(fitHeight, 500, 100)
        assertEquals(200, fitHeight.measuredWidth)
        assertEquals(100, fitHeight.measuredHeight)

        // 4. Both bounded: width-first fits (300 x 150 inside 300 x 200).
        val fitWidth = LNode(LNode.BOX)
        Modifier.aspectRatio(2f).applyTo(fitWidth, e)
        layout(fitWidth, 300, 200)
        assertEquals(300, fitWidth.measuredWidth)
        assertEquals(150, fitWidth.measuredHeight)

        // 5. matchHeightConstraintsFirst = true vs false when exact conflicting constraints apply:
        // incoming fixed 200x100 with ratio 1f -> neither fits enforce=true;
        // width-first measures inner child at 200x200, height-first measures inner child at
        // 100x100.
        val childWidthFirst =
            LNode(LNode.BOX).apply {
                width = LNode.FILL
                height = LNode.FILL
            }
        val boxWidthFirst = LNode(LNode.BOX).apply { append(childWidthFirst) }
        Modifier.size(200.dp, 100.dp)
            .aspectRatio(1f, matchHeightConstraintsFirst = false)
            .applyTo(boxWidthFirst, e)
        layout(boxWidthFirst, 400, 400)
        assertEquals(200, childWidthFirst.measuredWidth)
        assertEquals(200, childWidthFirst.measuredHeight)

        val childHeightFirst =
            LNode(LNode.BOX).apply {
                width = LNode.FILL
                height = LNode.FILL
            }
        val boxHeightFirst = LNode(LNode.BOX).apply { append(childHeightFirst) }
        Modifier.size(200.dp, 100.dp)
            .aspectRatio(1f, matchHeightConstraintsFirst = true)
            .applyTo(boxHeightFirst, e)
        layout(boxHeightFirst, 400, 400)
        assertEquals(100, childHeightFirst.measuredWidth)
        assertEquals(100, childHeightFirst.measuredHeight)

        // 6. Completely unbounded: passes through to child's natural size.
        val unbounded = LNode(LNode.BOX).apply { append(fixedBox(75, 45)) }
        Modifier.aspectRatio(2f).applyTo(unbounded, e)
        layout(unbounded, LNode.INFINITE, LNode.INFINITE)
        assertEquals(75, unbounded.measuredWidth)
        assertEquals(45, unbounded.measuredHeight)

        // 7. Composes with padding in chain order.
        val padded = LNode(LNode.BOX)
        Modifier.padding(10.dp).fillMaxWidth().aspectRatio(2f).applyTo(padded, e)
        layout(padded, 220, LNode.INFINITE)
        // Outer width 220 - 20 padding = 200 -> 2:1 height = 100 -> outer height = 100 + 20 = 120.
        assertEquals(220, padded.measuredWidth)
        assertEquals(120, padded.measuredHeight)

        // 8. Rejects invalid ratios.
        assertFailsWith<IllegalArgumentException> { Modifier.aspectRatio(0f) }
        assertFailsWith<IllegalArgumentException> { Modifier.aspectRatio(-1f) }
        assertFailsWith<IllegalArgumentException> { Modifier.aspectRatio(Float.NaN) }
        assertFailsWith<IllegalArgumentException> { Modifier.aspectRatio(Float.POSITIVE_INFINITY) }
    }

    // --- FlowRow & FlowColumn ----------------------------------------------------------------

    @Test
    fun flowRowWrappingSpacingArrangementsAndAlignment() {
        val e = env(1f)
        // Width 100, mainSpacing 10, crossSpacing 8:
        // Items: A(40x20), B(40x30) -> line 0: width 40+10+40=90, height 30
        //        C(50x16), D(30x24) -> line 1: width 50+10+30=90, height 24
        val flow =
            FlowNode(
                    horizontal = true,
                    mainArrangement = LNode.ARRANGE_CENTER,
                    mainSpacing = 10,
                    crossArrangement = LNode.ARRANGE_START,
                    crossSpacing = 8,
                    itemCrossAlign = Alignment.CenterVertically.code,
                    maxItemsInEachLine = Int.MAX_VALUE,
                )
                .apply { width = 100 }
        val a = fixedBox(40, 20)
        val b = fixedBox(40, 30)
        val c = fixedBox(50, 16)
        Modifier.align(Alignment.Bottom).applyTo(c, e) // override line vertical align
        val d = fixedBox(30, 24)
        flow.append(a)
        flow.append(b)
        flow.append(c)
        flow.append(d)

        layout(flow, 100, LNode.INFINITE)
        assertEquals(100, flow.measuredWidth)
        assertEquals(30 + 8 + 24, flow.measuredHeight)

        // Line 0: free = 10, lead = 5 -> A at x=5, y=(30-20)/2=5; B at x=55, y=0
        assertEquals(5 to 5, a.x to a.y)
        assertEquals(55 to 0, b.x to b.y)
        // Line 1: cy = 38, free = 10, lead = 5 -> C (Bottom override) at x=5, y=38+(24-16)=46; D at
        // x=65, y=38
        assertEquals(5 to 46, c.x to c.y)
        assertEquals(65 to 38, d.x to d.y)
    }

    @Test
    fun flowRowMaxItemsInEachRowAndExcludedNodes() {
        val flow =
            FlowNode(
                horizontal = true,
                mainArrangement = LNode.ARRANGE_START,
                mainSpacing = 6,
                crossArrangement = LNode.ARRANGE_START,
                crossSpacing = 4,
                itemCrossAlign = Alignment.Top.code,
                maxItemsInEachLine = 2,
            )
        val items = List(5) { fixedBox(20, 10) }
        flow.append(anchor())
        flow.append(items[0])
        flow.append(fixedBox(80, 80).apply { isHidden = true })
        flow.append(items[1])
        flow.append(anchor())
        flow.append(items[2])
        flow.append(items[3])
        flow.append(items[4])

        layout(flow, 500, LNode.INFINITE)
        // 5 visible items, max 2 per row => 3 rows: [0,1], [2,3], [4]
        assertEquals(20 + 6 + 20, flow.measuredWidth)
        assertEquals(10 + 4 + 10 + 4 + 10, flow.measuredHeight)
        assertEquals(0 to 0, items[0].x to items[0].y)
        assertEquals(26 to 0, items[1].x to items[1].y)
        assertEquals(0 to 14, items[2].x to items[2].y)
        assertEquals(26 to 14, items[3].x to items[3].y)
        assertEquals(0 to 28, items[4].x to items[4].y)
    }

    @Test
    fun flowRowAndFlowColumnRtlMirroring() {
        // FlowRow RTL: width=100, mainSpacing=10, items A(30x20), B(40x20) -> A at 70..100, B at
        // 20..60
        val flowRow =
            FlowNode(
                    horizontal = true,
                    mainArrangement = LNode.ARRANGE_START,
                    mainSpacing = 10,
                    crossArrangement = LNode.ARRANGE_START,
                    crossSpacing = 0,
                    itemCrossAlign = Alignment.Top.code,
                    maxItemsInEachLine = Int.MAX_VALUE,
                )
                .apply {
                    width = 100
                    isRtl = true
                }
        val a = fixedBox(30, 20)
        val b = fixedBox(40, 20)
        flowRow.append(a)
        flowRow.append(b)
        layout(flowRow, 100, LNode.INFINITE)
        assertEquals(70, a.x)
        assertEquals(20, b.x)

        // FlowColumn RTL: width=100, height=50, crossSpacing=10, items C(30x30), D(20x30)
        // Column 0 (width 30) placed at right edge: x=70..100; Column 1 (width 20) at
        // x=70-10-20=40..60
        val flowCol =
            FlowNode(
                    horizontal = false,
                    mainArrangement = LNode.ARRANGE_START,
                    mainSpacing = 0,
                    crossArrangement = LNode.ARRANGE_START,
                    crossSpacing = 10,
                    itemCrossAlign = Alignment.Start.code,
                    maxItemsInEachLine = Int.MAX_VALUE,
                )
                .apply {
                    width = 100
                    height = 50
                    isRtl = true
                }
        val c = fixedBox(30, 30)
        val d = fixedBox(20, 30)
        flowCol.append(c)
        flowCol.append(d)
        layout(flowCol, 100, 50)
        assertEquals(70 to 0, c.x to c.y)
        assertEquals(40 to 0, d.x to d.y)
    }

    @Test
    fun flowColumnWrappingAndCrossAlignment() {
        // Height 60, mainSpacing 8, crossSpacing 12:
        // Items: A(20x25), B(30x25) -> col 0: height 25+8+25=58, width 30
        //        C(24x40)           -> col 1: height 40, width 24
        val flowCol =
            FlowNode(
                horizontal = false,
                mainArrangement = LNode.ARRANGE_START,
                mainSpacing = 8,
                crossArrangement = LNode.ARRANGE_START,
                crossSpacing = 12,
                itemCrossAlign = Alignment.End.code,
                maxItemsInEachLine = Int.MAX_VALUE,
            )
        val a = fixedBox(20, 25)
        val b = fixedBox(30, 25)
        val c = fixedBox(24, 40)
        flowCol.append(a)
        flowCol.append(b)
        flowCol.append(c)

        layout(flowCol, LNode.INFINITE, 60)
        assertEquals(30 + 12 + 24, flowCol.measuredWidth)
        assertEquals(58, flowCol.measuredHeight)
        // Col 0 width 30, End-aligned: A(20) at x=10, y=0; B(30) at x=0, y=33
        assertEquals(10 to 0, a.x to a.y)
        assertEquals(0 to 33, b.x to b.y)
        // Col 1 starts at x=42: C(24) at x=42, y=0
        assertEquals(42 to 0, c.x to c.y)
    }

    // --- Property test: FlowRow & FlowColumn never overlap and stay inside container ---------

    @Test
    fun propertyRandomFlowRowAndFlowColumnNeverOverlapAndStayInsideContainer() {
        val arrangements =
            intArrayOf(
                LNode.ARRANGE_START,
                LNode.ARRANGE_CENTER,
                LNode.ARRANGE_END,
                LNode.ARRANGE_SPACE_BETWEEN,
                LNode.ARRANGE_SPACE_AROUND,
                LNode.ARRANGE_SPACE_EVENLY,
            )
        val crossAligns =
            intArrayOf(LNode.ALIGN_TOP_START, LNode.ALIGN_CENTER, LNode.ALIGN_BOTTOM_END)

        for (seed in 0 until 200) {
            val rng = Random(seed)
            val horizontal = rng.nextBoolean()
            val rtl = rng.nextBoolean()
            val mainArr = arrangements[rng.nextInt(arrangements.size)]
            val crossArr = arrangements[rng.nextInt(arrangements.size)]
            val mainSpacing = rng.nextInt(0, 16)
            val crossSpacing = rng.nextInt(0, 16)
            val itemCrossAlign = crossAligns[rng.nextInt(crossAligns.size)]
            val maxItems = if (rng.nextInt(3) == 0) rng.nextInt(1, 5) else Int.MAX_VALUE
            val padL = rng.nextInt(0, 12)
            val padT = rng.nextInt(0, 12)
            val padR = rng.nextInt(0, 12)
            val padB = rng.nextInt(0, 12)
            val containerMain = rng.nextInt(80, 320)

            val flow =
                FlowNode(
                        horizontal = horizontal,
                        mainArrangement = mainArr,
                        mainSpacing = mainSpacing,
                        crossArrangement = crossArr,
                        crossSpacing = crossSpacing,
                        itemCrossAlign = itemCrossAlign,
                        maxItemsInEachLine = maxItems,
                    )
                    .apply {
                        paddingLeft = padL
                        paddingTop = padT
                        paddingRight = padR
                        paddingBottom = padB
                        isRtl = rtl
                        if (horizontal) width = containerMain else height = containerMain
                    }

            val innerMainBudget =
                maxOf(1, containerMain - if (horizontal) padL + padR else padT + padB)
            val count = rng.nextInt(0, 22)
            val visibleNodes = ArrayList<LNode>()
            for (i in 0 until count) {
                when (rng.nextInt(10)) {
                    0 -> flow.append(anchor())
                    1 ->
                        flow.append(
                            fixedBox(rng.nextInt(10, 60), rng.nextInt(10, 60)).apply {
                                isHidden = true
                            }
                        )
                    else -> {
                        val w =
                            if (horizontal) rng.nextInt(8, maxOf(9, minOf(innerMainBudget, 90)))
                            else rng.nextInt(8, 70)
                        val h =
                            if (horizontal) rng.nextInt(8, 70)
                            else rng.nextInt(8, maxOf(9, minOf(innerMainBudget, 90)))
                        val box = fixedBox(w, h)
                        flow.append(box)
                        visibleNodes.add(box)
                    }
                }
            }

            if (horizontal) {
                layout(flow, containerMain, LNode.INFINITE)
            } else {
                layout(flow, LNode.INFINITE, containerMain)
            }

            val innerLeft = padL
            val innerTop = padT
            val innerRight = flow.measuredWidth - padR
            val innerBottom = flow.measuredHeight - padB

            // Invariant 1: every visible child stays strictly inside the container's inner bounds.
            for (node in visibleNodes) {
                assertTrue(
                    node.x >= innerLeft && node.x + node.measuredWidth <= innerRight,
                    "seed=$seed horizontal=$horizontal rtl=$rtl x=[${node.x}..${node.x + node.measuredWidth}] outside [$innerLeft..$innerRight]",
                )
                assertTrue(
                    node.y >= innerTop && node.y + node.measuredHeight <= innerBottom,
                    "seed=$seed horizontal=$horizontal rtl=$rtl y=[${node.y}..${node.y + node.measuredHeight}] outside [$innerTop..$innerBottom]",
                )
            }

            // Invariant 2: no two visible children overlap.
            for (i in 0 until visibleNodes.size) {
                val a = visibleNodes[i]
                val aR = a.x + a.measuredWidth
                val aB = a.y + a.measuredHeight
                for (j in i + 1 until visibleNodes.size) {
                    val b = visibleNodes[j]
                    val bR = b.x + b.measuredWidth
                    val bB = b.y + b.measuredHeight
                    val overlaps = a.x < bR && aR > b.x && a.y < bB && aB > b.y
                    assertTrue(
                        !overlaps,
                        "seed=$seed horizontal=$horizontal rtl=$rtl overlap between ($a: ${a.x},${a.y} ${a.measuredWidth}x${a.measuredHeight}) and ($b: ${b.x},${b.y} ${b.measuredWidth}x${b.measuredHeight})",
                    )
                }
            }
        }
    }

    // --- Host & @Ui integration (CrowView RTL + Box/Row/Column/FlowRow/FlowColumn) ------

    @Test
    fun hostViewRtlAndUiComponentsWorkEndToEnd() {
        val activity =
            org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java)
                .setup()
                .get()
        activity.applicationInfo.flags =
            activity.applicationInfo.flags or android.content.pm.ApplicationInfo.FLAG_SUPPORTS_RTL
        val host = CrowView(activity)
        host.layoutDirection = View.LAYOUT_DIRECTION_RTL
        activity.setContentView(host)
        val owner = host.setContent {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.Start,
            ) {
                Box(Modifier.size(100.dp, 40.dp), contentAlignment = Alignment.TopStart) {
                    Box(Modifier.size(20.dp, 10.dp)) {}
                }
                Row(
                    modifier = Modifier.fillMaxWidth().height(40.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Box(Modifier.size(30.dp, 10.dp)) {}
                    Box(Modifier.size(40.dp, 20.dp)) {}
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    maxItemsInEachRow = 2,
                ) {
                    Box(Modifier.size(30.dp, 12.dp)) {}
                    Box(Modifier.size(30.dp, 12.dp)) {}
                    Box(Modifier.size(30.dp, 12.dp)) {}
                }
                FlowColumn(
                    modifier = Modifier.height(50.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.size(20.dp, 20.dp)) {}
                    Box(Modifier.size(20.dp, 20.dp)) {}
                    Box(Modifier.size(20.dp, 20.dp)) {}
                }
            }
        }
        try {
            val wSpec = View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
            host.measure(wSpec, hSpec)
            host.layout(0, 0, 200, 400)

            val col = host.root!!.children!![0]
            assertTrue(host.root!!.isRtl)
            val box = col.children!![0]
            val row = col.children!![1]
            val flowRow = col.children!![2]
            val flowCol = col.children!![3]

            // Column has Start alignment in RTL => box (100px) is at right edge x=100.
            assertEquals(100, box.x)
            // Inside box (100px), TopStart in RTL => child (20px) is at x=80, y=0.
            assertEquals(80, box.children!![0].x)
            assertEquals(0, box.children!![0].y)

            // Row (200px) in RTL with Bottom verticalAlignment:
            // child 0 (30x10) at x=170, y=30; child 1 (40x20) at x=170-8-40=122, y=20.
            assertEquals(170 to 30, row.children!![0].x to row.children!![0].y)
            assertEquals(122 to 20, row.children!![1].x to row.children!![1].y)

            // FlowRow (200px) in RTL, maxItems=2:
            // row 0: item 0 at x=170, item 1 at x=134; row 1: item 2 at x=170, y=16.
            assertEquals(170 to 0, flowRow.children!![0].x to flowRow.children!![0].y)
            assertEquals(134 to 0, flowRow.children!![1].x to flowRow.children!![1].y)
            assertEquals(170 to 16, flowRow.children!![2].x to flowRow.children!![2].y)

            // FlowColumn (fixed height 50, spacing 4) wraps after 2 items (content height
            // 20+4+20=44; +4+20=68 > 50).
            assertEquals(20 + 8 + 20, flowCol.measuredWidth)
            assertEquals(50, flowCol.measuredHeight)
            assertEquals(44, flowCol.contentHeight)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun wrapContentWidthRespectsRtl() {
        val e = env(1f)
        val node = LNode(LNode.BOX)
        Modifier.size(100.dp, 40.dp).wrapContentWidth(Alignment.Start).width(20.dp).applyTo(node, e)
        layout(node, 100, 40)
        assertEquals(0, node.contentInsetLeft)

        node.isRtl = true
        layout(node, 100, 40)
        assertEquals(80, node.contentInsetLeft)
    }
}
