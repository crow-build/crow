package crow.ui.node

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.Shader
import crow.ui.GlassStyle
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [GlassStyle.lift]: smoked glass over pages of one color, against iOS 27's dark toolbar button.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GlassLiftTest {
    private val smoked = GlassStyle(saturation = 1.38f, tint = 0x64525252, lift = 0.6f)

    /** Pages and the button's middle over them, photographed on iOS 27.3. */
    private val ios =
        listOf(
            0x000000 to 0x202020,
            0x1C1C1C to 0x3B3B3B,
            0x4D4D4D to 0x646464,
            0x999999 to 0x949494,
            0xFFFFFF to 0xB9B9B9,
            0x5A1414 to 0x862E2E,
            0x101850 to 0x2C367D,
            0x28A03C to 0x25AA3C,
            0xFFA000 to 0xF59300,
        )

    /** The middle of a button over [page]; [flat] takes the shader's short way through there. */
    private fun middle(source: String, page: Int, flat: Boolean): Int {
        val beneath = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        beneath.setPixel(0, 0, page or (0xFF shl 24))
        // Robolectric's older Skia: no color qualifier (plain vectors do), sample() for eval().
        val shader =
            RuntimeShader(
                source.replace("layout(color) ", "").replace("content.eval(", "sample(content, ")
            )
        fun set(name: String, vararg v: Float) = shader.setFloatUniform(name, v)
        shader.setInputShader(
            "content",
            BitmapShader(beneath, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP),
        )
        if (source === GlassShaders.Liquid) {
            set("rects", *FloatArray(32).also { floatArrayOf(4f, 4f, 132f, 132f).copyInto(it) })
            set("radii", *FloatArray(32).also { it.fill(66f, 0, 4) })
            set("count", 1f)
            set("smoothing", 1f)
            set("touchRadius", 168f)
        } else {
            set("rect", 4f, 4f, 132f, 132f)
            set("radii", 66f, 66f, 66f, 66f)
        }
        set("corner", 2f)
        if (source === GlassShaders.Lip) {
            set("band", 30f)
        } else {
            set("refractionHeight", 30f)
            set("flatDepth", if (flat) 33f else 1000f)
            set("hairline", 1.5f)
        }
        set("saturation", smoked.saturation)
        set("lift", smoked.lift)
        set("tint", 0x52 / 255f, 0x52 / 255f, 0x52 / 255f, 0x64 / 255f)
        set("innerReach", 1f)
        set("rimWidth", 3f)
        set("light", 0.7f, 0.7f)
        val out = Bitmap.createBitmap(140, 140, Bitmap.Config.ARGB_8888)
        val canvas =
            object : Canvas(out) {
                override fun isHardwareAccelerated(): Boolean = true
            }
        canvas.drawPaint(Paint().apply { this.shader = shader })
        return out.getPixel(70, 70)
    }

    private fun assertNear(expected: Int, actual: Int, name: String) {
        for (shift in intArrayOf(16, 8, 0)) {
            val off = abs((expected shr shift and 0xFF) - (actual shr shift and 0xFF))
            assertTrue(off <= 4, "$name: #%06X, iOS #%06X".format(actual and 0xFFFFFF, expected))
        }
    }

    @Test
    fun everyShaderShowsPagesAsIosDoes() {
        val shaders =
            listOf(
                "one shape" to GlassShaders.LiquidSingle,
                "many shapes" to GlassShaders.Liquid,
                "lip" to GlassShaders.Lip,
            )
        for ((name, source) in shaders) for (flat in listOf(true, false)) for ((page, glass) in
            ios) assertNear(
            glass,
            middle(source, page, flat),
            "$name, flat $flat, over #%06X".format(page),
        )
    }

    @Test
    fun onlyLightGlassIsOutlinedAtTheTop() {
        assertEquals(0f, GlassEffects.outlineTop(smoked))
        assertEquals(
            0f,
            GlassEffects.outlineTop(GlassStyle.Clear.copy(fallback = 0xEB27272A.toInt())),
        )
        assertEquals(0.27f, GlassEffects.outlineTop(GlassStyle.Clear))
        assertEquals(0.27f, GlassEffects.outlineTop(GlassStyle(tint = 0x88FBFBFB.toInt())))
    }

    @Test
    fun theToneOfTheGlassIsWhatTheShaderDraws() {
        for ((page, glass) in ios) {
            val gray = Color.green(page)
            if (Color.red(page) != gray || Color.blue(page) != gray) continue
            assertEquals(Color.green(glass) / 255f, seenThrough(smoked, gray / 255f), 0.012f)
        }
        // Without a lift it is the tint alone; a strong one stops at white.
        assertEquals(0.5f, seenThrough(GlassStyle(tint = 0), 0.5f), 1e-4f)
        assertEquals(1f, seenThrough(GlassStyle(tint = 0, lift = 3f), 0.8f), 1e-4f)
    }
}
