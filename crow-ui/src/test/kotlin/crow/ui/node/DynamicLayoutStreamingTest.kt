package crow.ui.node

import android.graphics.Paint
import android.text.DynamicLayout
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.style.ForegroundColorSpan
import android.text.style.LineHeightSpan
import android.text.style.RelativeSizeSpan
import android.text.style.WrapTogetherSpan
import java.util.Random
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Property, cost, and fallback tests for [TextNode]'s API 28+ incremental [DynamicLayout] path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DynamicLayoutStreamingTest {

    private class CountingProbe : MountProbe {
        var staticBuilt = 0
        var dynamicBuilt = 0
        var dynamicAppended = 0
        var desiredWidth = 0
        var shaped = 0
        var boringChecked = 0
        var boringBuilt = 0
        var lineWidthMeasured = 0
        var dynamicLinesDrawn = 0

        fun reset() {
            staticBuilt = 0
            dynamicBuilt = 0
            dynamicAppended = 0
            desiredWidth = 0
            shaped = 0
            boringChecked = 0
            boringBuilt = 0
            lineWidthMeasured = 0
            dynamicLinesDrawn = 0
        }

        override fun onTextStaticLayoutBuilt(node: TextNode) {
            staticBuilt++
        }

        override fun onTextDynamicLayoutBuilt(node: TextNode) {
            dynamicBuilt++
        }

        override fun onTextDynamicLayoutAppended(node: TextNode) {
            dynamicAppended++
        }

        override fun onTextDesiredWidth(node: TextNode) {
            desiredWidth++
        }

        override fun onTextShaped(node: TextNode) {
            shaped++
        }

        override fun onTextBoringLayoutCheck(node: TextNode) {
            boringChecked++
        }

        override fun onTextBoringLayoutBuilt(node: TextNode) {
            boringBuilt++
        }

        override fun onTextLineWidthMeasured(node: TextNode, lines: Int) {
            lineWidthMeasured += lines
        }

        override fun onTextDynamicLinesDrawn(node: TextNode, lines: Int) {
            dynamicLinesDrawn += lines
        }
    }

    /** Matches `TextNode`'s `CustomLineHeightSpan` for direct `StaticLayout` reference builds. */
    private class RefLineHeightSpan(private val targetHeight: Int) : LineHeightSpan {
        override fun chooseHeight(
            text: CharSequence,
            start: Int,
            end: Int,
            spanstartv: Int,
            lineHeight: Int,
            fm: Paint.FontMetricsInt,
        ) {
            val originHeight = fm.descent - fm.ascent
            if (originHeight <= 0) return
            val diff = targetHeight - originHeight
            val topAdjust = diff / 2
            val bottomAdjust = diff - topAdjust
            fm.ascent -= topAdjust
            fm.descent += bottomAdjust
            fm.top = minOf(fm.top, fm.ascent)
            fm.bottom = maxOf(fm.bottom, fm.descent)
        }
    }

    private fun buildReferenceStaticLayout(
        text: CharSequence,
        style: TextNodeStyle,
        maxWidth: Int,
        rtl: Boolean,
    ): StaticLayout {
        val source: CharSequence =
            if (style.hasCustomLineHeight) {
                SpannableString(text).apply {
                    setSpan(
                        RefLineHeightSpan(style.lineHeight),
                        0,
                        length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            } else {
                text
            }
        val heuristic =
            if (rtl) TextDirectionHeuristics.FIRSTSTRONG_RTL
            else TextDirectionHeuristics.FIRSTSTRONG_LTR
        val alignment =
            if (rtl && !heuristic.isRtl(source, 0, source.length)) {
                when (style.layoutAlignment) {
                    Layout.Alignment.ALIGN_NORMAL -> Layout.Alignment.ALIGN_OPPOSITE
                    Layout.Alignment.ALIGN_OPPOSITE -> Layout.Alignment.ALIGN_NORMAL
                    else -> style.layoutAlignment
                }
            } else {
                style.layoutAlignment
            }
        return StaticLayout.Builder.obtain(source, 0, source.length, style.paint, maxOf(0, maxWidth))
            .setAlignment(alignment)
            .setTextDirection(heuristic)
            .setIncludePad(false)
            .build()
    }

    private fun assertLayoutsEqual(
        expected: Layout,
        actual: Layout,
        rng: Random,
        context: String,
    ) {
        assertEquals(expected.height, actual.height, "$context: height")
        assertEquals(expected.lineCount, actual.lineCount, "$context: lineCount")
        val lines = expected.lineCount
        for (i in 0 until lines) {
            assertEquals(expected.getLineStart(i), actual.getLineStart(i), "$context: line $i start")
            assertEquals(expected.getLineEnd(i), actual.getLineEnd(i), "$context: line $i end")
            assertEquals(expected.getLineTop(i), actual.getLineTop(i), "$context: line $i top")
            assertEquals(
                expected.getLineBaseline(i),
                actual.getLineBaseline(i),
                "$context: line $i baseline",
            )
            assertEquals(
                expected.getLineLeft(i),
                actual.getLineLeft(i),
                0.01f,
                "$context: line $i left",
            )
            assertEquals(
                expected.getLineRight(i),
                actual.getLineRight(i),
                0.01f,
                "$context: line $i right",
            )
            assertEquals(
                expected.getLineWidth(i),
                actual.getLineWidth(i),
                0.01f,
                "$context: line $i width",
            )
        }
        // Sample vertical and horizontal hit-test queries across lines and edges.
        val height = expected.height
        val width = expected.width.coerceAtLeast(1)
        val sampledYs =
            intArrayOf(
                0,
                height / 4,
                height / 2,
                (height - 1).coerceAtLeast(0),
                if (height > 0) rng.nextInt(height) else 0,
            )
        for (y in sampledYs) {
            val expLine = expected.getLineForVertical(y)
            val actLine = actual.getLineForVertical(y)
            assertEquals(expLine, actLine, "$context: getLineForVertical($y)")
            val lineLeft = expected.getLineLeft(expLine)
            val lineRight = expected.getLineRight(expLine)
            val sampledXs =
                floatArrayOf(
                    0f,
                    lineLeft,
                    (lineLeft + lineRight) * 0.5f,
                    lineRight,
                    width.toFloat(),
                    rng.nextFloat() * width,
                )
            for (x in sampledXs) {
                assertEquals(
                    expected.getOffsetForHorizontal(expLine, x),
                    actual.getOffsetForHorizontal(actLine, x),
                    "$context: getOffsetForHorizontal(line=$expLine, x=$x)",
                )
            }
        }
    }

    private fun randomMultiParagraphText(rng: Random, kind: Int): String {
        val asciiWords =
            arrayOf(
                "alpha",
                "streaming",
                "paragraph",
                "layout",
                "dynamic",
                "reflow",
                "Crow",
                "Android",
                "12345",
                "supercalifragilistic",
                "(note)",
                "a",
                "end.",
            )
        val emojiTokens = arrayOf("🚀", "🔥", "🎉", "👨‍👩‍👧‍👦", "✨", "🤖", "🌍", "🧪")
        val rtlWords =
            arrayOf(
                "مرحبا",
                "بالعالم",
                "السلام",
                "عليكم",
                "שלום",
                "עולם",
                "בדיקה",
                "تطوير",
                "١٢٣",
            )
        val neutralTokens = arrayOf("123", "---", "(...)", "42!", "2026")

        val paragraphCount = 2 + rng.nextInt(6)
        val sb = StringBuilder()
        for (p in 0 until paragraphCount) {
            if (p > 0) sb.append('\n')
            // Occasionally emit empty lines.
            if (rng.nextInt(5) == 0) continue
            val wordCount = 1 + rng.nextInt(14)
            for (w in 0 until wordCount) {
                if (w > 0) sb.append(' ')
                val token =
                    when (kind) {
                        0 -> asciiWords[rng.nextInt(asciiWords.size)]
                        1 ->
                            if (rng.nextBoolean()) emojiTokens[rng.nextInt(emojiTokens.size)]
                            else asciiWords[rng.nextInt(asciiWords.size)]
                        2 -> rtlWords[rng.nextInt(rtlWords.size)]
                        3 ->
                            when (rng.nextInt(3)) {
                                0 -> asciiWords[rng.nextInt(asciiWords.size)]
                                1 -> rtlWords[rng.nextInt(rtlWords.size)]
                                else -> emojiTokens[rng.nextInt(emojiTokens.size)]
                            }
                        else ->
                            if (p == 0 && w < 3) neutralTokens[rng.nextInt(neutralTokens.size)]
                            else if (rng.nextBoolean()) asciiWords[rng.nextInt(asciiWords.size)]
                            else rtlWords[rng.nextInt(rtlWords.size)]
                    }
                sb.append(token)
            }
        }
        if (rng.nextInt(3) == 0) sb.append('\n')
        if (rng.nextInt(4) == 0) sb.append('\n')
        return sb.toString()
    }

    /**
     * Splits [full] into random chunks without splitting UTF-16 surrogate pairs (so every streamed
     * prefix is valid Unicode).
     */
    private fun randomChunks(full: String, rng: Random): List<Int> {
        val cutPoints = ArrayList<Int>()
        var pos = 0
        while (pos < full.length) {
            val step = 1 + rng.nextInt(24)
            var next = minOf(full.length, pos + step)
            if (next < full.length && Character.isHighSurrogate(full[next - 1])) {
                next = minOf(full.length, next + 1)
            }
            if (next > pos) {
                cutPoints.add(next)
                pos = next
            }
        }
        return cutPoints
    }

    @Test
    fun propertyIncrementalDynamicLayoutMatchesFreshStaticLayoutAcrossRandomStreams() {
        val rng = Random(0x57EA1234L)
        val alignments =
            intArrayOf(
                TextNodeStyle.ALIGN_START,
                TextNodeStyle.ALIGN_CENTER,
                TextNodeStyle.ALIGN_END,
            )
        var totalAppendsChecked = 0
        var dynamicStepsObserved = 0

        for (caseIdx in 0 until 45) {
            val kind = caseIdx % 5
            val rtl = caseIdx % 3 == 2
            val align = alignments[caseIdx % alignments.size]
            val lineHeightPx = if (caseIdx % 2 == 0) 42f else 0f
            val sizePx = 22f + rng.nextInt(14)
            val widthPx = 140 + rng.nextInt(340)
            val style =
                TextNodeStyle(
                    sizePx = sizePx,
                    color = 0xFF111111.toInt(),
                    align = align,
                    lineHeightPx = lineHeightPx,
                )
            val fullText = randomMultiParagraphText(rng, kind)
            if (fullText.length < 4) continue
            val cuts = randomChunks(fullText, rng)
            if (cuts.size < 2) continue

            // Compare FILL node directly against fresh StaticLayout at maxWidth, and WRAP node
            // against a fresh TextNode measured with identical constraints.
            val fillRoot = LNode(LNode.BOX).apply { setExplicitRtl(rtl) }
            val fillNode =
                TextNode(fullText.substring(0, cuts[0]), style).apply {
                    width = LNode.FILL
                    keepLayout = true
                }
            fillRoot.append(fillNode)
            fillNode.measure(maxWidth = widthPx, maxHeight = LNode.INFINITE)

            val wrapRoot = LNode(LNode.BOX).apply { setExplicitRtl(rtl) }
            val wrapNode =
                TextNode(fullText.substring(0, cuts[0]), style).apply {
                    width = LNode.WRAP
                    keepLayout = true
                }
            wrapRoot.append(wrapNode)
            wrapNode.measure(maxWidth = widthPx, maxHeight = LNode.INFINITE)

            for (step in 1 until cuts.size) {
                val prefix = fullText.substring(0, cuts[step])
                fillNode.setText(prefix)
                fillNode.measure(maxWidth = widthPx, maxHeight = LNode.INFINITE)

                val actualFill = assertNotNull(fillNode.currentLayout)
                if (actualFill is DynamicLayout) dynamicStepsObserved++
                val expectedStatic = buildReferenceStaticLayout(prefix, style, widthPx, rtl)
                assertLayoutsEqual(
                    expectedStatic,
                    actualFill,
                    rng,
                    "case=$caseIdx kind=$kind rtl=$rtl align=$align lh=$lineHeightPx w=$widthPx step=$step len=${prefix.length}",
                )

                // Wrap-content node must match a fresh TextNode (exact measuredWidth/Height + layout).
                wrapNode.setText(prefix)
                wrapNode.measure(maxWidth = widthPx, maxHeight = LNode.INFINITE)
                val freshWrapRoot = LNode(LNode.BOX).apply { setExplicitRtl(rtl) }
                val freshWrap =
                    TextNode(prefix, style).apply {
                        width = LNode.WRAP
                        keepLayout = true
                    }
                freshWrapRoot.append(freshWrap)
                freshWrap.measure(maxWidth = widthPx, maxHeight = LNode.INFINITE)
                assertEquals(
                    freshWrap.measuredWidth,
                    wrapNode.measuredWidth,
                    "case=$caseIdx step=$step wrap measuredWidth",
                )
                assertEquals(
                    freshWrap.measuredHeight,
                    wrapNode.measuredHeight,
                    "case=$caseIdx step=$step wrap measuredHeight",
                )
                assertLayoutsEqual(
                    assertNotNull(freshWrap.currentLayout),
                    assertNotNull(wrapNode.currentLayout),
                    rng,
                    "case=$caseIdx step=$step wrap layout",
                )
                totalAppendsChecked++
            }
        }

        assertTrue(totalAppendsChecked >= 200, "Expected >=200 checked appends, got $totalAppendsChecked")
        assertTrue(
            dynamicStepsObserved >= 150,
            "Expected DynamicLayout active on most appends, got $dynamicStepsObserved/$totalAppendsChecked",
        )
    }

    @Test
    fun costAppendingToLongMultiParagraphTextAvoidsStaticLayoutAndFullRescan() {
        val baseParagraphs =
            (1..35).joinToString("\n") { i ->
                "Paragraph $i: Crow streams tokens directly into Android DynamicLayout so earlier paragraphs stay untouched."
            } + "\nTail paragraph: "

        for (lineHeightPx in floatArrayOf(0f, 44f)) {
            val style =
                TextNodeStyle(
                    sizePx = 30f,
                    color = 0xFF111111.toInt(),
                    lineHeightPx = lineHeightPx,
                )

            // 1. WRAP width (matches benchmarks/stream-md plain mode).
            val wrapNode = TextNode(baseParagraphs, style).apply { width = LNode.WRAP }
            wrapNode.measure(maxWidth = 600, maxHeight = LNode.INFINITE)
            val initialLines = wrapNode.lineCount
            assertTrue(initialLines >= 60, "Expected long multi-paragraph text (>=60 lines), got $initialLines")

            // First append promotes to DynamicLayout once.
            var text = "$baseParagraphs start"
            val probe = CountingProbe()
            activeMountProbe = probe
            try {
                wrapNode.setText(text)
                wrapNode.measure(maxWidth = 600, maxHeight = LNode.INFINITE)
                assertEquals(0, probe.staticBuilt, "First append should promote directly to DynamicLayout")
                assertEquals(1, probe.dynamicBuilt, "First append builds DynamicLayout once")
                assertEquals(0, probe.desiredWidth, "Must not call Layout.getDesiredWidth")
                assertEquals(0, probe.shaped, "Must not shape single-line MeasuredText")
                val dynLayout = assertIs<DynamicLayout>(wrapNode.currentLayout)

                // Subsequent 40 appends must reuse the exact DynamicLayout instance with zero
                // StaticLayout/DynamicLayout rebuilds and O(tail lines) width checks.
                probe.reset()
                val chunks = 40
                for (i in 0 until chunks) {
                    text += " token$i"
                    wrapNode.setText(text)
                    wrapNode.measure(maxWidth = 600, maxHeight = LNode.INFINITE)
                    assertSame(dynLayout, wrapNode.currentLayout, "Must reuse same DynamicLayout at chunk $i")
                }

                assertEquals(0, probe.staticBuilt, "lh=$lineHeightPx: no StaticLayout builds on append")
                assertEquals(0, probe.dynamicBuilt, "lh=$lineHeightPx: no DynamicLayout rebuilds on append")
                assertEquals(chunks, probe.dynamicAppended, "lh=$lineHeightPx: every chunk must hit incremental append")
                assertEquals(0, probe.desiredWidth, "lh=$lineHeightPx: zero getDesiredWidth calls")
                assertEquals(0, probe.shaped, "lh=$lineHeightPx: zero MeasuredText shapes")
                assertEquals(0, probe.boringChecked, "lh=$lineHeightPx: zero BoringLayout checks")
                assertEquals(0, probe.boringBuilt, "lh=$lineHeightPx: zero BoringLayout builds")
                assertEquals(0, wrapNode.shapeCount, "lh=$lineHeightPx: shapeCount stays 0")

                // Without closed-line width caching, 40 appends x >=60 lines would measure >=2400 lines.
                // With caching, only the tail paragraph (~1..8 lines) is measured per append.
                val avgLinesPerAppend = probe.lineWidthMeasured.toDouble() / chunks
                assertTrue(
                    avgLinesPerAppend < initialLines / 4.0,
                    "lh=$lineHeightPx: expected O(tail) line-width scans, got ${probe.lineWidthMeasured} total ($avgLinesPerAppend/append vs $initialLines total lines)",
                )

                // Verify per-paragraph CustomLineHeightSpans never span across a paragraph break
                // (a whole-text WrapTogetherSpan would force DynamicLayout.reflow back to offset 0).
                if (lineHeightPx > 0f) {
                    val spanned = dynLayout.text as Spanned
                    val wrapSpans = spanned.getSpans(0, spanned.length, WrapTogetherSpan::class.java)
                    assertTrue(wrapSpans.size >= 35, "Expected per-paragraph line-height spans, got ${wrapSpans.size}")
                    for (span in wrapSpans) {
                        val st = spanned.getSpanStart(span)
                        val en = spanned.getSpanEnd(span)
                        val innerNewline = spanned.subSequence(st, (en - 1).coerceAtLeast(st)).indexOf('\n')
                        assertEquals(
                            -1,
                            innerNewline,
                            "WrapTogetherSpan [$st, $en) must not cross a paragraph boundary",
                        )
                    }
                }

                // 2. FILL width: zero getLineWidth calls on incremental appends.
                val fillNode = TextNode(baseParagraphs, style).apply { width = LNode.FILL }
                fillNode.measure(maxWidth = 600, maxHeight = LNode.INFINITE)
                var fillText = "$baseParagraphs start"
                fillNode.setText(fillText)
                fillNode.measure(maxWidth = 600, maxHeight = LNode.INFINITE)
                val fillDyn = assertIs<DynamicLayout>(fillNode.currentLayout)
                probe.reset()
                repeat(20) { i ->
                    fillText += " chunk$i"
                    fillNode.setText(fillText)
                    fillNode.measure(maxWidth = 600, maxHeight = LNode.INFINITE)
                    assertSame(fillDyn, fillNode.currentLayout)
                }
                assertEquals(0, probe.staticBuilt)
                assertEquals(0, probe.dynamicBuilt)
                assertEquals(20, probe.dynamicAppended)
                assertEquals(0, probe.desiredWidth)
                assertEquals(0, probe.lineWidthMeasured, "FILL width must skip all getLineWidth calls")
            } finally {
                activeMountProbe = null
            }
        }
    }

    @Test
    fun fallbacksProduceIdenticalLayoutToFullPath() {
        val rng = Random(0xFA11BACL)
        val styleA = TextNodeStyle(sizePx = 30f, color = 0xFF111111.toInt(), lineHeightPx = 42f)
        val styleB = TextNodeStyle(sizePx = 36f, color = 0xFF111111.toInt(), lineHeightPx = 54f)
        val styleColorOnly = TextNodeStyle(sizePx = 30f, color = 0xFFCC0000.toInt(), lineHeightPx = 42f)
        val initial = "First paragraph here.\nSecond paragraph with more text."

        fun freshNode(
            t: CharSequence,
            s: TextNodeStyle = styleA,
            maxW: Int = 360,
            maxL: Int = Int.MAX_VALUE,
            ov: Int = TextNode.OVERFLOW_CLIP,
            wrap: Boolean = true,
            rtl: Boolean = false,
        ): TextNode {
            val root = LNode(LNode.BOX).apply { setExplicitRtl(rtl) }
            return TextNode(t, s).apply {
                width = LNode.FILL
                keepLayout = true
                setMaxLines(maxL)
                setOverflow(ov)
                setSoftWrap(wrap)
                root.append(this)
                measure(maxWidth = maxW, maxHeight = LNode.INFINITE)
            }
        }

        fun makeDynamicNode(): TextNode {
            val n = TextNode(initial, styleA).apply {
                width = LNode.FILL
                keepLayout = true
            }
            n.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            n.setText("$initial Appended once.")
            n.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            assertIs<DynamicLayout>(n.currentLayout)
            return n
        }

        // 1. Non-append edit (prefix modified / truncated / replaced).
        run {
            val node = makeDynamicNode()
            val edited = "Edited first paragraph.\nSecond paragraph with more text. Appended once."
            node.setText(edited)
            node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            assertFalse(node.currentLayout is DynamicLayout)
            val ref = freshNode(edited)
            assertLayoutsEqual(assertNotNull(ref.currentLayout), assertNotNull(node.currentLayout), rng, "non-append edit")

            // Truncation (shorter prefix).
            val shorter = "Edited first"
            node.setText(shorter)
            node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            assertLayoutsEqual(
                assertNotNull(freshNode(shorter).currentLayout),
                assertNotNull(node.currentLayout),
                rng,
                "truncation",
            )
        }

        // 2. Spanned text & prefix span change must fall back cleanly.
        run {
            val node = makeDynamicNode()
            val span1 =
                SpannableString("$initial Appended once. Styled").apply {
                    setSpan(RelativeSizeSpan(1.5f), 0, 5, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(ForegroundColorSpan(0xFF0000FF.toInt()), 0, 5, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            node.setText(span1)
            node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            assertFalse(node.currentLayout is DynamicLayout)
            assertLayoutsEqual(
                assertNotNull(freshNode(span1).currentLayout),
                assertNotNull(node.currentLayout),
                rng,
                "spanned initial",
            )

            // Same prefix chars + suffix, but prefix metric span changed -> must not reuse old layout.
            val span2 =
                SpannableString("$initial Appended once. Styled more").apply {
                    setSpan(RelativeSizeSpan(2.2f), 0, 5, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            node.setText(span2)
            node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            assertFalse(node.currentLayout is DynamicLayout)
            val ref2 = freshNode(span2)
            assertEquals(ref2.measuredHeight, node.measuredHeight)
            assertLayoutsEqual(
                assertNotNull(ref2.currentLayout),
                assertNotNull(node.currentLayout),
                rng,
                "spanned prefix span change",
            )
        }

        // 3. Width change rebuilds layout at new width.
        run {
            val node = makeDynamicNode()
            val beforeLayout = node.currentLayout
            node.measure(maxWidth = 220, maxHeight = LNode.INFINITE)
            assertTrue(node.currentLayout !== beforeLayout)
            val ref = freshNode("$initial Appended once.", maxW = 220)
            assertEquals(ref.measuredHeight, node.measuredHeight)
            assertLayoutsEqual(
                assertNotNull(ref.currentLayout),
                assertNotNull(node.currentLayout),
                rng,
                "width change",
            )
        }

        // 4. Style change: color-only keeps DynamicLayout; metric change rebuilds.
        run {
            val node = makeDynamicNode()
            val beforeLayout = node.currentLayout
            node.setStyle(styleColorOnly)
            assertSame(beforeLayout, node.currentLayout, "Color-only style swap must keep DynamicLayout")

            node.setStyle(styleB)
            node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            assertFalse(node.currentLayout is DynamicLayout)
            val ref = freshNode("$initial Appended once.", s = styleB)
            assertEquals(ref.measuredHeight, node.measuredHeight)
            assertLayoutsEqual(
                assertNotNull(ref.currentLayout),
                assertNotNull(node.currentLayout),
                rng,
                "style change",
            )
        }

        // 5. maxLines & ellipsis & softWrap=false & unbounded width all fall back cleanly.
        run {
            val node = makeDynamicNode()
            val longText = "$initial Appended once. Extra words to force multiple lines and ellipsis truncation here."
            node.setMaxLines(2)
            node.setOverflow(TextNode.OVERFLOW_ELLIPSIS)
            node.setText(longText)
            node.measure(maxWidth = 260, maxHeight = LNode.INFINITE)
            assertFalse(node.currentLayout is DynamicLayout)
            val refEllipsis =
                freshNode(longText, maxW = 260, maxL = 2, ov = TextNode.OVERFLOW_ELLIPSIS)
            assertEquals(refEllipsis.lineCount, node.lineCount)
            assertEquals(refEllipsis.ellipsisCount(1), node.ellipsisCount(1))
            assertEquals(refEllipsis.measuredHeight, node.measuredHeight)
            assertLayoutsEqual(
                assertNotNull(refEllipsis.currentLayout),
                assertNotNull(node.currentLayout),
                rng,
                "maxLines + ellipsis",
            )

            // softWrap = false + unbounded width.
            node.setMaxLines(Int.MAX_VALUE)
            node.setOverflow(TextNode.OVERFLOW_CLIP)
            node.setSoftWrap(false)
            node.measure(maxWidth = LNode.INFINITE, maxHeight = LNode.INFINITE)
            assertFalse(node.currentLayout is DynamicLayout)
            val refUnwrapped = freshNode(longText, maxW = LNode.INFINITE, wrap = false)
            assertEquals(refUnwrapped.measuredWidth, node.measuredWidth)
            assertEquals(refUnwrapped.measuredHeight, node.measuredHeight)
            assertLayoutsEqual(
                assertNotNull(refUnwrapped.currentLayout),
                assertNotNull(node.currentLayout),
                rng,
                "softWrap=false unbounded",
            )
        }

        // 6. RTL layout: neutral prefix that later receives a strong LTR char flips alignment cleanly.
        run {
            val root = LNode(LNode.BOX).apply { setExplicitRtl(true) }
            val node = TextNode("123 - 456", styleA).apply {
                width = LNode.FILL
                keepLayout = true
            }
            root.append(node)
            node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            node.setText("123 - 456\n789")
            node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            assertIs<DynamicLayout>(node.currentLayout)

            // Appending a strong LTR char flips FIRSTSTRONG_RTL from true to false -> alignment flip.
            val flippedText = "123 - 456\n789 hello world"
            node.setText(flippedText)
            node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            val ref = buildReferenceStaticLayout(flippedText, styleA, 360, rtl = true)
            val actualFlipped = assertNotNull(node.currentLayout)
            assertLayoutsEqual(ref, actualFlipped, rng, "RTL alignment flip")
            assertTrue(abs(ref.getLineLeft(0) - actualFlipped.getLineLeft(0)) < 0.01f)
        }
    }

    @Test
    fun streamFromEmptyWrapContentMatchesPlainBenchmarkFlow() {
        val style = TextNodeStyle(sizePx = 32f, color = 0xFF111111.toInt())
        val reply =
            (1..35).joinToString("\n\n") { i ->
                "Section $i: Crow streams plain tokens into a single wrap-content Text node at 400 chars/s in 12-character bursts."
            }
        assertTrue(reply.length >= 3800)

        val node = TextNode("", style).apply { width = LNode.WRAP }
        node.measure(maxWidth = 992, maxHeight = LNode.INFINITE)

        val probe = CountingProbe()
        activeMountProbe = probe
        try {
            var sent = 0
            var step = 0
            while (sent < reply.length) {
                sent = minOf(reply.length, sent + 12)
                node.setText(reply.substring(0, sent))
                node.measure(maxWidth = 992, maxHeight = LNode.INFINITE)
                step++
            }
            assertTrue(step > 300)
            assertIs<DynamicLayout>(node.currentLayout)
            assertTrue(probe.staticBuilt <= 1, "Expected <=1 initial StaticLayout, got ${probe.staticBuilt}")
            assertEquals(1, probe.dynamicBuilt, "Expected exactly 1 DynamicLayout build")
            assertTrue(probe.dynamicAppended > 250, "Expected >250 incremental appends, got ${probe.dynamicAppended}")
            assertEquals(0, probe.desiredWidth, "Expected 0 getDesiredWidth calls")
            val totalLines = node.lineCount
            val avgMeasuredPerStep = probe.lineWidthMeasured.toDouble() / step
            assertTrue(
                avgMeasuredPerStep < totalLines / 6.0,
                "Expected O(tail) line-width scans across full stream, got avg $avgMeasuredPerStep vs $totalLines lines",
            )
        } finally {
            activeMountProbe = null
        }

        val fresh = TextNode(reply, style).apply { width = LNode.WRAP }
        fresh.measure(maxWidth = 992, maxHeight = LNode.INFINITE)
        assertEquals(fresh.measuredWidth, node.measuredWidth)
        assertEquals(fresh.measuredHeight, node.measuredHeight)
        assertEquals(fresh.lineCount, node.lineCount)
        assertLayoutsEqual(
            assertNotNull(fresh.currentLayout),
            assertNotNull(node.currentLayout),
            Random(42L),
            "full stream parity",
        )
    }

    @Test
    fun wrapContentWidthShrinksCorrectlyWhenTailLineWraps() {
        val style = TextNodeStyle(sizePx = 30f, color = 0xFF111111.toInt())
        val maxW = 240
        val node = TextNode("Hi\naaaa bbbb", style).apply { width = LNode.WRAP }
        node.measure(maxWidth = maxW, maxHeight = LNode.INFINITE)
        // Promote to DynamicLayout while tail still fits on one wide line near maxW.
        node.setText("Hi\naaaa bbbb c")
        node.measure(maxWidth = maxW, maxHeight = LNode.INFINITE)
        assertIs<DynamicLayout>(node.currentLayout)
        val widthBeforeWrap = node.measuredWidth

        // Growing the final word pushes it onto a new line, shrinking the widest line in the box.
        val wrapped = "Hi\naaaa bbbb cccccc"
        node.setText(wrapped)
        node.measure(maxWidth = maxW, maxHeight = LNode.INFINITE)
        assertIs<DynamicLayout>(node.currentLayout)

        val fresh = TextNode(wrapped, style).apply { width = LNode.WRAP }
        fresh.measure(maxWidth = maxW, maxHeight = LNode.INFINITE)
        assertTrue(
            fresh.measuredWidth < widthBeforeWrap,
            "Test setup must shrink max line width on wrap ($widthBeforeWrap -> ${fresh.measuredWidth})",
        )
        assertEquals(fresh.measuredWidth, node.measuredWidth, "WRAP width must shrink when tail line wraps")
        assertEquals(fresh.measuredHeight, node.measuredHeight)
    }

    @Test
    fun drawBetweenAppendAndMeasureReusesDynamicLayout() {
        val style = TextNodeStyle(sizePx = 30f, color = 0xFF111111.toInt(), lineHeightPx = 42f)
        val node = TextNode("First line\nSecond line", style).apply { width = LNode.FILL }
        node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
        node.setText("First line\nSecond line growing")
        node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
        val dyn = assertIs<DynamicLayout>(node.currentLayout)

        val bmp =
            android.graphics.Bitmap.createBitmap(400, 300, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        try {
            node.setText("First line\nSecond line growing more\nThird line")
            // Draw while dirty (before next measure), as happens during streaming layer recording.
            node.drawContent(canvas, 0f, 0f)
            assertSame(dyn, node.currentLayout)
            node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            assertSame(dyn, node.currentLayout)
            node.drawContent(canvas, 0f, 0f)
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun hardwareDrawCachesClosed32LineChunksAndReRecordsOnColorChange() {
        val baseParagraphs =
            (1..40).joinToString("\n") { i ->
                "Paragraph $i: Crow caches closed 32-line plain LTR paragraphs in hardware RenderNode chunks."
            } + "\nTail: "
        val style = TextNodeStyle(sizePx = 30f, color = 0xFF111111.toInt(), lineHeightPx = 42f)
        val node = TextNode(baseParagraphs, style).apply { width = LNode.WRAP }
        node.measure(maxWidth = 600, maxHeight = LNode.INFINITE)
        var text = "$baseParagraphs start"
        node.setText(text)
        node.measure(maxWidth = 600, maxHeight = LNode.INFINITE)
        val dyn = assertIs<DynamicLayout>(node.currentLayout)
        val initialLines = node.lineCount
        assertTrue(initialLines >= 80, "Expected >=80 lines for >=2 closed 32-line chunks, got $initialLines")

        val hostNode = android.graphics.RenderNode("test-host")
        fun drawHardware() {
            hostNode.setPosition(0, 0, 700, node.measuredHeight + 64)
            val c = hostNode.beginRecording()
            try {
                node.drawContent(c, 0f, 0f)
            } finally {
                hostNode.endRecording()
            }
        }

        val probe = CountingProbe()
        activeMountProbe = probe
        try {
            // First hardware draw records all closed 32-line chunks + tail.
            drawHardware()
            assertEquals(initialLines, probe.dynamicLinesDrawn)

            // 20 subsequent appends must only draw tail lines (never re-draw closed chunks).
            probe.reset()
            val appends = 20
            repeat(appends) { i ->
                text += " tok$i"
                node.setText(text)
                node.measure(maxWidth = 600, maxHeight = LNode.INFINITE)
                assertSame(dyn, node.currentLayout)
                drawHardware()
            }
            val avgLinesDrawn = probe.dynamicLinesDrawn.toDouble() / appends
            assertTrue(
                avgLinesDrawn < initialLines / 3.0,
                "Expected O(tail) hardware draw lines, got avg $avgLinesDrawn vs $initialLines total lines",
            )

            // Color change re-records closed chunks once, then reuses them again.
            probe.reset()
            node.setColor(0xFF0055AA.toInt())
            drawHardware()
            assertEquals(node.lineCount, probe.dynamicLinesDrawn, "Color change must re-record cached chunks")
            probe.reset()
            drawHardware()
            assertTrue(
                probe.dynamicLinesDrawn < initialLines / 3,
                "Subsequent draw after color change must reuse re-recorded chunks, got ${probe.dynamicLinesDrawn}",
            )

            // Eviction discards native chunk display lists cleanly.
            node.discardLayers()
            probe.reset()
            drawHardware()
            assertEquals(node.lineCount, probe.dynamicLinesDrawn, "discardLayers must clear cached chunks")
        } finally {
            activeMountProbe = null
            hostNode.discardDisplayList()
        }
    }

    @Test
    fun plainLtrDrawMatchesDynamicLayoutBitmapPixelForPixel() {
        val text =
            "First paragraph with normal text, numbers 12345, and emoji 🚀.\n\n" +
                "Second paragraph wrapping across multiple lines to verify baselines and line height match Layout.draw."
        for (style in listOf(
            TextNodeStyle(sizePx = 28f, color = 0xFF1A1A1A.toInt(), lineHeightPx = 40f),
            TextNodeStyle(sizePx = 28f, color = 0xFF1A1A1A.toInt(), strikethrough = true, letterSpacingEm = 0.05f),
        )) {
            val node = TextNode("First paragraph", style).apply { width = LNode.FILL }
            node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            node.setText(text)
            node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            val dyn = assertIs<DynamicLayout>(node.currentLayout)

            val w = 380
            val h = node.measuredHeight + 20
            val bmpFast = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val bmpRef = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                node.drawContent(android.graphics.Canvas(bmpFast), 0f, 0f)
                dyn.paint.color = style.color
                dyn.draw(android.graphics.Canvas(bmpRef))
                val pFast = IntArray(w * h)
                val pRef = IntArray(w * h)
                bmpFast.getPixels(pFast, 0, w, 0, 0, w, h)
                bmpRef.getPixels(pRef, 0, w, 0, 0, w, h)
                assertTrue(
                    pFast.contentEquals(pRef),
                    "Plain LTR fast draw must match DynamicLayout.draw pixel-for-pixel",
                )
            } finally {
                bmpFast.recycle()
                bmpRef.recycle()
            }
        }
    }

    @Test
    fun tabOrRtlAppendFallsBackFromPlainLtrFastDraw() {
        val style = TextNodeStyle(sizePx = 28f, color = 0xFF111111.toInt())
        for (suffix in listOf("\tindented", " مرحبا")) {
            val node = TextNode("Hello\nWorld", style).apply { width = LNode.FILL }
            node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            node.setText("Hello\nWorld more")
            node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            assertIs<DynamicLayout>(node.currentLayout)

            val bmp = android.graphics.Bitmap.createBitmap(380, 200, android.graphics.Bitmap.Config.ARGB_8888)
            val probe = CountingProbe()
            activeMountProbe = probe
            try {
                node.drawContent(android.graphics.Canvas(bmp), 0f, 0f)
                assertTrue(probe.dynamicLinesDrawn > 0, "Plain LTR must use fast draw before suffix '$suffix'")

                probe.reset()
                node.setText("Hello\nWorld more$suffix")
                node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
                node.drawContent(android.graphics.Canvas(bmp), 0f, 0f)
                assertEquals(0, probe.dynamicLinesDrawn, "Suffix '$suffix' must fall back to Layout.draw")
            } finally {
                activeMountProbe = null
                bmp.recycle()
            }
        }
    }

    @Test
    fun wideningDynamicLayoutToSingleLineThenAppendingMeasuresAndDrawsCorrectly() {
        val style = TextNodeStyle(sizePx = 30f, color = 0xFF111111.toInt())
        val node = TextNode("Hello world", style).apply { width = LNode.WRAP }
        node.measure(maxWidth = 120, maxHeight = LNode.INFINITE)
        node.setText("Hello world foo")
        node.measure(maxWidth = 120, maxHeight = LNode.INFINITE)
        assertIs<DynamicLayout>(node.currentLayout)

        // Widen so the text fits on a single line via the MeasuredText fast path.
        node.measure(maxWidth = 1000, maxHeight = LNode.INFINITE)
        assertTrue(node.drawsShapedRuns, "Widened text should use single-line MeasuredText fast path")
        assertTrue(node.measuredWidth > 0)

        // Append more plain text while still fitting on one line at width 1000.
        val longer = "Hello world foo bar"
        node.setText(longer)
        node.measure(maxWidth = 1000, maxHeight = LNode.INFINITE)

        val fresh = TextNode(longer, style).apply { width = LNode.WRAP }
        fresh.measure(maxWidth = 1000, maxHeight = LNode.INFINITE)
        assertEquals(fresh.measuredWidth, node.measuredWidth, "Widened appended text must match fresh width")

        val bmp = android.graphics.Bitmap.createBitmap(1000, 100, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            node.drawContent(android.graphics.Canvas(bmp), 0f, 0f)
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun mixedDirectionStreamingWrapTextDoesNotRebuildDynamicLayoutEveryAppend() {
        val style = TextNodeStyle(sizePx = 28f, color = 0xFF111111.toInt())
        val node = TextNode("Hello world\nسلام دنیا", style).apply { width = LNode.WRAP }
        node.measure(maxWidth = 800, maxHeight = LNode.INFINITE)

        val probe = CountingProbe()
        activeMountProbe = probe
        try {
            var text = "Hello world\nسلام دنیا"
            repeat(20) { i ->
                text += " $i"
                node.setText(text)
                node.measure(maxWidth = 800, maxHeight = LNode.INFINITE)
            }
            assertTrue(
                probe.dynamicBuilt <= 1,
                "Mixed-direction narrow WRAP stream must not rebuild DynamicLayout on every append (dynamicBuilt=${probe.dynamicBuilt}, staticBuilt=${probe.staticBuilt})",
            )
            // Verify layout still matches a fresh TextNode.
            val fresh = TextNode(text, style).apply { width = LNode.WRAP }
            fresh.measure(maxWidth = 800, maxHeight = LNode.INFINITE)
            assertEquals(fresh.measuredWidth, node.measuredWidth)
            assertEquals(fresh.measuredHeight, node.measuredHeight)
        } finally {
            activeMountProbe = null
        }
    }

    @Test
    fun customLineHeightMatchesStaticLayoutForTrailingNewlineAndEmptyParagraphs() {
        val rng = Random(1234L)
        for (lineHeightPx in floatArrayOf(18f, 56f)) {
            val style = TextNodeStyle(sizePx = 28f, color = 0xFF111111.toInt(), lineHeightPx = lineHeightPx)
            val cases =
                listOf(
                    listOf("a", "a\n"),
                    listOf("a", "a\n", "a\n\n"),
                    listOf("a", "a\n", "a\n\n", "a\n\nb"),
                    listOf("a", "a\n\nb"),
                    listOf("a", "a\n\nb\n"),
                    listOf("\n", "\n\n", "\n\na\n\n"),
                    listOf("First line\n", "First line\n\n", "First line\n\nSecond line\n"),
                )
            for ((idx, steps) in cases.withIndex()) {
                val node = TextNode(steps[0], style).apply {
                    width = LNode.FILL
                    keepLayout = true
                }
                node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
                for (s in 1 until steps.size) {
                    val cur = steps[s]
                    node.setText(cur)
                    node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
                    val actual = assertIs<DynamicLayout>(node.currentLayout)
                    val expected = buildReferenceStaticLayout(cur, style, 360, rtl = false)
                    assertLayoutsEqual(
                        expected,
                        actual,
                        rng,
                        "lh=$lineHeightPx case=$idx step=$s text=${cur.replace("\n", "\\n")}",
                    )
                    val fresh = TextNode(cur, style).apply {
                        width = LNode.FILL
                        keepLayout = true
                    }
                    fresh.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
                    assertEquals(fresh.measuredHeight, node.measuredHeight)
                }
            }
        }
    }

    @Test
    fun plainLtrDrawMatchesLayoutWithStrikethroughSpacingAndDiscardsChunksOnTabAppend() {
        val trickyText =
            "First paragraph with strikethrough and spacing   \n\n" +
                "Soft wrap line with spaces before break    word word word word word word\n" +
                "Emoji 👨‍👩‍👧‍👦 🚀 ✨ and accents café\r\n" +
                "Trailing spaces at end   "
        val styles =
            listOf(
                TextNodeStyle(
                    sizePx = 28f,
                    color = 0xFF1A1A1A.toInt(),
                    lineHeightPx = 44f,
                    strikethrough = true,
                    letterSpacingEm = 0.08f,
                ),
                TextNodeStyle(sizePx = 28f, color = 0xFF1A1A1A.toInt(), strikethrough = true),
                TextNodeStyle(
                    sizePx = 28f,
                    color = 0xFF1A1A1A.toInt(),
                    letterSpacingEm = -0.03f,
                    lineHeightPx = 48f,
                ),
            )
        for ((si, style) in styles.withIndex()) {
            val node = TextNode("First", style).apply { width = LNode.FILL }
            node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            node.setText(trickyText)
            node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
            val dyn = assertIs<DynamicLayout>(node.currentLayout)

            val w = 380
            val h = node.measuredHeight + 20
            val bmpFast =
                android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val bmpRef =
                android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                node.drawContent(android.graphics.Canvas(bmpFast), 0f, 0f)
                dyn.paint.color = style.color
                dyn.draw(android.graphics.Canvas(bmpRef))
                val pFast = IntArray(w * h)
                val pRef = IntArray(w * h)
                bmpFast.getPixels(pFast, 0, w, 0, 0, w, h)
                bmpRef.getPixels(pRef, 0, w, 0, 0, w, h)
                assertTrue(
                    pFast.contentEquals(pRef),
                    "style $si: drawDynamicPlainLtr must match DynamicLayout.draw pixel-for-pixel",
                )
            } finally {
                bmpFast.recycle()
                bmpRef.recycle()
            }
        }

        // Verify RenderNode chunk bounds when line 31 is followed by an empty line, and that
        // appending a tab discards previously cached chunk RenderNodes immediately.
        val style = TextNodeStyle(sizePx = 28f, color = 0xFF111111.toInt(), lineHeightPx = 42f)
        val lines32 = (0 until 32).joinToString("\n") { "Line $it" } + "\n\n"
        val node = TextNode("Line 0", style).apply { width = LNode.FILL }
        node.measure(maxWidth = 500, maxHeight = LNode.INFINITE)
        node.setText(lines32)
        node.measure(maxWidth = 500, maxHeight = LNode.INFINITE)
        val dyn = assertIs<DynamicLayout>(node.currentLayout)
        val host = android.graphics.RenderNode("test-host-empty")
        fun drawHw() {
            host.setPosition(0, 0, 600, node.measuredHeight + 100)
            val c = host.beginRecording()
            try {
                node.drawContent(c, 0f, 0f)
            } finally {
                host.endRecording()
            }
        }
        try {
            drawHw()
            val expectedTop0 = dyn.getLineTop(0)
            val expectedBottom31 = dyn.getLineBottom(31)
            node.setText(lines32 + "After empty line\n" + (34..66).joinToString("\n") { "Line $it" })
            node.measure(maxWidth = 500, maxHeight = LNode.INFINITE)
            drawHw()
            assertEquals(expectedTop0, dyn.getLineTop(0))
            assertEquals(expectedBottom31, dyn.getLineBottom(31))
            assertEquals(dyn.getLineBottom(31), dyn.getLineTop(32))

            val extField = TextNode::class.java.getDeclaredField("textExt").apply { isAccessible = true }
            val ext = extField.get(node)!!
            val dynField = ext.javaClass.getDeclaredField("dynamic").apply { isAccessible = true }
            val dynState = dynField.get(ext)!!
            val chunksField = dynState.javaClass.getDeclaredField("chunks").apply { isAccessible = true }
            val chunksBefore = chunksField.get(dynState) as List<*>
            assertEquals(2, chunksBefore.size)
            val rn0 = chunksBefore[0] as android.graphics.RenderNode
            val rn1 = chunksBefore[1] as android.graphics.RenderNode
            assertEquals(dyn.getLineTop(0), rn0.top)
            assertEquals(dyn.getLineBottom(31), rn0.bottom)
            assertEquals(dyn.getLineTop(32), rn1.top)
            assertEquals(dyn.getLineBottom(63), rn1.bottom)

            node.setText(node.text.toString() + "\tindented")
            node.measure(maxWidth = 500, maxHeight = LNode.INFINITE)
            assertEquals(
                null,
                chunksField.get(dynState),
                "Appending a tab/RTL char disables plain-LTR fast draw and must discard cached chunks",
            )
        } finally {
            host.discardDisplayList()
        }
    }

    @Test
    fun mutatedNonStringCharSequenceBypassesDynamicAppendAndMatchesFreshNode() {
        val style = TextNodeStyle(sizePx = 30f, color = 0xFF111111.toInt(), lineHeightPx = 42f)
        val node = TextNode("iiiii\nsec", style).apply { width = LNode.WRAP }
        node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)

        // Promote to DynamicLayout using a mutable non-String CharSequence (StringBuilder).
        val sb = StringBuilder("iiiii\nsecond")
        node.setText(sb)
        node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
        assertIs<DynamicLayout>(node.currentLayout)
        val widthBefore = node.measuredWidth

        // Mutate the previously held StringBuilder in place (same length) so an identity/prefix
        // check against `old` alone would wrongly conclude the next value extends `dyn.base`.
        sb.replace(0, 5, "WWWWW")
        val next = StringBuilder("WWWWW\nsecond more")
        node.setText(next)
        node.measure(maxWidth = 360, maxHeight = LNode.INFINITE)

        val fresh = TextNode("WWWWW\nsecond more", style).apply { width = LNode.WRAP }
        fresh.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
        assertTrue(
            fresh.measuredWidth > widthBefore,
            "Test setup must widen line 1 (before=$widthBefore, fresh=${fresh.measuredWidth})",
        )
        assertEquals("WWWWW\nsecond more", assertNotNull(node.currentLayout).text.toString())
        assertEquals(fresh.measuredWidth, node.measuredWidth)
        assertEquals(fresh.measuredHeight, node.measuredHeight)

        val w = maxOf(node.measuredWidth, fresh.measuredWidth) + 16
        val h = maxOf(node.measuredHeight, fresh.measuredHeight) + 16
        val bmpActual =
            android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val bmpFresh =
            android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            node.drawContent(android.graphics.Canvas(bmpActual), 0f, 0f)
            fresh.drawContent(android.graphics.Canvas(bmpFresh), 0f, 0f)
            val pActual = IntArray(w * h)
            val pFresh = IntArray(w * h)
            bmpActual.getPixels(pActual, 0, w, 0, 0, w, h)
            bmpFresh.getPixels(pFresh, 0, w, 0, 0, w, h)
            assertTrue(
                pActual.contentEquals(pFresh),
                "Rendered pixels after in-place CharSequence mutation must match a fresh TextNode",
            )
        } finally {
            bmpActual.recycle()
            bmpFresh.recycle()
        }
    }

    @Test
    fun swappingOnlyMonospaceRemeasuresOnStaticAndStreamingPaths() {
        val prop = TextNodeStyle(sizePx = 28f, color = 0xFF111111.toInt(), monospace = false)
        val mono = TextNodeStyle(sizePx = 28f, color = 0xFF111111.toInt(), monospace = true)

        // 1. Static single-line fast path.
        val singleText = "iiiiiiiiiiii"
        val single = TextNode(singleText, prop).apply { width = LNode.WRAP }
        single.measure(maxWidth = 500, maxHeight = LNode.INFINITE)
        val singlePropW = single.measuredWidth
        single.setStyle(mono)
        single.measure(maxWidth = 500, maxHeight = LNode.INFINITE)
        val freshSingle = TextNode(singleText, mono).apply { width = LNode.WRAP }
        freshSingle.measure(maxWidth = 500, maxHeight = LNode.INFINITE)
        assertTrue(
            single.measuredWidth > singlePropW,
            "Static single-line width must grow when swapping to monospace ($singlePropW -> ${single.measuredWidth})",
        )
        assertEquals(freshSingle.measuredWidth, single.measuredWidth)

        // 2. Static multi-line path.
        val multiText = "iiiiiiiiiiii\niiiiiiiiiiii"
        val staticMulti = TextNode(multiText, prop).apply { width = LNode.WRAP }
        staticMulti.measure(maxWidth = 500, maxHeight = LNode.INFINITE)
        assertFalse(staticMulti.currentLayout is DynamicLayout)
        val multiPropW = staticMulti.measuredWidth
        staticMulti.setStyle(mono)
        staticMulti.measure(maxWidth = 500, maxHeight = LNode.INFINITE)
        val freshMulti = TextNode(multiText, mono).apply { width = LNode.WRAP }
        freshMulti.measure(maxWidth = 500, maxHeight = LNode.INFINITE)
        assertTrue(
            staticMulti.measuredWidth > multiPropW,
            "Static multi-line width must grow when swapping to monospace ($multiPropW -> ${staticMulti.measuredWidth})",
        )
        assertEquals(freshMulti.measuredWidth, staticMulti.measuredWidth)

        // 3. Streaming DynamicLayout path.
        val stream = TextNode("iiiiiiii\niiii", prop).apply { width = LNode.WRAP }
        stream.measure(maxWidth = 500, maxHeight = LNode.INFINITE)
        stream.setText("iiiiiiii\niiiiiiiiiiii")
        stream.measure(maxWidth = 500, maxHeight = LNode.INFINITE)
        assertIs<DynamicLayout>(stream.currentLayout)
        val streamPropW = stream.measuredWidth
        stream.setStyle(mono)
        stream.measure(maxWidth = 500, maxHeight = LNode.INFINITE)
        val freshStream = TextNode("iiiiiiii\niiiiiiiiiiii", mono).apply { width = LNode.WRAP }
        freshStream.measure(maxWidth = 500, maxHeight = LNode.INFINITE)
        assertTrue(
            stream.measuredWidth > streamPropW,
            "Streaming DynamicLayout width must grow when swapping to monospace ($streamPropW -> ${stream.measuredWidth})",
        )
        assertEquals(freshStream.measuredWidth, stream.measuredWidth)
        assertFalse(prop.sameLayoutAs(mono), "sameLayoutAs must distinguish monospace")
        assertFalse(mono.sameLayoutAs(prop), "sameLayoutAs must be symmetric for monospace")
    }

    @Test
    fun plainLtrFastDrawSkippedWhenBrushIsSetOnStaticAndDynamicPaths() {
        val text = "MMMMMM\nMMMMMM"
        val red = 0xFFFF0000.toInt()
        val green = 0xFF00AA00.toInt()
        val blue = 0xFF0000FF.toInt()
        val transparent = 0x00000000

        // Test both a SolidColor brush (where plain-LTR draw would overwrite paint.color with the
        // node's base color) and a LinearGradient brush with a transparent base color (where
        // plain-LTR draw would overwrite paint alpha with 0 and wipe out the gradient).
        val cases =
            listOf(
                Triple("solid", red, crow.ui.Brush.solid(green)),
                Triple("gradient", transparent, crow.ui.Brush.horizontalGradient(listOf(red, blue))),
            )

        for ((label, baseColor, brush) in cases) {
            val style = TextNodeStyle(sizePx = 32f, color = baseColor)

            // 1. Static plain-LTR multi-line path.
            val staticNode = TextNode(text, style).apply { width = LNode.FILL }
            staticNode.setBrush(brush)
            staticNode.measure(maxWidth = 300, maxHeight = LNode.INFINITE)
            val staticLayout = assertNotNull(staticNode.currentLayout)
            assertFalse(staticLayout is DynamicLayout)

            // 2. Dynamic plain-LTR streaming path.
            val dynNode = TextNode("MMMMMM", style).apply { width = LNode.FILL }
            dynNode.measure(maxWidth = 300, maxHeight = LNode.INFINITE)
            dynNode.setText(text)
            dynNode.setBrush(brush)
            dynNode.measure(maxWidth = 300, maxHeight = LNode.INFINITE)
            val dynLayout = assertIs<DynamicLayout>(dynNode.currentLayout)

            val w = 300
            val h = maxOf(staticNode.measuredHeight, dynNode.measuredHeight) + 16
            val bmpStatic =
                android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val bmpDyn =
                android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val bmpRef =
                android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val probe = CountingProbe()
            activeMountProbe = probe
            try {
                staticNode.drawContent(android.graphics.Canvas(bmpStatic), 0f, 0f)
                dynNode.drawContent(android.graphics.Canvas(bmpDyn), 0f, 0f)
                assertEquals(
                    0,
                    probe.dynamicLinesDrawn,
                    "$label: plain-LTR dynamic draw must not run when a Brush is set",
                )

                // Reference: Layout.draw with the same Brush applied to its paint.
                val refPaint = staticLayout.paint
                val prevColor = refPaint.color
                val prevShader = refPaint.shader
                try {
                    crow.ui.applyBrushToPaint(
                        staticNode,
                        refPaint,
                        brush,
                        staticNode.measuredWidth.toFloat(),
                        staticNode.measuredHeight.toFloat(),
                        hardwareAccelerated = false,
                    )
                    staticLayout.draw(android.graphics.Canvas(bmpRef))
                } finally {
                    refPaint.color = prevColor
                    refPaint.shader = prevShader
                }

                val pStatic = IntArray(w * h)
                val pDyn = IntArray(w * h)
                val pRef = IntArray(w * h)
                bmpStatic.getPixels(pStatic, 0, w, 0, 0, w, h)
                bmpDyn.getPixels(pDyn, 0, w, 0, 0, w, h)
                bmpRef.getPixels(pRef, 0, w, 0, 0, w, h)
                assertTrue(
                    pRef.any { (it ushr 24) >= 180 },
                    "$label: reference Layout.draw must paint opaque glyph pixels",
                )
                assertTrue(
                    pStatic.contentEquals(pRef),
                    "$label: static plain-LTR with Brush must match Layout.draw pixel-for-pixel",
                )
                assertTrue(
                    pDyn.contentEquals(pRef),
                    "$label: dynamic plain-LTR with Brush must match Layout.draw pixel-for-pixel (dynLayout=$dynLayout)",
                )
            } finally {
                activeMountProbe = null
                bmpStatic.recycle()
                bmpDyn.recycle()
                bmpRef.recycle()
            }
        }
    }
}
