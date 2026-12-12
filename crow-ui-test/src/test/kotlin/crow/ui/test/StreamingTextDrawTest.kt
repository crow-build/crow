package crow.ui.test

import android.graphics.Bitmap
import android.graphics.Canvas
import crow.signals.flush
import crow.signals.signal
import crow.ui.Text
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class StreamingTextDrawTest {
    @Test
    fun aDeltaAfterLayoutDoesNotBlankTheReasoningPanel() {
        val reasoning = signal("Step 1\nWeighing options")
        headless(widthDp = 240, heightDp = 160, density = 1f) {
            Text(reasoning.value, color = 0xff00ff00.toInt())
        }.use { app ->
            app.settle()
            val image = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(image)
            fun hasInk(): Boolean {
                image.eraseColor(0)
                app.host.draw(canvas)
                return (0 until image.height).any { y ->
                    (0 until image.width).any { x -> image.getPixel(x, y) != 0 }
                }
            }
            assertTrue(hasInk(), "initial multiline text")
            reasoning.value += " carefully"
            flush()
            // A frame can record a dirty layer before the next traversal measures the new text.
            assertTrue(hasInk(), "streamed text disappeared between layout and draw")
            app.frame()
            app.find("Weighing options carefully")
            assertTrue(hasInk())
        }
    }
}
