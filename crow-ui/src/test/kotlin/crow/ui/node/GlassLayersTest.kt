package crow.ui.node

import android.graphics.RenderNode
import crow.ui.GlassStyle
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.dp
import crow.ui.glass
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the glass asks the GPU to fill each frame (Android 13+). The lens layer is the shapes plus
 * the lens's own reach, not the blur's padding, and the shadow is cached in its own layer: together
 * ~1.7 ms of GPU time per frame on a Snapdragon 695 (docs/benchmarks/GLASS.md). The drawing itself
 * is checked on a device: headless rendering draws no RenderNode effects.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GlassLayersTest {

    private fun glassApp(style: GlassStyle): HeadlessApp =
        headless(widthDp = 300, heightDp = 100, density = 1f) {
            crow.ui.Box(Modifier.size(200.dp, 50.dp).glass(style, RoundedCornerShape(25.dp)))
        }

    private fun HeadlessApp.preparedSurface(): GlassSurface {
        settle()
        val surface = root.child(0).glassSurface!!
        surface.prepare(1f / 60f, 0f)
        return surface
    }

    /**
     * Records the backdrop and the lens layer. Robolectric's Skia can't compile the glass shaders
     * (no `layout(color)`), and the lens shader is made after the layer is recorded.
     */
    private fun GlassSurface.recordLensLayer(generation: Long = 1L) {
        val shaderError = runCatching { render(generation) }.exceptionOrNull()
        assertTrue(
            shaderError == null || shaderError.message.orEmpty().contains("layout qualifier"),
            "only the shader compile may fail here: $shaderError",
        )
    }

    @Test
    fun backdropChangeOnlyRecordsTheBackdrop() {
        glassApp(GlassStyle.Regular.copy(shadow = null)).use { app ->
            val s = app.preparedSurface()
            s.recordLensLayer()
            fun layer(name: String): RenderNode {
                val field = GlassSurface::class.java.getDeclaredField(name)
                field.isAccessible = true
                return field.get(s) as RenderNode
            }
            val names = listOf("backdrop", "blurInner", "blurred", "content")
            val layers = names.map(::layer)
            assertEquals(4, layers.distinct().size)
            // Each recording sets its node's position. Leave a marker to distinguish a new
            // display list from reuse of the same RenderNode with its old list.
            for (layer in layers) layer.setPosition(1, 0, layer.width + 1, layer.height)
            s.prepare(1f / 60f, 0f)
            s.recordLensLayer(generation = 2L)
            assertEquals(layers, names.map(::layer))
            assertEquals(listOf(0, 1, 1, 1), layers.map { it.left })
        }
    }

    @Test
    fun compatibleControlsShareOnlyTheBlurAndSplitWhenTheKernelChanges() {
        headless(widthDp = 300, heightDp = 100, density = 1f) {
            crow.ui.Box(Modifier.size(80.dp, 44.dp).glass(GlassStyle.Regular))
            crow.ui.Box(Modifier.size(44.dp, 44.dp).glass(GlassStyle.Regular))
        }.use { app ->
            app.settle()
            val controls = List(2) { checkNotNull(app.root.child(it).glassSurface) }
            val (first, second) = controls
            fun prepare() {
                for (s in controls) s.prepare(1f / 60f, 0f)
                GlassSurface.shareBlurs(controls, ArrayList())
                for (s in controls) s.recordLensLayer()
            }
            prepare()
            val layer = checkNotNull(first.blurLayer)
            assertTrue(layer === second.blurLayer, "compatible controls must share a blur target")
            assertEquals(82, first.lensLayerWidth)
            assertEquals(46, second.lensLayerWidth)
            prepare()
            assertTrue(layer === first.blurLayer)
            second.style = second.style.copy(blur = 4.dp)
            prepare()
            assertTrue(first.blurLayer !== second.blurLayer)
        }
    }

    @Test
    fun stripSlotsKeepDisjointKernelSupportAtOddSizesAndAfterReordering() {
        headless(widthDp = 300, heightDp = 200, density = 1f) {
            crow.ui.Box(Modifier.size(77.dp, 45.dp).glass())
            crow.ui.Box(Modifier.size(55.dp, 63.dp).glass())
            crow.ui.Box(Modifier.size(142.dp, 35.dp).glass())
            crow.ui.Box(Modifier.size(49.dp, 44.dp).glass())
        }.use { app ->
            app.settle()
            val controls = List(4) { checkNotNull(app.root.child(it).glassSurface) }
            for (s in controls) s.prepare(1f / 60f, 0f)
            GlassSurface.shareBlurs(controls, ArrayList())
            for (s in controls) s.recordLensLayer()
            assertTrue(controls.take(3).all { it.blurLayer === controls.first().blurLayer })
            assertTrue(controls.last().blurLayer !== controls.first().blurLayer, "strip exceeded three lenses")
            val random = kotlin.random.Random(695)
            repeat(50) {
                val radius = random.nextInt(2, 7)
                val slots = controls.shuffled(random).take(random.nextInt(2, 4))
                for (s in slots) {
                    s.style = s.style.copy(blur = radius.dp)
                    s.prepare(1f / 60f, 0f)
                }
                GlassSurface.shareBlurs(slots, ArrayList())
                val support = kotlin.math.ceil(1.5 * radius).toInt() + 1
                var end = 0
                for (s in slots) {
                    assertTrue(s.blurX - support >= end, "neighbouring kernels overlap")
                    end = s.blurX + (s.node.measuredWidth + 2 * s.margin + 1) / 2 + support
                    assertTrue(s.blurY >= 0)
                }
            }
        }
    }

    @Test
    fun theLensLayerIsTheShapeNotTheBlursPadding() {
        glassApp(GlassStyle(blur = 12.dp, refractionAmount = 28.dp)).use { app ->
            val s = app.preparedSurface()
            assertEquals(13, s.margin, "the backdrop and blur keep the blur's radius (+1)")
            assertEquals(12, s.lensShift, "the lens needs only 1 px for antialiasing")
            s.recordLensLayer()
            assertEquals(202, s.lensLayerWidth)
            assertEquals(52, s.lensLayerHeight)
        }
    }

    @Test
    fun anInteractiveLensKeepsRoomToSwell() {
        glassApp(GlassStyle(blur = 12.dp, refractionAmount = 28.dp, interactive = true)).use { app
            ->
            val s = app.preparedSurface()
            // Swelling: 2.5% of 200 + 8 dp = 13, so the lens pads 14 and the backdrop as much.
            assertEquals(14, s.margin)
            assertEquals(0, s.lensShift)
            s.recordLensLayer()
            assertEquals(228, s.lensLayerWidth)
        }
    }

    @Test
    fun aLensStrongerThanTheSurfaceKeepsItsReach() {
        // 80 dp of refraction on a 50 dp tall surface can pull from 30 px past its far edge.
        glassApp(GlassStyle(blur = 12.dp, refractionAmount = 80.dp)).use { app ->
            val s = app.preparedSurface()
            assertEquals(31, s.margin)
            assertEquals(0, s.lensShift)
            s.recordLensLayer()
            assertEquals(262, s.lensLayerWidth)
        }
    }

    @Test
    fun theLensSeesItsShapesInItsOwnLayersCoordinates() {
        glassApp(GlassStyle(blur = 12.dp, refractionAmount = 28.dp)).use { app ->
            val s = app.preparedSurface()
            assertEquals(1, GlassEffects.fillShapes(s, shift = 0f))
            val padded = GlassEffects.rects.copyOf(4)
            assertEquals(13f, padded[0], "the shape sits inside the backdrop's padding")
            GlassEffects.fillShapes(s, shift = s.lensShift.toFloat())
            assertEquals(1f, GlassEffects.rects[0], "and 1 px inside the lens layer")
            assertEquals(1f, GlassEffects.rects[1])
            assertEquals(padded[2], GlassEffects.rects[2], "the size doesn't move")
        }
    }

    @Test
    fun theShadowIsDrawnFromACachedLayer() {
        assertTrue(
            GlassEffects.newShadowNode().useCompositingLayer,
            "the shader runs when the shadow changes, not every frame",
        )
    }
}
