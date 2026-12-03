package crow.ui.node

import android.graphics.Insets
import android.util.DisplayMetrics
import android.view.WindowInsets
import androidx.test.core.app.ApplicationProvider
import crow.signals.flush
import crow.signals.root
import crow.ui.Alignment
import crow.ui.Dp
import crow.ui.Modifier
import crow.ui.UiEnv
import crow.ui.background
import crow.ui.clickable
import crow.ui.defaultMinSize
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.heightIn
import crow.ui.imePadding
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.requiredHeight
import crow.ui.requiredSize
import crow.ui.requiredWidth
import crow.ui.safeDrawingPadding
import crow.ui.size
import crow.ui.sizeIn
import crow.ui.statusBarsPadding
import crow.ui.update
import crow.ui.weight
import crow.ui.width
import crow.ui.widthIn
import crow.ui.wrapContentHeight
import crow.ui.wrapContentSize
import crow.ui.wrapContentWidth
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Direct [LNode] layout tests running on the JVM via Robolectric (no compiler plugin needed): box
 * model, padding/size ordering, `establishBox`, dynamic paddings, row/column weights, all six row
 * arrangements, fractional widths, hidden vs dormant nodes, and incremental layout.
 */
@RunWith(RobolectricTestRunner::class)
class NodeLayoutTest {
    private fun env(density: Float = 1f): UiEnv {
        val metrics = DisplayMetrics().apply { this.density = density }
        return UiEnv(metrics, ApplicationProvider.getApplicationContext())
    }

    private fun layout(root: LNode, maxWidth: Int, maxHeight: Int, exactWidth: Boolean = false) {
        root.measure(maxWidth, maxHeight, exactWidth)
        root.place()
    }

    /** Records every real measure (cache misses) and the pre-hide measured dimensions. */
    private class CountingNode(kind: Int = BOX) : LNode(kind) {
        var measureCount: Int = 0
        var lastMeasuredWidth: Int = -1
        var lastMeasuredHeight: Int = -1

        override fun measured() {
            measureCount++
            lastMeasuredWidth = measuredWidth
            lastMeasuredHeight = measuredHeight
        }
    }

    private fun fixedBox(w: Int, h: Int): CountingNode =
        CountingNode(LNode.BOX).apply {
            width = w
            height = h
        }

    private fun fillBox(): CountingNode =
        CountingNode(LNode.BOX).apply {
            width = LNode.FILL
            height = LNode.FILL
        }

    // --- Box model & establishBox ------------------------------------------------------------

    @Test
    fun establishBoxMovesPriorPaddingToMarginAndKeepsLaterPaddingInner() {
        val node =
            LNode(LNode.BOX).apply {
                paddingLeft = 4
                paddingTop = 6
                paddingRight = 8
                paddingBottom = 10
            }
        assertFalse(node.isBoxEstablished)
        assertEquals(0, node.marginLeft)
        assertEquals(0, node.marginTop)

        node.establishBox()
        assertTrue(node.isBoxEstablished)
        assertEquals(4, node.marginLeft)
        assertEquals(6, node.marginTop)
        assertEquals(8, node.marginRight)
        assertEquals(10, node.marginBottom)
        assertEquals(0, node.paddingLeft)
        assertEquals(0, node.paddingTop)
        assertEquals(0, node.paddingRight)
        assertEquals(0, node.paddingBottom)

        // Padding added after establishing the box stays inner even if establishBox is called
        // again.
        node.paddingLeft = 2
        node.paddingTop = 3
        node.paddingRight = 5
        node.paddingBottom = 7
        node.establishBox()

        assertEquals(4, node.marginLeft)
        assertEquals(6, node.marginTop)
        assertEquals(8, node.marginRight)
        assertEquals(10, node.marginBottom)
        assertEquals(2, node.paddingLeft)
        assertEquals(3, node.paddingTop)
        assertEquals(5, node.paddingRight)
        assertEquals(7, node.paddingBottom)
    }

    @Test
    fun hitTestExcludesOuterMarginAndIncludesInnerPadding() {
        val node = LNode(LNode.BOX)
        Modifier.padding(10.dp).size(40.dp).clickable {}.padding(8.dp).applyTo(node, env(1f))
        layout(node, 200, 200)

        assertEquals(60, node.measuredWidth)
        assertEquals(60, node.measuredHeight)
        assertEquals(10, node.marginLeft)
        assertEquals(8, node.paddingLeft)

        // Points in the outer margin miss.
        assertNull(node.hitTest(5, 30))
        assertNull(node.hitTest(55, 30))
        assertNull(node.hitTest(30, 5))
        assertNull(node.hitTest(30, 55))
        assertNull(node.hitTest(50, 50)) // exclusive outer edge: measuredWidth - marginRight

        // Points inside the box (including its inner padding) hit.
        assertSame(node, node.hitTest(10, 10))
        assertSame(node, node.hitTest(12, 12))
        assertSame(node, node.hitTest(49, 49))
    }

    @Test
    fun boxAlignmentTopStartAndCenterRespectsMarginsAndPadding() {
        val box =
            LNode(LNode.BOX).apply {
                paddingLeft = 10
                paddingTop = 6
                paddingRight = 10
                paddingBottom = 6
                establishBox()
                width = 100
                height = 80
                paddingLeft = 4
                paddingTop = 2
                paddingRight = 4
                paddingBottom = 2
            }
        val child = fixedBox(20, 10)
        box.append(child)
        layout(box, 200, 200)

        assertEquals(120, box.measuredWidth)
        assertEquals(92, box.measuredHeight)
        assertEquals(14, child.x)
        assertEquals(8, child.y)

        box.contentAlignment = LNode.ALIGN_CENTER
        box.invalidateLayout()
        layout(box, 200, 200)

        // innerW = 100 - 8 = 92, innerH = 80 - 4 = 76
        assertEquals(14 + (92 - 20) / 2, child.x)
        assertEquals(8 + (76 - 10) / 2, child.y)
    }

    // --- Order-dependent sizing & padding in modifier chains (Compose semantics) -------------

    @Test
    fun paddingBeforeSizeAddsOuterMargin() {
        val box = LNode(LNode.BOX)
        val child = fillBox()
        box.append(child)
        Modifier.padding(10.dp).size(40.dp).applyTo(box, env(1f))
        layout(box, 200, 200)

        assertEquals(60, box.measuredWidth)
        assertEquals(60, box.measuredHeight)
        assertEquals(10, box.marginLeft)
        assertEquals(0, box.paddingLeft)
        assertEquals(40, child.measuredWidth)
        assertEquals(40, child.measuredHeight)
        assertEquals(10, child.x)
        assertEquals(10, child.y)
    }

    @Test
    fun sizeBeforePaddingKeepsTotalSizeAndShrinksContent() {
        val box = LNode(LNode.BOX)
        val child = fillBox()
        box.append(child)
        Modifier.size(40.dp).padding(10.dp).applyTo(box, env(1f))
        layout(box, 200, 200)

        assertEquals(40, box.measuredWidth)
        assertEquals(40, box.measuredHeight)
        assertEquals(0, box.marginLeft)
        assertEquals(10, box.paddingLeft)
        assertEquals(20, child.measuredWidth)
        assertEquals(20, child.measuredHeight)
        assertEquals(10, child.x)
        assertEquals(10, child.y)
    }

    @Test
    fun twoPaddingsAroundOneSize() {
        val box = LNode(LNode.BOX)
        val child = fillBox()
        box.append(child)
        Modifier.padding(8.dp).size(40.dp).padding(6.dp).applyTo(box, env(1f))
        layout(box, 200, 200)

        assertEquals(56, box.measuredWidth)
        assertEquals(56, box.measuredHeight)
        assertEquals(28, child.measuredWidth)
        assertEquals(28, child.measuredHeight)
        assertEquals(14, child.x)
        assertEquals(14, child.y)
    }

    @Test
    fun paddingBetweenBackgroundAndHeightAddsToOuterHeightAndBackgroundCoversIt() {
        // Pokédex app bar pattern: `background` covers the 24 px top padding AND the 64 px bar.
        val bar = LNode(LNode.BOX)
        val title = fillBox()
        bar.append(title)
        Modifier.fillMaxWidth()
            .background(0xFF112233.toInt())
            .padding(top = 24.dp)
            .height(64.dp)
            .applyTo(bar, env(1f))
        layout(bar, 300, 400)

        assertEquals(300, bar.measuredWidth)
        assertEquals(88, bar.measuredHeight)
        assertEquals(300, title.measuredWidth)
        assertEquals(64, title.measuredHeight)
        assertEquals(0, title.x)
        assertEquals(24, title.y)

        val bg = IntArray(4)
        bar.backgroundRect(bg)
        assertEquals(listOf(0, 0, 300, 88), bg.toList())
    }

    @Test
    fun dynamicPaddingBetweenBackgroundAndHeightAddsToOuterHeightAndTracksUpdates() {
        // Same as `fillMaxWidth().background(...).statusBarsPadding().height(64.dp).padding(start =
        // 16, end = 4)`,
        // including starting from 0 inset at mount and updating in the layout phase.
        val bar = LNode(LNode.BOX)
        val title = fillBox()
        bar.append(title)
        val e = env(1f)
        Modifier.fillMaxWidth().background(0xFF112233.toInt()).applyTo(bar, e)
        val inset = bar.addDynamicPadding()
        Modifier.height(64.dp).padding(start = 16.dp, end = 4.dp).applyTo(bar, e)

        // Initially 0 inset -> bar is 64 tall.
        layout(bar, 300, 400)
        assertEquals(300, bar.measuredWidth)
        assertEquals(64, bar.measuredHeight)
        assertEquals(280, title.measuredWidth)
        assertEquals(64, title.measuredHeight)
        assertEquals(16, title.x)
        assertEquals(0, title.y)

        // Status bar inset arrives (30 px) -> bar grows to 94, content stays 64 below inset.
        inset.set(0, 30, 0, 0)
        layout(bar, 300, 400)
        assertEquals(94, bar.measuredHeight)
        assertEquals(64, title.measuredHeight)
        assertEquals(16, title.x)
        assertEquals(30, title.y)
        val bg = IntArray(4)
        bar.backgroundRect(bg)
        assertEquals(listOf(0, 0, 300, 94), bg.toList())

        // Inset changes to 48 px -> bar grows to 112, background covers all 112 px.
        inset.set(0, 48, 0, 0)
        layout(bar, 300, 400)
        assertEquals(112, bar.measuredHeight)
        assertEquals(64, title.measuredHeight)
        assertEquals(48, title.y)
        bar.backgroundRect(bg)
        assertEquals(listOf(0, 0, 300, 112), bg.toList())
    }

