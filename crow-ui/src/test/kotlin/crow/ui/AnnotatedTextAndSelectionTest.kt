@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui

import android.os.SystemClock
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.UnderlineSpan
import android.view.MotionEvent
import android.view.ViewConfiguration
import crow.runtime.TextRange
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.node.contentInsetLeft
import crow.ui.node.contentInsetTop
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unit and headless tests for [AnnotatedText], [buildAnnotatedText], [Text] with clickable links,
 * [TextSelectionState], and [SelectableText].
 */
@RunWith(RobolectricTestRunner::class)
class AnnotatedTextAndSelectionTest {
    @Test
    fun baselineShiftRaisesSuperscriptsLowersSubscriptsAndNestedShiftsAddUp() {
        val annotated = buildAnnotatedText {
            append("e")
            withStyle(SpanStyle(fontSizeSp = 10f, baselineShift = BaselineShift.Superscript)) {
                append("x")
                withStyle(SpanStyle(baselineShift = BaselineShift.Superscript)) { append("2") }
            }
            withStyle(SpanStyle(baselineShift = BaselineShift.Subscript)) { append("i") }
            withStyle(SpanStyle(baselineShift = BaselineShift(0f))) { append(" ") }
        }
        val spanned = annotated.toSpanned(scaledDensity = 2f)
        val shifts = spanned.getSpans(0, spanned.length, BaselineShiftSpan::class.java)
        assertEquals(3, shifts.size, "A zero shift adds no span")

        fun shiftAt(offset: Int): Int {
            val tp = TextPaint().apply { textSize = 40f }
            for (span in spanned.getSpans(offset, offset + 1, android.text.style.MetricAffectingSpan::class.java)) {
                span.updateMeasureState(tp)
            }
            return tp.baselineShift
        }
        val sup = shiftAt(1)
        val nested = shiftAt(2)
        val sub = shiftAt(3)
        assertTrue(sup < 0, "A superscript is raised (negative shift), got $sup")
        assertTrue(nested < sup, "A superscript inside a superscript climbs further: $nested vs $sup")
        assertTrue(sub > 0, "A subscript is lowered (positive shift), got $sub")
        assertEquals(0, shiftAt(0), "Unstyled text stays on the baseline")
        // The shift is half of the span's own (20px) ascent, not the 40px base paint's.
        val ownAscent = TextPaint().apply { textSize = 20f }.ascent()
        assertEquals(kotlin.math.ceil(ownAscent * 0.5f).toInt(), sup)
    }

    @Test
    fun fontSizeScaleIsRelativeToTheSurroundingSizeAndNestedScalesMultiply() {
        val annotated = buildAnnotatedText {
            append("a")
            withStyle(SpanStyle(fontSizeScale = 0.5f, baselineShift = BaselineShift.Superscript)) {
                append("b")
                withStyle(SpanStyle(fontSizeScale = 0.5f)) { append("c") }
            }
            withStyle(SpanStyle(fontSizeScale = 1f)) { append("d") }
        }
        val spanned = annotated.toSpanned(scaledDensity = 2f)
        assertEquals(2, spanned.getSpans(0, spanned.length, android.text.style.RelativeSizeSpan::class.java).size)

        fun paintAt(offset: Int): TextPaint {
            val tp = TextPaint().apply { textSize = 40f }
            for (span in spanned.getSpans(offset, offset + 1, android.text.style.MetricAffectingSpan::class.java)) {
                span.updateMeasureState(tp)
            }
            return tp
        }
        assertEquals(40f, paintAt(0).textSize)
        assertEquals(20f, paintAt(1).textSize)
        assertEquals(10f, paintAt(2).textSize)
        assertEquals(40f, paintAt(3).textSize)
        // The shift uses the scaled (20px) ascent.
        val ownAscent = TextPaint().apply { textSize = 20f }.ascent()
        assertEquals(kotlin.math.ceil(ownAscent * 0.5f).toInt(), paintAt(1).baselineShift)
    }


    private fun findTextNode(root: LNode): TextNode {
        if (root is TextNode) return root
        for (child in root.children.orEmpty()) {
            val found = runCatching { findTextNode(child) }.getOrNull()
            if (found != null) return found
        }
        error("No TextNode found in tree")
    }

