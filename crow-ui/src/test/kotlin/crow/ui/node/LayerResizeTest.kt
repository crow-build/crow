package crow.ui.node

import android.graphics.RenderNode
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.background
import crow.ui.dp
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.width
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A node with its own layer must be recorded again when a layout pass changes its size, even if
 * that layer was recorded (and cleaned) between the change that asked for the layout and the layout
 * itself. Found on a device: Lens's `SegmentedControl` pill learns its width from `onSizeChanged`
 * and stayed invisible on a screen where a frame was drawn before the relayout.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LayerResizeTest {

    private fun HeadlessApp.drawHardware() {
        val rn = RenderNode("layer-resize-test-hw")
        rn.setPosition(0, 0, widthPx, heightPx)
        val c = rn.beginRecording()
        try {
            host.draw(c)
        } finally {
            rn.endRecording()
        }
    }

    @Test
    fun aLayerDrawnBeforeTheLayoutThatResizesItIsRecordedAgainAtItsNewSize() {
        var w by signal(0)
        headless(widthDp = 200, heightDp = 100, density = 1f) {
                Box(Modifier.size(200.dp, 100.dp)) {
                    Box(
                        Modifier.height(20.dp)
                            .width { w.dp }
                            .graphicsLayer { alpha = 0.99f }
                            .background(0xFFFFFFFF.toInt())
                    )
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                val pill = app.root.child(0).child(0)

                // The width changes and the pill's layer is marked dirty...
                w = 80
                flush()
                // ...a frame draws before the relayout runs (recording the layer at width 0)...
                app.drawHardware()
                // ...then the layout gives the pill its new width.
                app.settle()
                app.drawHardware()

                assertEquals(80, pill.measuredWidth)
                val layer = checkNotNull(pill.extOrNull?.layer) { "the pill draws through a layer" }
                val spare = 2 * LayerReach.SPARE // a pixel at each side
                assertEquals(
                    80 + spare,
                    layer.width,
                    "the pill's layer is recorded at its new width",
                )
            }
    }
}
