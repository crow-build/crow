package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RenderNode
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Overlay
import crow.ui.Row
import crow.ui.SymbolEffect
import crow.ui.dp
import crow.ui.graphicsLayer
import crow.ui.offset
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.vectorSymbol
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LayerVisibilityAndIconTest {

    private fun HeadlessApp.drawHardware() {
        val rn = RenderNode("layer-visibility-test-hw")
        rn.setPosition(0, 0, widthPx, heightPx)
        val c = rn.beginRecording()
        try {
            host.draw(c)
        } finally {
            rn.endRecording()
        }
    }

    @Test
    fun roundedCardScrimUsesOneRoundRectAndSkipsTransparentPixels() {
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Box(Modifier.size(100.dp).graphicsLayer { cornerRadius = 20f })
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                val card = app.root.child(0)
                val pixels = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
                var rounds = 0
                val canvas = object : Canvas(pixels) {
                    override fun isHardwareAccelerated(): Boolean = true
                    override fun drawRenderNode(node: RenderNode) = Unit

                    override fun drawRoundRect(
                        left: Float, top: Float, right: Float, bottom: Float,
                        rx: Float, ry: Float, paint: Paint,
                    ) {
                        rounds++
                        super.drawRoundRect(left, top, right, bottom, rx, ry, paint)
                    }
                }
                fun draw(alpha: Float) {
                    card.setLayerProperties(
                        cornerTopStart = 20f, cornerTopEnd = 20f,
                        cornerBottomStart = 20f, cornerBottomEnd = 20f,
                        scrimAlpha = alpha,
                    )
                    card.draw(canvas, 0f, 0f)
                }
                draw(0.5f)
                assertEquals(1, rounds)
                assertEquals(0, pixels.getPixel(0, 0))
                assertEquals(0x7F000000, pixels.getPixel(50, 50))
                draw(0.001f)
                assertEquals(1, rounds)
            }
    }

    @Test
    fun rerecordingAChildAlonePreservesItsTransitionElevation() {
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.size(120.dp).graphicsLayer { shadowElevation = 18f })
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                val child = app.root.child(0)
                val layer = checkNotNull(child.extOrNull?.layer)
                assertEquals(18f, layer.elevation)
                child.invalidateDraw()
                child.recordLayerIfDirty()
                assertEquals(18f, layer.elevation)
            }
    }

    @Test
    fun dormantAndHiddenOnPromotedChildDirtiesEnclosingLayerAndSkipsDormantRecording() {
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.size(200.dp).graphicsLayer { alpha = 0.99f }) {
                    Box(Modifier.size(120.dp).graphicsLayer { alpha = 0.99f })
                    Box(Modifier.size(120.dp).graphicsLayer { alpha = 0.99f })
                }
            }
            .use { app ->
                app.settle()
                // Hardware draw promotes parent, childA, and childB to real RenderNode layers.
                app.drawHardware()
                val parent = app.root.child(0)
                val childA = parent.child(0)
                val childB = parent.child(1)
                app.host.dirtyLayers.clear()

                // Going dormant must dirty the enclosing parent layer so it omits childA,
                // and must not add childA to be recorded at 0x0.
                childA.isDormant = true
                assertTrue(
                    parent in app.host.dirtyLayers,
                    "enclosing layer must re-record when a promoted child goes dormant",
                )
                assertFalse(
                    childA in app.host.dirtyLayers,
                    "dormant child must not be queued for layer recording",
                )

                app.settle()
                app.drawHardware()
                assertEquals(0, childA.measuredWidth)

                // Even if a dormant node's layer is explicitly dirtied, recordLayerIfDirty must
                // skip it.
                app.host.dirtyLayers.clear()
                childA.invalidateDraw()
                childA.recordLayerIfDirty()
                // Waking childA must dirty both childA and its enclosing parent layer.
                app.host.dirtyLayers.clear()
                childA.isDormant = false
                assertTrue(
                    parent in app.host.dirtyLayers,
                    "enclosing layer must re-record when a promoted child wakes",
                )
                assertTrue(
                    childA in app.host.dirtyLayers,
                    "waking promoted child must re-record its own layer",
                )

                app.settle()
                app.drawHardware()
                assertEquals(120, childA.measuredWidth)

                // Same contract for isHidden.
                app.host.dirtyLayers.clear()
                childB.isHidden = true
                assertTrue(
                    parent in app.host.dirtyLayers,
                    "enclosing layer must re-record when a promoted child hides",
                )
            }
    }

    @Test
    fun togglingDormantRepeatedlyDoesNotSpuriouslyPromoteNode() {
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.size(200.dp)) {
                    Box(Modifier.size(100.dp))
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                val tab = app.root.child(0).child(0)
                repeat(5) {
                    tab.isDormant = true
                    app.settle()
                    app.drawHardware()
                    tab.isDormant = false
                    app.settle()
                    app.drawHardware()
                }
                // If tab were promoted to its own layer, invalidateDraw() would queue tab in
                // dirtyLayers.
                app.host.dirtyLayers.clear()
                tab.invalidateDraw()
                assertFalse(
                    tab in app.host.dirtyLayers,
                    "tab visibility switches should not spuriously promote tab root to a layer",
                )
            }
    }

    @Test
    fun iconTriggerDoesNotReplayWhenValueIsUnchanged() {
        val sym = vectorSymbol("star", "M12,2L15,9L22,9L16,14L18,21L12,17L6,21L8,14L2,9L9,9Z")
        var selected by signal(0)
        headless(widthDp = 240, heightDp = 80, density = 1f) {
                Row {
                    for (i in 0 until 3) {
                        var selectedPulse by signal(0)
                        renderEffect({ selected == i }) { isSel, prev ->
                            if (isSel && prev == false) selectedPulse++
                        }
                        Icon(sym, effect = SymbolEffect.Bounce, trigger = selectedPulse)
                    }
                    // Direct boolean trigger for an untouched index (selected == 2 stays false on 0
                    // -> 1).
                    Icon(sym, effect = SymbolEffect.Bounce, trigger = selected == 2)
                }
            }
            .use { app ->
                app.settle()
                val icons = ArrayList<IconNode>()
                app.findAll {
                    if (it is IconNode) icons += it
                    false
                }
                assertEquals(4, icons.size)

                selected = 1
                // Step into the middle of the bounce spring (~100 ms).
                repeat(6) { app.frame(dtMillis = 16L) }

                assertEquals(1f, icons[0].effectScale, "previously selected tab should not bounce")
                assertTrue(
                    icons[1].effectScale > 1.05f,
                    "newly selected tab should bounce, got ${icons[1].effectScale}",
                )
                assertEquals(1f, icons[2].effectScale, "untouched tab should not bounce")
                assertEquals(
                    1f,
                    icons[3].effectScale,
                    "unchanged boolean trigger (false -> false) must not replay bounce",
                )
            }
    }

    @Test
    fun overlayMovementDoesNotBumpMainContentGeneration() {
        var offsetY by signal(0f)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.size(200.dp))
                Overlay(open = true, onDismissRequest = {}) {
                    Box(Modifier.size(100.dp).offset { crow.ui.Offset(0f, offsetY) })
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                val mainBefore = app.host.mainContentGeneration
                val allBefore = app.host.contentGeneration

                offsetY = 40f
                app.settle()

                assertEquals(
                    mainBefore,
                    app.host.mainContentGeneration,
                    "moving an overlay must not invalidate main-tree glass backdrops",
                )
                assertTrue(
                    app.host.contentGeneration > allBefore,
                    "moving an overlay must bump overall contentGeneration for overlay glass",
                )
            }
    }
}