    @Test
    fun buildAnnotatedTextBuildsNestedStylesAnnotationsAndSpans() {
        val red = 0xFFFF0000.toInt()
        val yellow = 0xFFFFFF00.toInt()
        val blue = 0xFF0000FF.toInt()

        val annotated = buildAnnotatedText {
            append("Hello ")
            withStyle(SpanStyle(color = red, fontWeight = FontWeight.Bold, underline = true)) {
                append("World")
            }
            append(" — visit ")
            withLink(
                url = "https://crow.dev",
                style =
                    SpanStyle(
                        color = blue,
                        underline = true,
                        background = yellow,
                        fontSizeSp = 18f,
                    ),
            ) {
                append("Crow")
            }
            append(" ")
            withStyle(SpanStyle(italic = true, strikethrough = true)) {
                append("old")
            }
        }

        assertEquals("Hello World — visit Crow old", annotated.text)
        assertEquals(3, annotated.spanStyles.size)
        assertEquals(1, annotated.annotations.size)

        // Link lookup at "Crow" (indices 20..24)
        assertNull(annotated.linkAt(0))
        assertEquals("https://crow.dev", annotated.linkAt(20))
        assertEquals("https://crow.dev", annotated.linkAt(23))
        assertNull(annotated.linkAt(24))

        val spanned = annotated.toSpanned(scaledDensity = 2f)
        val fgSpans = spanned.getSpans(0, spanned.length, ForegroundColorSpan::class.java)
        assertEquals(2, fgSpans.size)
        assertEquals(red, fgSpans[0].foregroundColor)
        assertEquals(blue, fgSpans[1].foregroundColor)

        val bgSpans = spanned.getSpans(0, spanned.length, BackgroundColorSpan::class.java)
        assertEquals(1, bgSpans.size)
        assertEquals(yellow, bgSpans[0].backgroundColor)

        val sizeSpans = spanned.getSpans(0, spanned.length, AbsoluteSizeSpan::class.java)
        assertEquals(1, sizeSpans.size)
        assertEquals(36, sizeSpans[0].size)

        val typefaceSpans = spanned.getSpans(0, spanned.length, SpanTypefaceMetricSpan::class.java)
        assertEquals(2, typefaceSpans.size)

        // Nested italic inside bold must preserve both bold weight and italic style.
        val tp = TextPaint()
        typefaceSpans[0].updateDrawState(tp) // bold
        typefaceSpans[1].updateDrawState(tp) // italic
        assertTrue(tp.typeface.isBold, "Nested italic span must not clobber inherited bold weight")
        assertTrue(tp.typeface.isItalic, "Nested italic span must apply italic style")

        assertEquals(2, spanned.getSpans(0, spanned.length, UnderlineSpan::class.java).size)
        assertEquals(1, spanned.getSpans(0, spanned.length, StrikethroughSpan::class.java).size)
    }

    @Test
    fun textWithAnnotatedTextUpdatesLiveDispatchesLinkClicksAndDoesNotLeak() {
        val labelSig = signal("Docs")
        var mounts = 0
        val clicks = ArrayList<Pair<String, String>>()

        headless(widthDp = 320, heightDp = 200, density = 1f) {
                mounts++
                val doc by {
                    buildAnnotatedText {
                        append("Read ")
                        withLink("https://crow.dev/docs") {
                            append(labelSig.value)
                        }
                    }
                }
                Box(Modifier.fillMaxSize()) {
                    Text(
                        text = doc,
                        fontSize = 18.sp,
                        onLinkClick = { tag, value -> clicks += tag to value },
                    )
                }
            }
            .use { app ->
                app.settle()
                assertEquals(1, mounts)
                val textNode = findTextNode(app.root)
                assertEquals("Read Docs", textNode.text.toString())

                // Tap directly on the "Docs" span using its laid-out caret midpoint.
                val linkStartX = textNode.caretX(5)
                val linkEndX = textNode.caretX(9)
                val midX = (linkStartX + linkEndX) * 0.5f
                val midY = (textNode.lineTop(0) + textNode.lineBottom(0)) * 0.5f
                app.tap(midX, midY)
                assertEquals(listOf(AnnotatedText.LINK_TAG to "https://crow.dev/docs"), clicks)

                // Tap on non-link "Read" text: must not trigger onLinkClick.
                val nonLinkMidX = (textNode.caretX(0) + textNode.caretX(4)) * 0.5f
                app.tap(nonLinkMidX, midY)
                assertEquals(1, clicks.size)

                // Live update changes spanned text in place without remounting.
                labelSig.value = "Guide"
                app.settle()
                assertEquals(1, mounts)
                assertEquals("Read Guide", textNode.text.toString())
            }

        assertEquals(
            0,
            subscriberCount(labelSig),
            "AnnotatedText reactive binding must not leak subscribers",
        )
    }

