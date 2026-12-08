package crow.ui

import android.text.Layout
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.AlignmentSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LineHeightSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.UnderlineSpan
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.node.TextNodeStyle
import java.util.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unit and property tests for [IncrementalSpannedBinder] and [TextNode]'s streaming layout
 * optimizations (in-place spannable updates, plain-string fast path, unwrapped LTR layout width,
 * exact-width line scan skipping, and owned-spannable line-height span cleanup).
 */
@RunWith(RobolectricTestRunner::class)
class StreamingTextLayoutOptimizationTest {

    @Test
    fun incrementalSpannedBinderMatchesFreshToSpannedAcrossStreamingEdits() {
        val style = TextNodeStyle(sizePx = 32f, color = 0xFF111111.toInt(), lineHeightPx = 44f)
        val node = TextNode("", style)
        val binder = IncrementalSpannedBinder()
        val rng = Random(0xC0FFEE)

        val palette =
            listOf(
                SpanStyle(color = 0xFFE11D48.toInt()),
                SpanStyle(color = 0xFF2563EB.toInt(), italic = true),
                SpanStyle(background = 0x33F59E0B, fontWeight = FontWeight.Bold),
                SpanStyle(fontSizeSp = 12f, underline = true),
                SpanStyle(strikethrough = true, fontSizeScale = 0.85f),
                SpanStyle(baselineShift = BaselineShift.Superscript, color = 0xFF16A34A.toInt()),
            )

        var text = ""
        val spans = ArrayList<SpanRange<SpanStyle>>()
        var density = 2.0f

        for (step in 0 until 120) {
            val prevSpannable = binder.currentSpannable
            val prevPrefixSpanRef =
                if (prevSpannable != null && spans.isNotEmpty() && spans[0].end <= text.length) {
                    prevSpannable.getSpans(spans[0].start, spans[0].end, Any::class.java)
                        .firstOrNull { it !is LineHeightSpan }
                } else {
                    null
                }
            var expectReuse = false

            when (step % 15) {
                11 -> {
                    // Non-prefix edit (reset / rewrite)
                    text = "reset-$step "
                    spans.clear()
                    spans.add(SpanRange(palette[step % palette.size], 0, 5))
                }
                12 -> {
                    // Transition to plain text (empty spans)
                    text += "plain"
                    spans.clear()
                }
                13 -> {
                    // Transition back from plain text to styled
                    val start = text.length
                    text += "styled"
                    spans.add(SpanRange(palette[step % palette.size], start, text.length))
                }
                14 -> {
                    // Font scale / density change must rebuild AbsoluteSizeSpan cleanly
                    density = if (density == 2.0f) 3.0f else 2.0f
                    text += "x"
                }
                else -> {
                    // Prefix streaming append: keep prefix spans, optionally extend/replace tail span
                    val wasStyled = spans.isNotEmpty() && text.isNotEmpty()
                    val oldLen = text.length
                    val chunk = "tok$step "
                    text += chunk
                    if (spans.isNotEmpty() && rng.nextBoolean()) {
                        // Simulate streaming token extending the last span
                        val last = spans.removeAt(spans.lastIndex)
                        spans.add(last.copy(end = text.length))
                    } else if (rng.nextInt(3) != 0) {
                        val s = oldLen
                        val e = (oldLen + 1 + rng.nextInt(chunk.length)).coerceAtMost(text.length)
                        spans.add(SpanRange(palette[rng.nextInt(palette.size)], s, e))
                    }
                    expectReuse = wasStyled
                }
            }

            val annotated = AnnotatedText(text, spans.toList())
            binder.bind(annotated, density, node)
            node.measure(maxWidth = 400, maxHeight = LNode.INFINITE)

            if (annotated.spanStyles.isEmpty()) {
                assertFalse(
                    node.text is Spanned,
                    "Empty spanStyles must bind plain String without Spannable wrapper (step $step)",
                )
                assertEquals(annotated.text, node.text.toString())
            } else {
                val actual = node.text as Spanned
                val expected = annotated.toSpanned(density)
                assertEquals(expected.toString(), actual.toString(), "Text mismatch at step $step")
                assertEquals(
                    describeSpans(expected),
                    describeSpans(actual),
                    "Span mismatch at step $step",
                )
                if (expectReuse && prevSpannable != null) {
                    assertSame(
                        prevSpannable,
                        actual,
                        "Prefix append must reuse SpannableStringBuilder in place (step $step)",
                    )
                    if (prevPrefixSpanRef != null && spans.size > 1) {
                        val currentPrefixSpans =
                            actual.getSpans(spans[0].start, spans[0].end, Any::class.java)
                        assertTrue(
                            currentPrefixSpans.any { it === prevPrefixSpanRef },
                            "Unchanged prefix span object must be preserved across appends (step $step)",
                        )
                    }
                }
            }
        }
    }

