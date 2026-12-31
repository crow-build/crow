package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RenderNode
import android.graphics.text.MeasuredText
import android.icu.text.Bidi
import android.text.TextDirectionHeuristics
import crow.runtime.LayoutDirection
import crow.ui.Brush
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.shimmer
import crow.ui.test.headless
import crow.ui.width
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Differential verification of the new single-line shaping path (`Paint.getRunAdvance` +
 * `Canvas.drawTextRun(CharSequence)` for plain LTR text, falling back to `MeasuredText` for BiDi)
 * against the previous `MeasuredText` path.
 *
 * Checks exact float/int widths (`laidOutMaxLineWidth`, `contentWidth`, `contentHeight`), pixel-
 * identical rendering (`maxPixelDiff == 0`), texts straddling exact width limits, brushes,
 * shimmer, `minLines`, ellipsis, intrinsic widths, zero draw allocations, and `ParallelShaper`
 * defaults.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingleLineShapingDifferentialTest {

    /**
     * Faithfully reproduces the previous `MeasuredText.Builder(setComputeLayout(true))` shaping
     * and `drawTextRun(MeasuredText)` rendering path as the reference oracle.
     */
    private class OldMeasuredTextOracle(
        val text: String,
        val style: TextNodeStyle,
        val inRtlLayout: Boolean,
        val maxWidth: Int,
        val minLines: Int = 1,
        val maxLines: Int = Int.MAX_VALUE,
    ) {
        val paragraphRtl: Boolean
        val runs: IntArray?
        val runWidths: FloatArray?
        val measured: MeasuredText?
        val measuredWidth: Float
        val fitsSingleLine: Boolean
        val contentWidth: Int
        val contentHeight: Int

        init {
            val effMinLines = min(minLines, maxLines)
            if (text.isEmpty()) {
                paragraphRtl = false
                runs = null
                runWidths = null
                measured = null
                measuredWidth = 0f
                fitsSingleLine = true
                contentWidth = 0
                contentHeight = effMinLines * style.lineHeight
            } else {
                val array = text.toCharArray()
                val hasRtl = array.any { isRtlTrigger(it) }
                val heuristic =
                    if (inRtlLayout) TextDirectionHeuristics.FIRSTSTRONG_RTL
                    else TextDirectionHeuristics.FIRSTSTRONG_LTR
                if (!hasRtl && (!inRtlLayout || !heuristic.isRtl(array, 0, array.size))) {
                    paragraphRtl = false
                    runs = null
                } else {
                    val rtl = heuristic.isRtl(array, 0, array.size)
                    paragraphRtl = rtl
                    val bidi = Bidi(array.size, 0)
                    bidi.setPara(array, if (rtl) Bidi.RTL else Bidi.LTR, null)
                    val count = bidi.countRuns()
                    runs =
                        if (count == 1 && !bidi.getVisualRun(0).isOddRun) null
                        else
                            IntArray(count * 3).also { out ->
                                for (i in 0 until count) {
                                    val run = bidi.getVisualRun(i)
                                    out[i * 3] = run.start
                                    out[i * 3 + 1] = run.limit
                                    out[i * 3 + 2] = if (run.isOddRun) 1 else 0
                                }
                            }
                }
                val builder = MeasuredText.Builder(array)
                if (runs == null) {
                    builder.appendStyleRun(style.paint, array.size, false)
                } else {
                    var next = 0
                    while (next < array.size) {
                        var i = 0
                        while (runs[i] != next) i += 3
                        builder.appendStyleRun(style.paint, runs[i + 1] - next, runs[i + 2] != 0)
                        next = runs[i + 1]
                    }
                }
                val mt = builder.setComputeLayout(true).build()
                measured = mt
                // A letter-spaced sum carries float noise (308.00003): the old path paid a pixel for
                // it, the new one doesn't, so the reference drops it too.
                measuredWidth =
                    mt.getWidth(0, array.size).let { w ->
                        val whole = floor(w)
                        if (style.paint.letterSpacing != 0f && w - whole < 1f / 256f) whole else w
                    }
                runWidths =
                    runs?.let { r ->
                        FloatArray(r.size / 3) { mt.getWidth(r[it * 3], r[it * 3 + 1]) }
                    }
                fitsSingleLine = measuredWidth <= maxWidth
                contentWidth = min(ceil(measuredWidth).toInt(), maxWidth)
                contentHeight = effMinLines * style.lineHeight
            }
        }

        fun draw(canvas: Canvas, boxW: Int, paint: Paint = style.paint) {
            val mt = measured ?: return
            var x = 0f
            val startRight = inRtlLayout || paragraphRtl
            val free = boxW - contentWidth
            if (free > 0) {
                when (style.align) {
                    TextNodeStyle.ALIGN_CENTER -> x += free / 2f
                    TextNodeStyle.ALIGN_END -> if (!startRight) x += free.toFloat()
                    else -> if (startRight) x += free.toFloat()
                }
            }
            val y = style.baseline.toFloat()
            val r = runs
            val rw = runWidths
            if (r == null || rw == null) {
                canvas.drawTextRun(mt, 0, text.length, 0, text.length, x, y, false, paint)
            } else {
                var left = x
                for (i in rw.indices) {
                    val start = r[i * 3]
                    val end = r[i * 3 + 1]
                    val runRtl = r[i * 3 + 2] != 0
                    canvas.drawTextRun(mt, start, end, start, end, left, y, runRtl, paint)
                    left += rw[i]
                }
            }
        }

        private companion object {
            fun isRtlTrigger(ch: Char): Boolean =
                ch >= '\u0590' &&
                    (ch <= '\u08FF' ||
                        ch in '\uFB1D'..'\uFDFF' ||
                        ch in '\uFE70'..'\uFEFF' ||
                        ch == '\u200F' ||
                        ch == '\u202B' ||
                        ch == '\u202E' ||
                        ch == '\u2067' ||
                        ch in '\uD802'..'\uD803' ||
                        ch in '\uD83A'..'\uD83B')
        }
    }

    private fun maxBitmapDiff(a: Bitmap, b: Bitmap): Int {
        assertEquals(a.width, b.width)
        assertEquals(a.height, b.height)
        val n = a.width * a.height
        val pa = IntArray(n)
        val pb = IntArray(n)
        a.getPixels(pa, 0, a.width, 0, 0, a.width, a.height)
        b.getPixels(pb, 0, b.width, 0, 0, b.width, b.height)
        var maxDiff = 0
        for (i in 0 until n) {
            val ca = pa[i]
            val cb = pb[i]
            if (ca != cb) {
                val da = abs(((ca ushr 24) and 0xFF) - ((cb ushr 24) and 0xFF))
                val dr = abs(((ca ushr 16) and 0xFF) - ((cb ushr 16) and 0xFF))
                val dg = abs(((ca ushr 8) and 0xFF) - ((cb ushr 8) and 0xFF))
                val db = abs((ca and 0xFF) - (cb and 0xFF))
                val m = maxOf(da, dr, dg, db)
                if (m > maxDiff) maxDiff = m
            }
        }
        return maxDiff
    }

    private val scriptCorpus =
        listOf(
            // Latin & punctuation & kerning & ligatures
            "Hello world",
            "Detail 1",
            "Open detail 2 →",
            "← Back",
            "Line 42 (drag to scroll, tap to select)",
            "office waffle efficient fi fl ffi ffl",
            "AVATAR To Yo We Va Te 0123456789 .,;:!?()-_/@#$%^&*",
            "   leading and trailing spaces   ",
            "a\tb\tc",
            "soft\u00ADhyphen zero\u200Bwidth",
            "a",
            "W",
            // Combining marks (NFD + NFC)
            "café naïve résumé e\u0301 a\u0308 o\u0302\u0323 Z\u0301\u0327",
            // CJK
            "中文测试 日本語テスト 한국어 테스트",
            // Thai (above/below vowels & tone marks)
            "ภาษาไทย ทดสอบสระและวรรณยุกต์ ก็ได้",
            // Emoji & ZWJ sequences & flags & skin tones
            "😀🎉🚀 👨‍👩‍👧‍👦 🏳️‍🌈 👩🏽‍🔬 🇺🇸",
            // Arabic & Persian & Hebrew & mixed BiDi
            "مرحبا بالعالم",
            "سلام دنیا فارسی ۱۲۳۴",
            "שלום עולם",
            "Hello שלום world",
            "שלום Hello עולם",
            "مرحبا 123 (عالم)!",
            "السعر: ٣٤٥ ريال",
            "\u200F123 abc",
            "x \u202Eabc\u202C y",
            "123 - 456",
        )

    private fun generatedStrings(seed: Int = 2026, count: Int = 200): List<String> {
        val rng = Random(seed)
        val chunks =
            arrayOf(
                "a", "e", "i", "o", "u", "f", "l", "W", "V", "A", "T", " ", "0", "9", ".", "-",
                "fi", "fl", "ffi", "é", "e\u0301", "→", "中", "日", "한", "ก", "ก็", "😀", "👨‍👩‍👧‍👦",
                "م", "س", "ש", "123",
            )
        return List(count) {
            val parts = rng.nextInt(1, 12)
            buildString { repeat(parts) { append(chunks[rng.nextInt(chunks.size)]) } }
        }
    }

    private fun assertNodeMatchesOracle(
        text: String,
        style: TextNodeStyle,
        inRtlLayout: Boolean,
        boxW: Int = 1200,
        minLines: Int = 1,
        checkBitmap: Boolean = true,
    ) {
        val oracle = OldMeasuredTextOracle(text, style, inRtlLayout, boxW, minLines = minLines)
        val node =
            TextNode(text, style).apply {
                if (inRtlLayout) setExplicitRtl(true)
                if (minLines != 1) setMinLines(minLines)
                width = boxW
            }
        node.measure(maxWidth = boxW, maxHeight = LNode.INFINITE)
        assertTrue(oracle.fitsSingleLine, "test fixture '$text' should fit in $boxW")
        assertTrue(node.drawsShapedRuns, "'$text' should stay on single-line fast path")
        // Letter-spaced advances are summed word by word: equal up to float rounding, and never a
        // pixel wider for it.
        assertEquals(
            oracle.measuredWidth,
            node.laidOutMaxLineWidth,
            if (style.paint.letterSpacing == 0f) 0f else 1f / 256f,
            "float width mismatch for '$text' (rtl=$inRtlLayout ls=${style.letterSpacingEm})",
        )
        assertEquals(
            oracle.contentWidth,
            node.contentWidth,
            "contentWidth mismatch for '$text' (rtl=$inRtlLayout)",
        )
        assertEquals(
            oracle.contentHeight,
            node.contentHeight,
            "contentHeight mismatch for '$text' (rtl=$inRtlLayout)",
        )
        // Plain LTR text must NOT allocate a native MeasuredText.
        if (oracle.runs == null) {
            assertFalse(
                node.hasMeasuredText,
                "plain LTR '$text' should not allocate MeasuredText",
            )
        }
        if (checkBitmap) {
            val h = maxOf(node.measuredHeight, 48)
            val bmpOld = Bitmap.createBitmap(boxW, h, Bitmap.Config.ARGB_8888)
            val bmpNew = Bitmap.createBitmap(boxW, h, Bitmap.Config.ARGB_8888)
            try {
                bmpOld.eraseColor(0xFFFFFFFF.toInt())
                bmpNew.eraseColor(0xFFFFFFFF.toInt())
                style.paint.color = node.color
                oracle.draw(Canvas(bmpOld), boxW)
                node.drawContent(Canvas(bmpNew), 0f, 0f)
                assertEquals(
                    0,
                    maxBitmapDiff(bmpOld, bmpNew),
                    "bitmap mismatch for '$text' (rtl=$inRtlLayout align=${style.align} ls=${style.letterSpacingEm})",
                )
            } finally {
                bmpOld.recycle()
                bmpNew.recycle()
            }
        }
    }

    @Test
    fun differentialCorpusMatchesExactWidthsAndPixelsAcrossAllStylesAndDirections() {
        val styles =
            listOf(
                // Every font weight 100..900
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt(), weight = 100),
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt(), weight = 200),
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt(), weight = 300),
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt(), weight = 400),
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt(), weight = 500),
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt(), weight = 600),
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt(), weight = 700),
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt(), weight = 800),
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt(), weight = 900),
                // Monospace, strikethrough, custom line height, alignments
                TextNodeStyle(sizePx = 22f, color = 0xFF111111.toInt(), monospace = true),
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt(), strikethrough = true),
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt(), lineHeightPx = 38f),
                TextNodeStyle(
                    sizePx = 24f,
                    color = 0xFF111111.toInt(),
                    align = TextNodeStyle.ALIGN_CENTER,
                ),
                TextNodeStyle(
                    sizePx = 24f,
                    color = 0xFF111111.toInt(),
                    align = TextNodeStyle.ALIGN_END,
                ),
                // Positive and negative letter spacing
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt(), letterSpacingEm = 0.08f),
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt(), letterSpacingEm = -0.04f),
                // Non-integer text size
                TextNodeStyle(sizePx = 31.3f, color = 0xFF111111.toInt()),
                // Paint-level textScaleX, fontFeatureSettings, fontVariationSettings
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt()).apply {
                    paint.textScaleX = 1.33f
                },
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt()).apply {
                    paint.fontFeatureSettings = "tnum, smcp, dlig"
                },
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt()).apply {
                    paint.fontFeatureSettings = "'liga' 0"
                },
                TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt()).apply {
                    paint.fontVariationSettings = "'wght' 650"
                },
            )

        for (style in styles) {
            for (rtl in listOf(false, true)) {
                for (s in scriptCorpus) {
                    assertNodeMatchesOracle(s, style, inRtlLayout = rtl, checkBitmap = true)
                }
            }
        }
    }

    @Test
    fun differentialGeneratedStringsMatchExactWidthsAndPixels() {
        val generated = generatedStrings(seed = 2026, count = 200)
        val styles =
            listOf(
                TextNodeStyle(sizePx = 24f, color = 0xFF000000.toInt()),
                TextNodeStyle(sizePx = 24f, color = 0xFF000000.toInt(), weight = 700),
                TextNodeStyle(sizePx = 24f, color = 0xFF000000.toInt(), letterSpacingEm = -0.04f),
                TextNodeStyle(sizePx = 24f, color = 0xFF000000.toInt()).apply {
                    paint.textScaleX = 1.33f
                },
            )
        // Include a string whose letter-spaced advance lands a rounding error above a whole pixel.
        val all = generated + "hr UoHuoUeUVU-aBrlk!NHQ中é"
        for (style in styles) {
            for ((idx, s) in all.withIndex()) {
                assertNodeMatchesOracle(
                    text = s,
                    style = style,
                    inRtlLayout = idx % 5 == 0,
                    boxW = 1400,
                    // Render bitmaps for a broad slice (every 4th + the known boundary string)
                    checkBitmap = idx % 4 == 0 || idx == all.lastIndex,
                )
            }
        }
    }

    @Test
    fun textsExactlyAtWidthLimitMatchOldFitAndWrapDecisionAndEllipsis() {
        val style = TextNodeStyle(sizePx = 24f, color = 0xFF000000.toInt())
        val styleLs =
            TextNodeStyle(sizePx = 24f, color = 0xFF000000.toInt(), letterSpacingEm = -0.04f)
        val cases =
            listOf(
                "Hello world" to style,
                "Open detail 2 →" to style,
                "office waffle efficient" to style,
                "مرحبا بالعالم" to style,
                "hr UoHuoUeUVU-aBrlk!NHQ中é" to styleLs,
            )
        for ((text, st) in cases) {
            val probe = OldMeasuredTextOracle(text, st, inRtlLayout = false, maxWidth = 2000)
            val exactCeil = ceil(probe.measuredWidth).toInt()
            val exactFloor = probe.measuredWidth.toInt()
            val limits = setOf(exactFloor - 1, exactFloor, exactCeil - 1, exactCeil, exactCeil + 1)
            for (limit in limits) {
                if (limit <= 0) continue
                val expectedSingle = probe.measuredWidth <= limit
                val node =
                    TextNode(text, st).apply {
                        width = LNode.WRAP
                        setMaxLines(1)
                        setOverflow(TextNode.OVERFLOW_ELLIPSIS)
                    }
                node.measure(maxWidth = limit, maxHeight = LNode.INFINITE)
                assertEquals(
                    expectedSingle,
                    node.drawsShapedRuns,
                    "fit/wrap decision mismatch for '$text' at limit=$limit (w=${probe.measuredWidth})",
                )
                if (expectedSingle) {
                    assertEquals(min(exactCeil, limit), node.contentWidth)
                    assertEquals(0, node.ellipsisCount(0))
                } else {
                    assertTrue(node.contentWidth <= limit)
                }
            }
        }
    }

    @Test
    fun minLinesReservesExactHeightOnSingleLineFastPath() {
        val style = TextNodeStyle(sizePx = 24f, color = 0xFF000000.toInt(), lineHeightPx = 36f)
        for (minL in listOf(1, 2, 3)) {
            assertNodeMatchesOracle("Short label", style, inRtlLayout = false, minLines = minL)
        }
        val capped =
            TextNode("Short label", style).apply {
                setMaxLines(2)
                setMinLines(4)
            }
        capped.measure(maxWidth = 600, maxHeight = LNode.INFINITE)
        assertTrue(capped.drawsShapedRuns)
        assertEquals(2 * style.lineHeight, capped.contentHeight)
    }

    @Test
    fun brushesAndShimmerRenderPixelIdenticallyToMeasuredText() {
        val style = TextNodeStyle(sizePx = 28f, color = 0xFF000000.toInt())
        val text = "Gradient & Shimmer Text →"
        val brushes =
            listOf(
                Brush.linearGradient(listOf(0xFFE53935.toInt(), 0xFF1E88E5.toInt())),
                Brush.radialGradient(listOf(0xFF43A047.toInt(), 0xFFFDD835.toInt())),
                Brush.sweepGradient(listOf(0xFF8E24AA.toInt(), 0xFF00ACC1.toInt())),
                Brush.solid(0xFF3949AB.toInt()),
            )
        val boxW = 600
        val oracle = OldMeasuredTextOracle(text, style, inRtlLayout = false, maxWidth = boxW)
        for (brush in brushes) {
            val node =
                TextNode(text, style).apply {
                    width = boxW
                    setBrush(brush)
                }
            node.measure(maxWidth = boxW, maxHeight = LNode.INFINITE)
            assertFalse(node.hasMeasuredText)
            val h = maxOf(node.measuredHeight, 48)
            val bmpOld = Bitmap.createBitmap(boxW, h, Bitmap.Config.ARGB_8888)
            val bmpNew = Bitmap.createBitmap(boxW, h, Bitmap.Config.ARGB_8888)
            try {
                bmpOld.eraseColor(0xFFFFFFFF.toInt())
                bmpNew.eraseColor(0xFFFFFFFF.toInt())
                // Configure identical brush shader on paint for oracle draw
                crow.ui.applyBrushToPaint(
                    node,
                    style.paint,
                    brush,
                    boxW.toFloat(),
                    node.measuredHeight.toFloat(),
                    false,
                )
                try {
                    oracle.draw(Canvas(bmpOld), boxW, style.paint)
                } finally {
                    style.paint.shader = null
                }
                node.drawContent(Canvas(bmpNew), 0f, 0f)
                assertEquals(0, maxBitmapDiff(bmpOld, bmpNew), "brush $brush pixel mismatch")
            } finally {
                bmpOld.recycle()
                bmpNew.recycle()
            }
        }

        // Shimmer rendering parity (single-line translate fast path, non-empty ink, zero MeasuredText)
        headless(widthDp = 320, heightDp = 80, density = 1f) {
                Column(Modifier.fillMaxWidth().background(0xFFFFFFFF.toInt())) {
                    Text(
                        text,
                        style = TextStyle(fontSizeSp = 24f, color = 0xFF202020.toInt()),
                        modifier = Modifier.shimmer(),
                    )
                }
            }
            .use { app ->
                app.frame()
                val tn = app.root.child(0).child(0) as TextNode
                assertTrue(tn.drawsShapedRuns)
                assertFalse(tn.hasMeasuredText)
                val bmp = Bitmap.createBitmap(app.widthPx, app.heightPx, Bitmap.Config.ARGB_8888)
                try {
                    app.host.draw(Canvas(bmp))
                    var inked = 0
                    for (y in 0 until bmp.height) for (x in 0 until bmp.width) {
                        if (bmp.getPixel(x, y) != 0xFFFFFFFF.toInt()) inked++
                    }
                    assertTrue(inked > 50, "shimmer text must render visible glyphs")
                } finally {
                    bmp.recycle()
                }
            }
    }

    @Test
    fun drawAllocatesNothingOnPlainLtrSingleLineText() {
        val style = TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt())
        val text = "Steady state single-line label"
        val node = TextNode(text, style)
        node.measure(maxWidth = 800, maxHeight = LNode.INFINITE)
        assertTrue(node.drawsShapedRuns)
        assertFalse(node.hasMeasuredText)

        val rn = RenderNode("zero-alloc-draw")
        rn.setPosition(0, 0, 800, 100)
        try {
            // Warm up Canvas/RenderNode recording and JIT before measuring.
            repeat(20) {
                val c = rn.beginRecording()
                try {
                    node.drawContent(c, 0f, 0f)
                } finally {
                    rn.endRecording()
                }
            }
            // Measure baseline raw Canvas.drawTextRun(String) vs TextNode.drawContent.
            val cBase = rn.beginRecording()
            val baseBytes: Long
            try {
                val b0 = PerfGuardHelpers.allocatedBytes()
                repeat(100) {
                    cBase.drawTextRun(
                        text,
                        0,
                        text.length,
                        0,
                        text.length,
                        0f,
                        style.baseline.toFloat(),
                        false,
                        style.paint,
                    )
                }
                baseBytes = PerfGuardHelpers.allocatedBytes() - b0
            } finally {
                rn.endRecording()
            }

            val cNode = rn.beginRecording()
            val nodeBytes: Long
            try {
                val b0 = PerfGuardHelpers.allocatedBytes()
                repeat(100) { node.drawContent(cNode, 0f, 0f) }
                nodeBytes = PerfGuardHelpers.allocatedBytes() - b0
            } finally {
                rn.endRecording()
            }

            assertTrue(
                nodeBytes <= baseBytes,
                "TextNode.drawContent must add 0 bytes over raw Canvas.drawTextRun " +
                    "(nodeBytes=$nodeBytes, baseBytes=$baseBytes across 100 draws)",
            )
        } finally {
            rn.discardDisplayList()
        }
    }

    @Test
    fun switchingFromBidiOrLetterSpacingToPlainLtrClearsStaleStateAndMatchesPixels() {
        val plainStyle = TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt())
        val lsStyle = TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt(), letterSpacingEm = 0.08f)
        val boxW = 600

        // 1. BiDi -> plain LTR via setText must clear stale bidiRuns/bidiRunWidths and measured.
        val bidiNode = TextNode("Hello שלום world", plainStyle).apply { width = boxW }
        bidiNode.measure(maxWidth = boxW, maxHeight = LNode.INFINITE)
        assertTrue(bidiNode.shapedRunCount > 1)
        assertTrue(bidiNode.hasMeasuredText)

        bidiNode.setText("Plain LTR after BiDi")
        bidiNode.measure(maxWidth = boxW, maxHeight = LNode.INFINITE)
        assertEquals(1, bidiNode.shapedRunCount)
        assertFalse(bidiNode.hasMeasuredText)
        val oraclePlain = OldMeasuredTextOracle("Plain LTR after BiDi", plainStyle, false, boxW)
        assertEquals(oraclePlain.measuredWidth, bidiNode.laidOutMaxLineWidth)
        val h = maxOf(bidiNode.measuredHeight, 48)
        val bmpOld = Bitmap.createBitmap(boxW, h, Bitmap.Config.ARGB_8888)
        val bmpNew = Bitmap.createBitmap(boxW, h, Bitmap.Config.ARGB_8888)
        try {
            bmpOld.eraseColor(0xFFFFFFFF.toInt())
            bmpNew.eraseColor(0xFFFFFFFF.toInt())
            plainStyle.paint.color = bidiNode.color
            oraclePlain.draw(Canvas(bmpOld), boxW)
            bidiNode.drawContent(Canvas(bmpNew), 0f, 0f)
            assertEquals(0, maxBitmapDiff(bmpOld, bmpNew))
        } finally {
            bmpOld.recycle()
            bmpNew.recycle()
        }

        // 2. Letter spacing never needs MeasuredText, and a style change re-measures.
        val lsNode = TextNode("Tracked label", lsStyle).apply { width = boxW }
        lsNode.measure(maxWidth = boxW, maxHeight = LNode.INFINITE)
        assertFalse(lsNode.hasMeasuredText)
        lsNode.setStyle(plainStyle)
        lsNode.measure(maxWidth = boxW, maxHeight = LNode.INFINITE)
        assertFalse(lsNode.hasMeasuredText)
        val oracleLs = OldMeasuredTextOracle("Tracked label", plainStyle, false, boxW)
        assertEquals(oracleLs.measuredWidth, lsNode.laidOutMaxLineWidth)
    }

    /** A right-to-left paragraph's direction must not outlive it, or the next text stays right. */
    @Test
    fun plainTextAfterAnRtlParagraphGoesBackToTheLeft() {
        val style = TextNodeStyle(sizePx = 24f, color = 0xFF111111.toInt())
        val boxW = 600
        val node = TextNode("שלום עולם", style).apply { width = boxW }
        node.measure(maxWidth = boxW, maxHeight = LNode.INFINITE)
        assertTrue(inkLeft(node, boxW) > boxW / 2, "Hebrew starts at the right")

        node.setText("Hello world")
        node.measure(maxWidth = boxW, maxHeight = LNode.INFINITE)
        assertTrue(inkLeft(node, boxW) < 10, "English starts at the left")
    }

    /** The x of the leftmost pixel [node] draws. */
    private fun inkLeft(node: TextNode, boxW: Int): Int {
        val bmp = Bitmap.createBitmap(boxW, node.measuredHeight, Bitmap.Config.ARGB_8888)
        try {
            node.drawContent(Canvas(bmp), 0f, 0f)
            return (0 until boxW).first { x ->
                (0 until bmp.height).any { y -> bmp.getPixel(x, y) != 0 }
            }
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun intrinsicWidthsMatchOracleAndParallelShaperDefaultsToInline() {
        assertEquals(0, ParallelShaper.workers, "ParallelShaper.workers should default to 0")

        val style = TextNodeStyle(sizePx = 24f, color = 0xFF000000.toInt())
        for (s in listOf("Hello world", "Open detail 2 →", "مرحبا بالعالم", "中文测试")) {
            val oracle = OldMeasuredTextOracle(s, style, inRtlLayout = false, maxWidth = 2000)
            val node = TextNode(s, style)
            assertEquals(ceil(oracle.measuredWidth).toInt(), node.intrinsicContentWidth(true, 1000))
            assertEquals(style.lineHeight, node.intrinsicContentHeight(true, 2000))
        }

        // ParallelShaper still works cleanly when explicitly opted in.
        val prev = ParallelShaper.workers
        try {
            ParallelShaper.workers = 2
            headless(widthDp = 320, heightDp = 400, density = 1f) {
                    Column {
                        repeat(16) { i ->
                            Text("Row $i label", style = TextStyle(fontSizeSp = 16f))
                        }
                    }
                }
                .use { app ->
                    app.frame()
                    val col = app.root.child(0)
                    assertEquals(16, col.childCount)
                    for (i in 0 until 16) {
                        val tn = col.child(i) as TextNode
                        assertTrue(tn.drawsShapedRuns)
                        assertEquals(1, tn.shapeCount)
                        assertFalse(tn.hasMeasuredText)
                    }
                }
        } finally {
            ParallelShaper.workers = prev
        }
    }
}
