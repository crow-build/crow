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
            crow.ui.Box(Modifier.size(31.dp, 31.dp).glass())
            crow.ui.Box(Modifier.size(64.dp, 40.dp).glass())
            crow.ui.Box(Modifier.size(40.dp, 40.dp).glass())
        }.use { app ->
            app.settle()
            val controls = List(7) { checkNotNull(app.root.child(it).glassSurface) }
            for (s in controls) s.prepare(1f / 60f, 0f)
            GlassSurface.shareBlurs(controls, ArrayList())
            for (s in controls) s.recordLensLayer()
            assertTrue(controls.take(6).all { it.blurLayer === controls.first().blurLayer })
            assertTrue(controls.last().blurLayer !== controls.first().blurLayer, "strip exceeded six lenses")
            val random = kotlin.random.Random(695)
            repeat(50) {
                val radius = random.nextInt(2, 7)
                val slots = controls.shuffled(random).take(random.nextInt(2, 7))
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
    fun quarterResSurfacesShareBlurStripsAcrossNonConsecutiveSiblings() {
        val blur12 = GlassStyle(blur = 12.dp, refractionAmount = 28.dp)
        val blur14 = GlassStyle(blur = 14.dp, refractionAmount = 20.dp)
        headless(widthDp = 400, heightDp = 800, density = 2f) {
            crow.ui.Box(Modifier.size(360.dp, 56.dp).glass(blur12)) // 0: top bar (12dp)
            crow.ui.Box(Modifier.size(188.dp, 74.dp).glass(blur14)) // 1: panel (14dp)
            crow.ui.Box(Modifier.size(160.dp, 48.dp).glass(blur12)) // 2: toolbar (12dp)
            crow.ui.Box(Modifier.size(52.dp, 52.dp).glass(blur12)) // 3: fab 1 (12dp)
            crow.ui.Box(Modifier.size(52.dp, 52.dp).glass(blur12)) // 4: fab 2 (12dp)
            crow.ui.Box(Modifier.size(360.dp, 60.dp).glass(blur12)) // 5: bottom bar (12dp)
        }.use { app ->
            app.settle()
            val surfaces = List(6) { checkNotNull(app.root.child(it).glassSurface) }
            for (s in surfaces) s.prepare(1f / 60f, 0f)
            GlassSurface.shareBlurs(surfaces, ArrayList())
            for (s in surfaces) s.recordLensLayer()

            val strip1 = checkNotNull(surfaces[0].blurLayer)
            assertTrue(surfaces[2].blurLayer === strip1, "12dp toolbar must join 12dp top bar past 14dp panel")
            assertTrue(surfaces[3].blurLayer === strip1, "12dp fab 1 must join strip 1")
            val panelLayer = checkNotNull(surfaces[1].blurLayer)
            assertTrue(panelLayer !== strip1, "14dp panel must keep its own blur kernel")
            assertTrue(surfaces[4].blurLayer === strip1, "12dp fab 2 must join strip 1")
            assertTrue(surfaces[5].blurLayer === strip1, "12dp bottom bar must join strip 1")

            // Quarter-res gutter: 2 extra sigmas per side (on top of each slot's 1-sigma margin)
            // keeps 3-sigma separation without inflating backdrop width: ceil(2 * 12 * 2 * 0.25) + 1 = 13.
            val support = kotlin.math.ceil(2.0 * 12.0 * 2.0 * 0.25).toInt() + 1
            var end = 0
            for (s in surfaces - surfaces[1]) {
                assertTrue(s.blurX - support >= end, "quarter-res kernels must stay disjoint")
                val sw = kotlin.math.ceil((s.node.measuredWidth + 2 * s.margin) * 0.25).toInt()
                end = s.blurX + sw + support
                assertTrue(s.blurY >= 0)
            }
        }
    }

    @Test
    fun clearChromeSharesItsWideScatter() {
        val chrome = GlassStyle(blur = 1.dp, diffusion = 0.7f, diffusionRadius = 20.dp)
        headless(widthDp = 400, heightDp = 600, density = 2f) {
            crow.ui.Box(Modifier.size(360.dp, 56.dp).glass(chrome))
            crow.ui.Box(Modifier.size(52.dp, 52.dp).glass(chrome))
            crow.ui.Box(Modifier.size(360.dp, 60.dp).glass(chrome))
            crow.ui.Box(Modifier.size(52.dp, 52.dp).glass(chrome.copy(diffusion = 0.4f)))
        }.use { app ->
            app.settle()
            val surfaces = List(4) { checkNotNull(app.root.child(it).glassSurface) }
            fun frame() {
                for (s in surfaces) s.prepare(1f / 60f, 0f)
                GlassSurface.shareBlurs(surfaces, ArrayList())
                for (s in surfaces) s.recordLensLayer()
            }
            frame()
            val shared = checkNotNull(surfaces[0].hazeLayer)
            assertTrue(surfaces[1].hazeLayer === shared && surfaces[2].hazeLayer === shared)
            assertTrue(surfaces[3].hazeLayer !== shared, "a different opacity is its own layer")
            assertTrue(surfaces.all { it.blurLayer == null }, "the sharp picture has no blur layer")

            // Three sigmas around every slot, in texels an eighth of the size. The slot's own
            // margin is one of them.
            val support = kotlin.math.ceil(2.0 * 20.0 * 2.0 * 0.125).toInt() + 1
            var end = 0
            for (s in surfaces.take(3)) {
                assertTrue(s.blurX - support >= end, "neighbouring scatter leaks in")
                val width = s.node.measuredWidth + 2 * s.margin
                end = s.blurX + kotlin.math.ceil(width * 0.125).toInt() + support
            }

            // Glass with both a blur and a scatter draws two pictures of its backdrop, which one
            // slot can't hold: each keeps its own layers.
            for (s in surfaces) s.style = chrome.copy(blur = 12.dp)
            frame()
            assertEquals(4, surfaces.map { it.hazeLayer }.toSet().size)
            assertEquals(4, surfaces.map { it.blurLayer }.toSet().size)
            assertTrue(surfaces.all { it.blurX == 0 && it.blurY == 0 })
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

    @Test
    fun singleShapeLensShaderOmitsMultiShapeLoopAndDispersion() {
        assertTrue(
            !GlassShaders.LiquidSingle.contains("rects[8]") &&
                !GlassShaders.LiquidSingle.contains("sdgTriangle") &&
                !GlassShaders.LiquidSingle.contains("dispersion"),
            "LiquidSingle must stay free of multi-shape loop, arrow SDF, and dispersion fetches",
        )
        assertTrue(
            GlassShaders.LiquidSingle.contains("uniform float4 rect;") &&
                GlassShaders.LiquidSingle.contains("sdgShape(coord, rect, radii, corner)"),
            "LiquidSingle must evaluate a single rect directly",
        )
    }

    @Test
    fun quarterResInteractiveStripPreservesThreeSigmaSeparationFromLensBoundary() {
        val interactiveBlur12 =
            GlassStyle(blur = 12.dp, refractionAmount = 28.dp, interactive = true)
        headless(widthDp = 400, heightDp = 300, density = 2f) {
            crow.ui.Box(Modifier.size(200.dp, 50.dp).glass(interactiveBlur12))
            crow.ui.Box(Modifier.size(200.dp, 50.dp).glass(interactiveBlur12))
        }.use { app ->
            app.settle()
            val surfaces = List(2) { checkNotNull(app.root.child(it).glassSurface) }
            for (s in surfaces) s.prepare(1f / 60f, 0f)
            GlassSurface.shareBlurs(surfaces, ArrayList())
            for (s in surfaces) s.recordLensLayer()

            val (s0, s1) = surfaces
            assertTrue(s0.blurLayer === s1.blurLayer, "interactive 12dp controls share a quarter-res strip")
            assertEquals(0, s0.lensShift, "interactive swell makes lensMargin == margin (lensShift == 0)")

            val sigma3 = kotlin.math.ceil(3.0 * 12.0 * 2.0 * 0.25).toInt() + 1
            val sw0 = kotlin.math.ceil((s0.node.measuredWidth + 2 * s0.margin) * 0.25).toInt()
            val slot0LensRight = s0.blurX + sw0 - kotlin.math.floor(s0.lensShift * 0.25).toInt()
            val slot1BackdropLeft = (s0.blurX + sw0 + s1.blurX) / 2
            val separation = slot1BackdropLeft - slot0LensRight
            assertTrue(
                separation >= sigma3,
                "quarter-res interactive lens edge must stay >= 3 sigmas ($sigma3 texels) from neighbor backdrop, got $separation",
            )
        }
    }

    @Test
    fun blurStripRebuildsWhenOnlyBlurRadiusChangesWithSameSlotWidths() {
        // Interactive swell margin on 80x44 at density=1 is 11px, which dominates both 4dp (5px)
        // and 6dp (7px) blur margins: slot widths, heights, scale (0.5), and gutter stay identical,
        // isolating BlurStrip.matches' radius check.
        val interactive4 = GlassStyle(blur = 4.dp, interactive = true)
        headless(widthDp = 300, heightDp = 120, density = 1f) {
            crow.ui.Box(Modifier.size(80.dp, 44.dp).glass(interactive4))
            crow.ui.Box(Modifier.size(80.dp, 44.dp).glass(interactive4))
        }.use { app ->
            app.settle()
            val controls = List(2) { checkNotNull(app.root.child(it).glassSurface) }
            val (first, second) = controls
            fun runFrame(gen: Long) {
                for (s in controls) s.prepare(1f / 60f, 0f)
                GlassSurface.shareBlurs(controls, ArrayList())
                for (s in controls) s.recordLensLayer(gen)
            }

            runFrame(1L)
            val stripBefore = checkNotNull(first.blurLayer)
            assertTrue(stripBefore === second.blurLayer, "controls must share initial half-res strip")
            val marginBefore = first.margin

            val interactive6 = interactive4.copy(blur = 6.dp)
            first.style = interactive6
            second.style = interactive6
            runFrame(2L)

            assertEquals(
                marginBefore,
                first.margin,
                "test setup requires identical margin/slot width across the blur radius change",
            )
            val stripAfter = checkNotNull(first.blurLayer)
            assertTrue(stripAfter === second.blurLayer, "controls still share a strip at 6dp")
            assertTrue(
                stripAfter !== stripBefore,
                "changing only blur radius while slot widths match must rebuild BlurStrip",
            )
        }
    }

    @Test
    fun singleShapeShaderSelectedOnlyForOnePlainNonArrowNonDispersiveUntouchedShape() {
        val plain = GlassStyle.Regular.copy(dispersion = 0f, interactive = true)
        glassApp(plain).use { app ->
            val s = app.preparedSurface()

            // 1. One plain, non-arrow, non-dispersive, untouched shape -> single shader.
            s.recordLensLayer(1L)
            assertTrue(s.shouldUseSingleShader(), "one plain shape must select single shader")
            assertTrue(s.selectedSingleShader, "applyEffect must choose LiquidSingle for one plain shape")

            // 2. Arrow shape -> full shader.
            s.arrowSource = { floatArrayOf(10f, 50f, 30f, 50f, 20f, 62f, 2f) }
            s.prepare(1f / 60f, 0f)
            s.recordLensLayer(2L)
            assertTrue(!s.shouldUseSingleShader(), "arrow shape must select full shader")
            assertTrue(!s.selectedSingleShader, "applyEffect must choose Liquid when arrow is present")

            // Removing arrow returns to single shader.
            s.arrowSource = null
            s.prepare(1f / 60f, 0f)
            s.recordLensLayer(3L)
            assertTrue(s.shouldUseSingleShader())
            assertTrue(s.selectedSingleShader)

            // 3. Dispersion > 0 -> full shader.
            s.style = plain.copy(dispersion = 0.08f)
            s.prepare(1f / 60f, 0f)
            s.recordLensLayer(4L)
            assertTrue(!s.shouldUseSingleShader(), "dispersion > 0 must select full shader")
            assertTrue(!s.selectedSingleShader, "applyEffect must choose Liquid when dispersion > 0")

            // Removing dispersion returns to single shader.
            s.style = plain
            s.prepare(1f / 60f, 0f)
            s.recordLensLayer(5L)
            assertTrue(s.shouldUseSingleShader())
            assertTrue(s.selectedSingleShader)

            // 4. Touched / highlight > 0.001 -> full shader.
            s.touchDown(50f, 25f)
            s.prepare(1f / 60f, 0f)
            s.recordLensLayer(6L)
            assertTrue(!s.shouldUseSingleShader(), "touched/highlighted surface must select full shader")
            assertTrue(!s.selectedSingleShader, "applyEffect must choose Liquid while touch highlight is active")
        }

        // 5. Two shapes in a GlassGroup -> full shader.
        headless(widthDp = 300, heightDp = 100, density = 1f) {
            crow.ui.GlassGroup(Modifier.size(200.dp, 60.dp), style = plain) {
                crow.ui.Row {
                    crow.ui.Box(Modifier.size(60.dp, 40.dp).glass(plain))
                    crow.ui.Box(Modifier.size(60.dp, 40.dp).glass(plain))
                }
            }
        }.use { app ->
            app.settle()
            val groupSurface = checkNotNull(app.root.child(0).glassSurface)
            groupSurface.prepare(1f / 60f, 0f)
            assertEquals(2, groupSurface.shapes.size)
            groupSurface.recordLensLayer(1L)
            assertTrue(!groupSurface.shouldUseSingleShader(), "2-shape group must select full shader")
            assertTrue(!groupSurface.selectedSingleShader, "applyEffect must choose Liquid for 2 shapes")
        }

        // 6. Single shrinking ghost shape -> full shader.
        headless(widthDp = 300, heightDp = 100, density = 1f) {
            crow.ui.GlassGroup(Modifier.size(200.dp, 60.dp), style = plain) {
                crow.ui.Box(Modifier.size(60.dp, 40.dp).glass(plain))
            }
        }.use { app ->
            app.settle()
            val groupNode = app.root.child(0)
            val groupSurface = checkNotNull(groupNode.glassSurface)
            val memberSurface = checkNotNull(groupNode.child(0).glassSurface)
            groupSurface.prepare(1f / 60f, 0f)
            groupSurface.removeMember(memberSurface)
            groupSurface.prepare(1f / 60f, 0f)
            assertEquals(1, groupSurface.shapes.size)
            assertTrue(groupSurface.shapes[0].ghost)
            groupSurface.recordLensLayer(2L)
            assertTrue(!groupSurface.shouldUseSingleShader(), "ghost shape must select full shader")
            assertTrue(!groupSurface.selectedSingleShader, "applyEffect must choose Liquid for a ghost shape")
        }
    }
}
