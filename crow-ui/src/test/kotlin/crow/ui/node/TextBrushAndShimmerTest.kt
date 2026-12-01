package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import crow.motion.Motion
import crow.runtime.LayoutDirection
import crow.runtime.TextState
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Brush
import crow.ui.Canvas
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.Modifier
import crow.ui.SelectableText
import crow.ui.ShaderBrush
import crow.ui.SpanStyle
import crow.ui.Text
import crow.ui.TextField
import crow.ui.TextSelectionState
import crow.ui.TextStyle
import crow.ui.buildAnnotatedText
import crow.ui.deriveShimmerHighlight
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.shimmer
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Headless rendering, draw-phase invalidation, reduced-motion, RTL, and allocation tests for
 * [TextStyle.brush] (`LinearGradient`, `RadialGradient`, `SweepGradient`, `SolidColor`,
 * `ShaderBrush`) and [Modifier.shimmer].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TextBrushAndShimmerTest {
    private val Red = 0xFFFF0000.toInt()
    private val Green = 0xFF00FF00.toInt()
    private val Blue = 0xFF0000FF.toInt()
    private val White = 0xFFFFFFFF.toInt()
    private val Black = 0xFF000000.toInt()
    private val DarkGray = 0xFF404040.toInt()

    private fun HeadlessApp.pixels(): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        host.draw(AndroidCanvas(bitmap))
        return bitmap
    }

    private fun HeadlessApp.drawHardware() {
        val rn = RenderNode("text-brush-hw")
        rn.setPosition(0, 0, widthPx, heightPx)
        val c = rn.beginRecording()
        try {
            host.draw(c)
        } finally {
            rn.endRecording()
        }
    }

    private data class ChannelStats(
        val count: Int,
        val avgR: Double,
        val avgG: Double,
        val avgB: Double,
    ) {
        val avgLum: Double
            get() = 0.2126 * avgR + 0.7152 * avgG + 0.0722 * avgB
    }

    /** Samples all opaque/semi-opaque glyph pixels inside `[x0, x1) × [y0, y1)`. */
    private fun Bitmap.sampleGlyphs(x0: Int, y0: Int, x1: Int, y1: Int): ChannelStats {
        var count = 0
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        val left = x0.coerceIn(0, width)
        val right = x1.coerceIn(left, width)
        val top = y0.coerceIn(0, height)
        val bottom = y1.coerceIn(top, height)
        for (y in top until bottom) {
            for (x in left until right) {
                val px = getPixel(x, y)
                if (Color.alpha(px) >= 180) {
                    count++
                    sumR += Color.red(px)
                    sumG += Color.green(px)
                    sumB += Color.blue(px)
                }
            }
        }
        return if (count == 0) ChannelStats(0, 0.0, 0.0, 0.0)
        else ChannelStats(count, sumR / count, sumG / count, sumB / count)
    }

    private fun Bitmap.regionEquals(other: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int): Boolean {
        val left = x0.coerceIn(0, minOf(width, other.width))
        val right = x1.coerceIn(left, minOf(width, other.width))
        val top = y0.coerceIn(0, minOf(height, other.height))
        val bottom = y1.coerceIn(top, minOf(height, other.height))
        for (y in top until bottom) {
            for (x in left until right) {
                if (getPixel(x, y) != other.getPixel(x, y)) return false
            }
        }
        return true
    }

    @Test
    fun textStyleBrushPaintsLinearRadialSweepAndSolidGradientsWithoutLeakingToSiblings() {
        val base = TextStyle(fontSizeSp = 36f, fontWeight = FontWeight.Bold)
        val linear = base.copy(brush = Brush.horizontalGradient(listOf(Red, Blue)))
        val radial = base.copy(brush = Brush.radialGradient(listOf(White, Blue)))
        val sweep = base.copy(brush = Brush.sweepGradient(listOf(Red, Green, Blue, Red)))
        val solid = base.copy(brush = Brush.solid(Green))

        headless(widthDp = 320, heightDp = 360, density = 1f) {
                Column(Modifier.padding(all = 8.dp)) {
                    // Explicit Black color must be ignored when brush is set.
                    Text("MMMMMM", style = linear, color = Black)
                    Text("MMMMMM", style = radial, color = Black)
                    Text("MMMM\nMMMM", style = sweep, color = Black)
                    Text("MMMMMM", style = solid, color = Black)
                    // Sibling sharing the same TextNodeStyle (no brush) must keep pure Red (no
                    // shader leak).
                    Text("MMMMMM", style = base, color = Red)
                }
            }
            .use { app ->
                app.settle()
                val px = app.pixels()
                val col = app.root.child(0)

                // 1. LinearGradient: left glyphs reddish, right glyphs bluish.
                val linNode = col.child(0) as TextNode
                val linLeft =
                    px.sampleGlyphs(
                        linNode.x + col.x,
                        linNode.y + col.y,
                        linNode.x + col.x + linNode.measuredWidth / 3,
                        linNode.y + col.y + linNode.measuredHeight,
                    )
                val linRight =
                    px.sampleGlyphs(
                        linNode.x + col.x + (linNode.measuredWidth * 2) / 3,
                        linNode.y + col.y,
                        linNode.x + col.x + linNode.measuredWidth,
                        linNode.y + col.y + linNode.measuredHeight,
                    )
                assertTrue(
                    linLeft.count > 20,
                    "expected glyph pixels on left of linear gradient text",
                )
                assertTrue(
                    linRight.count > 20,
                    "expected glyph pixels on right of linear gradient text",
                )
                assertTrue(
                    linLeft.avgR > linLeft.avgB + 60.0,
                    "left linear glyphs should be reddish: $linLeft",
                )
                assertTrue(
                    linRight.avgB > linRight.avgR + 60.0,
                    "right linear glyphs should be bluish: $linRight",
                )

                // 2. RadialGradient: center glyphs brighter (White->Blue) than outer edge glyphs.
                val radNode = col.child(1) as TextNode
                val radCenter =
                    px.sampleGlyphs(
                        radNode.x + col.x + radNode.measuredWidth / 3,
                        radNode.y + col.y,
                        radNode.x + col.x + (radNode.measuredWidth * 2) / 3,
                        radNode.y + col.y + radNode.measuredHeight,
                    )
                val radEdge =
                    px.sampleGlyphs(
                        radNode.x + col.x,
                        radNode.y + col.y,
                        radNode.x + col.x + radNode.measuredWidth / 5,
                        radNode.y + col.y + radNode.measuredHeight,
                    )
                assertTrue(radCenter.count > 20 && radEdge.count > 20)
                assertTrue(
                    radCenter.avgR > radEdge.avgR + 30.0,
                    "radial center should be brighter than edge: center=$radCenter edge=$radEdge",
                )

                // 3. SweepGradient: bottom-right (around 45°, Red->Green) differs strongly from
                // top-left (around 225°, Blue->Red).
                val swNode = col.child(2) as TextNode
                val swBottomRight =
                    px.sampleGlyphs(
                        swNode.x + col.x + swNode.measuredWidth / 2,
                        swNode.y + col.y + swNode.measuredHeight / 2,
                        swNode.x + col.x + swNode.measuredWidth,
                        swNode.y + col.y + swNode.measuredHeight,
                    )
                val swTopLeft =
                    px.sampleGlyphs(
                        swNode.x + col.x,
                        swNode.y + col.y,
                        swNode.x + col.x + swNode.measuredWidth / 2,
                        swNode.y + col.y + swNode.measuredHeight / 2,
                    )
                assertTrue(swBottomRight.count > 20 && swTopLeft.count > 20)
                assertTrue(
                    swBottomRight.avgG > swTopLeft.avgG + 30.0,
                    "sweep bottom-right should be greener than top-left: br=$swBottomRight tl=$swTopLeft",
                )
                assertTrue(
                    swTopLeft.avgB > swBottomRight.avgB + 30.0,
                    "sweep top-left should be bluer than bottom-right: tl=$swTopLeft br=$swBottomRight",
                )

                // 4. SolidColor brush overrides Black color with Green.
                val solNode = col.child(3) as TextNode
                val solStats =
                    px.sampleGlyphs(
                        solNode.x + col.x,
                        solNode.y + col.y,
                        solNode.x + col.x + solNode.measuredWidth,
                        solNode.y + col.y + solNode.measuredHeight,
                    )
                assertTrue(solStats.count > 20)
                assertTrue(
                    solStats.avgG > 240.0 && solStats.avgR < 15.0 && solStats.avgB < 15.0,
                    "SolidColor brush should paint pure green: $solStats",
                )

                // 5. Sibling sharing TextNodeStyle keeps pure Red (paint.shader was cleared after
                // brush draws).
                val plainNode = col.child(4) as TextNode
                val plainStats =
                    px.sampleGlyphs(
                        plainNode.x + col.x,
                        plainNode.y + col.y,
                        plainNode.x + col.x + plainNode.measuredWidth,
                        plainNode.y + col.y + plainNode.measuredHeight,
                    )
                assertTrue(plainStats.count > 20)
                assertTrue(
                    plainStats.avgR > 240.0 && plainStats.avgG < 15.0 && plainStats.avgB < 15.0,
                    "Sibling plain text must not inherit brush shader: $plainStats",
                )
            }
    }

    @Test
    fun textStyleBrushWorksOnAnnotatedTextSelectableTextAndTextField() {
        val gradStyle =
            TextStyle(
                fontSizeSp = 32f,
                fontWeight = FontWeight.Bold,
                brush = Brush.horizontalGradient(listOf(Red, Blue)),
            )
        val annotated = buildAnnotatedText {
            append("MMM")
            withStyle(SpanStyle(underline = true)) { append("MMM") }
        }
        val fieldState = TextState("MMMMMM")
        val selState = TextSelectionState()

        headless(widthDp = 320, heightDp = 240, density = 1f) {
                Column(Modifier.padding(all = 8.dp)) {
                    Text(text = annotated, style = gradStyle)
                    SelectableText(text = "MMMMMM", state = selState, style = gradStyle)
                    TextField(
                        state = fieldState,
                        style = gradStyle,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            .use { app ->
                app.settle()
                val px = app.pixels()
                val col = app.root.child(0)

                for (i in 0..2) {
                    val child = col.child(i)
                    val target = (child as? TextNode) ?: (child as TextFieldNode).textNode
                    val ox = col.x + child.x + if (child is TextFieldNode) target.x else 0
                    val oy = col.y + child.y + if (child is TextFieldNode) target.y else 0
                    val left =
                        px.sampleGlyphs(
                            ox,
                            oy,
                            ox + target.measuredWidth / 3,
                            oy + target.measuredHeight,
                        )
                    val right =
                        px.sampleGlyphs(
                            ox + (target.measuredWidth * 2) / 3,
                            oy,
                            ox + target.measuredWidth,
                            oy + target.measuredHeight,
                        )
                    assertTrue(
                        left.count > 15 && right.count > 15,
                        "child[$i] missing glyph pixels: left=$left right=$right",
                    )
                    assertTrue(
                        left.avgR > left.avgB + 50.0,
                        "child[$i] left should be reddish: $left",
                    )
                    assertTrue(
                        right.avgB > right.avgR + 50.0,
                        "child[$i] right should be bluish: $right",
                    )
                }
            }
    }

    @Test
    fun textStyleShaderBrushTracksUniformsInDrawPhaseWithoutRemeasure() {
        val agsl =
            """
            uniform float2 uSize;
            uniform float uPhase;
            half4 main(float2 fragCoord) {
                return half4(uPhase, 0.0, 1.0 - uPhase, 1.0);
            }
            """
                .trimIndent()
        var phase by signal(0.25f)
        var unrelated by signal(0)
        var uniformRuns = 0
        var lastWidth = 0f
        var lastHeight = 0f
        var lastPhase = -1f
        var siblingDraws = 0

        val shaderBrush =
            ShaderBrush(
                agsl = agsl,
                fallback = Brush.horizontalGradient(listOf(Red, Blue)),
            ) {
                uniformRuns++
                lastWidth = width
                lastHeight = height
                lastPhase = phase
                float2("uSize", width, height)
                float("uPhase", phase)
            }

        headless(widthDp = 240, heightDp = 120, density = 1f) {
                Column {
                    Text(
                        "MMMMMM",
                        style =
                            TextStyle(
                                fontSizeSp = 30f,
                                fontWeight = FontWeight.Bold,
                                brush = shaderBrush,
                            ),
                    )
                    Canvas(Modifier.size(40.dp)) {
                        siblingDraws++
                        drawRect(Green)
                    }
                }
            }
            .use { app ->
                app.settle()
                val textNode = app.root.child(0).child(0) as TextNode
                // Software canvas uses fallback gradient without crashing or invoking AGSL
                // uniforms.
                val swPx = app.pixels()
                val left =
                    swPx.sampleGlyphs(0, 0, textNode.measuredWidth / 3, textNode.measuredHeight)
                val right =
                    swPx.sampleGlyphs(
                        (textNode.measuredWidth * 2) / 3,
                        0,
                        textNode.measuredWidth,
                        textNode.measuredHeight,
                    )
                assertTrue(
                    left.avgR > left.avgB + 40.0,
                    "software fallback should paint red on left: $left",
                )
                assertTrue(
                    right.avgB > right.avgR + 40.0,
                    "software fallback should paint blue on right: $right",
                )
                assertEquals(0, uniformRuns)

                // Hardware canvas compiles RuntimeShader and tracks uniforms inside TextNode's
                // drawReaction.
                app.drawHardware()
                assertEquals(1, uniformRuns)
                assertEquals(textNode.measuredWidth.toFloat(), lastWidth)
                assertEquals(textNode.measuredHeight.toFloat(), lastHeight)
                assertEquals(0.25f, lastPhase)
                assertIs<RuntimeShader>(textNode.shaderCache?.cachedShader(shaderBrush))

                val measuresBefore = textNode.measureCount
                val shapesBefore = textNode.shapeCount
                val siblingBefore = siblingDraws

                // Unrelated signal must not invalidate the shader text node or redraw sibling.
                unrelated = 42
                app.settle()
                assertFalse(app.host.hasPendingFrame)
                assertEquals(1, uniformRuns)
                assertEquals(
                    siblingBefore,
                    siblingDraws,
                    "unrelated signal must not redraw sibling",
                )

                phase = 0.75f
                app.frame(dtMillis = 0L)
                assertFalse(
                    app.host.isLayoutRequested,
                    "ShaderBrush uniform change must not request layout",
                )
                app.drawHardware()
                assertEquals(2, uniformRuns)
                assertEquals(0.75f, lastPhase)
                assertEquals(
                    measuresBefore,
                    textNode.measureCount,
                    "ShaderBrush uniform change must not re-measure",
                )
                assertEquals(
                    shapesBefore,
                    textNode.shapeCount,
                    "ShaderBrush uniform change must not re-shape",
                )
            }
    }

    @Test
    fun changingTextStyleBrushSkipsMeasureLayoutAndReshaping() {
        val base = TextStyle(fontSizeSp = 32f, fontWeight = FontWeight.Bold, color = Black)
        val gradRedBlue = Brush.horizontalGradient(listOf(Red, Blue))
        val gradGreenBlue = Brush.horizontalGradient(listOf(Green, Blue))
        var currentBrush by signal<Brush?>(gradRedBlue)

        headless(widthDp = 280, heightDp = 160, density = 1f) {
                Column {
                    Text("MMMMMM", style = base.copy(brush = currentBrush))
                    Text("MMMM\nMMMM", style = base.copy(brush = currentBrush))
                }
            }
            .use { app ->
                app.settle()
                val singleNode = app.root.child(0).child(0) as TextNode
                val multiNode = app.root.child(0).child(1) as TextNode
                val singleMeasures = singleNode.measureCount
                val singleShapes = singleNode.shapeCount
                val multiMeasures = multiNode.measureCount
                // The style cache ignores the brush: a new brush must not mint a new TextNodeStyle
                // (that would grow the cache on every animated brush value).
                val singleStyle = singleNode.style

                val beforePx = app.pixels()
                val beforeLeft =
                    beforePx.sampleGlyphs(
                        0,
                        0,
                        singleNode.measuredWidth / 3,
                        singleNode.measuredHeight,
                    )
                assertTrue(beforeLeft.avgR > beforeLeft.avgG + 60.0)

                // Switch gradient brush, radial, sweep, solid, and back to null — zero re-measures!
                for (next in
                    listOf<Brush?>(
                        gradGreenBlue,
                        Brush.radialGradient(listOf(White, Blue)),
                        Brush.sweepGradient(listOf(Red, Green, Blue)),
                        Brush.solid(Red),
                        null,
                        gradGreenBlue,
                    )) {
                    val redrawsBefore = singleNode.extOrNull?.contentChanges ?: 0
                    currentBrush = next
                    app.frame(dtMillis = 0L)
                    assertTrue(
                        (singleNode.extOrNull?.contentChanges ?: 0) > redrawsBefore,
                        "brush=$next must re-record the text",
                    )
                    assertSame(
                        singleStyle,
                        singleNode.style,
                        "brush=$next must reuse the cached TextNodeStyle",
                    )
                    assertFalse(
                        app.host.isLayoutRequested,
                        "changing TextStyle.brush to $next must not request layout",
                    )
                    assertEquals(
                        singleMeasures,
                        singleNode.measureCount,
                        "single-line Text re-measured on brush=$next",
                    )
                    assertEquals(
                        singleShapes,
                        singleNode.shapeCount,
                        "single-line Text re-shaped on brush=$next",
                    )
                    assertEquals(
                        multiMeasures,
                        multiNode.measureCount,
                        "multi-line Text re-measured on brush=$next",
                    )
                }

                val afterPx = app.pixels()
                val afterLeft =
                    afterPx.sampleGlyphs(
                        0,
                        0,
                        singleNode.measuredWidth / 3,
                        singleNode.measuredHeight,
                    )
                assertTrue(
                    afterLeft.avgG > afterLeft.avgR + 60.0,
                    "updated brush must redraw green on left: $afterLeft",
                )
            }
    }

    @Test
    fun shimmerSweepsLeftToRightInLtrAndRightToLeftInRtl() {
        val style = TextStyle(fontSizeSp = 32f, fontWeight = FontWeight.Bold)

        fun measureSweep(
            direction: LayoutDirection
        ): Pair<Pair<Double, Double>, Pair<Double, Double>> {
            lateinit var earlyLR: Pair<Double, Double>
            lateinit var lateLR: Pair<Double, Double>
            headless(widthDp = 320, heightDp = 80, density = 1f, layoutDirection = direction) {
                    Text(
                        "MMMMMMMMMM",
                        style = style,
                        color = DarkGray,
                        modifier = Modifier.shimmer(),
                    )
                }
                .use { app ->
                    // Step to ~450 ms (phase ≈ 0.225 of 2000 ms period).
                    repeat(9) { app.frame(dtMillis = 50L) }
                    val node = app.root.child(0) as TextNode
                    val earlyPx = app.pixels()
                    val w = node.measuredWidth
                    val h = node.measuredHeight
                    val earlyL =
                        earlyPx.sampleGlyphs(node.x, node.y, node.x + w / 3, node.y + h).avgLum
                    val earlyR =
                        earlyPx
                            .sampleGlyphs(node.x + (w * 2) / 3, node.y, node.x + w, node.y + h)
                            .avgLum
                    earlyLR = earlyL to earlyR

                    // Step another 1100 ms to ~1550 ms (phase ≈ 0.775 of 2000 ms period).
                    repeat(22) { app.frame(dtMillis = 50L) }
                    val latePx = app.pixels()
                    val lateL =
                        latePx.sampleGlyphs(node.x, node.y, node.x + w / 3, node.y + h).avgLum
                    val lateR =
                        latePx
                            .sampleGlyphs(node.x + (w * 2) / 3, node.y, node.x + w, node.y + h)
                            .avgLum
                    lateLR = lateL to lateR
                }
            return earlyLR to lateLR
        }

        val (ltrEarly, ltrLate) = measureSweep(LayoutDirection.Ltr)
        assertTrue(
            ltrEarly.first > ltrEarly.second + 15.0,
            "LTR early sweep should highlight left over right: $ltrEarly",
        )
        assertTrue(
            ltrLate.second > ltrLate.first + 15.0,
            "LTR late sweep should highlight right over left: $ltrLate",
        )

        val (rtlEarly, rtlLate) = measureSweep(LayoutDirection.Rtl)
        assertTrue(
            rtlEarly.second > rtlEarly.first + 15.0,
            "RTL early sweep should highlight right over left: $rtlEarly",
        )
        assertTrue(
            rtlLate.first > rtlLate.second + 15.0,
            "RTL late sweep should highlight left over right: $rtlLate",
        )
    }

    @Test
    fun shimmerStopsAndDrawsPlainTextUnderReducedMotionAndZeroTimeScale() {
        val style = TextStyle(fontSizeSp = 32f, fontWeight = FontWeight.Bold)
        headless(widthDp = 320, heightDp = 120, density = 1f) {
                Column {
                    Text("MMMMMMMMMM", style = style, color = DarkGray)
                    Text(
                        "MMMMMMMMMM",
                        style = style,
                        color = DarkGray,
                        modifier = Modifier.shimmer(),
                    )
                }
            }
            .use { app ->
                // Advance to mid-sweep (~1000 ms, phase ≈ 0.5) where highlight sits cleanly on the
                // glyphs.
                repeat(20) { app.frame(dtMillis = 50L) }
                val col = app.root.child(0)
                val plainNode = col.child(0) as TextNode
                val shimmerNode = col.child(1) as TextNode
                val w = plainNode.measuredWidth
                val h = plainNode.measuredHeight
                assertTrue(app.hasPendingWork(), "active shimmer must schedule frames")

                val runningPx = app.pixels()
                val plainLum = runningPx.sampleGlyphs(0, plainNode.y, w, plainNode.y + h).avgLum
                val shimmerLum =
                    runningPx.sampleGlyphs(0, shimmerNode.y, w, shimmerNode.y + h).avgLum
                assertTrue(
                    shimmerLum > plainLum + 15.0,
                    "active shimmer should brighten glyphs: plain=$plainLum shimmer=$shimmerLum",
                )

                // 1. Live reducedMotion = true -> stops scheduling frames and draws plain text.
                app.setReducedMotion(true)
                app.frame(dtMillis = 16L)
                assertFalse(app.hasPendingWork(), "reducedMotion=true must stop shimmer frames")
                val reducedPx = app.pixels()
                val reducedPlain = Bitmap.createBitmap(reducedPx, 0, plainNode.y, w, h)
                val reducedShimmer = Bitmap.createBitmap(reducedPx, 0, shimmerNode.y, w, h)
                assertTrue(
                    reducedPlain.regionEquals(reducedShimmer, 0, 0, w, h),
                    "reducedMotion=true must draw identical plain text",
                )

                // 2. Live resume -> resumes scheduling frames and shimmers again.
                app.setReducedMotion(false)
                repeat(20) { app.frame(dtMillis = 50L) }
                assertTrue(app.hasPendingWork(), "reducedMotion=false must resume shimmer frames")
                val resumedPx = app.pixels()
                val resumedLum =
                    resumedPx.sampleGlyphs(0, shimmerNode.y, w, shimmerNode.y + h).avgLum
                assertTrue(
                    resumedLum > plainLum + 15.0,
                    "resumed shimmer must brighten glyphs again",
                )

                // 3. System animator duration scale 0 (Motion.timeScale = 0f) -> stops and draws
                // plain text.
                Motion.timeScale = 0f
                app.frame(dtMillis = 16L)
                assertFalse(app.hasPendingWork(), "Motion.timeScale=0f must stop shimmer frames")
                val zeroScalePx = app.pixels()
                val zeroPlain = Bitmap.createBitmap(zeroScalePx, 0, plainNode.y, w, h)
                val zeroShimmer = Bitmap.createBitmap(zeroScalePx, 0, shimmerNode.y, w, h)
                assertTrue(
                    zeroPlain.regionEquals(zeroShimmer, 0, 0, w, h),
                    "Motion.timeScale=0f must draw identical plain text",
                )
            }
    }

    @Test
    fun shimmerEnabledTogglePeriodAndCleanupSkipMeasureAndLeakZeroFrames() {
        var running by signal(true)
        var show by signal(true)
        val style = TextStyle(fontSizeSp = 28f, fontWeight = FontWeight.Bold)

        headless(widthDp = 280, heightDp = 120, density = 1f) {
                Column {
                    Text("MMMMMMMMMM", style = style, color = DarkGray)
                    if (show) {
                        Text(
                            "MMMMMMMMMM",
                            style = style,
                            color = DarkGray,
                            modifier = Modifier.shimmer(running),
                        )
                    }
                }
            }
            .use { app ->
                app.frame(dtMillis = 50L)
                val col = app.root.child(0)
                val plainNode = col.child(0) as TextNode
                val shimmerNode = app.root.findFirstTextNodeAfter(plainNode)
                assertNotNull(shimmerNode)
                val shimmerState = assertNotNull(shimmerNode.shimmer)
                val measuresBefore = shimmerNode.measureCount
                val shapesBefore = shimmerNode.shapeCount

                // Verify 2 s linear endless period (~1000 ms -> ~0.5, ~2000 ms -> wraps near 0).
                repeat(19) { app.frame(dtMillis = 50L) } // total ~1000 ms
                val midPhase = shimmerState.runner.activePhase
                assertTrue(
                    midPhase in 0.42f..0.58f,
                    "expected ~0.5 phase at 1000ms of 2s period, got $midPhase",
                )
                repeat(20) { app.frame(dtMillis = 50L) } // total ~2000 ms -> wrapped
                val wrappedPhase = shimmerState.runner.activePhase
                assertTrue(
                    wrappedPhase < 0.15f || wrappedPhase > 0.85f,
                    "expected phase wrap at 2000ms, got $wrappedPhase",
                )
                assertEquals(
                    measuresBefore,
                    shimmerNode.measureCount,
                    "shimmer animation must never re-measure",
                )
                assertEquals(
                    shapesBefore,
                    shimmerNode.shapeCount,
                    "shimmer animation must never re-shape",
                )

                // Toggle enabled -> false: stops scheduling frames and draws plain text without
                // re-measuring.
                running = false
                app.frame(dtMillis = 0L)
                app.frame(dtMillis = 16L)
                assertFalse(app.hasPendingWork(), "disabled shimmer must stop scheduling frames")
                assertEquals(measuresBefore, shimmerNode.measureCount)
                val w = plainNode.measuredWidth
                val h = plainNode.measuredHeight
                val disabledPx = app.pixels()
                val plainBmp = Bitmap.createBitmap(disabledPx, 0, plainNode.y, w, h)
                val disabledBmp = Bitmap.createBitmap(disabledPx, 0, shimmerNode.y, w, h)
                assertTrue(
                    plainBmp.regionEquals(disabledBmp, 0, 0, w, h),
                    "disabled shimmer must draw plain text",
                )

                // Toggle enabled -> true: resumes without re-measuring.
                running = true
                app.frame(dtMillis = 16L)
                assertTrue(app.hasPendingWork(), "re-enabled shimmer must resume scheduling frames")
                assertEquals(measuresBefore, shimmerNode.measureCount)

                // Unmount -> stops scheduling frames cleanly.
                show = false
                app.frame(dtMillis = 0L)
                app.frame(dtMillis = 16L)
                assertFalse(app.hasPendingWork(), "unmounted shimmer must stop scheduling frames")
            }
    }

    @Test
    fun aShimmerMountedBeforeTheHostClockStartsWhenTheClockArrives() {
        // On a device the host installs Motion.clock after the first composition: compose with
        // no clock (headless installs its own first, so take it away during composition).
        var hostClock: crow.motion.FrameClock? = null
        try {
            headless(widthDp = 280, heightDp = 60, density = 1f) {
                    hostClock = Motion.clock
                    Motion.clock = null
                    Text(
                        "Thinking",
                        style = TextStyle(fontSizeSp = 28f),
                        color = DarkGray,
                        modifier = Modifier.shimmer(),
                    )
                }
                .use { app ->
                    val node = app.root.child(0) as TextNode
                    Motion.clock = hostClock
                    crow.ui.LoopingPhaseDriver.clockInstalled()
                    repeat(10) { app.frame(dtMillis = 50L) }
                    val phase = assertNotNull(node.shimmer).runner.activePhase
                    assertTrue(phase > 0f, "the sweep must run once the clock exists, phase=$phase")
                }
        } finally {
            if (Motion.clock == null) Motion.clock = hostClock
        }
    }

    @Test
    fun aShimmerMountedDisabledStartsWhenEnabled() {
        var running by signal(false)
        val style = TextStyle(fontSizeSp = 28f, fontWeight = FontWeight.Bold)
        headless(widthDp = 280, heightDp = 60, density = 1f) {
                // Live text as well, like a label that changes with the state (Text's full path).
                Text(
                    if (running) "Thinking" else "Idle",
                    style = style,
                    color = DarkGray,
                    modifier = Modifier.shimmer(running),
                )
            }
            .use { app ->
                app.frame(dtMillis = 16L)
                val node = app.root.child(0) as TextNode
                assertFalse(app.hasPendingWork(), "a disabled shimmer schedules nothing")
                running = true
                repeat(10) { app.frame(dtMillis = 50L) }
                assertTrue(app.hasPendingWork(), "enabling must start the sweep")
                val phase =
                    assertNotNull(node.shimmer, "the shimmer must be attached").runner.activePhase
                assertTrue(phase > 0f, "the sweep must be moving, phase=$phase")
            }
    }

    @Test
    fun shimmerHighlightDerivesFromTextColorAcrossLightDarkAndBrightColors() {
        val mutedLight = 0xFF71717A.toInt()
        val mutedDark = 0xFFA1A1AA.toInt()
        val blue = 0xCC3B82F6.toInt()
        val pureWhite = 0xFFFFFFFF.toInt()

        for (base in listOf(Black, DarkGray, mutedLight, mutedDark, blue, pureWhite)) {
            val hi = deriveShimmerHighlight(base)
            assertNotEquals(
                base,
                hi,
                "highlight must differ from base 0x${base.toUInt().toString(16)}",
            )
            assertEquals(Color.alpha(base), Color.alpha(hi), "highlight must preserve alpha")
        }
        // Dark/muted text lifts brighter toward white.
        assertTrue(Color.red(deriveShimmerHighlight(DarkGray)) > Color.red(DarkGray) + 80)
        assertTrue(Color.red(deriveShimmerHighlight(mutedDark)) > Color.red(mutedDark) + 40)
        // Blue tint stays bluish (blue channel stays highest).
        val hiBlue = deriveShimmerHighlight(blue)
        assertTrue(Color.blue(hiBlue) > Color.red(hiBlue), "colored highlight should preserve hue")
        // White text dips below white so shimmer stays visible.
        assertTrue(Color.red(deriveShimmerHighlight(pureWhite)) < 200)
    }

    @Test
    fun shimmerFramesAllocateZeroBytesAfterWarmup() {
        val style = TextStyle(fontSizeSp = 24f, fontWeight = FontWeight.Medium)
        val bitmap = Bitmap.createBitmap(240, 80, Bitmap.Config.ARGB_8888)
        val canvas = AndroidCanvas(bitmap)

        // 1. Direct steady-state shimmer tick + TextNode drawContent: strictly 0 bytes/frame.
        headless(widthDp = 240, heightDp = 80, density = 1f) {
                Text("Thinking…", style = style, color = DarkGray, modifier = Modifier.shimmer())
            }
            .use { app ->
                app.frame()
                val textNode = app.root.child(0) as TextNode
                val shimmerState = assertNotNull(textNode.shimmer)
                val runner = shimmerState.runner
                val dtNanos = 16_666_667.0

                // Warm up JIT, cached LinearGradient, and Android Shader's internal mLocalMatrix.
                repeat(60) {
                    runner.step(dtNanos)
                    textNode.drawContent(canvas, 0f, 0f)
                }

                val samples = 120
                val before = PerfGuardHelpers.allocatedBytes()
                repeat(samples) {
                    runner.step(dtNanos)
                    textNode.drawContent(canvas, 0f, 0f)
                }
                val perFrame = (PerfGuardHelpers.allocatedBytes() - before) / samples
                println("PERF_GUARD textShimmerDirect: $perFrame B/frame")
                assertEquals(
                    0L,
                    perFrame,
                    "Steady-state shimmer tick + draw must allocate 0 B/frame (allocated $perFrame B)",
                )
            }

        // 1b. Wrapped text takes the StaticLayout path: Android's Shader.setLocalMatrix discards
        // the
        // native shader, and re-creating it registers a native-allocation cleaner (~300 B). Plain
        // wrapped text allocates 0 B here, so this bounds the platform's cost and nothing more.
        headless(widthDp = 240, heightDp = 80, density = 1f) {
                Text(
                    "Thinking\nabout it",
                    style = style,
                    color = DarkGray,
                    modifier = Modifier.shimmer(),
                )
            }
            .use { app ->
                app.frame()
                val textNode = app.root.child(0) as TextNode
                val runner = assertNotNull(textNode.shimmer).runner
                repeat(60) {
                    runner.step(16_666_667.0)
                    textNode.drawContent(canvas, 0f, 0f)
                }
                val before = PerfGuardHelpers.allocatedBytes()
                repeat(120) {
                    runner.step(16_666_667.0)
                    textNode.drawContent(canvas, 0f, 0f)
                }
                val perFrame = (PerfGuardHelpers.allocatedBytes() - before) / 120
                assertTrue(
                    perFrame <= 512L,
                    "multi-line shimmer allocated $perFrame B/frame (budget 512)",
                )
            }

        // 2. Full headless frame guard (PerfGuardTest style: subtracts Robolectric redraw
        // baseline).
        val baseline =
            (1..3).minOf {
                PerfGuardHelpers.measureBaselineRedrawFrameBytes(
                    widthDp = 240,
                    heightDp = 80,
                    density = 1f,
                    warmup = 30,
                    samples = 60,
                )
            }
        var totalPerFrame = 0L
        var active = false
        headless(widthDp = 240, heightDp = 80, density = 1f) {
                Text("Thinking…", style = style, color = DarkGray, modifier = Modifier.shimmer())
            }
            .use { app ->
                repeat(60) { app.frame() }
                totalPerFrame =
                    (1..3).minOf {
                        val before = PerfGuardHelpers.allocatedBytes()
                        repeat(60) { app.frame() }
                        (PerfGuardHelpers.allocatedBytes() - before) / 60
                    }
                active = app.hasPendingWork()
            }
        val net = totalPerFrame - baseline
        println(
            "PERF_GUARD textShimmerHost: total=$totalPerFrame B, baseline=$baseline B, net=$net B"
        )
        assertTrue(active, "shimmer must remain active during measurement")
        // Only TestFrameClock's toTypedArray() + single TextNode redraw over baseline.
        assertTrue(
            net <= 256L,
            "shimmer host frame allocated $net B/frame net (total=$totalPerFrame, baseline=$baseline, budget=256)",
        )
    }

    private fun LNode.findFirstTextNodeAfter(skip: TextNode): TextNode? {
        for (i in 0 until childCount) {
            val c = child(i)
            if (c is TextNode && c !== skip) return c
            val nested = c.findFirstTextNodeAfter(skip)
            if (nested != null) return nested
        }
        return null
    }
}
