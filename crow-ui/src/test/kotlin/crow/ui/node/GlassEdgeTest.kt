package crow.ui.node

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RuntimeShader
import android.graphics.Shader
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The edge of glass with nothing but a plain page beneath, where the edge is all there is to see. A
 * round button, 132 px across at a density of 3, against what iOS 27 draws.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GlassEdgeTest {

    /**
     * The button over a page of one [gray], drawn by the shader [source] for one or many shapes.
     */
    private fun button(gray: Int, source: String = GlassShaders.LiquidSingle): Bitmap {
        val page = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        page.setPixel(0, 0, Color.rgb(gray, gray, gray))
        // Robolectric's older Skia: no color qualifier (plain vectors do), sample() for eval().
        val shader =
            RuntimeShader(
                source.replace("layout(color) ", "").replace("content.eval(", "sample(content, ")
            )
        fun set(name: String, vararg v: Float) = shader.setFloatUniform(name, v)
        shader.setInputShader(
            "content",
            BitmapShader(page, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP),
        )
        if (source === GlassShaders.Liquid) {
            set("rects", *FloatArray(32).also { floatArrayOf(4f, 4f, 132f, 132f).copyInto(it) })
            set("radii", *FloatArray(32).also { it.fill(66f, 0, 4) })
            set("count", 1f)
            set("smoothing", 1f)
            set("arrowA", 0f, 0f, 0f, 0f)
            set("arrowB", 0f, 0f, 0f, 0f)
            set("dispersion", 0f)
            set("touch", 0f, 0f, 0f)
            set("touchRadius", 168f)
        } else {
            set("rect", 4f, 4f, 132f, 132f)
            set("radii", 66f, 66f, 66f, 66f)
        }
        set("corner", 2f)
        set("refractionHeight", 60f)
        set("refractionAmount", 96f)
        set("depth", 0f)
        set("saturation", 1f)
        set("tint", 0.984f, 0.984f, 0.984f, 0.533f)
        set("frost", 1f, 1f, 1f, 0.5f)
        set("fresnel", 0.12f)
        set("rimColor", 1f, 1f, 1f, 0.4f)
        set("outline", 0f, 0f, 0f, 0.31f)
        set("innerShade", 0f, 0f, 0f, 0.016f)
        set("innerReach", 42f)
        set("rimWidth", 3f)
        set("hairline", 1.5f)
        set("outlineTop", 0.27f)
        set("flatDepth", 67.2f)
        set("light", 0.7f, 0.7f)
        val out = Bitmap.createBitmap(140, 140, Bitmap.Config.ARGB_8888)
        val canvas =
            object : Canvas(out) {
                override fun isHardwareAccelerated(): Boolean = true
            }
        canvas.drawColor(Color.rgb(gray, gray, gray))
        canvas.drawPaint(Paint().apply { this.shader = shader })
        return out
    }

    private fun Bitmap.gray(x: Int, y: Int) = Color.green(getPixel(x, y))

    /** The darkest pixel the ray at [degrees] from the middle meets near the edge. */
    private fun Bitmap.hairlineAt(degrees: Int): Int {
        val t = degrees * PI / 180
        return (60..68).minOf { r ->
            gray((70 + r * cos(t)).toInt(), (70 + r * sin(t)).toInt())
        }
    }

    @Test
    fun theHairlineClosesAroundTheGlass() {
        val out = button(gray = 255)
        for (degrees in 0 until 360 step 5) {
            val dark = out.hairlineAt(degrees)
            assertTrue(dark <= 241, "at $degrees degrees: $dark, as good as white")
            assertTrue(dark >= 170, "at $degrees degrees: $dark, a border")
        }
        // iOS: 176 at the sides, 231 at the top.
        assertEquals(176f, out.hairlineAt(0).toFloat(), 8f)
        assertEquals(176f, out.hairlineAt(180).toFloat(), 8f)
        assertEquals(231f, out.hairlineAt(270).toFloat(), 6f)
    }

    /**
     * How much darkness the line adds up to across its width, averaged near [degrees]: everything
     * within one dp (3 px) of its darkest point.
     */
    private fun Bitmap.lineAt(degrees: Int): Float {
        var sum = 0f
        for (d in degrees - 4..degrees + 4) {
            val t = d * PI / 180
            val across = List(36) { i -> between(60 + i * 0.25, cos(t), sin(t)) }
            val darkest = across.indices.minBy { across[it] }
            for (i in maxOf(0, darkest - 12)..minOf(35, darkest + 12)) sum += 255 - across[i]
        }
        return sum
    }

    /** The gray [r] px from the button's middle, between the four pixels around that point. */
    private fun Bitmap.between(r: Double, dx: Double, dy: Double): Float {
        val x = 70 + r * dx - 0.5
        val y = 70 + r * dy - 0.5
        val l = x.toInt()
        val t = y.toInt()
        val u = (x - l).toFloat()
        val v = (y - t).toFloat()
        return (gray(l, t) * (1 - u) + gray(l + 1, t) * u) * (1 - v) +
            (gray(l, t + 1) * (1 - u) + gray(l + 1, t + 1) * u) * v
    }

    @Test
    fun theHairlineFadesAroundTheCornerAsOnIos() {
        val out = button(gray = 255)
        val side = out.lineAt(5)
        // iOS 27's toolbar button, measured the same way, as parts of the line at its side.
        for ((degrees, part) in listOf(25 to 0.82f, 45 to 0.61f, 65 to 0.38f)) assertEquals(
            part,
            out.lineAt(degrees) / side,
            0.09f,
            "at $degrees degrees",
        )
    }

    @Test
    fun theHairlineIsHalfADpWide() {
        val out = button(gray = 255)
        val dark = (4 until 20).map { 255 - out.gray(it, 70) }
        assertTrue(dark[0] > 70 && dark[1] in 25..55, "one and a half pixels: $dark")
        assertTrue(dark.drop(2).all { it <= 8 }, "and no more: $dark")
    }

    @Test
    fun aBrightLineFollowsTheHairlineAtTheTopAndBottom() {
        val out = button(gray = 242)
        for (y in listOf(4..9, 130..135)) {
            val brightest = y.maxOf { out.gray(70, it) }
            assertTrue(brightest >= 253, "$brightest")
        }
        assertTrue((4..9).maxOf { out.gray(it, 70) } < 250, "but not at the sides")
    }

    @Test
    fun glassIsNotDarkerThanALightPage() {
        // Right in the middle, past the shade. iOS: 248 over 242, 253 over 255.
        assertEquals(247f, button(gray = 242).gray(70, 84).toFloat(), 1.5f)
        assertEquals(253f, button(gray = 255).gray(70, 84).toFloat(), 1.5f)
    }

    @Test
    fun theShadeIsFaintAndFallsFromTheTop() {
        val out = button(gray = 255)
        val top = out.gray(70, 4 + 30)
        assertEquals(249f, top.toFloat(), 1f, "as on iOS")
        assertTrue(out.gray(70, 136 - 30) > top + 2, "less from the bottom")
        for (y in 12 until 130) {
            val step = abs(out.gray(70, y) - out.gray(70, y + 1))
            assertTrue(step <= 1, "a step of $step at $y: an edge where there is none")
        }
    }

    @Test
    fun oneShapeAndManyDrawTheSameEdge() {
        val one = button(gray = 242)
        val many = button(gray = 242, GlassShaders.Liquid)
        for (y in 0 until 140) for (x in 0 until 140) {
            val off = abs(one.gray(x, y) - many.gray(x, y))
            assertTrue(off <= 1, "off by $off at $x, $y")
        }
    }

    /**
     * Glass draws its corners in a shader, everything else with a path: they have to look alike.
     */
    @Test
    fun aGlassCardHasTheCornersOfAContinuousShape() {
        for (source in listOf(GlassShaders.SingleShape, GlassShaders.Field)) {
            val call =
                if (source === GlassShaders.Field) "sdgShape(p, r, k)" else "sdgShape(p, r, k, 2.5)"
            val shader =
                RuntimeShader(
                    source +
                        """
                        half4 main(float2 p) {
                            float4 r = float4(0.0, 0.0, 300.0, 200.0);
                            float4 k = float4(60.0 * ${GlassSurface.CONTINUOUS_RADIUS});
                            return half4(half3(half(clamp(0.5 - $call.z, 0.0, 1.0))), 1.0);
                        }
                        """
                )
            if (source === GlassShaders.Field) shader.setFloatUniform("corner", 2.5f)
            val glass = Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888)
            object : Canvas(glass) {
                    override fun isHardwareAccelerated(): Boolean = true
                }
                .drawPaint(Paint().apply { this.shader = shader })
            val card = Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888)
            val path = Path().apply { addContinuousRect(0f, 0f, 300f, 200f, 60f) }
            Canvas(card).drawColor(Color.BLACK)
            Canvas(card).drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
            // Along each row, how far apart the two edges are. The rows above run along the edge,
            // where a hair's difference is many pixels wide; the corner is symmetric.
            for (y in 16 until 95) {
                val a = (0 until 100).sumOf { 255 - glass.gray(it, y) } / 255f
                val b = (0 until 100).sumOf { 255 - card.gray(it, y) } / 255f
                assertEquals(b, a, 0.4f, "row $y")
            }
        }
    }
}
