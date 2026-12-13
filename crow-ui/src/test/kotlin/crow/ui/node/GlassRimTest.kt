package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RuntimeShader
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GlassRimTest {
    @Test
    fun refractedLightStrengthensHorizontalHighlightsAndLeavesEndsDark() {
        // Run the production rim math in isolation. Robolectric lacks the lens's color qualifiers.
        val shader = RuntimeShader(
            GlassShaders.Rim + """
                half4 main(float2 p) {
                    float y = (p.x - 50.5) / 50.0;
                    float2 n = float2(sqrt(max(0.0, 1.0 - y*y)), y);
                    half3 sampleColor = p.y < 1.0 ? half3(0.1) : half3(0.9, 0.6, 0.3);
                    half3 c = rimLight(n, float2(0.0, 1.0), sampleColor);
                    return half4(c, 1.0);
                }
            """
        )
        val bitmap = Bitmap.createBitmap(101, 2, Bitmap.Config.ARGB_8888)
        // Allow Robolectric’s native Skia to evaluate this shader on the bitmap.
        val canvas = object : Canvas(bitmap) {
            override fun isHardwareAccelerated(): Boolean = true
        }
        canvas.drawPaint(Paint().apply { this.shader = shader })
        fun red(x: Int, y: Int) = (bitmap.getPixel(x, y) shr 16) and 255
        for (row in 0..1) {
            assertTrue(red(50, row) == 0)
            for (x in 0 until 50) {
                assertTrue(red(x, row) >= red(x + 1, row))
                assertTrue(red(100 - x, row) >= red(99 - x, row))
            }
            assertTrue(red(0, row) > red(10, row) && red(10, row) > red(50, row))
        }
        assertTrue(red(0, 1) > red(0, 0))
        assertTrue(red(0, 1) > (bitmap.getPixel(0, 1) and 255))
    }
}
