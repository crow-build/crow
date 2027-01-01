package crow.ui.node

import android.graphics.RenderNode
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.CompositingStrategy
import crow.ui.Modifier
import crow.ui.background
import crow.ui.dp
import crow.ui.graphicsLayer
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `graphicsLayer { compositingStrategy }` decides whether the node's RenderNode is drawn through a
 * cached offscreen buffer. Streaming Markdown switches it on and off per frame of a reply, so it
 * must follow the signal both ways and fall back to [CompositingStrategy.Auto] when the block no
 * longer sets it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CompositingStrategyTest {

    private fun HeadlessApp.drawHardware() {
        val rn = RenderNode("compositing-strategy-test-hw")
        rn.setPosition(0, 0, widthPx, heightPx)
        val c = rn.beginRecording()
        try {
            host.draw(c)
        } finally {
            rn.endRecording()
        }
    }

    @Test
    fun theLayerUsesAnOffscreenBufferOnlyWhileTheBlockAsksForOne() {
        var offscreen by signal(false)
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Box(
                    Modifier.size(40.dp, 40.dp)
                        .graphicsLayer {
                            // Set only in one branch: the other must read back as Auto.
                            if (offscreen) compositingStrategy = CompositingStrategy.Offscreen
                        }
                        .background(0xFFFFFFFF.toInt())
                )
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                val box = app.root.child(0)
                fun layer() = checkNotNull(box.extOrNull?.layer) { "the box draws through a layer" }
                assertFalse(layer().useCompositingLayer, "Auto draws straight into the parent")

                offscreen = true
                flush()
                app.drawHardware()
                assertTrue(layer().useCompositingLayer, "Offscreen caches the layer in a buffer")

                offscreen = false
                flush()
                app.drawHardware()
                assertFalse(layer().useCompositingLayer, "the buffer is released when it stops")
                assertEquals(40 + 2 * LayerReach.SPARE, layer().width)
            }
    }
}