    @Test
    fun windowInsetsModifiersComposeWithHeightInChainOrderWithoutRemount() {
        val e = env(1f)
        val bar = LNode(LNode.BOX)
        val title = fillBox()
        bar.append(title)
        val imeBox = LNode(LNode.BOX)
        val imeChild = fillBox()
        imeBox.append(imeChild)

        val dispose = root { dispose ->
            Modifier.fillMaxWidth()
                .background(0xFF112233.toInt())
                .statusBarsPadding()
                .height(64.dp)
                .padding(start = 16.dp, end = 4.dp)
                .applyTo(bar, e)
            Modifier.fillMaxWidth()
                .safeDrawingPadding()
                .imePadding()
                .height(50.dp)
                .applyTo(imeBox, e)
            dispose
        }
        try {
            e.insets.update(
                WindowInsets.Builder()
                    .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, 36, 0, 0))
                    .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 200))
                    .build()
            )
            flush()
            layout(bar, 300, 600)
            layout(imeBox, 300, 600)

            assertEquals(100, bar.measuredHeight)
            assertEquals(64, title.measuredHeight)
            assertEquals(36, title.y)
            assertEquals(16, title.x)

            // safeDrawingPadding (top 36, bottom 200) + height 50; the imePadding after it adds
            // nothing, since safe drawing already includes the keyboard (each inset padded once).
            assertEquals(36 + 200 + 50, imeBox.measuredHeight)
            assertEquals(50, imeChild.measuredHeight)
            assertEquals(36, imeChild.y)

            // Keyboard closes -> layout-phase update on the same node, no remount.
            e.insets.update(
                WindowInsets.Builder()
                    .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, 36, 0, 0))
                    .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 0))
                    .build()
            )
            flush()
            layout(imeBox, 300, 600)
            assertEquals(36 + 50, imeBox.measuredHeight)
            assertEquals(50, imeChild.measuredHeight)
            assertEquals(36, imeChild.y)
        } finally {
            dispose()
        }
    }

    @Test
    fun widthAndHeightSeparatedByPaddingComposePerAxis() {
        val box = LNode(LNode.BOX)
        val child = fillBox()
        box.append(child)
        Modifier.padding(8.dp)
            .width(60.dp)
            .padding(6.dp)
            .height(30.dp)
            .padding(4.dp)
            .applyTo(box, env(1f))
        layout(box, 200, 200)

        // Width: 8 + 60 + 8 = 76; content width = 60 - 12 - 8 = 40.
        // Height: 8 + 6 + 30 + 6 + 8 = 58; content height = 30 - 8 = 22.
        assertEquals(76, box.measuredWidth)
        assertEquals(58, box.measuredHeight)
        assertEquals(40, child.measuredWidth)
        assertEquals(22, child.measuredHeight)
        assertEquals(18, child.x)
        assertEquals(18, child.y)
    }

    @Test
    fun outerSizeConstrainsInnerSize() {
        val e = env(1f)

        val a = LNode(LNode.BOX)
        Modifier.width(100.dp).width(50.dp).applyTo(a, e)
        layout(a, 300, 300)
        assertEquals(100, a.measuredWidth)

        val b = LNode(LNode.BOX)
        Modifier.fillMaxWidth().width(50.dp).applyTo(b, e)
        layout(b, 300, 300)
        assertEquals(300, b.measuredWidth)

        val c = LNode(LNode.BOX)
        val child = fillBox()
        c.append(child)
        Modifier.padding(8.dp).size(60.dp).padding(6.dp).size(30.dp).padding(4.dp).applyTo(c, e)
        layout(c, 300, 300)
        assertEquals(76, c.measuredWidth)
        assertEquals(76, c.measuredHeight)
        assertEquals(40, child.measuredWidth)
        assertEquals(40, child.measuredHeight)
        assertEquals(18, child.x)
        assertEquals(18, child.y)
    }

    @Test
    fun fillMaxWidthFractionAndFillMaxSizeComposeWithPadding() {
        val e = env(1f)

        // padding before fillMaxWidth(0.5f): fraction applies to the width remaining inside
        // padding.
        val padThenFill = LNode(LNode.BOX)
        val c1 = fillBox()
        padThenFill.append(c1)
        Modifier.padding(16.dp).fillMaxWidth(0.5f).applyTo(padThenFill, e)
        layout(padThenFill, 200, 200)
        assertEquals(84, c1.measuredWidth)
        assertEquals(116, padThenFill.measuredWidth)
        assertEquals(16, c1.x)

        // fillMaxWidth(0.5f) before padding: padding eats into the half-width box.
        val fillThenPad = LNode(LNode.BOX)
        val c2 = fillBox()
        fillThenPad.append(c2)
        Modifier.fillMaxWidth(0.5f).padding(16.dp).applyTo(fillThenPad, e)
        layout(fillThenPad, 200, 200)
        assertEquals(100, fillThenPad.measuredWidth)
        assertEquals(68, c2.measuredWidth)
        assertEquals(16, c2.x)

        // background -> padding -> fillMaxSize -> padding
        val nested = LNode(LNode.BOX)
        val c3 = fillBox()
        nested.append(c3)
        Modifier.background(0xFF223344.toInt())
            .padding(10.dp)
            .fillMaxSize()
            .padding(5.dp)
            .applyTo(nested, e)
        layout(nested, 200, 150)
        assertEquals(200, nested.measuredWidth)
        assertEquals(150, nested.measuredHeight)
        assertEquals(170, c3.measuredWidth)
        assertEquals(120, c3.measuredHeight)
        assertEquals(15, c3.x)
        assertEquals(15, c3.y)
    }

    @Test
    fun weightComposesWithPaddingHeightAndBackgroundInRow() {
        val e = env(1f)
        val row =
            LNode(LNode.ROW).apply {
                width = 200
                height = 40
            }
        // Pokédex StatRow pattern: weight -> horizontal padding -> height -> background.
        val bar = LNode(LNode.BOX)
        val fill = fillBox()
        bar.append(fill)
        Modifier.weight(1f)
            .padding(horizontal = 16.dp)
            .height(18.dp)
            .background(0xFFFFFFFF.toInt())
            .applyTo(bar, e)
        row.append(bar)
        layout(row, 200, 40)

        assertEquals(200, bar.measuredWidth)
        assertEquals(18, bar.measuredHeight)
        assertEquals(168, fill.measuredWidth)
        assertEquals(18, fill.measuredHeight)
        assertEquals(16, fill.x)
        val bg = IntArray(4)
        bar.backgroundRect(bg)
        assertEquals(listOf(16, 0, 184, 18), bg.toList())

        // Background before padding covers the full weighted share.
        val row2 =
            LNode(LNode.ROW).apply {
                width = 200
                height = 40
            }
        val bar2 = LNode(LNode.BOX)
        val fill2 = fillBox()
        bar2.append(fill2)
        Modifier.weight(1f)
            .background(0xFFFF0000.toInt())
            .padding(horizontal = 16.dp)
            .height(18.dp)
            .applyTo(bar2, e)
        row2.append(bar2)
        layout(row2, 200, 40)

        assertEquals(200, bar2.measuredWidth)
        assertEquals(18, bar2.measuredHeight)
        assertEquals(168, fill2.measuredWidth)
        assertEquals(16, fill2.x)
        bar2.backgroundRect(bg)
        assertEquals(listOf(0, 0, 200, 18), bg.toList())
    }

    @Test
    fun backgroundClickableAndOnSizeChangedFollowTheirPositionInChain() {
        val e = env(1f)
        val bg = IntArray(4)

        // background after size + padding covers only the content inside the padding.
        val bgAfterPad = LNode(LNode.BOX)
        Modifier.size(100.dp).padding(10.dp).background(0xFFFF0000.toInt()).applyTo(bgAfterPad, e)
        layout(bgAfterPad, 300, 300)
        assertEquals(100, bgAfterPad.measuredWidth)
        assertEquals(100, bgAfterPad.measuredHeight)
        bgAfterPad.backgroundRect(bg)
        assertEquals(listOf(10, 10, 90, 90), bg.toList())

        // background before padding + size covers the padding too.
        val bgBeforePad = LNode(LNode.BOX)
        Modifier.background(0xFFFF0000.toInt()).padding(10.dp).size(40.dp).applyTo(bgBeforePad, e)
        layout(bgBeforePad, 300, 300)
        assertEquals(60, bgBeforePad.measuredWidth)
        assertEquals(60, bgBeforePad.measuredHeight)
        bgBeforePad.backgroundRect(bg)
        assertEquals(listOf(0, 0, 60, 60), bg.toList())

        // padding(10) -> background -> padding(20) -> height(64) -> padding(8)
        val multi = LNode(LNode.BOX)
        val child = fillBox()
        multi.append(child)
        Modifier.padding(10.dp)
            .background(0xFFFF0000.toInt())
            .padding(20.dp)
            .height(64.dp)
            .padding(8.dp)
            .applyTo(multi, e)
        layout(multi, 300, 400)
        assertEquals(300, multi.measuredWidth)
        assertEquals(124, multi.measuredHeight)
        assertEquals(224, child.measuredWidth)
        assertEquals(48, child.measuredHeight)
        assertEquals(38, child.x)
        assertEquals(38, child.y)
        multi.backgroundRect(bg)
        assertEquals(listOf(10, 10, 290, 114), bg.toList())

        // clickable after padding excludes the padding; clickable before padding includes it.
        val clickAfterPad = LNode(LNode.BOX)
        Modifier.background(0xFF00FF00.toInt())
            .padding(10.dp)
            .clickable {}
            .size(40.dp)
            .applyTo(clickAfterPad, e)
        layout(clickAfterPad, 200, 200)
        assertEquals(60, clickAfterPad.measuredWidth)
        assertNull(clickAfterPad.hitTest(5, 5))
        assertSame(clickAfterPad, clickAfterPad.hitTest(15, 15))
        assertNull(clickAfterPad.hitTest(55, 55))

        val clickBeforePad = LNode(LNode.BOX)
        Modifier.clickable {}.padding(10.dp).size(40.dp).applyTo(clickBeforePad, e)
        layout(clickBeforePad, 200, 200)
        assertEquals(60, clickBeforePad.measuredWidth)
        assertSame(clickBeforePad, clickBeforePad.hitTest(5, 5))
        assertSame(clickBeforePad, clickBeforePad.hitTest(55, 55))

        // onSizeChanged reports the size at its own stage in the chain.
        var reportedInnerW = -1
        var reportedInnerH = -1
        val sizedInner = LNode(LNode.BOX)
        Modifier.size(100.dp)
            .padding(10.dp)
            .onSizeChanged { w, h ->
                reportedInnerW = w
                reportedInnerH = h
            }
            .applyTo(sizedInner, e)
        layout(sizedInner, 200, 200)
        assertEquals(80, reportedInnerW)
        assertEquals(80, reportedInnerH)
    }

    @Test
    fun commonModifierChainsStayOnFastPathWithoutLayoutChain() {
        val e = env(1f)
        val a = LNode(LNode.BOX)
        Modifier.padding(16.dp)
            .size(40.dp)
            .background(0xFFFF0000.toInt())
            .padding(8.dp)
            .applyTo(a, e)
        assertFalse(a.hasLayoutChain)

        val b = LNode(LNode.BOX)
        Modifier.fillMaxWidth().background(0xFFFF0000.toInt()).padding(16.dp).applyTo(b, e)
        assertFalse(b.hasLayoutChain)

        val c = LNode(LNode.BOX)
        Modifier.fillMaxWidth(0.5f).height(18.dp).background(0xFFFF0000.toInt()).applyTo(c, e)
        assertFalse(c.hasLayoutChain)

        // All-unspecified sizeIn / defaultMinSize are no-ops and do not allocate a layout chain.
        val d = LNode(LNode.BOX)
        Modifier.sizeIn().defaultMinSize().widthIn().heightIn().applyTo(d, e)
        assertFalse(d.hasLayoutChain)
    }

    @Test
    fun widthInHeightInAndSizeInClampContentAndRespectIncomingBounds() {
        val e = env(1f)

        // Small child (20x15) expands to min bounds (60x48).
        val minBox = LNode(LNode.BOX)
        minBox.append(fixedBox(20, 15))
        Modifier.widthIn(min = 60.dp).heightIn(min = 48.dp).applyTo(minBox, e)
        layout(minBox, 300, 300)
        assertEquals(60, minBox.measuredWidth)
        assertEquals(48, minBox.measuredHeight)

        // Large child (200x180) is capped at max bounds (120x90).
        val maxBox = LNode(LNode.BOX)
        val largeChild = fixedBox(200, 180)
        maxBox.append(largeChild)
        Modifier.sizeIn(minWidth = 40.dp, minHeight = 30.dp, maxWidth = 120.dp, maxHeight = 90.dp)
            .applyTo(maxBox, e)
        layout(maxBox, 300, 300)
        assertEquals(120, maxBox.measuredWidth)
        assertEquals(90, maxBox.measuredHeight)
        assertEquals(120, largeChild.measuredWidth)
        assertEquals(90, largeChild.measuredHeight)

        // Incoming constraints tighter than sizeIn win (`enforceIncoming = true`).
        val constrained = LNode(LNode.BOX)
        constrained.append(fixedBox(10, 10))
        Modifier.size(80.dp, 50.dp)
            .sizeIn(minWidth = 100.dp, minHeight = 20.dp, maxWidth = 200.dp, maxHeight = 30.dp)
            .applyTo(constrained, e)
        layout(constrained, 300, 300)
        assertEquals(80, constrained.measuredWidth)
        assertEquals(50, constrained.measuredHeight)

        // When min > max on sizeIn, max wins (Compose's SizeNode.targetConstraints).
        val inverted = LNode(LNode.BOX)
        inverted.append(fixedBox(10, 10))
        Modifier.widthIn(min = 100.dp, max = 60.dp)
            .heightIn(min = 80.dp, max = 45.dp)
            .applyTo(inverted, e)
        layout(inverted, 300, 300)
        assertEquals(60, inverted.measuredWidth)
        assertEquals(45, inverted.measuredHeight)
    }

    @Test
    fun listItemRowWithHeightInEnforcesMinHeightAndGrowsWithoutStrut() {
        val e = env(1f)

        // One-line ListItem pattern: Row(Modifier.fillMaxWidth().heightIn(min =
        // 56.dp).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment =
        // Alignment.CenterVertically)
        val shortRow = LNode(LNode.ROW).apply { contentAlignment = LNode.ALIGN_CENTER }
        val badge = fixedBox(28, 28)
        val headline = fixedBox(120, 22).apply { weight = 1f }
        shortRow.append(badge)
        shortRow.append(headline)
        Modifier.fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .applyTo(shortRow, e)
        layout(shortRow, 360, LNode.INFINITE)

        assertEquals(360, shortRow.measuredWidth)
        assertEquals(56, shortRow.measuredHeight)
        // Vertically centered in innerH = 56 - 16 = 40: badge at 8 + (40 - 28)/2 = 14, headline at
        // 8 + (40 - 22)/2 = 17.
        assertEquals(16, badge.x)
        assertEquals(14, badge.y)
        assertEquals(44, headline.x)
        assertEquals(17, headline.y)

        // Tall wrapped/scaled content (e.g. 70 px) grows the row to 70 + 16 = 86 px without
        // clipping.
        val tallRow = LNode(LNode.ROW)
        val tallText = fixedBox(200, 70).apply { weight = 1f }
        tallRow.append(tallText)
        Modifier.fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .applyTo(tallRow, e)
        layout(tallRow, 360, LNode.INFINITE)

        assertEquals(360, tallRow.measuredWidth)
        assertEquals(86, tallRow.measuredHeight)
        assertEquals(8, tallText.y)
    }

    @Test
    fun defaultMinSizeAppliesOnlyWhenIncomingMinIsZero() {
        val e = env(1f)

        // Incoming min is 0 -> defaultMinSize(48, 40) applies.
        val fromZero = LNode(LNode.BOX)
        fromZero.append(fixedBox(12, 10))
        Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 40.dp).applyTo(fromZero, e)
        layout(fromZero, 200, 200)
        assertEquals(48, fromZero.measuredWidth)
        assertEquals(40, fromZero.measuredHeight)

        // Incoming min is already non-zero (24x20 from outer widthIn/heightIn) ->
        // defaultMinSize(48, 40) is ignored.
        val nonZeroMin = LNode(LNode.BOX)
        nonZeroMin.append(fixedBox(12, 10))
        Modifier.widthIn(min = 24.dp)
            .heightIn(min = 20.dp)
            .defaultMinSize(minWidth = 48.dp, minHeight = 40.dp)
            .applyTo(nonZeroMin, e)
        layout(nonZeroMin, 200, 200)
        assertEquals(24, nonZeroMin.measuredWidth)
        assertEquals(20, nonZeroMin.measuredHeight)

        // By contrast, widthIn/heightIn after a smaller min DOES raise the minimum.
        val raisedMin = LNode(LNode.BOX)
        raisedMin.append(fixedBox(12, 10))
        Modifier.widthIn(min = 24.dp)
            .heightIn(min = 20.dp)
            .widthIn(min = 48.dp)
            .heightIn(min = 40.dp)
            .applyTo(raisedMin, e)
        layout(raisedMin, 200, 200)
        assertEquals(48, raisedMin.measuredWidth)
        assertEquals(40, raisedMin.measuredHeight)

        // Incoming max smaller than defaultMinSize caps it.
        val capped = LNode(LNode.BOX)
        capped.append(fixedBox(10, 10))
        Modifier.defaultMinSize(minWidth = 100.dp, minHeight = 80.dp).applyTo(capped, e)
        layout(capped, 60, 50)
        assertEquals(60, capped.measuredWidth)
        assertEquals(50, capped.measuredHeight)
    }

    @Test
    fun requiredSizeIgnoresIncomingConstraintsAndCentersWhenDisagreeing() {
        val e = env(1f)
        val bg = IntArray(4)

        // Smaller requiredSize (40x30) inside tight size (100x80): reports 100x80 to parent,
        // centers 40x30 at (30, 25).
        val smaller = LNode(LNode.BOX)
        val c1 = fillBox()
        smaller.append(c1)
        Modifier.size(100.dp, 80.dp)
            .requiredSize(40.dp, 30.dp)
            .background(0xFFFF0000.toInt())
            .applyTo(smaller, e)
        layout(smaller, 300, 300)
        assertEquals(100, smaller.measuredWidth)
        assertEquals(80, smaller.measuredHeight)
        assertEquals(40, c1.measuredWidth)
        assertEquals(30, c1.measuredHeight)
        assertEquals(30, c1.x)
        assertEquals(25, c1.y)
        smaller.backgroundRect(bg)
        assertEquals(listOf(30, 25, 70, 55), bg.toList())

        // Larger requiredSize (100x80) inside tight size (60x40): reports 60x40 to parent, centers
        // 100x80 at (-20, -20).
        val larger = LNode(LNode.BOX)
        val c2 = fillBox()
        larger.append(c2)
        Modifier.size(60.dp, 40.dp)
            .requiredSize(100.dp, 80.dp)
            .background(0xFF00FF00.toInt())
            .clickable {}
            .applyTo(larger, e)
        layout(larger, 300, 300)
        assertEquals(60, larger.measuredWidth)
        assertEquals(40, larger.measuredHeight)
        assertEquals(100, c2.measuredWidth)
        assertEquals(80, c2.measuredHeight)
        assertEquals(-20, c2.x)
        assertEquals(-20, c2.y)
        larger.backgroundRect(bg)
        assertEquals(listOf(-20, -20, 80, 60), bg.toList())
        // Hit-testing reaches the overflowing clickable stage and rejects outside it.
        assertSame(larger, larger.hitTest(-20, -20))
        assertSame(larger, larger.hitTest(79, 59))
        assertNull(larger.hitTest(-21, 0))
        assertNull(larger.hitTest(80, 0))

        // Per-axis requiredWidth and requiredHeight compose independently.
        val perAxis = LNode(LNode.BOX)
        val c3 = fillBox()
        perAxis.append(c3)
        Modifier.size(100.dp, 50.dp).requiredWidth(40.dp).requiredHeight(90.dp).applyTo(perAxis, e)
        layout(perAxis, 300, 300)
        assertEquals(100, perAxis.measuredWidth)
        assertEquals(50, perAxis.measuredHeight)
        assertEquals(40, c3.measuredWidth)
        assertEquals(90, c3.measuredHeight)
        assertEquals(30, c3.x)
        assertEquals(-20, c3.y)
    }

    @Test
    fun wrapContentSizeWidthAndHeightRelaxMinConstraintsAndAlignContent() {
        val e = env(1f)
        val bg = IntArray(4)

        // 2D alignments inside a 100x80 box wrapping a 30x20 child.
        fun check2D(align: Alignment, expectedX: Int, expectedY: Int) {
            val node = LNode(LNode.BOX)
            val child = fixedBox(30, 20)
            node.append(child)
            Modifier.size(100.dp, 80.dp)
                .wrapContentSize(align)
                .background(0xFF123456.toInt())
                .applyTo(node, e)
            layout(node, 300, 300)
            assertEquals(100, node.measuredWidth)
            assertEquals(80, node.measuredHeight)
            assertEquals(30, child.measuredWidth)
            assertEquals(20, child.measuredHeight)
            assertEquals(expectedX, child.x)
            assertEquals(expectedY, child.y)
            node.backgroundRect(bg)
            assertEquals(listOf(expectedX, expectedY, expectedX + 30, expectedY + 20), bg.toList())
        }

        check2D(Alignment.TopStart, 0, 0)
        check2D(Alignment.TopCenter, 35, 0)
        check2D(Alignment.TopEnd, 70, 0)
        check2D(Alignment.CenterStart, 0, 30)
        check2D(Alignment.Center, 35, 30)
        check2D(Alignment.CenterEnd, 70, 30)
        check2D(Alignment.BottomStart, 0, 60)
        check2D(Alignment.BottomCenter, 35, 60)
        check2D(Alignment.BottomEnd, 70, 60)

        // 1D wrapContentWidth leaves height locked to incoming 80 px.
        val wrapW = LNode(LNode.BOX)
        val cw = fillBox()
        wrapW.append(cw)
        Modifier.size(100.dp, 80.dp).wrapContentWidth(Alignment.End).width(25.dp).applyTo(wrapW, e)
        layout(wrapW, 300, 300)
        assertEquals(100, wrapW.measuredWidth)
        assertEquals(80, wrapW.measuredHeight)
        assertEquals(25, cw.measuredWidth)
        assertEquals(80, cw.measuredHeight)
        assertEquals(75, cw.x)
        assertEquals(0, cw.y)

        // 1D wrapContentHeight leaves width locked to incoming 100 px.
        val wrapH = LNode(LNode.BOX)
        val ch = fillBox()
        wrapH.append(ch)
        Modifier.size(100.dp, 80.dp)
            .wrapContentHeight(Alignment.Bottom)
            .height(30.dp)
            .applyTo(wrapH, e)
        layout(wrapH, 300, 300)
        assertEquals(100, wrapH.measuredWidth)
        assertEquals(80, wrapH.measuredHeight)
        assertEquals(100, ch.measuredWidth)
        assertEquals(30, ch.measuredHeight)
        assertEquals(0, ch.x)
        assertEquals(50, ch.y)

        // Unbounded wrapContentSize allows child (120x90) to exceed parent (60x50) and aligns
        // overflow.
        val unboundedCenter = LNode(LNode.BOX)
        val cu = fixedBox(120, 90)
        unboundedCenter.append(cu)
        Modifier.size(60.dp, 50.dp)
            .wrapContentSize(Alignment.Center, unbounded = true)
            .applyTo(unboundedCenter, e)
        layout(unboundedCenter, 300, 300)
        assertEquals(60, unboundedCenter.measuredWidth)
        assertEquals(50, unboundedCenter.measuredHeight)
        assertEquals(120, cu.measuredWidth)
        assertEquals(90, cu.measuredHeight)
        assertEquals(-30, cu.x)
        assertEquals(-20, cu.y)

        val unboundedEnd = LNode(LNode.BOX)
        val ce = fixedBox(120, 90)
        unboundedEnd.append(ce)
        Modifier.size(60.dp, 50.dp)
            .wrapContentSize(Alignment.BottomEnd, unbounded = true)
            .applyTo(unboundedEnd, e)
        layout(unboundedEnd, 300, 300)
        assertEquals(-60, ce.x)
        assertEquals(-40, ce.y)
    }

    private sealed class RefStep {
        data class Pad(val l: Int, val t: Int, val r: Int, val b: Int) : RefStep()

        data class DynPad(var l: Int, var t: Int, var r: Int, var b: Int) : RefStep()

        data class Size(val w: Int, val h: Int, val wf: Float = 1f) : RefStep()

        data class SizeIn(val minW: Int, val maxW: Int, val minH: Int, val maxH: Int) : RefStep()

        data class DefaultMin(val minW: Int, val minH: Int) : RefStep()

        data class Required(val w: Int, val h: Int) : RefStep()

        data class Wrap(
            val horiz: Boolean,
            val vert: Boolean,
            val hBias: Float,
            val vBias: Float,
            val unbounded: Boolean,
        ) : RefStep()

        data object Bg : RefStep()

        data object Click : RefStep()
    }

    @Test
    fun randomModifierChainsMatchComposeReferenceModel() {
        // Naive recursive reference model of Compose's outside-in modifier chain semantics.
        class RefResult(
            val w: Int,
            val h: Int,
            val childW: Int,
            val childH: Int,
            val childX: Int,
            val childY: Int,
            val bgRect: IntArray?,
            val clickRect: IntArray?,
        )

        fun evalRef(
            steps: List<RefStep>,
            maxW: Int,
            maxH: Int,
            exactW: Boolean,
            fixedChildW: Int,
            fixedChildH: Int,
        ): RefResult {
            var bgRect: IntArray? = null
            var clickRect: IntArray? = null
            var childW = 0
            var childH = 0
            var childX = 0
            var childY = 0

            fun shiftInner(dx: Int, dy: Int) {
                if (dx == 0 && dy == 0) return
                childX += dx
                childY += dy
                bgRect?.let {
                    it[0] += dx
                    it[1] += dy
                    it[2] += dx
                    it[3] += dy
                }
                clickRect?.let {
                    it[0] += dx
                    it[1] += dy
                    it[2] += dx
                    it[3] += dy
                }
            }

            fun eval(i: Int, minW: Int, maxW: Int, minH: Int, maxH: Int): Pair<Int, Int> {
                if (i == steps.size) {
                    val cw =
                        if (fixedChildW >= 0) minOf(fixedChildW, maxW)
                        else if (maxW == LNode.INFINITE) 0 else maxW
                    val ch =
                        if (fixedChildH >= 0) minOf(fixedChildH, maxH)
                        else if (maxH == LNode.INFINITE) 0 else maxH
                    childW = cw
                    childH = ch
                    childX = 0
                    childY = 0
                    return cw.coerceIn(minW, maxW) to ch.coerceIn(minH, maxH)
                }
                return when (val s = steps[i]) {
                    is RefStep.Pad -> {
                        val h = s.l + s.r
                        val v = s.t + s.b
                        val (cw, ch) =
                            eval(
                                i + 1,
                                maxOf(0, minW - h),
                                if (maxW == LNode.INFINITE) LNode.INFINITE else maxOf(0, maxW - h),
                                maxOf(0, minH - v),
                                if (maxH == LNode.INFINITE) LNode.INFINITE else maxOf(0, maxH - v),
                            )
                        shiftInner(s.l, s.t)
                        (cw + h).coerceIn(minW, maxW) to (ch + v).coerceIn(minH, maxH)
                    }
                    is RefStep.DynPad -> {
                        val h = s.l + s.r
                        val v = s.t + s.b
                        val (cw, ch) =
                            eval(
                                i + 1,
                                maxOf(0, minW - h),
                                if (maxW == LNode.INFINITE) LNode.INFINITE else maxOf(0, maxW - h),
                                maxOf(0, minH - v),
                                if (maxH == LNode.INFINITE) LNode.INFINITE else maxOf(0, maxH - v),
                            )
                        shiftInner(s.l, s.t)
                        (cw + h).coerceIn(minW, maxW) to (ch + v).coerceIn(minH, maxH)
                    }
                    is RefStep.Size -> {
                        var nMinW = minW
                        var nMaxW = maxW
                        if (s.w >= 0) {
                            val tw = s.w.coerceIn(minW, maxW)
                            nMinW = tw
                            nMaxW = tw
                        } else if (s.w == LNode.FILL && maxW != LNode.INFINITE) {
                            val tw = (maxW * s.wf).toInt().coerceIn(minW, maxW)
                            nMinW = tw
                            nMaxW = tw
                        }
                        var nMinH = minH
                        var nMaxH = maxH
                        if (s.h >= 0) {
                            val th = s.h.coerceIn(minH, maxH)
                            nMinH = th
                            nMaxH = th
                        } else if (s.h == LNode.FILL && maxH != LNode.INFINITE) {
                            val th = maxH.coerceIn(minH, maxH)
                            nMinH = th
                            nMaxH = th
                        }
                        val (cw, ch) = eval(i + 1, nMinW, nMaxW, nMinH, nMaxH)
                        cw.coerceIn(minW, maxW) to ch.coerceIn(minH, maxH)
                    }
                    is RefStep.SizeIn -> {
                        val tMaxW = if (s.maxW == LNode.UNSPECIFIED) LNode.INFINITE else s.maxW
                        val tMinW = if (s.minW == LNode.UNSPECIFIED) 0 else minOf(s.minW, tMaxW)
                        val tMaxH = if (s.maxH == LNode.UNSPECIFIED) LNode.INFINITE else s.maxH
                        val tMinH = if (s.minH == LNode.UNSPECIFIED) 0 else minOf(s.minH, tMaxH)
                        val nMinW = tMinW.coerceIn(minW, maxW)
                        val nMaxW = tMaxW.coerceIn(minW, maxW)
                        val nMinH = tMinH.coerceIn(minH, maxH)
                        val nMaxH = tMaxH.coerceIn(minH, maxH)
                        val (cw, ch) = eval(i + 1, nMinW, nMaxW, nMinH, nMaxH)
                        cw.coerceIn(minW, maxW) to ch.coerceIn(minH, maxH)
                    }
                    is RefStep.DefaultMin -> {
                        val nMinW =
                            if (s.minW != LNode.UNSPECIFIED && minW == 0) minOf(s.minW, maxW)
                            else minW
                        val nMinH =
                            if (s.minH != LNode.UNSPECIFIED && minH == 0) minOf(s.minH, maxH)
                            else minH
                        val (cw, ch) = eval(i + 1, nMinW, maxW, nMinH, maxH)
                        cw.coerceIn(minW, maxW) to ch.coerceIn(minH, maxH)
                    }
                    is RefStep.Required -> {
                        val nMinW = if (s.w >= 0) s.w else minW
                        val nMaxW = if (s.w >= 0) s.w else maxW
                        val nMinH = if (s.h >= 0) s.h else minH
                        val nMaxH = if (s.h >= 0) s.h else maxH
                        val (cw, ch) = eval(i + 1, nMinW, nMaxW, nMinH, nMaxH)
                        val ow = cw.coerceIn(minW, maxW)
                        val oh = ch.coerceIn(minH, maxH)
                        shiftInner((ow - cw) / 2, (oh - ch) / 2)
                        ow to oh
                    }
                    is RefStep.Wrap -> {
                        val nMinW = if (s.horiz) 0 else minW
                        val nMaxW = if (s.horiz && s.unbounded) LNode.INFINITE else maxW
                        val nMinH = if (s.vert) 0 else minH
                        val nMaxH = if (s.vert && s.unbounded) LNode.INFINITE else maxH
                        val (cw, ch) = eval(i + 1, nMinW, nMaxW, nMinH, nMaxH)
                        val ow = cw.coerceIn(minW, maxW)
                        val oh = ch.coerceIn(minH, maxH)
                        val dx = if (s.horiz) ((ow - cw) / 2f * (1f + s.hBias)).roundToInt() else 0
                        val dy = if (s.vert) ((oh - ch) / 2f * (1f + s.vBias)).roundToInt() else 0
                        shiftInner(dx, dy)
                        ow to oh
                    }
                    RefStep.Bg -> {
                        val (w, h) = eval(i + 1, minW, maxW, minH, maxH)
                        bgRect = intArrayOf(0, 0, w, h)
                        w to h
                    }
                    RefStep.Click -> {
                        val (w, h) = eval(i + 1, minW, maxW, minH, maxH)
                        clickRect = intArrayOf(0, 0, w, h)
                        w to h
                    }
                }
            }

            val (w, h) = eval(0, if (exactW) maxW else 0, maxW, 0, maxH)
            return RefResult(w, h, childW, childH, childX, childY, bgRect, clickRect)
        }

        val alignments2D =
            arrayOf(
                Alignment.TopStart,
                Alignment.TopCenter,
                Alignment.TopEnd,
                Alignment.CenterStart,
                Alignment.Center,
                Alignment.CenterEnd,
                Alignment.BottomStart,
                Alignment.BottomCenter,
                Alignment.BottomEnd,
            )
        val alignmentsH = arrayOf(Alignment.Start, Alignment.CenterHorizontally, Alignment.End)
        val alignmentsV = arrayOf(Alignment.Top, Alignment.CenterVertically, Alignment.Bottom)

        val e = env(1f)
        val rng = java.util.Random(42L)
        val bgActual = IntArray(4)

        for (seed in 0 until 400) {
            val count = 1 + rng.nextInt(7)
            val steps = ArrayList<RefStep>(count)
            var hasBg = false
            var hasClick = false
            for (k in 0 until count) {
                when (rng.nextInt(16)) {
                    0 ->
                        steps.add(
                            RefStep.Pad(
                                rng.nextInt(15),
                                rng.nextInt(15),
                                rng.nextInt(15),
                                rng.nextInt(15),
                            )
                        )
                    1 ->
                        steps.add(
                            RefStep.DynPad(
                                rng.nextInt(12),
                                rng.nextInt(20),
                                rng.nextInt(12),
                                rng.nextInt(20),
                            )
                        )
                    2 -> steps.add(RefStep.Size(10 + rng.nextInt(120), LNode.WRAP))
                    3 -> steps.add(RefStep.Size(LNode.WRAP, 10 + rng.nextInt(120)))
                    4 -> steps.add(RefStep.Size(10 + rng.nextInt(100), 10 + rng.nextInt(100)))
                    5 ->
                        steps.add(RefStep.Size(LNode.FILL, LNode.WRAP, (1 + rng.nextInt(10)) / 10f))
                    6 -> steps.add(RefStep.Size(LNode.FILL, LNode.FILL))
                    7 ->
                        if (!hasBg) {
                            hasBg = true
                            steps.add(RefStep.Bg)
                        }
                    8 ->
                        if (!hasClick) {
                            hasClick = true
                            steps.add(RefStep.Click)
                        }
                    9 -> {
                        val minW =
                            if (rng.nextBoolean()) 10 + rng.nextInt(100) else LNode.UNSPECIFIED
                        val maxW =
                            if (rng.nextBoolean()) 20 + rng.nextInt(150) else LNode.UNSPECIFIED
                        steps.add(RefStep.SizeIn(minW, maxW, LNode.UNSPECIFIED, LNode.UNSPECIFIED))
                    }
                    10 -> {
                        val minH =
                            if (rng.nextBoolean()) 10 + rng.nextInt(100) else LNode.UNSPECIFIED
                        val maxH =
                            if (rng.nextBoolean()) 20 + rng.nextInt(150) else LNode.UNSPECIFIED
                        steps.add(RefStep.SizeIn(LNode.UNSPECIFIED, LNode.UNSPECIFIED, minH, maxH))
                    }
                    11 -> {
                        val minW =
                            if (rng.nextBoolean()) 10 + rng.nextInt(100) else LNode.UNSPECIFIED
                        val maxW =
                            if (rng.nextBoolean()) 20 + rng.nextInt(150) else LNode.UNSPECIFIED
                        val minH =
                            if (rng.nextBoolean()) 10 + rng.nextInt(100) else LNode.UNSPECIFIED
                        val maxH =
                            if (rng.nextBoolean()) 20 + rng.nextInt(150) else LNode.UNSPECIFIED
                        steps.add(RefStep.SizeIn(minW, maxW, minH, maxH))
                    }
                    12 -> {
                        val minW =
                            if (rng.nextBoolean()) 10 + rng.nextInt(100) else LNode.UNSPECIFIED
                        val minH =
                            if (rng.nextBoolean()) 10 + rng.nextInt(100) else LNode.UNSPECIFIED
                        steps.add(RefStep.DefaultMin(minW, minH))
                    }
                    13 -> {
                        when (rng.nextInt(3)) {
                            0 ->
                                steps.add(
                                    RefStep.Required(10 + rng.nextInt(140), LNode.UNSPECIFIED)
                                )
                            1 ->
                                steps.add(
                                    RefStep.Required(LNode.UNSPECIFIED, 10 + rng.nextInt(140))
                                )
                            else ->
                                steps.add(
                                    RefStep.Required(10 + rng.nextInt(140), 10 + rng.nextInt(140))
                                )
                        }
                    }
                    14 -> {
                        val unbounded = rng.nextBoolean()
                        when (rng.nextInt(3)) {
                            0 -> {
                                val a = alignmentsH[rng.nextInt(alignmentsH.size)]
                                steps.add(
                                    RefStep.Wrap(
                                        horiz = true,
                                        vert = false,
                                        hBias = a.bias,
                                        vBias = 0f,
                                        unbounded = unbounded,
                                    )
                                )
                            }
                            1 -> {
                                val a = alignmentsV[rng.nextInt(alignmentsV.size)]
                                steps.add(
                                    RefStep.Wrap(
                                        horiz = false,
                                        vert = true,
                                        hBias = 0f,
                                        vBias = a.bias,
                                        unbounded = unbounded,
                                    )
                                )
                            }
                            else -> {
                                val a = alignments2D[rng.nextInt(alignments2D.size)]
                                steps.add(
                                    RefStep.Wrap(
                                        horiz = true,
                                        vert = true,
                                        hBias = a.horizontalBias,
                                        vBias = a.verticalBias,
                                        unbounded = unbounded,
                                    )
                                )
                            }
                        }
                    }
                    15 -> {
                        val s = 10 + rng.nextInt(120)
                        steps.add(RefStep.Required(s, s))
                    }
                }
            }

            val useFixedChild = rng.nextBoolean()
            val fixedChildW = if (useFixedChild) 5 + rng.nextInt(120) else -1
            val fixedChildH = if (useFixedChild) 5 + rng.nextInt(120) else -1

            val node = LNode(LNode.BOX)
            val child = if (useFixedChild) fixedBox(fixedChildW, fixedChildH) else fillBox()
            node.append(child)
            val dynPairs = ArrayList<Pair<RefStep.DynPad, DynamicPadding>>()
            for (s in steps) {
                when (s) {
                    is RefStep.Pad ->
                        Modifier.padding(
                                start = s.l.dp,
                                top = s.t.dp,
                                end = s.r.dp,
                                bottom = s.b.dp,
                            )
                            .applyTo(node, e)
                    is RefStep.DynPad -> {
                        val p = node.addDynamicPadding()
                        p.set(s.l, s.t, s.r, s.b)
                        dynPairs.add(s to p)
                    }
                    is RefStep.Size ->
                        when {
                            s.w == LNode.FILL && s.h == LNode.FILL ->
                                Modifier.fillMaxSize().applyTo(node, e)
                            s.w == LNode.FILL -> Modifier.fillMaxWidth(s.wf).applyTo(node, e)
                            s.w >= 0 && s.h >= 0 -> Modifier.size(s.w.dp, s.h.dp).applyTo(node, e)
                            s.w >= 0 -> Modifier.width(s.w.dp).applyTo(node, e)
                            else -> Modifier.height(s.h.dp).applyTo(node, e)
                        }
                    is RefStep.SizeIn -> {
                        val minW = if (s.minW == LNode.UNSPECIFIED) Dp.Unspecified else s.minW.dp
                        val maxW = if (s.maxW == LNode.UNSPECIFIED) Dp.Unspecified else s.maxW.dp
                        val minH = if (s.minH == LNode.UNSPECIFIED) Dp.Unspecified else s.minH.dp
                        val maxH = if (s.maxH == LNode.UNSPECIFIED) Dp.Unspecified else s.maxH.dp
                        when {
                            s.minH == LNode.UNSPECIFIED && s.maxH == LNode.UNSPECIFIED ->
                                Modifier.widthIn(min = minW, max = maxW).applyTo(node, e)
                            s.minW == LNode.UNSPECIFIED && s.maxW == LNode.UNSPECIFIED ->
                                Modifier.heightIn(min = minH, max = maxH).applyTo(node, e)
                            else ->
                                Modifier.sizeIn(
                                        minWidth = minW,
                                        minHeight = minH,
                                        maxWidth = maxW,
                                        maxHeight = maxH,
                                    )
                                    .applyTo(node, e)
                        }
                    }
                    is RefStep.DefaultMin -> {
                        val minW = if (s.minW == LNode.UNSPECIFIED) Dp.Unspecified else s.minW.dp
                        val minH = if (s.minH == LNode.UNSPECIFIED) Dp.Unspecified else s.minH.dp
                        Modifier.defaultMinSize(minWidth = minW, minHeight = minH).applyTo(node, e)
                    }
                    is RefStep.Required ->
                        when {
                            s.w >= 0 && s.h >= 0 && s.w == s.h ->
                                Modifier.requiredSize(s.w.dp).applyTo(node, e)
                            s.w >= 0 && s.h >= 0 ->
                                Modifier.requiredSize(s.w.dp, s.h.dp).applyTo(node, e)
                            s.w >= 0 -> Modifier.requiredWidth(s.w.dp).applyTo(node, e)
                            else -> Modifier.requiredHeight(s.h.dp).applyTo(node, e)
                        }
                    is RefStep.Wrap ->
                        when {
                            s.horiz && !s.vert -> {
                                val a = alignmentsH.first { it.bias == s.hBias }
                                Modifier.wrapContentWidth(a, s.unbounded).applyTo(node, e)
                            }
                            !s.horiz && s.vert -> {
                                val a = alignmentsV.first { it.bias == s.vBias }
                                Modifier.wrapContentHeight(a, s.unbounded).applyTo(node, e)
                            }
                            else -> {
                                val a = alignments2D.first {
                                    it.horizontalBias == s.hBias && it.verticalBias == s.vBias
                                }
                                Modifier.wrapContentSize(a, s.unbounded).applyTo(node, e)
                            }
                        }
                    RefStep.Bg -> Modifier.background(0xFF112233.toInt()).applyTo(node, e)
                    RefStep.Click -> Modifier.clickable {}.applyTo(node, e)
                }
            }

            val maxW = 100 + rng.nextInt(300)
            val maxH = if (rng.nextInt(4) == 0) LNode.INFINITE else 100 + rng.nextInt(300)
            val exactW = rng.nextBoolean()

            // Verify initial layout and one dynamic-padding mutation pass.
            for (pass in 0..1) {
                if (pass == 1) {
                    if (dynPairs.isEmpty()) break
                    for ((refDyn, liveDyn) in dynPairs) {
                        refDyn.l = rng.nextInt(16)
                        refDyn.t = rng.nextInt(30)
                        refDyn.r = rng.nextInt(16)
                        refDyn.b = rng.nextInt(30)
                        liveDyn.set(refDyn.l, refDyn.t, refDyn.r, refDyn.b)
                    }
                }
                layout(node, maxW, maxH, exactW)
                val ref = evalRef(steps, maxW, maxH, exactW, fixedChildW, fixedChildH)
                val ctx =
                    "seed=$seed pass=$pass maxW=$maxW maxH=$maxH exactW=$exactW fixed=($fixedChildW,$fixedChildH) steps=$steps"

                assertEquals(ref.w, node.measuredWidth, "width ($ctx)")
                assertEquals(ref.h, node.measuredHeight, "height ($ctx)")
                assertEquals(ref.childW, child.measuredWidth, "childW ($ctx)")
                assertEquals(ref.childH, child.measuredHeight, "childH ($ctx)")
                assertEquals(ref.childX, child.x, "childX ($ctx)")
                assertEquals(ref.childY, child.y, "childY ($ctx)")

                ref.bgRect?.let { expectedBg ->
                    node.backgroundRect(bgActual)
                    assertEquals(expectedBg.toList(), bgActual.toList(), "bgRect ($ctx)")
                }
                ref.clickRect?.let { cr ->
                    if (cr[2] > cr[0] && cr[3] > cr[1]) {
                        assertSame(node, node.hitTest(cr[0], cr[1]), "click top-left ($ctx)")
                        assertSame(
                            node,
                            node.hitTest(cr[2] - 1, cr[3] - 1),
                            "click bottom-right ($ctx)",
                        )
                        assertNull(node.hitTest(cr[0] - 1, cr[1]), "click outside left ($ctx)")
                        assertNull(node.hitTest(cr[2], cr[1]), "click outside right ($ctx)")
                    }
                }
            }
        }
    }

    // --- Dynamic paddings moving with the box ------------------------------------------------

    @Test
    fun dynamicPaddingBeforeEstablishBoxMovesIntoMarginAndTracksUpdates() {
        val box = LNode(LNode.BOX)
        val child = fillBox()
        box.append(child)

        val pad = box.addDynamicPadding()
        pad.set(4, 10, 4, 0)
        assertEquals(4, box.paddingLeft)
        assertEquals(10, box.paddingTop)
        assertEquals(0, box.marginTop)

        box.width = 100
        box.height = 50
        box.establishBox()

        assertEquals(4, box.marginLeft)
        assertEquals(10, box.marginTop)
        assertEquals(0, box.paddingLeft)
        assertEquals(0, box.paddingTop)

        layout(box, 300, 300)
        assertEquals(108, box.measuredWidth)
        assertEquals(60, box.measuredHeight)
        assertEquals(100, child.measuredWidth)
        assertEquals(50, child.measuredHeight)
        assertEquals(4, child.x)
        assertEquals(10, child.y)

        // Subsequent inset update must adjust margin, leaving inner padding 0 and content size
        // 100x50.
        pad.set(8, 24, 8, 6)
        layout(box, 300, 300)
        assertEquals(8, box.marginLeft)
        assertEquals(24, box.marginTop)
        assertEquals(6, box.marginBottom)
        assertEquals(0, box.paddingTop)
        assertEquals(116, box.measuredWidth)
        assertEquals(80, box.measuredHeight)
        assertEquals(100, child.measuredWidth)
        assertEquals(50, child.measuredHeight)
        assertEquals(8, child.x)
        assertEquals(24, child.y)

        // Shrinking back to 0 (e.g. IME closed) restores original bounds.
        pad.set(0, 0, 0, 0)
        layout(box, 300, 300)
        assertEquals(100, box.measuredWidth)
        assertEquals(50, box.measuredHeight)
        assertEquals(0, child.x)
        assertEquals(0, child.y)
    }

    @Test
    fun dynamicPaddingAddedBeforeEstablishBoxUpdatesMarginEvenWhenInitiallyZero() {
        val box = LNode(LNode.BOX)
        val pad = box.addDynamicPadding()
        box.width = 100
        box.height = 50
        box.establishBox()

        // First non-zero value arrives after establishBox; it must still go into margin.
        pad.set(5, 12, 5, 12)
        assertEquals(5, box.marginLeft)
        assertEquals(12, box.marginTop)
        assertEquals(0, box.paddingLeft)
        assertEquals(0, box.paddingTop)
    }

    @Test
    fun dynamicPaddingAddedAfterEstablishBoxStaysInner() {
        val box =
            LNode(LNode.BOX).apply {
                width = 100
                height = 80
                establishBox()
            }
        val child = fillBox()
        box.append(child)

        val inner = box.addDynamicPadding()
        box.establishBox() // second call must not move `inner` to margin
        inner.set(10, 15, 10, 5)
        layout(box, 300, 300)

        assertEquals(0, box.marginLeft)
        assertEquals(0, box.marginTop)
        assertEquals(10, box.paddingLeft)
        assertEquals(15, box.paddingTop)
        assertEquals(100, box.measuredWidth)
        assertEquals(80, box.measuredHeight)
        assertEquals(80, child.measuredWidth)
        assertEquals(60, child.measuredHeight)
        assertEquals(10, child.x)
        assertEquals(15, child.y)
    }

    @Test
    fun staticAndMultipleDynamicPaddingsComposeIndependently() {
        val box = LNode(LNode.BOX)
        box.paddingLeft = 5
        box.paddingTop = 5
        box.paddingRight = 5
        box.paddingBottom = 5
        val outerDyn = box.addDynamicPadding()
        outerDyn.set(10, 10, 10, 10)

        box.width = 100
        box.height = 100
        box.establishBox()

        box.paddingLeft = 4
        box.paddingTop = 4
        box.paddingRight = 4
        box.paddingBottom = 4
        val innerDyn = box.addDynamicPadding()
        innerDyn.set(6, 6, 6, 6)

        assertEquals(15, box.marginLeft)
        assertEquals(15, box.marginTop)
        assertEquals(10, box.paddingLeft)
        assertEquals(10, box.paddingTop)

        outerDyn.set(20, 2, 20, 2)
        innerDyn.set(1, 8, 1, 8)
        assertEquals(25, box.marginLeft)
        assertEquals(7, box.marginTop)
        assertEquals(5, box.paddingLeft)
        assertEquals(12, box.paddingTop)
    }

    // --- Row and Column weights --------------------------------------------------------------

    @Test
    fun rowWeightsSplitRemainingWidthAndPreserveInterleavedOrder() {
        val row =
            LNode(LNode.ROW).apply {
                width = LNode.FILL
                height = 60
            }
        val fixed1 = fixedBox(40, 20)
        val weighted1 =
            LNode(LNode.BOX).apply {
                weight = 1f
                height = 30
            }
        val fixed2 = fixedBox(20, 40)
        val weighted2 =
            LNode(LNode.BOX).apply {
                weight = 3f
                height = 10
            }
        row.append(fixed1)
        row.append(weighted1)
        row.append(fixed2)
        row.append(weighted2)
        layout(row, 300, 60)

        // Remaining = 300 - 40 - 20 = 240; shares 1:3 -> 60 and 180 (exactWidth = true).
        assertEquals(40, fixed1.measuredWidth)
        assertEquals(60, weighted1.measuredWidth)
        assertEquals(20, fixed2.measuredWidth)
        assertEquals(180, weighted2.measuredWidth)

        assertEquals(0, fixed1.x)
        assertEquals(40, weighted1.x)
        assertEquals(100, fixed2.x)
        assertEquals(120, weighted2.x)

        // Top-aligned by default (matching Compose's Row default verticalAlignment =
        // Alignment.Top).
        assertEquals(0, fixed1.y)
        assertEquals(0, weighted1.y)
        assertEquals(0, fixed2.y)
        assertEquals(0, weighted2.y)
    }

    @Test
    fun rowWeightedChildGetsZeroWhenFixedChildrenFillWidth() {
        val row =
            LNode(LNode.ROW).apply {
                width = 100
                height = 40
            }
        val fixed = fixedBox(120, 40)
        val weighted =
            LNode(LNode.BOX).apply {
                weight = 1f
                height = 40
            }
        row.append(fixed)
        row.append(weighted)
        layout(row, 100, 40)

        assertEquals(100, fixed.measuredWidth)
        assertEquals(0, weighted.measuredWidth)
        assertEquals(100, weighted.x)
    }

    @Test
    fun columnWeightsSplitRemainingHeightForFillAndScrollChildren() {
        val col =
            LNode(LNode.COLUMN).apply {
                width = 200
                height = 300
            }
        val header = fixedBox(200, 40)
        val scroll =
            LNode(LNode.SCROLL).apply {
                width = LNode.FILL
                height = LNode.FILL
                weight = 1f
                append(fixedBox(200, 500))
            }
        val body = fillBox().apply { weight = 2f }
        val footer = fixedBox(200, 20)
        col.append(header)
        col.append(scroll)
        col.append(body)
        col.append(footer)
        layout(col, 200, 300)

        // Remaining = 300 - 40 - 20 = 240; shares 1:2 -> 80 and 160.
        assertEquals(40, header.measuredHeight)
        assertEquals(80, scroll.measuredHeight)
        assertEquals(420, scroll.maxScrollY)
        assertEquals(160, body.measuredHeight)
        assertEquals(20, footer.measuredHeight)

        assertEquals(0, header.y)
        assertEquals(40, scroll.y)
        assertEquals(120, body.y)
        assertEquals(280, footer.y)
    }

    @Test
    fun columnWeightedChildFillsItsShareAsComposeDoes() {
        // Compose's weight(fill = true) default: an empty weighted box is a spacer (two demo
        // layouts broke on the old wrap behavior, 2026-11-22).
        val col =
            LNode(LNode.COLUMN).apply {
                width = 200
                height = 300
            }
        val weighted =
            LNode(LNode.BOX).apply {
                weight = 1f
                append(fixedBox(100, 35))
            }
        val footer = fixedBox(200, 50)
        col.append(weighted)
        col.append(footer)
        layout(col, 200, 300)

        assertEquals(250, weighted.measuredHeight)
        assertEquals(250, footer.y)
    }

    @Test
    fun columnWeightedChildWithoutFillTakesContentHeightNotFullShare() {
        val col =
            LNode(LNode.COLUMN).apply {
                width = 200
                height = 300
            }
        val weightedWrap =
            LNode(LNode.BOX).apply {
                weight = 1f
                weightWraps = true // weight(1f, fill = false)
                append(fixedBox(100, 35))
            }
        col.append(weightedWrap)
        layout(col, 200, 300)

        assertEquals(35, weightedWrap.measuredHeight)
    }

    // F_WEIGHT_WRAP and F_RTL once shared a bit: every RTL node wrapped its weighted share, and
    // every weight(fill = false) node laid out right-to-left.
    @Test
    fun rtlAndWeightWrapAreIndependentFlags() {
        val rtl = LNode(LNode.BOX).apply { isRtl = true }
        assertFalse(rtl.weightWraps)
        val wraps = LNode(LNode.BOX).apply { weightWraps = true }
        assertFalse(wraps.isRtl)
        val col =
            LNode(LNode.COLUMN).apply {
                width = 200
                height = 300
                isRtl = true
            }
        val weighted =
            LNode(LNode.BOX).apply {
                weight = 1f
                isRtl = true
                append(fixedBox(100, 35))
            }
        col.append(weighted)
        layout(col, 200, 300)
        assertEquals(300, weighted.measuredHeight)
    }

    @Test
    fun columnWeightsIgnoredUnderUnboundedHeight() {
        val col = LNode(LNode.COLUMN).apply { width = 200 }
        val child = fixedBox(200, 50).apply { weight = 1f }
        col.append(child)
        layout(col, 200, LNode.INFINITE)

        assertEquals(50, child.measuredHeight)
        assertEquals(50, col.measuredHeight)
    }

    @Test
    fun verticalScrollWithUnboundedHeightThrows() {
        val scroll =
            LNode(LNode.SCROLL).apply {
                width = LNode.FILL
                height = LNode.FILL
            }
        assertFailsWith<IllegalStateException> {
            scroll.measure(200, LNode.INFINITE)
        }
    }

    // --- Row arrangements (all six) ----------------------------------------------------------

    @Test
    fun rowArrangementsPositionChildrenAcrossAllSixModes() {
        fun positionsFor(arrangement: Int, spacing: Int = 0): List<Int> {
            val row =
                LNode(LNode.ROW).apply {
                    width = 300
                    height = 50
                    paddingLeft = 10
                    paddingRight = 10
                    setArrangement(arrangement, spacing)
                }
            val c1 = fixedBox(40, 20)
            val c2 = fixedBox(60, 20)
            val c3 = fixedBox(40, 20)
            row.append(c1)
            row.append(c2)
            row.append(c3)
            layout(row, 300, 50)
            return listOf(c1.x, c2.x, c3.x)
        }

        // innerW = 280, children = 40 + 60 + 40 = 140, free = 140, left = 10.
        assertEquals(listOf(10, 50, 110), positionsFor(LNode.ARRANGE_START))
        assertEquals(listOf(80, 120, 180), positionsFor(LNode.ARRANGE_CENTER))
        assertEquals(listOf(150, 190, 250), positionsFor(LNode.ARRANGE_END))
        // SPACE_EVENLY: step = 140 / 4 = 35
        assertEquals(listOf(45, 120, 215), positionsFor(LNode.ARRANGE_SPACE_EVENLY))
        // SPACE_BETWEEN: between = 140 / 2 = 70
        assertEquals(listOf(10, 120, 250), positionsFor(LNode.ARRANGE_SPACE_BETWEEN))
        // SPACE_AROUND: between = 140 / 3 = 46, lead = 46 / 2 = 23
        assertEquals(listOf(33, 119, 225), positionsFor(LNode.ARRANGE_SPACE_AROUND))

        // With explicit spacing = 10: used = 140 + 20 = 160, free = 120, center lead = 60.
        assertEquals(listOf(70, 120, 190), positionsFor(LNode.ARRANGE_CENTER, spacing = 10))
    }

    @Test
    fun rowWrapWidthIncludesArrangementSpacing() {
        val row =
            LNode(LNode.ROW).apply {
                setArrangement(LNode.ARRANGE_START, spacing = 12)
            }
        row.append(fixedBox(30, 20))
        row.append(fixedBox(50, 20))
        row.append(fixedBox(20, 20))
        layout(row, 300, 100)

        assertEquals(30 + 50 + 20 + 2 * 12, row.measuredWidth)
        assertEquals(0, row.child(0).x)
        assertEquals(42, row.child(1).x)
        assertEquals(104, row.child(2).x)
    }

    @Test
    fun rowArrangementsHandleSingleChildWithoutDividingByZero() {
        fun singleChildX(arrangement: Int): Int {
            val row =
                LNode(LNode.ROW).apply {
                    width = 200
                    height = 40
                    setArrangement(arrangement, 0)
                }
            val c = fixedBox(40, 20)
            row.append(c)
            layout(row, 200, 40)
            return c.x
        }

        // free = 160
        assertEquals(0, singleChildX(LNode.ARRANGE_START))
        assertEquals(80, singleChildX(LNode.ARRANGE_CENTER))
        assertEquals(160, singleChildX(LNode.ARRANGE_END))
        assertEquals(80, singleChildX(LNode.ARRANGE_SPACE_EVENLY))
        assertEquals(0, singleChildX(LNode.ARRANGE_SPACE_BETWEEN))
        assertEquals(80, singleChildX(LNode.ARRANGE_SPACE_AROUND))
    }

    // --- Fractional widths -------------------------------------------------------------------

    @Test
    fun fractionalWidthMeasuresFractionAndInvalidatesOnChange() {
        val box =
            LNode(LNode.BOX).apply {
                width = LNode.FILL
                height = 40
                widthFraction = 0.5f
            }
        layout(box, 300, 100)
        assertEquals(150, box.measuredWidth)

        box.widthFraction = 0.25f
        layout(box, 300, 100)
        assertEquals(75, box.measuredWidth)
    }

    @Test
    fun fillMaxWidthFractionModifierClampsAndAppliesInsideMargins() {
        val e = env(1f)
        val half = LNode(LNode.BOX)
        Modifier.padding(horizontal = 20.dp).fillMaxWidth(0.5f).height(30.dp).applyTo(half, e)
        layout(half, 240, 100)

        // boxMaxW = 240 - 40 = 200 -> box = 100 -> total with margins = 140.
        assertEquals(140, half.measuredWidth)
        assertEquals(20, half.marginLeft)

        val clampedHigh = LNode(LNode.BOX)
        Modifier.fillMaxWidth(1.5f).height(10.dp).applyTo(clampedHigh, e)
        layout(clampedHigh, 240, 100)
        assertEquals(240, clampedHigh.measuredWidth)

        val clampedLow = LNode(LNode.BOX)
        Modifier.fillMaxWidth(-0.25f).height(10.dp).applyTo(clampedLow, e)
        layout(clampedLow, 240, 100)
        assertEquals(0, clampedLow.measuredWidth)
    }

    // --- Hidden vs dormant nodes -------------------------------------------------------------

    @Test
    fun hiddenNodeMeasuresSubtreeButTakesNoSpaceOrInput() {
        val col = LNode(LNode.COLUMN).apply { width = 200 }
        val top = fixedBox(200, 40)
        val hiddenChild = fixedBox(60, 30)
        val hiddenBox =
            CountingNode(LNode.BOX).apply {
                width = 200
                height = 50
                clickable {}
                append(hiddenChild)
                isHidden = true
            }
        val bottom = fixedBox(200, 40)
        col.append(top)
        col.append(hiddenBox)
        col.append(bottom)

        layout(col, 200, 400)

        // Hidden node and its child WERE measured to their real sizes, then hiddenBox zeroed
        // itself.
        assertEquals(1, hiddenBox.measureCount)
        assertEquals(200, hiddenBox.lastMeasuredWidth)
        assertEquals(50, hiddenBox.lastMeasuredHeight)
        assertEquals(1, hiddenChild.measureCount)
        assertEquals(60, hiddenChild.measuredWidth)
        assertEquals(30, hiddenChild.measuredHeight)

        assertEquals(0, hiddenBox.measuredWidth)
        assertEquals(0, hiddenBox.measuredHeight)
        assertEquals(40, bottom.y)
        assertEquals(80, col.measuredHeight)
        assertNull(col.hitTest(50, 40))
        assertNull(hiddenBox.hitTest(10, 10))

        // Unhiding restores space and hit-testing.
        hiddenBox.isHidden = false
        layout(col, 200, 400)

        assertEquals(200, hiddenBox.measuredWidth)
        assertEquals(50, hiddenBox.measuredHeight)
        assertEquals(90, bottom.y)
        assertEquals(130, col.measuredHeight)
        assertSame(hiddenBox, col.hitTest(50, 50))
    }

    @Test
    fun dormantNodeSkipsMeasureAndRelayoutsFullSubtreeOnWake() {
        val col = LNode(LNode.COLUMN).apply { width = 200 }
        val top = fixedBox(200, 40)
        val nested = fixedBox(60, 30)
        val dormantBox =
            CountingNode(LNode.BOX).apply {
                width = 200
                height = 50
                clickable {}
                append(nested)
            }
        val bottom = fixedBox(200, 40)
        col.append(top)
        col.append(dormantBox)
        col.append(bottom)

        // First measure while awake.
        layout(col, 200, 400)
        assertEquals(1, dormantBox.measureCount)
        assertEquals(1, nested.measureCount)
        assertEquals(90, bottom.y)

        // Go dormant and re-measure with different constraints: skipped completely.
        dormantBox.isDormant = true
        layout(col, 250, 400)
        assertEquals(1, dormantBox.measureCount)
        assertEquals(1, nested.measureCount)
        assertEquals(0, dormantBox.measuredWidth)
        assertEquals(0, dormantBox.measuredHeight)
        assertEquals(40, bottom.y)
        assertNull(dormantBox.hitTest(10, 10))

        // Wake up with the original constraints: markSubtreeDirty must force a full re-layout
        // of both dormantBox and its previously clean descendant.
        dormantBox.isDormant = false
        layout(col, 200, 400)
        assertEquals(2, dormantBox.measureCount)
        assertEquals(2, nested.measureCount)
        assertEquals(200, dormantBox.measuredWidth)
        assertEquals(50, dormantBox.measuredHeight)
        assertEquals(90, bottom.y)
        assertSame(dormantBox, col.hitTest(50, 50))
    }

    @Test
    fun neverMeasuredDormantNodeStaysUnmeasuredUntilAwake() {
        val col = LNode(LNode.COLUMN).apply { width = 200 }
        val child = fixedBox(80, 30)
        val dormant =
            CountingNode(LNode.BOX).apply {
                width = 100
                height = 40
                append(child)
                isDormant = true
            }
        col.append(dormant)

        layout(col, 200, 200)
        assertEquals(0, dormant.measureCount)
        assertEquals(0, child.measureCount)
        assertEquals(0, dormant.measuredHeight)

        dormant.isDormant = false
        layout(col, 200, 200)
        assertEquals(1, dormant.measureCount)
        assertEquals(1, child.measureCount)
        assertEquals(40, dormant.measuredHeight)
    }

    // --- Incremental layout (counting measures) ----------------------------------------------

    @Test
    fun cleanTreeHitsMeasureCacheWithZeroRemeasures() {
        val col = CountingNode(LNode.COLUMN).apply { width = 200 }
        val rows = List(5) { fixedBox(200, 40) }
        rows.forEach { col.append(it) }

        layout(col, 200, 500)
        assertEquals(1, col.measureCount)
        rows.forEach { assertEquals(1, it.measureCount) }

        // Second pass with identical constraints does nothing.
        layout(col, 200, 500)
        assertEquals(1, col.measureCount)
        rows.forEach { assertEquals(1, it.measureCount) }
    }

    @Test
    fun aWeightedColumnWithoutExtKeepsFullPassesForItsChildren() {
        // The Pokédex home: a column whose weighted child holds content that changes. A weighted
        // child's height is a share of the leftover, so a child change must re-run the column's
        // pass;
        // with no NodeExt at the first measure, the column used to forget it had weighted children,
        // take the incremental path and measure the weighted child unbounded.
        val col =
            CountingNode(LNode.COLUMN).apply {
                width = 200
                height = 500
            }
        val bar = fixedBox(200, 100)
        val weighted =
            CountingNode(LNode.BOX).apply {
                width = LNode.FILL
                height = LNode.FILL
                weight = 1f
            }
        // Like the Pokédex's lazy grid, a scroll container refuses an unbounded height.
        val scroll =
            CountingNode(LNode.SCROLL).apply {
                width = LNode.FILL
                height = LNode.FILL
            }
        val content = fixedBox(50, 20)
        scroll.append(content)
        weighted.append(scroll)
        col.append(bar)
        col.append(weighted)
        layout(col, 200, 500)
        assertEquals(400, weighted.measuredHeight)

        content.invalidateLayout()
        layout(col, 200, 500) // threw "needs a bounded height" when the column forgot its weights
        assertEquals(400, weighted.measuredHeight)
        assertEquals(100, weighted.y)
    }

    @Test
    fun columnWithoutExtTracksItsFirstDirtyChild() {
        // A plain column has no NodeExt at its first measure; its first child change used to be
        // dropped (the dirty-children state lived in NodeExt, created dirty), costing a full pass.
        val col = CountingNode(LNode.COLUMN).apply { width = 200 }
        val rows = List(5) { fixedBox(200, 50) }
        val grandchild = fixedBox(40, 20)
        rows[2].append(grandchild)
        rows.forEach { col.append(it) }
        layout(col, 200, 500)
        assertEquals(1, col.measureCount)

        rows[2].contentAlignment = LNode.ALIGN_CENTER
        grandchild.invalidateLayout()
        layout(col, 200, 500)

        assertEquals(1, col.measureCount) // the incremental path, on the very first change
        assertEquals(listOf(1, 1, 2, 1, 1), rows.map { it.measureCount })
        assertEquals(80, grandchild.x)
    }

    @Test
    fun incrementalColumnRemeasuresOnlyDirtyChildWhenSizeHolds() {
        val col =
            CountingNode(LNode.COLUMN).apply {
                width = 200
                // With an outer margin (NodeExt exists before the first measure); see
                // columnWithoutExtTracksItsFirstDirtyChild.
                addMargin(4, 0, 4, 0)
            }
        val rows = List(5) { fixedBox(200, 50) }
        val grandchild = fixedBox(40, 20)
        rows[2].append(grandchild)
        rows.forEach { col.append(it) }

        layout(col, 208, 500)
        assertEquals(1, col.measureCount)
        assertEquals(0, grandchild.x)
        assertEquals(0, grandchild.y)

        // Mutate inside rows[2] without changing rows[2]'s outer 200x50 size.
        rows[2].contentAlignment = LNode.ALIGN_CENTER
        grandchild.invalidateLayout()
        layout(col, 208, 500)

        // Incremental fast path handled rows[2] without full-measuring the column or any sibling.
        assertEquals(1, col.measureCount)
        assertEquals(1, rows[0].measureCount)
        assertEquals(1, rows[1].measureCount)
        assertEquals(2, rows[2].measureCount)
        assertEquals(2, grandchild.measureCount)
        assertEquals(1, rows[3].measureCount)
        assertEquals(1, rows[4].measureCount)

        // And rows[2] placed its updated child.
        assertEquals(80, grandchild.x)
        assertEquals(15, grandchild.y)
    }

    @Test
    fun incrementalColumnFallsBackToFullPassWhenDirtyChildChangesSize() {
        val col = CountingNode(LNode.COLUMN).apply { width = 200 }
        val rows = List(5) { fixedBox(200, 40) }
        rows.forEach { col.append(it) }

        layout(col, 200, 500)
        assertEquals(200, col.measuredHeight)
        assertEquals(120, rows[3].y)
        assertEquals(160, rows[4].y)

        rows[2].height = 90
        rows[2].invalidateLayout()
        layout(col, 200, 500)

        // Column fell back to a full pass so trailing rows shift, while clean siblings still hit
        // their own measure cache.
        assertEquals(2, col.measureCount)
        assertEquals(1, rows[0].measureCount)
        assertEquals(1, rows[1].measureCount)
        assertEquals(2, rows[2].measureCount)
        assertEquals(1, rows[3].measureCount)
        assertEquals(1, rows[4].measureCount)

        assertEquals(250, col.measuredHeight)
        assertEquals(170, rows[3].y)
        assertEquals(210, rows[4].y)
    }

    @Test
    fun incrementalScrollRemeasuresOnlyDirtyChildAndUpdatesMaxScrollOnResize() {
        val scroll =
            CountingNode(LNode.SCROLL).apply {
                width = 200
                height = 100
                // With an outer margin (NodeExt exists before the first measure); see
                // columnWithoutExtTracksItsFirstDirtyChild.
                addMargin(4, 0, 4, 0)
            }
        val rows = List(4) { fixedBox(200, 40) }
        rows.forEach { scroll.append(it) }

        layout(scroll, 208, 100)
        assertEquals(1, scroll.measureCount)
        assertEquals(60, scroll.maxScrollY)

        // Same-size invalidation takes the incremental path.
        rows[1].invalidateLayout()
        layout(scroll, 208, 100)
        assertEquals(1, scroll.measureCount)
        assertEquals(1, rows[0].measureCount)
        assertEquals(2, rows[1].measureCount)
        assertEquals(1, rows[2].measureCount)
        assertEquals(1, rows[3].measureCount)

        // Size change falls back and updates maxScrollY + sibling y offsets.
        rows[1].height = 80
        rows[1].invalidateLayout()
        layout(scroll, 208, 100)
        assertEquals(2, scroll.measureCount)
        assertEquals(100, scroll.maxScrollY)
        assertEquals(120, rows[2].y)
        assertEquals(160, rows[3].y)
    }

    @Test
    fun incrementalColumnWithWeightedChildrenRecalculatesShareOnResize() {
        val col =
            CountingNode(LNode.COLUMN).apply {
                width = 200
                height = 300
                addMargin(4, 0, 4, 0)
            }
        val header = fixedBox(200, 40)
        val body = fillBox().apply { weight = 1f }
        col.append(header)
        col.append(body)

        layout(col, 208, 300)
        assertEquals(260, body.measuredHeight)
        assertEquals(40, body.y)

        // Even a same-size invalidation on a weighted column skips the incremental fast path
        // (hasWeightedChildren = true), and resizing header updates the weighted child's share.
        header.height = 100
        header.invalidateLayout()
        layout(col, 208, 300)
        assertEquals(2, col.measureCount)
        assertEquals(2, header.measureCount)
        assertEquals(2, body.measureCount)
        assertEquals(200, body.measuredHeight)
        assertEquals(100, body.y)
    }

    @Test
    fun incrementalColumnFallsBackWhenDirtyChildrenExceedCap() {
        val col = CountingNode(LNode.COLUMN).apply { width = 200 }
        val rows = List(135) { fixedBox(200, 10) }
        rows.forEach { col.append(it) }
        layout(col, 200, 2000)

        // Invalidate 130 rows (> MAX_DIRTY_CHILDREN = 128) without changing sizes.
        for (i in 0 until 130) rows[i].invalidateLayout()
        layout(col, 200, 2000)

        assertEquals(2, col.measureCount)
        for (i in 0 until 130) assertEquals(2, rows[i].measureCount, "dirty row $i")
        for (i in 130 until 135) assertEquals(1, rows[i].measureCount, "clean row $i")
    }
}
