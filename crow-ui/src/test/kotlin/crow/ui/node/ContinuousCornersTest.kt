package crow.ui.node

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import crow.runtime.LayoutDirection
import crow.runtime.Ui
import crow.ui.Box
import crow.ui.ContinuousCornerShape
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.SharedTransitionDraw
import crow.ui.background
import crow.ui.border
import crow.ui.clip
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.fillMaxSize
import crow.ui.size
import crow.ui.test.headless
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** Continuous corners: the curve itself, and every place a shape can be drawn. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ContinuousCornersTest {

    /** Points along [path], about [step] apart. */
    private fun points(path: Path, step: Float = 0.02f): List<FloatArray> {
        val measure = PathMeasure(path, false)
        val n = (measure.length / step).toInt()
        return List(n + 1) { i ->
            FloatArray(2).also { measure.getPosTan(measure.length * i / n, it, null) }
        }
    }

    private fun distance(x: Float, y: Float, points: List<FloatArray>): Float = points.minOf {
        hypot(it[0] - x, it[1] - y)
    }

    private fun continuous(w: Float, h: Float, radius: Float, smooth: Float = 1f) =
        Path().apply {
            addCorners(0f, 0f, w, h, FloatArray(CORNERS) { if (it < 8) radius else smooth })
        }

    /**
     * The top left corner SwiftUI gives for `RoundedRectangle(cornerRadius: 10, style:
     * .continuous).path(in:)` on macOS 27: the numbers of its `move` and three `curve`s.
     */
    private fun swiftUi(vararg c: Float) =
        Path().apply {
            moveTo(c[0], c[1])
            for (i in 2 until c.size step 6) cubicTo(
                c[i],
                c[i + 1],
                c[i + 2],
                c[i + 3],
                c[i + 4],
                c[i + 5],
            )
        }

    /** A [w] x [h] rectangle with a radius of 10 has SwiftUI's [corner], and so at other sizes. */
    private fun assertDraws(corner: Path, w: Float, h: Float) {
        for ((size, most) in listOf(1f to 0.04f, 4.8f to 0.14f, 20f to 0.15f)) {
            val expected = Path(corner).apply { transform(Matrix().apply { setScale(size, size) }) }
            val ours =
                points(continuous(w * size, h * size, 10f * size)).filter {
                    it[0] <= w * size / 2f + 0.1f && it[1] <= h * size / 2f + 0.1f
                }
            for (p in points(expected, 0.25f * size)) {
                val off = distance(p[0], p[1], ours)
                assertTrue(off < most, "$size: SwiftUI's curve at ${p[0]}, ${p[1]} is $off away")
            }
        }
    }

    /**
     * Android draws a convex path of quadratics quickly, and one that is neither slowly: whatever
     * the size, the radii and the place, rounding included, ours is both.
     */
    @Test
    fun itIsQuickToDraw() {
        val random = Random(11)
        repeat(20_000) { n ->
            val w = 4f + random.nextFloat() * 1000f
            val h = 4f + random.nextFloat() * (if (n % 2 == 0) 100f else 2000f)
            val l = random.nextFloat() * 1000f
            val t = random.nextFloat() * 2000f
            val radii = FloatArray(CORNERS)
            val even = 200f * random.nextFloat().pow(4)
            for (i in 0 until 4) {
                val r =
                    if (n % 3 == 0) random.nextInt(3) * 100f * random.nextFloat().pow(4) else even
                radii[i * 2] = r
                radii[i * 2 + 1] = r
            }
            radii.setSmoothness(1f)
            val path = CountingPath().apply { addCorners(l, t, l + w, t + h, radii) }
            assertEquals(0, path.cubics)
            assertTrue(path.quadratics <= if (radii.all { it <= 48f }) 16 else 24)
            @Suppress("DEPRECATION") // since Android 10 any path can cast a shadow; still true
            assertTrue(path.isConvex, "$w x $h at $l, $t with ${radii.toList()}")
        }
    }

    private class CountingPath : Path() {
        var cubics = 0
        var quadratics = 0

        override fun quadTo(a: Float, b: Float, c: Float, d: Float) {
            quadratics++
            super.quadTo(a, b, c, d)
        }

        override fun cubicTo(a: Float, b: Float, c: Float, d: Float, e: Float, f: Float) {
            cubics++
            super.cubicTo(a, b, c, d, e, f)
        }
    }

    @Test
    fun withRoomToSpareItIsTheCurveOfSwiftUi() {
        val corner =
            swiftUi(
                0f,
                15.28665f,
                0f,
                10.88490f,
                0f,
                8.68407f,
                0.74911f,
                6.31494f,
                1.69060f,
                3.72824f,
                3.72824f,
                1.69060f,
                6.31494f,
                0.74911f,
                8.68407f,
                0f,
                10.88490f,
                0f,
                15.28665f,
                0f,
            )
        assertDraws(corner, 100f, 100f)
    }

    @Test
    fun whereASideIsShortTheCurveTightensAlongThatSideAlone() {
        val tight =
            swiftUi(
                0f,
                11f,
                0f,
                9.84305f,
                0f,
                8.29156f,
                0.74911f,
                6.31494f,
                1.69060f,
                3.72824f,
                3.72824f,
                1.69060f,
                6.31494f,
                0.74911f,
                8.29156f,
                0f,
                9.84305f,
                0f,
                11f,
                0f,
            )
        assertDraws(tight, 22f, 22f)
        val wide =
            swiftUi(
                0f,
                11f,
                0f,
                9.84305f,
                0f,
                8.29156f,
                0.74911f,
                6.31494f,
                1.69060f,
                3.72824f,
                3.72824f,
                1.69060f,
                6.31494f,
                0.74911f,
                8.68407f,
                0f,
                10.88490f,
                0f,
                15.28665f,
                0f,
            )
        assertDraws(wide, 100f, 22f)
    }

    @Test
    fun aShapeTurningContinuousStartsFromTheCircularOne() {
        val arc = Path().apply { addRoundRect(0f, 0f, 60f, 40f, 12f, 12f, Path.Direction.CW) }
        val ours = points(continuous(60f, 40f, 12f, smooth = 0.0001f))
        for (p in points(arc, 0.5f)) assertTrue(distance(p[0], p[1], ours) < 0.03f)
    }

    /** Any size and any radii: one closed outline that never leaves the box. */
    @Test
    fun itStaysInTheBoxWhateverTheRadii() {
        val random = Random(7)
        repeat(300) {
            val w = 1f + random.nextFloat() * 200f
            val h = 1f + random.nextFloat() * 200f
            val radii = FloatArray(CORNERS)
            for (i in 0 until 4) {
                val r = if (random.nextInt(4) == 0) 0f else random.nextFloat() * 150f
                radii[i * 2] = r
                radii[i * 2 + 1] = r
            }
            radii.setSmoothness(random.nextFloat())
            val path = Path().apply { addCorners(0f, 0f, w, h, radii) }
            val measure = PathMeasure(path, false)
            assertTrue(measure.isClosed)
            assertTrue(measure.length <= 2 * (w + h) + 0.1f, "no loops: ${measure.length}")
            val at = FloatArray(2)
            for (i in 0..200) {
                measure.getPosTan(measure.length * i / 200, at, null)
                assertTrue(
                    at[0] in -0.01f..w + 0.01f && at[1] in -0.01f..h + 0.01f,
                    at.toList().toString(),
                )
            }
        }
    }

    // --- Where shapes are drawn ----------------------------------------------------------------

    private val ink = 0xFF204060.toInt()
    private val shape = ContinuousCornerShape(40.dp)

    private fun draw(
        name: String,
        direction: LayoutDirection = LayoutDirection.Ltr,
        content: @Ui () -> Unit,
    ): Bitmap {
        val file = File("build/continuous-corners/$name.png").apply { parentFile?.mkdirs() }
        headless(
                widthDp = 120,
                heightDp = 120,
                density = 1f,
                layoutDirection = direction,
                content = content,
            )
            .use { app ->
                app.settle()
                app.png(file)
            }
        return BitmapFactory.decodeFile(file.absolutePath)
    }

    /** What a 120 px box with corners of 40 px looks like, painted straight on a canvas. */
    private fun reference(stroke: Float = 0f): Bitmap {
        val out = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink }
        val half = stroke / 2
        if (stroke > 0f) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = stroke
        }
        val path = Path()
        path.addContinuousRect(half, half, 120 - half, 120 - half, 40 - half)
        canvas.drawPath(path, paint)
        return out
    }

    private fun worstDifference(a: Bitmap, b: Bitmap): Int {
        var worst = 0
        for (y in 0 until 120) for (x in 0 until 120) worst =
            maxOf(worst, abs(Color.red(a.getPixel(x, y)) - Color.red(b.getPixel(x, y))))
        return worst
    }

    private fun assertLooksLike(expected: Bitmap, actual: Bitmap) {
        val worst = worstDifference(expected, actual)
        assertTrue(worst <= 24, "a pixel is $worst off")
    }

    @Test
    fun anArcIsNotMistakenForIt() {
        val arc =
            draw("arc") {
                Page { Box(Modifier.size(120.dp).background(ink, RoundedCornerShape(40.dp))) {} }
            }
        assertTrue(worstDifference(reference(), arc) > 60)
    }

    @Test
    fun backgroundsAreContinuous() {
        assertLooksLike(
            reference(),
            draw("background") { Page { Box(Modifier.size(120.dp).background(ink, shape)) {} } },
        )
    }

    @Test
    fun aSecondBackgroundIsToo() {
        val white = 0xFFFFFFFF.toInt()
        assertLooksLike(
            reference(),
            draw("stacked") {
                Page { Box(Modifier.size(120.dp).background(white).background(ink, shape)) {} }
            },
        )
    }

    @Test
    fun clipsAreContinuous() {
        assertLooksLike(
            reference(),
            draw("clip") {
                Page {
                    Box(Modifier.size(120.dp).clip(shape)) {
                        Box(Modifier.fillMaxSize().background(ink)) {}
                    }
                }
            },
        )
    }

    @Test
    fun bordersAreContinuous() {
        assertLooksLike(
            reference(stroke = 4f),
            draw("border") { Page { Box(Modifier.size(120.dp).border(4.dp, ink, shape)) {} } },
        )
    }

    @Test
    fun readingRightToLeftMirrorsThemAndKeepsTheCurve() {
        val one = ContinuousCornerShape(topStart = 40.dp)
        fun box(name: String, direction: LayoutDirection) =
            draw(name, direction) { Page { Box(Modifier.size(120.dp).background(ink, one)) {} } }
        val ltr = box("ltr", LayoutDirection.Ltr)
        val rtl = box("rtl", LayoutDirection.Rtl)
        for (y in 0 until 120) for (x in 0 until 120) {
            val off = Color.red(ltr.getPixel(x, y)) - Color.red(rtl.getPixel(119 - x, y))
            assertTrue(abs(off) <= 24, "$off at $x, $y")
        }
    }

    @Test
    fun customDrawingCanBe() {
        assertLooksLike(
            reference(),
            draw("custom") {
                Page {
                    Box(
                        Modifier.size(120.dp).drawBehind {
                            drawRoundRect(ink, 40f, continuous = true)
                        }
                    ) {}
                }
            },
        )
    }

    @Test
    fun aMovingElementBlendsFromOneCurveToTheOther() {
        val card = cornersOf(20f, 20f, 20f, 20f, continuous = true)
        val photo = cornersOf(8f, 8f, 8f, 8f, continuous = false)
        val out = FloatArray(CORNERS)
        SharedTransitionDraw.lerpRadii8(card, photo, 0.25f, out)
        assertEquals(17f, out[0])
        assertEquals(0.75f, out.smoothness)
        // A full page has no corners, so there is nothing to blend to.
        SharedTransitionDraw.lerpRadii8(card, FloatArray(CORNERS), 0.5f, out)
        assertEquals(1f, out.smoothness)
        SharedTransitionDraw.lerpRadii8(FloatArray(CORNERS), card, 0.5f, out)
        assertEquals(1f, out.smoothness)
    }

    @Ui
    private fun Page(content: @Ui () -> Unit) {
        Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) { content() }
    }
}