    @Test
    fun textSelectionStateWordSelectionClampingAndClear() {
        val state = TextSelectionState()
        state.bindText("Hello Crow_UI world!")

        assertFalse(state.hasSelection)
        assertEquals("", state.selectedText.value)

        state.selectWordAt(7) // inside "Crow_UI"
        assertTrue(state.hasSelection)
        assertEquals("Crow_UI", state.selectedText.value)
        assertEquals(TextRange(6, 13), state.range.value)

        state.selectAll()
        assertEquals("Hello Crow_UI world!", state.selectedText.value)

        // Shrinking text clamps active selection safely.
        state.bindText("Hi")
        assertEquals("Hi", state.selectedText.value)

        state.clear()
        assertFalse(state.hasSelection)
        assertNull(state.range.value)
        assertEquals("", state.selectedText.value)
    }

    @Test
    fun selectableTextLongPressSelectsWordAndTapClearsSelection() {
        val textSig = signal("Alpha Beta Gamma")
        val state = TextSelectionState()
        val selectionEvents = ArrayList<String>()

        headless(widthDp = 320, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    SelectableText(
                        text = textSig.value,
                        state = state,
                        style = TextStyle(fontSizeSp = 18f),
                        onSelectionChange = { selectionEvents += it },
                    )
                }
            }
            .use { app ->
                app.settle()
                val textNode = findTextNode(app.root)
                val betaX = (textNode.caretX(6) + textNode.caretX(10)) * 0.5f
                val betaY = (textNode.lineTop(0) + textNode.lineBottom(0)) * 0.5f

                // Dispatch a long-press over "Beta".
                val t0 = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, betaX, betaY, 0)
                app.host.dispatchTouchEvent(down)
                down.recycle()
                val holdMs = ViewConfiguration.getLongPressTimeout().toLong() + 100L
                app.frame(dtMillis = holdMs)
                org.robolectric.shadows.ShadowLooper.idleMainLooper(
                    holdMs,
                    java.util.concurrent.TimeUnit.MILLISECONDS,
                )
                val up = MotionEvent.obtain(t0, t0 + holdMs, MotionEvent.ACTION_UP, betaX, betaY, 0)
                app.host.dispatchTouchEvent(up)
                up.recycle()
                app.settle()

                assertTrue(
                    state.hasSelection,
                    "Long press should select the word under the pointer",
                )
                assertEquals("Beta", state.selectedText.value)
                assertEquals(listOf("Beta"), selectionEvents)

                // Tapping again clears the selection without requesting layout.
                app.tap(betaX, betaY)
                assertFalse(state.hasSelection)
                assertEquals(listOf("Beta", ""), selectionEvents)
            }

        assertEquals(
            0,
            subscriberCount(textSig),
            "SelectableText must not leak subscribers on unmount",
        )
    }

    @Test
    fun paddedLinkHitTestingAndMultilineSelectionRectsWorkAccurately() {
        val clicks = ArrayList<String>()
        val state = TextSelectionState()

        headless(widthDp = 160, heightDp = 240, density = 1f) {
                Column(Modifier.fillMaxSize()) {
                    Text(
                        text =
                            buildAnnotatedText {
                                append("See ")
                                withLink("https://crow.dev/pad") { append("Crow") }
                            },
                        modifier = Modifier.padding(24.dp),
                        fontSize = 18.sp,
                        onLinkClick = { _, url -> clicks += url },
                    )
                    SelectableText(
                        text = "First line wraps cleanly across multiple lines for selection",
                        state = state,
                        modifier = Modifier.width(120.dp).padding(12.dp),
                        style = TextStyle(fontSizeSp = 16f),
                        copyOnLongPress = true,
                    )
                }
            }
            .use { app ->
                app.settle()
                val col = app.root.children!!.single()
                val linkTextNode = col.children!![0] as TextNode
                val selectTextNode = col.children!![1] as TextNode

                // Tap near the right edge of the last character 'w' in "Crow" inside the
                // 24dp-padded Text.
                val linkRightEdgeX = linkTextNode.contentInsetLeft + linkTextNode.caretX(8) - 1f
                val linkMidY =
                    linkTextNode.contentInsetTop +
                        (linkTextNode.lineTop(0) + linkTextNode.lineBottom(0)) * 0.5f
                app.tap(linkRightEdgeX, linkMidY)
                assertEquals(
                    listOf("https://crow.dev/pad"),
                    clicks,
                    "Right half of final link glyph inside padded Text must hit link",
                )

                // Multi-line selection across lines must emit non-empty rects on every covered
                // line.
                state.selectAll()
                val rects = ArrayList<FloatArray>()
                selectTextNode.forEachSelectionLineRect(0, selectTextNode.text.length) { l, t, r, b
                    ->
                    rects += floatArrayOf(l, t, r, b)
                }
                assertTrue(
                    rects.size >= 2,
                    "Expected multi-line selection to produce >= 2 line rects, got ${rects.size}",
                )
                for (r in rects) {
                    assertTrue(
                        r[2] > r[0] && r[3] > r[1],
                        "Each selection rect must have positive width and height",
                    )
                }
            }
    }
}
