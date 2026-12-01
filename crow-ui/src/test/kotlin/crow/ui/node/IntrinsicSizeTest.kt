package crow.ui.node

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.DisplayMetrics
import android.view.View
import androidx.test.core.app.ApplicationProvider
import crow.runtime.TextState
import crow.ui.IntrinsicSize
import crow.ui.Modifier
import crow.ui.UiEnv
import crow.ui.aspectRatio
import crow.ui.defaultMinSize
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.requiredWidth
import crow.ui.size
import crow.ui.weight
import crow.ui.width
import crow.ui.widthIn
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unit tests for [IntrinsicSize], [Modifier.width]`(IntrinsicSize)`,
 * [Modifier.height]`(IntrinsicSize)`, and [LNode] intrinsic measurement, caching, and invalidation
 * across containers and leaf nodes.
 */
@RunWith(RobolectricTestRunner::class)
class IntrinsicSizeTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private fun env(density: Float = 1f): UiEnv {
        val metrics = DisplayMetrics().apply { this.density = density }
        return UiEnv(metrics, context)
    }

    private val style = TextNodeStyle(sizePx = 16f, color = 0xFF000000.toInt())

    private fun layout(root: LNode, maxWidth: Int, maxHeight: Int, exactWidth: Boolean = false) {
        root.measure(maxWidth, maxHeight, exactWidth)
        root.place()
    }

    private fun fixedBox(w: Int, h: Int): LNode =
        LNode(LNode.BOX).apply {
            width = w
            height = h
        }

    private class IntrinsicCountingNode(
        var naturalWidth: Int = 50,
        var naturalHeight: Int = 20,
    ) : LNode(BOX) {
        var intrinsicWidthCalls = 0
        var intrinsicHeightCalls = 0

        override fun intrinsicContentWidth(max: Boolean, maxHeight: Int): Int {
            intrinsicWidthCalls++
            return naturalWidth
        }

        override fun intrinsicContentHeight(max: Boolean, maxWidth: Int): Int {
            intrinsicHeightCalls++
            return naturalHeight
        }

        override fun measureContent(maxWidth: Int, maxHeight: Int) {
            contentWidth = minOf(naturalWidth, maxWidth)
            contentHeight = minOf(naturalHeight, maxHeight)
        }
    }

    // --- Core column / menu pattern ----------------------------------------------------------

    @Test
    fun columnWithIntrinsicMaxWidthMatchesWidestFillMaxWidthItem() {
        val e = env()
        val column = LNode(LNode.COLUMN)
        Modifier.width(IntrinsicSize.Max).applyTo(column, e)

        val short =
            TextNode("Cut", style).also {
                Modifier.fillMaxWidth().padding(horizontal = 16.dp).applyTo(it, e)
                column.append(it)
            }
        val medium =
            TextNode("Copy", style).also {
                Modifier.fillMaxWidth().padding(horizontal = 16.dp).applyTo(it, e)
                column.append(it)
            }
        val wide =
            TextNode("Duplicate item", style).also {
                Modifier.fillMaxWidth().padding(horizontal = 16.dp).applyTo(it, e)
                column.append(it)
            }

        val expectedWidth = wide.maxIntrinsicWidth(LNode.INFINITE)
        assertTrue(expectedWidth > short.maxIntrinsicWidth(LNode.INFINITE))
        assertTrue(expectedWidth < 600)

        layout(column, 600, 600)

        assertEquals(expectedWidth, column.measuredWidth)
        assertEquals(expectedWidth, short.measuredWidth)
        assertEquals(expectedWidth, medium.measuredWidth)
        assertEquals(expectedWidth, wide.measuredWidth)
    }

    @Test
    fun widthInComposesWithIntrinsicMaxWidth() {
        val e = env()
        // Short items clamp up to min = 160.
        val shortMenu = LNode(LNode.COLUMN)
        Modifier.widthIn(min = 160.dp, max = 280.dp).width(IntrinsicSize.Max).applyTo(shortMenu, e)
        val item1 =
            TextNode("Cut", style).also {
                Modifier.fillMaxWidth().padding(horizontal = 12.dp).applyTo(it, e)
                shortMenu.append(it)
            }
        layout(shortMenu, 600, 600)
        assertEquals(160, shortMenu.measuredWidth)
        assertEquals(160, item1.measuredWidth)

        // Very long item clamps down to max = 280.
        val longMenu = LNode(LNode.COLUMN)
        Modifier.widthIn(min = 160.dp, max = 280.dp).width(IntrinsicSize.Max).applyTo(longMenu, e)
        val item2 =
            TextNode(
                    "An extraordinarily long menu item label that easily exceeds two hundred eighty pixels",
                    style,
                )
                .also {
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp).applyTo(it, e)
                    longMenu.append(it)
                }
        layout(longMenu, 600, 600)
        assertEquals(280, longMenu.measuredWidth)
        assertEquals(280, item2.measuredWidth)
    }

    // --- Text min width with BreakIterator (M6) ----------------------------------------------

    @Test
    fun textIntrinsicMinWidthHandlesSpacesHyphensSlashesAndCjk() {
        val e = env()
        val spaced = TextNode("a superlongword b", style)
        val wordOnly = TextNode("superlongword", style)
        assertEquals(
            wordOnly.maxIntrinsicWidth(LNode.INFINITE),
            spaced.minIntrinsicWidth(LNode.INFINITE),
        )
        assertTrue(
            spaced.minIntrinsicWidth(LNode.INFINITE) < spaced.maxIntrinsicWidth(LNode.INFINITE)
        )

        // Column with width(IntrinsicSize.Min) wraps multi-word text to its longest word.
        val col = LNode(LNode.COLUMN)
        Modifier.width(IntrinsicSize.Min).applyTo(col, e)
        val wrapped =
            TextNode("a superlongword b", style).also {
                Modifier.fillMaxWidth().applyTo(it, e)
                col.append(it)
            }
        layout(col, 600, 600)
        assertEquals(wordOnly.maxIntrinsicWidth(LNode.INFINITE), col.measuredWidth)
        assertTrue(
            wrapped.lineCount >= 2,
            "Expected wrapped text under IntrinsicSize.Min, got ${wrapped.lineCount}",
        )

        // M6: hyphenated word breaks at hyphens.
        val hyphenated = TextNode("super-long-hyphenated-identifier", style)
        val hyphenMin = hyphenated.minIntrinsicWidth(LNode.INFINITE)
        val hyphenMax = hyphenated.maxIntrinsicWidth(LNode.INFINITE)
        assertTrue(
            hyphenMin > 0 && hyphenMin < hyphenMax,
            "Expected hyphenated min ($hyphenMin) < max ($hyphenMax)",
        )

        // M6: slashed path breaks at slashes.
        val slashed = TextNode("alpha/bravo/charlie/delta", style)
        assertTrue(
            slashed.minIntrinsicWidth(LNode.INFINITE) < slashed.maxIntrinsicWidth(LNode.INFINITE)
        )

        // M6: CJK string with no spaces breaks between CJK characters.
        val cjk = TextNode("日本語のテスト文字列です", style)
        val cjkMin = cjk.minIntrinsicWidth(LNode.INFINITE)
        val cjkMax = cjk.maxIntrinsicWidth(LNode.INFINITE)
        assertTrue(cjkMin > 0 && cjkMin < cjkMax, "Expected CJK min ($cjkMin) < max ($cjkMax)")

        // softWrap = false disables soft breaking: min width equals max width.
        val noWrap = TextNode("hello world again", style).apply { setSoftWrap(false) }
        assertEquals(
            noWrap.maxIntrinsicWidth(LNode.INFINITE),
            noWrap.minIntrinsicWidth(LNode.INFINITE),
        )
    }

    // --- Row height(IntrinsicSize.Min/Max) & mutant killer -----------------------------------

    @Test
    fun rowHeightIntrinsicMinSizesFillMaxHeightDividerToTallestChild() {
        val e = env()
        val row = LNode(LNode.ROW)
        Modifier.height(IntrinsicSize.Min).applyTo(row, e)
        val text = TextNode("Line 1\nLine 2\nLine 3", style).also { row.append(it) }
        val divider =
            LNode(LNode.BOX).apply {
                width = 1
                height = LNode.FILL
                row.append(this)
            }
        layout(row, 400, 800)

        assertEquals(text.measuredHeight, row.measuredHeight)
        assertTrue(row.measuredHeight >= 3 * style.lineHeight)
        assertEquals(row.measuredHeight, divider.measuredHeight)
    }

    @Test
    fun intrinsicRowHeightUsesAssignedChildWidthsForWrappingText() {
        // Kills mutant: intrinsicRowHeight ignoring the widths it assigns to children.
        val e = env()
        val longText =
            "This is a long wrapping label that must break onto several lines inside a tight row"

        // Case 1: fixed sibling + divider + unweighted wrapping text (text gets 300 - 220 - 2 = 78
        // px).
        val row = LNode(LNode.ROW)
        Modifier.height(IntrinsicSize.Max).applyTo(row, e)
        row.append(fixedBox(220, 20))
        val divider =
            LNode(LNode.BOX).apply {
                width = 2
                height = LNode.FILL
                row.append(this)
            }
        val text = TextNode(longText, style).also { row.append(it) }

        val singleLineH = text.maxIntrinsicHeight(300)
        val tightH = text.maxIntrinsicHeight(78)
        assertTrue(
            tightH > singleLineH,
            "Test precondition: text must wrap at 78px ($tightH > $singleLineH)",
        )

        layout(row, 300, 800)
        assertEquals(tightH, row.measuredHeight)
        assertEquals(tightH, text.measuredHeight)
        assertEquals(tightH, divider.measuredHeight)

        // Case 2: fixed sibling + weighted wrapping text.
        val weightedRow = LNode(LNode.ROW)
        Modifier.height(IntrinsicSize.Max).applyTo(weightedRow, e)
        weightedRow.append(fixedBox(200, 20))
        val weightedText =
            TextNode(longText, style).also {
                Modifier.weight(1f).applyTo(it, e)
                weightedRow.append(it)
            }
        val expectedWeightedH = weightedText.maxIntrinsicHeight(100)
        assertTrue(expectedWeightedH > singleLineH)

        layout(weightedRow, 300, 800)
        assertEquals(expectedWeightedH, weightedRow.measuredHeight)
    }

    // --- Weighted children in intrinsic sums (M3) & weight(fill = false) (M4) ----------------

    @Test
    fun weightedChildrenContributeToIntrinsicSums_M3() {
        val e = env()
        // Equal-weight button row under width(IntrinsicSize.Max).
        val buttonRow = LNode(LNode.ROW).apply { setArrangement(LNode.ARRANGE_START, 10) }
        Modifier.width(IntrinsicSize.Max).applyTo(buttonRow, e)
        val save =
            LNode(LNode.BOX).also {
                Modifier.weight(1f).applyTo(it, e)
                it.append(TextNode("Save", style))
                buttonRow.append(it)
            }
        val cancel =
            LNode(LNode.BOX).also {
                Modifier.weight(1f).applyTo(it, e)
                it.append(TextNode("Cancel", style))
                buttonRow.append(it)
            }
        val maxBtnW =
            maxOf(
                TextNode("Save", style).maxIntrinsicWidth(LNode.INFINITE),
                TextNode("Cancel", style).maxIntrinsicWidth(LNode.INFINITE),
            )
        layout(buttonRow, 600, 200)
        assertEquals(maxBtnW * 2 + 10, buttonRow.measuredWidth)
        assertEquals(maxBtnW, save.measuredWidth)
        assertEquals(maxBtnW, cancel.measuredWidth)

        // Unequal weights: weight(1f) with 50px and weight(2f) with 60px -> unit = max(50, 30) = 50
        // -> total = 150.
        val unequalRow = LNode(LNode.ROW)
        Modifier.width(IntrinsicSize.Max).applyTo(unequalRow, e)
        val w1 =
            fixedBox(50, 20).also {
                Modifier.weight(1f).applyTo(it, e)
                unequalRow.append(it)
            }
        val w2 =
            fixedBox(60, 20).also {
                Modifier.weight(2f).applyTo(it, e)
                unequalRow.append(it)
            }
        layout(unequalRow, 600, 200)
        assertEquals(150, unequalRow.measuredWidth)
        assertEquals(50, w1.measuredWidth)
        assertEquals(100, w2.measuredWidth)

        // Menu item row: leading icon (24) + weighted label + trailing icon (16), spacing 8.
        val menu = LNode(LNode.COLUMN)
        Modifier.width(IntrinsicSize.Max).applyTo(menu, e)
        val menuRow = LNode(LNode.ROW).apply { setArrangement(LNode.ARRANGE_START, 8) }
        Modifier.fillMaxWidth().applyTo(menuRow, e)
        menuRow.append(fixedBox(24, 24))
        val label =
            TextNode("Duplicate", style).also {
                Modifier.weight(1f).applyTo(it, e)
                menuRow.append(it)
            }
        menuRow.append(fixedBox(16, 16))
        menu.append(menuRow)

        val expectedLabelW = label.maxIntrinsicWidth(LNode.INFINITE)
        layout(menu, 600, 200)
        assertEquals(24 + expectedLabelW + 16 + 16, menu.measuredWidth)
        assertEquals(expectedLabelW, label.measuredWidth)

        // Column main-axis intrinsic sum with weighted children.
        val weightedCol = LNode(LNode.COLUMN).apply { setArrangement(LNode.ARRANGE_START, 6) }
        Modifier.height(IntrinsicSize.Max).applyTo(weightedCol, e)
        weightedCol.append(fixedBox(40, 30).also { Modifier.weight(1f).applyTo(it, e) })
        weightedCol.append(fixedBox(40, 50).also { Modifier.weight(1f).applyTo(it, e) })
        layout(weightedCol, 200, 600)
        assertEquals(50 * 2 + 6, weightedCol.measuredHeight)
    }

    @Test
    fun weightFillFalseChildrenAreTreatedAsWeighted_M4() {
        val e = env()
        // Main-axis sum: weight(1f, fill = false) uses weighted formula (2 * 70 = 140, not 40 + 70
        // = 110).
        val row = LNode(LNode.ROW)
        Modifier.width(IntrinsicSize.Max).applyTo(row, e)
        row.append(fixedBox(40, 20).also { Modifier.weight(1f, fill = false).applyTo(it, e) })
        row.append(fixedBox(70, 20).also { Modifier.weight(1f, fill = false).applyTo(it, e) })
        assertEquals(140, row.maxIntrinsicWidth(LNode.INFINITE))

        // Cross-axis Row height: weight(1f, fill = false) receives its proportional share of
        // remaining width.
        val wrapRow = LNode(LNode.ROW)
        Modifier.height(IntrinsicSize.Max).applyTo(wrapRow, e)
        val longText = "Alpha Beta Gamma Delta Epsilon Zeta Eta Theta"
        val wrapChild =
            TextNode(longText, style).also {
                Modifier.weight(1f, fill = false).applyTo(it, e)
                wrapRow.append(it)
            }
        // Fixed sibling placed AFTER weighted child: weighted pass still runs after fixed pass!
        wrapRow.append(fixedBox(220, 20))
        val expectedH = wrapChild.maxIntrinsicHeight(80)
        assertTrue(expectedH > wrapChild.maxIntrinsicHeight(300))
        layout(wrapRow, 300, 600)
        assertEquals(expectedH, wrapRow.measuredHeight)

        // Cross-axis Column width: weight(1f, fill = false) receives remaining height share.
        val col = LNode(LNode.COLUMN)
        val weightedAspect =
            LNode(LNode.BOX).also {
                Modifier.weight(1f, fill = false).aspectRatio(2f).applyTo(it, e)
                col.append(it)
            }
        col.append(fixedBox(50, 120))
        // Remaining height out of 200 is 80 -> aspectRatio(2f) gives width 160.
        assertEquals(160, col.maxIntrinsicWidth(200))
        assertEquals(160, weightedAspect.maxIntrinsicWidth(80))
    }

    // --- Cache invalidation & mutant killers (M1) --------------------------------------------

    @Test
    fun ancestorIntrinsicCacheInvalidatesWhenDescendantTextGrows() {
        // Kills mutant: not clearing ancestor caches on invalidation.
        val e = env()
        val box = LNode(LNode.BOX)
        Modifier.width(IntrinsicSize.Max).applyTo(box, e)
        val col = LNode(LNode.COLUMN).also { box.append(it) }
        val text =
            TextNode("Hi", style).also {
                Modifier.fillMaxWidth().applyTo(it, e)
                col.append(it)
            }

        layout(box, 600, 600)
        val initialW = box.measuredWidth
        assertEquals(text.maxIntrinsicWidth(LNode.INFINITE), initialW)
        // Populate clean caches on Box and Column.
        assertEquals(initialW, box.maxIntrinsicWidth(LNode.INFINITE))
        assertEquals(initialW, col.maxIntrinsicWidth(LNode.INFINITE))

        text.setText("A significantly longer menu label")
        layout(box, 600, 600)
        val grownW = text.maxIntrinsicWidth(LNode.INFINITE)
        assertTrue(grownW > initialW)
        assertEquals(grownW, box.measuredWidth)
        assertEquals(grownW, text.measuredWidth)
        // After re-layout, clean ancestor caches must not still hold the stale pre-invalidation
        // value.
        assertEquals(grownW, col.maxIntrinsicWidth(LNode.INFINITE))
        assertEquals(grownW, box.maxIntrinsicWidth(LNode.INFINITE))

        // Also check single-line text directly under Column(width(IntrinsicSize.Max)) to verify
        // incremental column layout (remeasureDirtyChildren) does not skip re-querying intrinsics.
        val directCol = LNode(LNode.COLUMN)
        Modifier.width(IntrinsicSize.Max).applyTo(directCol, e)
        val singleLine =
            TextNode("Short", style).apply {
                setMaxLines(1)
                setSoftWrap(false)
                Modifier.fillMaxWidth().applyTo(this, e)
                directCol.append(this)
            }
        layout(directCol, 600, 600)
        val beforeDirect = directCol.measuredWidth
        singleLine.setText("Much wider single line label")
        layout(directCol, 600, 600)
        assertTrue(directCol.measuredWidth > beforeDirect)
        assertEquals(singleLine.maxIntrinsicWidth(LNode.INFINITE), directCol.measuredWidth)
    }

    @Test
    fun intrinsicCachePreventsRecomputingCleanSubtrees() {
        // Kills mutant: no intrinsic cache at all.
        val e = env()
        val box = LNode(LNode.BOX)
        Modifier.width(IntrinsicSize.Max).applyTo(box, e)
        val col = LNode(LNode.COLUMN).also { box.append(it) }
        val cleanChild =
            IntrinsicCountingNode(naturalWidth = 90, naturalHeight = 20).also { col.append(it) }
        val changingSibling = TextNode("One", style).also { col.append(it) }

        // Layout 1 (all dirty): computes once.
        layout(box, 600, 600)
        assertEquals(1, cleanChild.intrinsicWidthCalls)

        // Layout 2 with identical constraints: clean root returns early, 0 new calls.
        layout(box, 600, 600)
        assertEquals(1, cleanChild.intrinsicWidthCalls)

        // Sibling change #1: cleanChild is now layout-clean, so this query populates its cache.
        changingSibling.setText("One Two")
        layout(box, 600, 600)
        assertEquals(2, cleanChild.intrinsicWidthCalls)

        // Sibling change #2: cleanChild is still layout-clean and hits its cache -> 0 new calls!
        changingSibling.setText("One Two Three")
        layout(box, 600, 600)
        assertEquals(2, cleanChild.intrinsicWidthCalls)

        // Direct repeated queries on a clean node hit the cache.
        assertEquals(90, cleanChild.maxIntrinsicWidth(LNode.INFINITE))
        assertEquals(90, cleanChild.maxIntrinsicWidth(LNode.INFINITE))
        assertEquals(2, cleanChild.intrinsicWidthCalls)
        // Unweighted column width queries never invoke children's height intrinsics.
        assertEquals(0, cleanChild.intrinsicHeightCalls)
    }

    @Test
    fun nestedRowsWithPaddingAndNoExtraMeasurePassesInSteadyState() {
        val e = env()
        val menu = LNode(LNode.COLUMN)
        Modifier.width(IntrinsicSize.Max).padding(8.dp).applyTo(menu, e)

        val row1 = LNode(LNode.ROW).apply { setArrangement(LNode.ARRANGE_START, 6) }
        Modifier.fillMaxWidth().padding(horizontal = 10.dp).applyTo(row1, e)
        row1.append(fixedBox(20, 20))
        val label1 = TextNode("Rename", style).also { row1.append(it) }
        menu.append(row1)

        val row2 = LNode(LNode.ROW).apply { setArrangement(LNode.ARRANGE_START, 6) }
        Modifier.fillMaxWidth().padding(horizontal = 10.dp).applyTo(row2, e)
        row2.append(fixedBox(20, 20))
        val label2 = TextNode("Duplicate item", style).also { row2.append(it) }
        menu.append(row2)

        val expectedInnerW = 10 + 10 + 20 + 6 + label2.maxIntrinsicWidth(LNode.INFINITE)
        val expectedMenuW = expectedInnerW + 16

        layout(menu, 600, 600)
        assertEquals(expectedMenuW, menu.measuredWidth)
        assertEquals(expectedInnerW, row1.measuredWidth)
        assertEquals(expectedInnerW, row2.measuredWidth)
        assertEquals(1, label1.measureCount)
        assertEquals(1, label2.measureCount)

        // Steady-state re-layout with identical constraints performs zero extra measure passes.
        layout(menu, 600, 600)
        assertEquals(1, label1.measureCount)
        assertEquals(1, label2.measureCount)
    }

    @Test
    fun dormantSubtreeWakeClearsStaleIntrinsicCaches() {
        // Kills mutant: not clearing caches when a dormant subtree wakes.
        val e = env()
        val box = LNode(LNode.BOX)
        Modifier.width(IntrinsicSize.Max).applyTo(box, e)
        val col = LNode(LNode.COLUMN).also { box.append(it) }
        col.append(fixedBox(40, 20))
        val dormantBranch = LNode(LNode.BOX).also { col.append(it) }
        val innerLeaf = fixedBox(120, 20).also { dormantBranch.append(it) }

        // Initial layout: box = 120. Populate clean caches on innerLeaf and dormantBranch.
        layout(box, 600, 600)
        assertEquals(120, box.measuredWidth)
        assertEquals(120, innerLeaf.maxIntrinsicWidth(LNode.INFINITE))
        assertEquals(120, dormantBranch.maxIntrinsicWidth(LNode.INFINITE))

        // Make branch dormant: box shrinks to 40. Populate clean caches on col and box.
        dormantBranch.isDormant = true
        layout(box, 600, 600)
        assertEquals(40, box.measuredWidth)
        assertEquals(40, col.maxIntrinsicWidth(LNode.INFINITE))
        assertEquals(40, box.maxIntrinsicWidth(LNode.INFINITE))

        // Mutate innerLeaf directly while dormant (simulating changes while skipped), then wake.
        innerLeaf.width = 180
        dormantBranch.isDormant = false
        layout(box, 600, 600)
        assertEquals(180, box.measuredWidth)
        // Clean caches on the woken subtree must have been cleared by markSubtreeDirty (not stale
        // 120).
        assertEquals(180, innerLeaf.maxIntrinsicWidth(LNode.INFINITE))
        assertEquals(180, dormantBranch.maxIntrinsicWidth(LNode.INFINITE))
    }

    @Test
    fun neverMeasuredTextNodeDoesNotCacheStaleIntrinsics_M1() {
        // M1: TextNode setters return early while neverMeasured; because a never-measured node is
        // born dirty, its intrinsic queries must not write to the cache.
        val e = env()
        val box = LNode(LNode.BOX)
        Modifier.width(IntrinsicSize.Max).applyTo(box, e)
        val text = TextNode("Hi", style).also { box.append(it) }
        assertTrue(text.neverMeasured)

        val shortW = text.maxIntrinsicWidth(LNode.INFINITE)
        text.setText("Updated before first measure")
        assertTrue(text.neverMeasured)

        val updatedW = text.maxIntrinsicWidth(LNode.INFINITE)
        assertTrue(updatedW > shortW)

        layout(box, 600, 600)
        assertEquals(updatedW, box.measuredWidth)
    }

    // --- No measure / draw side effects (M5) & shapeWith caching nit -------------------------

    @Test
    fun intrinsicQueriesHaveNoMeasureOrDrawSideEffects_M5() {
        val e = env()
        // Part 1: clean multi-line TextNode queried at a wider width keeps its measured layout &
        // drawing.
        val text = TextNode("one two three four five six seven eight nine ten", style)
        var sizeChanges = 0
        Modifier.onSizeChanged { _, _ -> sizeChanges++ }.applyTo(text, e)
        layout(text, 90, 600)

        val measuredLines = text.lineCount
        val measuredW = text.measuredWidth
        val measuredH = text.measuredHeight
        val measuredMaxLineW = text.laidOutMaxLineWidth
        val measuresBefore = text.measureCount
        val sizeChangesBefore = sizeChanges
        assertTrue(measuredLines > 1, "Precondition: text should wrap to multiple lines at 90px")

        val beforeBmp =
            Bitmap.createBitmap(maxOf(1, measuredW), maxOf(1, measuredH), Bitmap.Config.ARGB_8888)
        text.draw(Canvas(beforeBmp), 0f, 0f)

        val unwrappedW = text.maxIntrinsicWidth(LNode.INFINITE)
        assertTrue(unwrappedW > measuredW)
        // Query a mid-range wrapping width that forces buildLayout() on the slow path (not the
        // single-line fast path) so any overwrite of `layout`/`layoutMaxWidth` is caught.
        val midW = (measuredW + unwrappedW) / 2
        val midH = text.maxIntrinsicHeight(midW)
        assertTrue(
            midH in (style.lineHeight + 1) until measuredH,
            "Expected midH ($midH) to wrap differently than measuredH ($measuredH)",
        )
        val wideH = text.maxIntrinsicHeight(800)
        assertTrue(
            wideH < midH,
            "Wide intrinsic height ($wideH) should be shorter than mid ($midH)",
        )
        assertTrue(text.minIntrinsicWidth(LNode.INFINITE) > 0)

        // State must be completely untouched.
        assertEquals(measuredLines, text.lineCount)
        assertEquals(measuredW, text.measuredWidth)
        assertEquals(measuredH, text.measuredHeight)
        assertEquals(measuredMaxLineW, text.laidOutMaxLineWidth)
        assertEquals(measuresBefore, text.measureCount)
        assertEquals(sizeChangesBefore, sizeChanges)

        val afterBmp =
            Bitmap.createBitmap(maxOf(1, measuredW), maxOf(1, measuredH), Bitmap.Config.ARGB_8888)
        text.draw(Canvas(afterBmp), 0f, 0f)
        assertTrue(
            beforeBmp.sameAs(afterBmp),
            "Drawing a clean TextNode must not change after an intrinsic query",
        )

        // Part 2: unmeasured node stays neverMeasured with 0 measured size and 0 callbacks.
        val fresh = TextNode("Fresh text", style)
        var freshCallbacks = 0
        Modifier.onSizeChanged { _, _ -> freshCallbacks++ }.applyTo(fresh, e)
        assertTrue(fresh.maxIntrinsicWidth(LNode.INFINITE) > 0)
        assertTrue(fresh.minIntrinsicWidth(LNode.INFINITE) > 0)
        assertTrue(fresh.maxIntrinsicHeight(100) > 0)
        assertTrue(fresh.minIntrinsicHeight(100) > 0)
        assertTrue(fresh.neverMeasured)
        assertEquals(0, fresh.measuredWidth)
        assertEquals(0, fresh.measuredHeight)
        assertEquals(0, fresh.measureCount)
        assertEquals(0, freshCallbacks)
    }

    @Test
    fun textShapedByMeasureIsNotReshapedOnFirstIntrinsicQuery() {
        val text = TextNode("Cached shaping width", style)
        layout(text, 400, 400)
        // Simulate a hardware-accelerated draw (like RenderNode.beginRecording), which releases
        // `measured` after recording glyphs into the display list.
        val hwCanvas =
            object : Canvas(Bitmap.createBitmap(400, 100, Bitmap.Config.ARGB_8888)) {
                override fun isHardwareAccelerated(): Boolean = true
            }
        text.draw(hwCanvas, 0f, 0f)
        val shapesAfterDraw = text.shapeCount
        assertTrue(shapesAfterDraw >= 1, "Precondition: single-line measure must have shaped text")
        assertTrue(text.maxIntrinsicWidth(LNode.INFINITE) > 0)
        assertEquals(style.lineHeight, text.maxIntrinsicHeight(400))
        assertEquals(shapesAfterDraw, text.shapeCount)
    }

    // --- TextFieldNode (M7) ------------------------------------------------------------------

    @Test
    fun textFieldNodeIntrinsicsMatchMeasureContent_M7() {
        val longText =
            "This is a very long input value that would wrap across multiple lines if not single-line"

        // Single-line field queries its text at INFINITE width, so height stays 1 line even at
        // tight width.
        val singleLineField =
            TextFieldNode(style).apply {
                singleLine = true
                state = TextState(longText)
            }
        assertEquals(style.lineHeight, singleLineField.maxIntrinsicHeight(60))
        assertEquals(
            singleLineField.textNode.maxIntrinsicWidth(LNode.INFINITE),
            singleLineField.maxIntrinsicWidth(LNode.INFINITE),
        )

        // Multi-line field queries its text at maxWidth, so height wraps at tight width.
        val multiLineField =
            TextFieldNode(style).apply {
                singleLine = false
                state = TextState(longText)
            }
        assertTrue(multiLineField.maxIntrinsicHeight(60) > style.lineHeight)

        // Placeholder contributes while empty and disappears once text is entered.
        val state = TextState("")
        val withPlaceholder =
            TextFieldNode(style).apply {
                this.state = state
                placeholderNode = TextNode("Enter a long placeholder prompt", style)
            }
        val placeholderW = withPlaceholder.placeholderNode!!.maxIntrinsicWidth(LNode.INFINITE)
        assertEquals(placeholderW, withPlaceholder.maxIntrinsicWidth(LNode.INFINITE))

        state.edit { insert(0, "Hi") }
        withPlaceholder.stateChanged()
        val hiW = withPlaceholder.textNode.maxIntrinsicWidth(LNode.INFINITE)
        assertTrue(hiW < placeholderW)
        assertEquals(hiW, withPlaceholder.maxIntrinsicWidth(LNode.INFINITE))
    }

    // --- ImageNode (M8) ----------------------------------------------------------------------

    @Test
    fun imageNodeBitmapArrivalUnderFillMaxWidthInvalidatesIntrinsicParent_M8() {
        val e = env()
        // Case 1: ImageNode with fillMaxWidth() under Column(width(IntrinsicSize.Max)).
        val col = LNode(LNode.COLUMN)
        Modifier.width(IntrinsicSize.Max).applyTo(col, e)
        val img =
            ImageNode().also {
                Modifier.fillMaxWidth().applyTo(it, e)
                col.append(it)
            }
        layout(col, 400, 400)
        assertEquals(0, col.measuredWidth)

        // Bitmap arrives: must invalidate layout so the intrinsic parent grows to 120.
        img.setBitmap(Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888))
        layout(col, 400, 400)
        assertEquals(120, col.measuredWidth)
        assertEquals(120, img.measuredWidth)

        // Case 2: ImageNode with fillMaxWidth().height(40.dp) under
        // Column(width(IntrinsicSize.Max)).
        val col2 = LNode(LNode.COLUMN)
        Modifier.width(IntrinsicSize.Max).applyTo(col2, e)
        val img2 =
            ImageNode().also {
                Modifier.fillMaxWidth().height(40.dp).applyTo(it, e)
                col2.append(it)
            }
        layout(col2, 400, 400)
        assertEquals(0, col2.measuredWidth)
        img2.setBitmap(Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888))
        layout(col2, 400, 400)
        // 120x80 scaled down to fit height 40 -> width 60.
        assertEquals(60, col2.measuredWidth)

        // Case 3 (M8b): aspectRatio matches measureContent even with no bitmap or small bitmap.
        val aspectImg = ImageNode().apply { aspectRatio = 2f }
        assertEquals(100, aspectImg.maxIntrinsicHeight(200))
        assertEquals(200, aspectImg.maxIntrinsicWidth(100))
        aspectImg.setBitmap(Bitmap.createBitmap(20, 10, Bitmap.Config.ARGB_8888))
        assertEquals(100, aspectImg.maxIntrinsicHeight(200))
        assertEquals(200, aspectImg.maxIntrinsicWidth(100))

        // Control (M8a): fillMaxWidth().height(40.dp) outside any intrinsic query stays draw-phase
        // only on bitmap arrival.
        val plainParent = LNode(LNode.COLUMN)
        val plainImg =
            ImageNode().also {
                Modifier.fillMaxWidth().height(40.dp).applyTo(it, e)
                plainParent.append(it)
            }
        val siblingCounter =
            IntrinsicCountingNode(naturalWidth = 50, naturalHeight = 20).also {
                plainParent.append(it)
            }
        layout(plainParent, 300, 400)
        plainImg.setBitmap(Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888))
        // Re-measuring with the same constraints skips measureContent because layout stayed clean.
        var measuredAgain = false
        plainParent.onSizeChanged { _, _ -> measuredAgain = true }
        layout(plainParent, 300, 400)
        assertFalse(measuredAgain)
        assertEquals(300, plainImg.measuredWidth)
        assertEquals(40, plainImg.measuredHeight)
        assertEquals(0, siblingCounter.intrinsicWidthCalls)
    }

    // --- IconNode (M9) -----------------------------------------------------------------------

    @Test
    fun iconNodeWithFillMaxWidthReportsSizePx_M9() {
        val e = env()
        val col = LNode(LNode.COLUMN)
        Modifier.width(IntrinsicSize.Max).applyTo(col, e)
        val icon =
            IconNode(24, context, 24f).also {
                Modifier.fillMaxWidth().applyTo(it, e)
                col.append(it)
            }
        assertEquals(24, icon.minIntrinsicWidth(LNode.INFINITE))
        assertEquals(24, icon.maxIntrinsicWidth(LNode.INFINITE))
        assertEquals(24, icon.minIntrinsicHeight(LNode.INFINITE))
        assertEquals(24, icon.maxIntrinsicHeight(LNode.INFINITE))

        layout(col, 400, 400)
        assertEquals(24, col.measuredWidth)
        assertEquals(24, icon.measuredWidth)
    }

    // --- RequiredSize cross axis & fillMaxWidth(fraction) (M10) ------------------------------

    @Test
    fun requiredSizeCrossAxisAndFillMaxWidthFractionScaleCrossConstraint_M10() {
        val e = env()
        val sample = "Alpha Beta Gamma Delta Epsilon Zeta"

        // requiredWidth(60.dp) forces width = 60 even when queried at width = 300.
        val reqText =
            TextNode(sample, style).also {
                Modifier.requiredWidth(60.dp).applyTo(it, e)
            }
        val unwrappedH = TextNode(sample, style).maxIntrinsicHeight(300)
        val reqIntrinsicH = reqText.maxIntrinsicHeight(300)
        layout(reqText, 300, 600)
        assertTrue(
            reqIntrinsicH > unwrappedH,
            "requiredWidth(60) must wrap text ($reqIntrinsicH > $unwrappedH)",
        )
        assertEquals(reqText.measuredHeight, reqIntrinsicH)

        // Flat-path fillMaxWidth(0.5f) scales cross constraint 160 -> 80.
        val flatHalf =
            TextNode(sample, style).also {
                Modifier.fillMaxWidth(0.5f).applyTo(it, e)
            }
        assertFalse(flatHalf.hasLayoutChain)
        val flatHalfH = flatHalf.maxIntrinsicHeight(160)
        layout(flatHalf, 160, 600)
        assertEquals(flatHalf.measuredHeight, flatHalfH)
        assertTrue(flatHalfH > TextNode(sample, style).maxIntrinsicHeight(160))

        // Chain-path LayoutOp.Size fillMaxWidth(0.5f) scales cross constraint identically.
        val chainHalf =
            TextNode(sample, style).also {
                Modifier.widthIn(min = 0.dp).fillMaxWidth(0.5f).padding(4.dp).applyTo(it, e)
            }
        assertTrue(chainHalf.hasLayoutChain)
        val chainHalfH = chainHalf.maxIntrinsicHeight(168)
        layout(chainHalf, 168, 600)
        assertEquals(chainHalf.measuredHeight, chainHalfH)
        assertTrue(chainHalfH > TextNode(sample, style).maxIntrinsicHeight(168))
    }

    // --- LayoutOp.Intrinsic cross-axis pass-through (M2), flat margins, excluded, aspect, Flow,
    // NativeView ---

    @Test
    fun intrinsicOpPassesOtherAxisThroughUnchanged_M2() {
        val e = env()
        val box = LNode(LNode.BOX)
        Modifier.width(IntrinsicSize.Min).applyTo(box, e)
        val text = TextNode("one two three four five six", style).also { box.append(it) }

        // Same axis (width): both min and max queries use the modifier's Min mode.
        assertEquals(text.minIntrinsicWidth(LNode.INFINITE), box.minIntrinsicWidth(LNode.INFINITE))
        assertEquals(text.minIntrinsicWidth(LNode.INFINITE), box.maxIntrinsicWidth(LNode.INFINITE))

        // Other axis (height): passes crossMax = 500 through unchanged (1 line, not min-width
        // wrapped).
        assertEquals(text.maxIntrinsicHeight(500), box.maxIntrinsicHeight(500))
        assertEquals(style.lineHeight, box.maxIntrinsicHeight(500))
    }

    @Test
    fun flatMarginsExcludedChildrenDefaultMinSizeAndAspectRatioZero() {
        val e = env()
        // Flat-path margins (padding before size / fillMaxWidth).
        val marginedFixed = LNode(LNode.BOX)
        Modifier.padding(12.dp).size(40.dp).applyTo(marginedFixed, e)
        assertFalse(marginedFixed.hasLayoutChain)
        assertEquals(64, marginedFixed.maxIntrinsicWidth(LNode.INFINITE))
        assertEquals(64, marginedFixed.maxIntrinsicHeight(LNode.INFINITE))

        val marginedFill = LNode(LNode.BOX).apply { append(fixedBox(30, 15)) }
        Modifier.padding(12.dp).fillMaxWidth().padding(4.dp).applyTo(marginedFill, e)
        assertFalse(marginedFill.hasLayoutChain)
        assertEquals(30 + 24 + 8, marginedFill.maxIntrinsicWidth(LNode.INFINITE))
        assertEquals(15 + 24 + 8, marginedFill.maxIntrinsicHeight(LNode.INFINITE))

        // defaultMinSize applies floor.
        val minSized = LNode(LNode.BOX).apply { append(fixedBox(20, 10)) }
        Modifier.defaultMinSize(minWidth = 80.dp, minHeight = 48.dp).applyTo(minSized, e)
        assertEquals(80, minSized.maxIntrinsicWidth(LNode.INFINITE))
        assertEquals(48, minSized.maxIntrinsicHeight(LNode.INFINITE))

        // Dormant, hidden, and anchor children contribute 0 and no spacing gaps.
        val row = LNode(LNode.ROW).apply { setArrangement(LNode.ARRANGE_START, 10) }
        row.append(fixedBox(30, 20))
        row.append(fixedBox(100, 50).apply { isDormant = true })
        row.append(fixedBox(100, 50).apply { isHidden = true })
        row.append(LNode(LNode.BOX).apply { isAnchor = true })
        row.append(fixedBox(40, 25))
        assertEquals(30 + 40 + 10, row.maxIntrinsicWidth(LNode.INFINITE))
        assertEquals(25, row.maxIntrinsicHeight(200))

        // LayoutOp.AspectRatio with crossMax == 0 gives 0.
        val aspect = LNode(LNode.BOX).apply { append(fixedBox(100, 100)) }
        Modifier.aspectRatio(2f).applyTo(aspect, e)
        assertEquals(0, aspect.maxIntrinsicWidth(0))
        assertEquals(0, aspect.maxIntrinsicHeight(0))
        assertEquals(200, aspect.maxIntrinsicWidth(100))
        assertEquals(50, aspect.maxIntrinsicHeight(100))
    }

    @Test
    fun flowNodeIntrinsicsRespectWrappingAndSkipCrossAxisInFlowMain() {
        val flow =
            FlowNode(
                horizontal = true,
                mainArrangement = LNode.ARRANGE_START,
                mainSpacing = 8,
                crossArrangement = LNode.ARRANGE_START,
                crossSpacing = 6,
                itemCrossAlign = LNode.ALIGN_TOP_START,
                maxItemsInEachLine = Int.MAX_VALUE,
            )
        val a =
            IntrinsicCountingNode(naturalWidth = 40, naturalHeight = 20).also { flow.append(it) }
        val b =
            IntrinsicCountingNode(naturalWidth = 60, naturalHeight = 30).also { flow.append(it) }
        val c =
            IntrinsicCountingNode(naturalWidth = 50, naturalHeight = 25).also { flow.append(it) }

        // Min width: widest child (each item can wrap onto its own line).
        assertEquals(60, flow.minIntrinsicWidth(LNode.INFINITE))
        // Max width: all items on one line with mainSpacing; must NOT query children's cross axis!
        assertEquals(40 + 8 + 60 + 8 + 50, flow.maxIntrinsicWidth(LNode.INFINITE))
        assertEquals(0, a.intrinsicHeightCalls)
        assertEquals(0, b.intrinsicHeightCalls)
        assertEquals(0, c.intrinsicHeightCalls)

        // Height at maxWidth = 110: line 1 = [a(40), b(60)] -> width 108, height 30; line 2 =
        // [c(50)] -> height 25; total = 30 + 6 + 25 = 61.
        assertEquals(61, flow.maxIntrinsicHeight(110))
    }

    @Test
    fun nativeViewNodeReportsIntrinsicWidthAndHeight() {
        val e = env()
        val view =
            object : View(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    setMeasuredDimension(135, 42)
                }
            }
        val box = LNode(LNode.BOX)
        Modifier.width(IntrinsicSize.Max).applyTo(box, e)
        val nativeNode =
            NativeViewNode(view).also {
                Modifier.fillMaxWidth().applyTo(it, e)
                box.append(it)
            }
        layout(box, 500, 500)
        assertEquals(135, box.measuredWidth)
        assertEquals(135, nativeNode.measuredWidth)
        assertEquals(42, nativeNode.maxIntrinsicHeight(LNode.INFINITE))
    }
}
