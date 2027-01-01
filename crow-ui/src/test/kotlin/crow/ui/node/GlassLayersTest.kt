package crow.ui.node

import android.graphics.RectF
import android.graphics.RenderNode
import crow.ui.GlassStyle
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.dp
import crow.ui.glass
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random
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
            val names = listOf("backdrop", "blurred", "content")
            val layers = names.map(::layer)
            assertEquals(3, layers.distinct().size)
            // Each recording sets its node's position. Leave a marker to distinguish a new
            // display list from reuse of the same RenderNode with its old list.
            for (layer in layers) layer.setPosition(1, 0, layer.width + 1, layer.height)
            s.prepare(1f / 60f, 0f)
            s.recordLensLayer(generation = 2L)
            assertEquals(layers, names.map(::layer))
            assertEquals(listOf(0, 1, 1), layers.map { it.left })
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

    /** A sheet at half height: a tall node whose shape the app draws shorter, its top in place. */
    @Test
    fun theLayersEndWhereAShortenedShapeDoes() {
        val style = GlassStyle(blur = 12.dp, refractionAmount = 28.dp)
        headless(widthDp = 300, heightDp = 1100, density = 1f) {
                crow.ui.Box(Modifier.size(200.dp, 1000.dp).glass(style, RoundedCornerShape(25.dp)))
            }
            .use { app ->
                val s = app.preparedSurface()
                fun drawnAt(height: Float): Int {
                    s.morphTo(1f, height / 1000f, dy = (height - 1000f) / 2f)
                    s.prepare(1f / 60f, 0f)
                    s.recordLensLayer()
                    return s.lensLayerHeight
                }
                val full = drawnAt(1000f)
                assertTrue(full in 1002..1040, "whole at full height: $full")
                assertEquals(512, drawnAt(400f), "400 px and its padding, in steps of 256")
                val blur = s.blurLayer as RenderNode
                assertTrue(blur.height < 512, "the blur is cut with it: ${blur.height}")
                assertEquals(512, drawnAt(450f), "a small move keeps the layers it has")
                assertEquals(full, drawnAt(1000f), "and it is whole again")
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
            GlassEffects.newShadowNode(isKept = true).useCompositingLayer,
            "the shader runs when the shadow changes, not every frame",
        )
    }

    @Test
    fun theShadowIsLeftOutOnlyWhereThereIsNone() {
        val random = Random(7)
        var holes = 0
        repeat(60) {
            val w = random.nextInt(4, 290)
            val h = random.nextInt(4, 190)
            val corner = random.nextInt(0, 120)
            headless(widthDp = 300, heightDp = 200, density = 1f) {
                    crow.ui.Box(
                        Modifier.size(w.dp, h.dp)
                            .glass(GlassStyle.Regular, RoundedCornerShape(corner.dp))
                    )
                }
                .use { app ->
                    val s = app.preparedSurface()
                    val hole = RectF()
                    val l = -20.25f
                    val t = -11.5f
                    if (!s.findShadowHole(l, t, hole)) return@use
                    holes++
                    val r = s.swelled(s.shapes.single()).copyOf()
                    val radius = s.drawnRadii(s.shapes.single(), r[2], r[3]).max()
                    val where = "$w x $h, corner $corner: $hole in ${r.toList()}"
                    // The distance to a rounded rectangle, at the hole's corners: none is closer.
                    for (x in listOf(hole.left, hole.right)) for (y in
                        listOf(hole.top, hole.bottom)) {
                        val dx = abs(x - r[0] - r[2] / 2f) - r[2] / 2f + radius
                        val dy = abs(y - r[1] - r[3] / 2f) - r[3] / 2f + radius
                        val out = hypot(max(dx, 0f), max(dy, 0f)) + min(max(dx, dy), 0f) - radius
                        assertTrue(out <= -1f, "$where: $out px from the edge")
                    }
                    for (d in
                        listOf(hole.left - l, hole.top - t, hole.right - l, hole.bottom - t)) {
                        assertEquals(d.roundToInt().toFloat(), d, 0.001f, "$where: on whole pixels")
                    }
                }
        }
        assertTrue(holes > 30, "only $holes shapes had any")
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
    fun aNewBlurRadiusAloneUpdatesTheBlur() {
        // The room to swell is wider than either blur, so no size changes with the radius.
        glassApp(GlassStyle(blur = 4.dp, interactive = true)).use { app ->
            val s = app.preparedSurface()
            s.recordLensLayer()
            val before = s.margin
            val blur = checkNotNull(s.blurLayer) as RenderNode
            blur.setPosition(1, 0, blur.width + 1, blur.height) // recording sets it back
            s.style = s.style.copy(blur = 6.dp)
            s.prepare(1f / 60f, 0f)
            s.recordLensLayer(generation = 2L)
            assertEquals(before, s.margin, "the test needs the same sizes")
            assertEquals(0, (s.blurLayer as RenderNode).left, "the blur kept its old radius")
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
            assertTrue(
                s.selectedSingleShader,
                "applyEffect must choose LiquidSingle for one plain shape",
            )

            // 2. Arrow shape -> full shader.
            s.arrowSource = { floatArrayOf(10f, 50f, 30f, 50f, 20f, 62f, 2f) }
            s.prepare(1f / 60f, 0f)
            s.recordLensLayer(2L)
            assertTrue(!s.shouldUseSingleShader(), "arrow shape must select full shader")
            assertTrue(
                !s.selectedSingleShader,
                "applyEffect must choose Liquid when arrow is present",
            )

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
            assertTrue(
                !s.selectedSingleShader,
                "applyEffect must choose Liquid when dispersion > 0",
            )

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
            assertTrue(
                !s.shouldUseSingleShader(),
                "touched/highlighted surface must select full shader",
            )
            assertTrue(
                !s.selectedSingleShader,
                "applyEffect must choose Liquid while touch highlight is active",
            )
        }

        // 5. Two shapes in a GlassGroup -> full shader.
        headless(widthDp = 300, heightDp = 100, density = 1f) {
                crow.ui.GlassGroup(Modifier.size(200.dp, 60.dp), style = plain) {
                    crow.ui.Row {
                        crow.ui.Box(Modifier.size(60.dp, 40.dp).glass(plain))
                        crow.ui.Box(Modifier.size(60.dp, 40.dp).glass(plain))
                    }
                }
            }
            .use { app ->
                app.settle()
                val groupSurface = checkNotNull(app.root.child(0).glassSurface)
                groupSurface.prepare(1f / 60f, 0f)
                assertEquals(2, groupSurface.shapes.size)
                groupSurface.recordLensLayer(1L)
                assertTrue(
                    !groupSurface.shouldUseSingleShader(),
                    "2-shape group must select full shader",
                )
                assertTrue(
                    !groupSurface.selectedSingleShader,
                    "applyEffect must choose Liquid for 2 shapes",
                )
            }

        // 6. Single shrinking ghost shape -> full shader.
        headless(widthDp = 300, heightDp = 100, density = 1f) {
                crow.ui.GlassGroup(Modifier.size(200.dp, 60.dp), style = plain) {
                    crow.ui.Box(Modifier.size(60.dp, 40.dp).glass(plain))
                }
            }
            .use { app ->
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
                assertTrue(
                    !groupSurface.shouldUseSingleShader(),
                    "ghost shape must select full shader",
                )
                assertTrue(
                    !groupSurface.selectedSingleShader,
                    "applyEffect must choose Liquid for a ghost shape",
                )
            }
    }
}