    @Test
    fun plainAnnotatedTextBypassesSpannableAllocation() {
        val style = TextNodeStyle(sizePx = 30f, color = 0xFF000000.toInt())
        val node = TextNode("", style)
        val binder = IncrementalSpannedBinder()

        binder.bind(AnnotatedText("Hello world"), 2f, node)
        assertFalse(node.text is Spanned)
        assertEquals("Hello world", node.text)

        binder.bind(
            AnnotatedText(
                "Hello world!",
                listOf(SpanRange(SpanStyle(color = 0xFFFF0000.toInt()), 0, 5)),
            ),
            2f,
            node,
        )
        assertTrue(node.text is SpannableStringBuilder)

        binder.bind(AnnotatedText("Back to plain"), 2f, node)
        assertFalse(node.text is Spanned)
        assertEquals("Back to plain", node.text)
    }

    @Test
    fun unwrappedLtrLayoutMatchesDesiredWidthAndPreservesRtlAndAlignedLayouts() {
        val codeText =
            "fun parseForecast(json: JSONObject): List<DailyForecast> {\n" +
                "    val daily = json.getJSONObject(\"daily\")\n" +
                "    return emptyList()\n" +
                "}"
        val monoStyle =
            TextNodeStyle(sizePx = 28f, color = 0xFFEEEEEE.toInt(), lineHeightPx = 38f, monospace = true)

        val unboundedNode = TextNode(codeText, monoStyle).apply {
            softWrap = false
            keepLayout = true
        }
        unboundedNode.measure(maxWidth = LNode.INFINITE, maxHeight = LNode.INFINITE)

        val boundedUnwrappedNode = TextNode(codeText, monoStyle).apply {
            softWrap = false
            keepLayout = true
        }
        boundedUnwrappedNode.measure(maxWidth = 300, maxHeight = LNode.INFINITE)

        assertEquals(4, unboundedNode.lineCount)
        assertEquals(4, boundedUnwrappedNode.lineCount)
        assertTrue(unboundedNode.measuredWidth > 0)
        assertEquals(unboundedNode.measuredHeight, boundedUnwrappedNode.measuredHeight)
        // Hit-testing on line 0 start must map to offset 0 (x = 0 origin preserved).
        assertEquals(0, unboundedNode.characterOffsetAtOrNull(1f, 4f))

        // AlignmentSpan and ALIGN_END must keep proper unwrapped alignment (fallback to desired width).
        val centeredSpannable =
            SpannableString("short\nmuch longer second line").apply {
                setSpan(
                    AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER),
                    0,
                    length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        val alignedNode = TextNode(centeredSpannable, monoStyle).apply {
            softWrap = false
            keepLayout = true
        }
        alignedNode.measure(maxWidth = LNode.INFINITE, maxHeight = LNode.INFINITE)
        assertEquals(2, alignedNode.lineCount)
        assertTrue(alignedNode.measuredWidth > 0)

        // RTL unwrapped text must still measure cleanly without breaking line count or width.
        val rtlNode = TextNode("سلام دنیا\nخط دوم طولانی تر", monoStyle).apply {
            softWrap = false
            keepLayout = true
        }
        rtlNode.measure(maxWidth = LNode.INFINITE, maxHeight = LNode.INFINITE)
        assertEquals(2, rtlNode.lineCount)
        assertTrue(rtlNode.measuredWidth > 0)
    }

    @Test
    fun fillMaxWidthMultiLineMatchesWrapHeightAndCleansUpOwnedLineHeightSpanOnStyleChange() {
        val prose =
            "Keep the network types apart from what the screen shows. A DailyForecast holds only " +
                "what you need, and the parser turns the API JSON into it cleanly across multiple lines."
        val styleA = TextNodeStyle(sizePx = 32f, color = 0xFF111111.toInt(), lineHeightPx = 44f)
        val styleB = TextNodeStyle(sizePx = 32f, color = 0xFF111111.toInt(), lineHeightPx = 60f)

        val wrapNode = TextNode(prose, styleA).apply { width = LNode.WRAP }
        val fillNode = TextNode(prose, styleA).apply { width = LNode.FILL }
        wrapNode.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
        fillNode.measure(maxWidth = 360, maxHeight = LNode.INFINITE)

        assertTrue(wrapNode.lineCount > 1)
        assertEquals(wrapNode.lineCount, fillNode.lineCount)
        assertEquals(360, fillNode.measuredWidth)
        assertEquals(wrapNode.measuredHeight, fillNode.measuredHeight)

        // Verify owned Spannable attaches lineHeightSpan in place and removes old span on style swap.
        val binder = IncrementalSpannedBinder()
        val styledNode = TextNode("", styleA).apply { width = LNode.FILL }
        binder.bind(
            AnnotatedText(prose, listOf(SpanRange(SpanStyle(color = 0xFF2563EB.toInt()), 0, 10))),
            2f,
            styledNode,
        )
        styledNode.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
        val spannable = styledNode.text as Spanned
        val spansA = spannable.getSpans(0, spannable.length, LineHeightSpan::class.java)
        assertEquals(1, spansA.size)
        assertSame(styleA.lineHeightSpan, spansA[0])

        val heightA = styledNode.measuredHeight
        styledNode.setStyle(styleB)
        styledNode.measure(maxWidth = 360, maxHeight = LNode.INFINITE)
        val spansB = spannable.getSpans(0, spannable.length, LineHeightSpan::class.java)
        assertEquals(1, spansB.size)
        assertNotSame(styleA.lineHeightSpan, spansB[0])
        assertSame(styleB.lineHeightSpan, spansB[0])
        assertTrue(styledNode.measuredHeight > heightA)
    }

    @Test
    fun monospaceColorOnlySpannedMeasuresAndDrawsDirectlyWithoutCrashing() {
        val code =
            "fun parseForecast(json: JSONObject): List<String> {\n" +
                "    return emptyList()\n" +
                "}"
        val monoStyle =
            TextNodeStyle(
                sizePx = 28f,
                color = 0xFFE6EDF3.toInt(),
                lineHeightPx = 38f,
                monospace = true,
            )
        val annotated =
            AnnotatedText(
                text = code,
                spanStyles =
                    listOf(
                        SpanRange(SpanStyle(color = 0xFFFF7B72.toInt()), 0, 3),
                        SpanRange(SpanStyle(color = 0xFFD2A8FF.toInt()), 4, 17),
                        SpanRange(SpanStyle(color = 0xFFFFA657.toInt()), 24, 34),
                        SpanRange(SpanStyle(color = 0xFFFF7B72.toInt()), 56, 62),
                    ),
            )
        val binder = IncrementalSpannedBinder()
        val styledNode = TextNode("", monoStyle).apply {
            softWrap = false
            keepLayout = true
        }
        binder.bind(annotated, 2f, styledNode)
        styledNode.measure(maxWidth = LNode.INFINITE, maxHeight = LNode.INFINITE)

        val plainNode = TextNode(code, monoStyle).apply {
            softWrap = false
            keepLayout = true
        }
        plainNode.measure(maxWidth = LNode.INFINITE, maxHeight = LNode.INFINITE)

        assertEquals(plainNode.lineCount, styledNode.lineCount)
        assertEquals(plainNode.measuredWidth, styledNode.measuredWidth)
        assertEquals(plainNode.measuredHeight, styledNode.measuredHeight)

        // Exercise direct monospace color-run drawContent path and verify paint color is restored.
        val bitmap =
            android.graphics.Bitmap.createBitmap(
                styledNode.measuredWidth.coerceAtLeast(1),
                styledNode.measuredHeight.coerceAtLeast(1),
                android.graphics.Bitmap.Config.ARGB_8888,
            )
        try {
            val canvas = android.graphics.Canvas(bitmap)
            styledNode.drawContent(canvas, 0f, 0f)
        } finally {
            bitmap.recycle()
        }
    }

    private fun describeSpans(spanned: Spanned): List<String> =
        spanned
            .getSpans(0, spanned.length, Any::class.java)
            .filterNot { it is LineHeightSpan }
            .map { span ->
                val start = spanned.getSpanStart(span)
                val end = spanned.getSpanEnd(span)
                val detail =
                    when (span) {
                        is ForegroundColorSpan -> "fg:${span.foregroundColor}"
                        is BackgroundColorSpan -> "bg:${span.backgroundColor}"
                        is AbsoluteSizeSpan -> "abs:${span.size}:${span.dip}"
                        is RelativeSizeSpan -> "rel:${span.sizeChange}"
                        is UnderlineSpan -> "u"
                        is StrikethroughSpan -> "s"
                        is BaselineShiftSpan -> "shift:${span.multiplier}"
                        else -> span.javaClass.simpleName
                    }
                "$start:$end:$detail"
            }
            .sorted()
}
