@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui.node

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.Shader
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.GlassStyle
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.background
import crow.ui.dp
import crow.ui.drawThroughGlass
import crow.ui.drawWithContent
import crow.ui.fillMaxSize
import crow.ui.glass
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Clear glass that moves over a control: what it sees, how it bends it, how the app shapes it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlassLensTest {
    private val clear = GlassStyle(blur = 0.dp)

    /** Records the backdrop as the frame hook does; Robolectric can't compile the glass shaders. */
    private fun GlassSurface.record(generation: Long) {
        prepare(1f / 60f, 0f)
        GlassSurface.replayGeneration = generation
        val error = runCatching { render(generation) }.exceptionOrNull()
        assertTrue(
            error == null || error.message.orEmpty().contains("layout qualifier"),
            "only the shader compile may fail here: $error",
        )
    }

    private fun HeadlessApp.glass(): GlassSurface =
        checkNotNull(root.child(0).child(1).glassSurface)

    @Test
    fun whatClearGlassSeesAndWhatTheScreenShowsFollowTheirOwnSignals() {
        val onScreen = signal(0)
        val beneath = signal(0)
        val drawn = ArrayList<String>()
        headless(widthDp = 200, heightDp = 100, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.fillMaxSize().drawThroughGlass { through ->
                            drawn += if (through) "glass ${beneath.value}" else "screen ${onScreen.value}"
                        }
                    )
                    Box(Modifier.size(60.dp).glass(clear))
                }
            }
            .use { app ->
                app.settle()
                assertEquals("screen 0", drawn.last())
                app.glass().record(1L)
                assertEquals("glass 0", drawn.last())
                // The glass drew last, and read nothing the screen's drawing did: both still count.
                assertEquals(1, subscriberCount(onScreen), "the screen follows its own signal")
                assertEquals(1, subscriberCount(beneath), "the glass follows its own signal")
            }
        assertEquals(0, subscriberCount(onScreen) + subscriberCount(beneath))
    }

    @Test
    fun blurredGlassNeverAsksForWhatIsSeenThroughIt() {
        var through = 0
        headless(widthDp = 200, heightDp = 100, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().drawThroughGlass { if (it) through++ })
                    Box(Modifier.size(60.dp).glass(GlassStyle.Regular))
                }
            }
            .use { app ->
                app.settle()
                app.glass().record(1L)
                assertEquals(0, through)
            }
    }

    @Test
    fun aMorphMovesTheShapeAndGivesItsCornersItsOwnRadius() {
        var out by signal(false)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.size(10.dp))
                    Box(
                        Modifier.size(100.dp, 50.dp)
                            .glass(
                                GlassStyle.Regular.copy(continuousCorners = false),
                                RoundedCornerShape(8.dp),
                                morph = {
                                    if (out) {
                                        scaleX = 0.4f
                                        translationX = 20f
                                        translationY = 60f
                                        cornerRadius = 100f
                                    }
                                },
                            )
                    )
                }
            }
            .use { app ->
                app.settle()
                val glass = app.glass()
                glass.prepare(1f / 60f, 0f)
                val shape = glass.shapes.single()
                val before = glass.swelled(shape).copyOf()
                assertEquals(8f, glass.drawnRadii(shape, before[2], before[3])[0])

                val margin = glass.margin
                out = true
                app.settle()
                glass.prepare(1f / 60f, 0f)
                val moved = glass.margin - margin // the padding the shape's place is measured from
                val after = glass.swelled(shape)
                assertEquals(40f, after[2], 0.01f)
                assertEquals(before[0] + 30f + 20f + moved, after[0], 0.01f, "about its center, then moved")
                assertEquals(before[1] + 60f + moved, after[1], 0.01f)
                assertEquals(20f, glass.drawnRadii(shape, 40f, 50f)[2], "at most half the drawn shape")
                assertTrue(
                    after[1] + after[3] <= 50f + 2 * glass.margin,
                    "the layer has room for where it went",
                )

                out = false
                app.settle()
                glass.prepare(1f / 60f, 0f)
                assertEquals(8f, glass.drawnRadii(shape, 100f, 50f)[0], "its own corners again")
            }
    }

    @Test
    fun aMorphScalesTheShapeAboutItsCenterWithoutLayout() {
        var scale by signal(1f)
        headless(widthDp = 200, heightDp = 100, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.size(10.dp))
                    Box(
                        Modifier.size(100.dp, 50.dp)
                            .glass(
                                GlassStyle.Regular.copy(interactive = true),
                                CircleShape,
                                morph = {
                                    scaleX = scale
                                    scaleY = 1f
                                },
                            )
                    )
                }
            }
            .use { app ->
                app.settle()
                val glass = app.glass()
                glass.prepare(1f / 60f, 0f)
                val before = glass.swelled(glass.shapes.single()).copyOf()
                scale = 1.1f
                app.settle()
                glass.touchDown(50f, 25f) // the app answers touch itself: no swell on top
                repeat(30) { glass.prepare(1f / 60f, 0f) }
                val after = glass.swelled(glass.shapes.single())
                assertEquals(before[2] * 1.1f, after[2], 0.01f)
                assertEquals(before[3], after[3], 0.01f)
                assertEquals(before[0] + before[2] / 2f, after[0] + after[2] / 2f, 0.01f)
                assertEquals(100, glass.node.measuredWidth)

                // However large, the shape stays inside the layer that draws it.
                scale = 1.6f
                app.settle()
                glass.prepare(1f / 60f, 0f)
                val large = glass.swelled(glass.shapes.single())
                assertTrue(large[0] >= glass.lensShift, "the left edge is drawn: ${large[0]}")
            }
    }

    @Test
    fun scatteredLightHasItsOwnSmallLayerOnlyWhenAskedFor() {
        fun field(name: String) =
            GlassSurface::class.java.getDeclaredField(name).apply { isAccessible = true }
        headless(widthDp = 200, heightDp = 100, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.size(10.dp))
                    Box(Modifier.size(80.dp).glass(clear))
                }
            }
            .use { app ->
                app.settle()
                val glass = app.glass()
                glass.record(1L)
                assertNull(field("haze").get(glass))
                glass.style = clear.copy(diffusion = 0.7f, diffusionRadius = 16.dp)
                glass.record(2L)
                val haze = assertNotNull(field("haze").get(glass)) as android.graphics.RenderNode
                assertEquals(0.7f, haze.alpha)
                // 16 dp of room on each side for light from further out, at an eighth.
                assertEquals((80 + 2 * 17 + 7) / 8, haze.width)
                assertEquals(
                    80 + 2 * glass.margin - 2 * glass.lensShift,
                    glass.lensLayerWidth,
                    "the full-resolution layer doesn't pay for that room",
                )
                assertTrue(glass.lensLayerWidth < 80 + 2 * 16)
                glass.style = clear
                glass.record(3L)
                assertNull(field("haze").get(glass))
            }
    }

    /** Runs the lip over [content] with a 60 x 40 pill at (20, 20) in a 100 x 80 picture. */
    private fun lip(
        dispersion: Float,
        innerShade: Float = 0f,
        fresnel: Float = 0f,
        content: (Int, Int) -> Int,
    ): Bitmap {
        val source = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
        for (y in 0 until 80) for (x in 0 until 100) source.setPixel(x, y, content(x, y))
        // Robolectric's older Skia: no color qualifier (plain vectors do), sample() for eval().
        val shader = RuntimeShader(GlassShaders.Lip.replace("layout(color) ", "").replace("content.eval(", "sample(content, "))
        shader.setInputShader(
            "content",
            BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP),
        )
        shader.setFloatUniform("rect", 20f, 20f, 60f, 40f)
        shader.setFloatUniform("radii", 20f, 20f, 20f, 20f)
        shader.setFloatUniform("corner", 2f)
        shader.setFloatUniform("band", 10f)
        shader.setFloatUniform("amount", 12f)
        shader.setFloatUniform("dispersion", dispersion)
        shader.setFloatUniform("saturation", 1f)
        shader.setFloatUniform("fresnel", fresnel)
        for (color in listOf("tint", "rimColor", "outline"))
            shader.setFloatUniform(color, 0f, 0f, 0f, 0f)
        shader.setFloatUniform("innerShade", 0f, 0f, 0f, innerShade)
        shader.setFloatUniform("innerReach", 8f)
        shader.setFloatUniform("rimWidth", 1f)
        shader.setFloatUniform("light", 0f, 1f)
        val out = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
        val canvas =
            object : Canvas(out) {
                override fun isHardwareAccelerated(): Boolean = true
            }
        canvas.drawPaint(Paint().apply { this.shader = shader })
        return out
    }

    @Test
    fun aLipShowsWhatLiesOutsideTheGlassAndTheMiddleShowsWhatIsBeneath() {
        // White beneath the glass, red all around it.
        val out =
            lip(dispersion = 0f) { x, y ->
                if (x in 20 until 80 && y in 20 until 60) Color.WHITE else Color.RED
            }
        assertEquals(Color.WHITE, out.getPixel(50, 40), "the flat middle is untouched")
        assertEquals(Color.RED, out.getPixel(50, 25), "halfway into the lip: from outside")
        assertEquals(Color.WHITE, out.getPixel(50, 31), "past the lip: straight again")
        assertEquals(0, out.getPixel(50, 10), "nothing is drawn outside the glass")
    }

    @Test
    fun dispersionSplitsTheLipIntoColorsAndLeavesTheMiddleAlone() {
        val stripes = { x: Int, _: Int -> if (x / 12 % 2 == 0) Color.WHITE else Color.BLACK }
        fun colored(bitmap: Bitmap, y: Int) =
            (35 until 65).count { x ->
                val c = bitmap.getPixel(x, y)
                Color.red(c) != Color.blue(c)
            }
        assertEquals(0, colored(lip(0f, content = stripes), 25))
        val split = lip(0.18f, content = stripes)
        assertTrue(colored(split, 25) > 15, "a spectrum along the edge: ${colored(split, 25)}")
        assertEquals(0, colored(split, 40))
    }

    @Test
    fun anInnerShadowFallsFromTheTopEdgeOnly() {
        val out = lip(dispersion = 0f, innerShade = 0.5f) { _, _ -> Color.WHITE }
        val top = Color.red(out.getPixel(50, 22))
        assertTrue(top in 130..200, "shaded under the top edge: $top")
        assertTrue(Color.red(out.getPixel(50, 28)) > top, "softer further in")
        assertEquals(Color.WHITE, out.getPixel(50, 45))
        assertTrue(Color.red(out.getPixel(50, 57)) > 240, "the bottom edge is lit")
        assertEquals(Color.WHITE, lip(0f) { _, _ -> Color.WHITE }.getPixel(50, 22))
    }

    @Test
    fun theLipsEdgeIsLitAboveAndBelowButNotAtItsSides() {
        val out = lip(dispersion = 0f, fresnel = 0.5f) { _, _ -> Color.BLACK }
        val top = Color.red(out.getPixel(50, 20))
        assertTrue(top > 60, "the top edge: $top")
        assertTrue(Color.red(out.getPixel(50, 59)) > 60, "the bottom edge")
        assertEquals(0, Color.red(out.getPixel(21, 40)), "the side")
        assertEquals(0, Color.red(out.getPixel(50, 40)), "the middle")
    }

    @Test
    fun contentDrawnAsLightAddsToWhatItLiesOn() {
        headless(widthDp = 40, heightDp = 40, density = 1f) {
                Box(Modifier.size(40.dp).background(0xFF646464.toInt())) {
                    Box(Modifier.size(20.dp).drawWithContent { drawContentAsLight(0.5f) }) {
                        Box(Modifier.size(20.dp).background(0xFF3C0000.toInt()))
                    }
                }
            }
            .use { app ->
                app.settle()
                val bitmap = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
                app.host.draw(Canvas(bitmap))
                val lit = bitmap.getPixel(10, 10)
                assertEquals(110.0, Color.red(lit).toDouble(), 2.0) // 100 / 2 + 60
                assertEquals(50.0, Color.green(lit).toDouble(), 2.0) // 100 / 2
                assertEquals(0xFF646464.toInt(), bitmap.getPixel(30, 30))
            }
    }

    @Test
    fun aRoundClipShowsOneLookInsideAndTheOtherAround() {
        headless(widthDp = 40, heightDp = 40, density = 1f) {
                Box(
                    Modifier.size(40.dp).drawWithContent {
                        clipRoundRect(10f, 10f, 10f, 30f, 30f) { drawRect(Color.RED) }
                        clipRoundRect(10f, 10f, 10f, 30f, 30f, outside = true) {
                            drawRect(Color.BLUE)
                        }
                    }
                )
            }
            .use { app ->
                app.settle()
                val bitmap = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
                app.host.draw(Canvas(bitmap))
                assertEquals(Color.RED, bitmap.getPixel(20, 20))
                assertEquals(Color.BLUE, bitmap.getPixel(5, 20))
                assertEquals(Color.BLUE, bitmap.getPixel(11, 11), "outside the rounded corner")
                assertNotEquals(0, bitmap.getPixel(10, 20))
            }
    }
}
