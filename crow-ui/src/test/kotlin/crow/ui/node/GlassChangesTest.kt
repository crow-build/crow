package crow.ui.node

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.RenderNode
import android.view.ViewGroup
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.GlassStyle
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.SheetBase
import crow.ui.SheetDetent
import crow.ui.SheetState
import crow.ui.background
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.fillMaxSize
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.padding
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.width
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowLooper
import org.robolectric.util.ReflectionHelpers

/**
 * Glass draws again only when something that shows through it changed: once too often costs its
 * blur and repaints everything between two bars, once too seldom leaves an old picture in the
 * glass. (Android 12, whose glass needs no shader that Robolectric can't compile.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class GlassChangesTest {

    private val style = GlassStyle(blur = 4.dp, shadow = null)
    private val shape = RoundedCornerShape(10.dp)

    private fun HeadlessApp.drawHardware() {
        flush()
        settle()
        draw()
    }

    private fun HeadlessApp.draw() {
        val rn = RenderNode("glass-changes-test")
        rn.setPosition(0, 0, widthPx, heightPx)
        val c = rn.beginRecording()
        try {
            host.draw(c)
        } finally {
            rn.endRecording()
        }
    }

    private fun HeadlessApp.isSeen(vararg path: Int): Boolean {
        var n = root
        for (i in path) n = n.child(i)
        return checkNotNull(n.glassSurface).isSeen
    }

    /** In a window, without which there is no hardware and no glass, until the layers are known. */
    private fun HeadlessApp.drawSettled() {
        settle()
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        ShadowChoreographer.setPaused(true) // frames come from drawHardware alone
        Robolectric.setupActivity(android.app.Activity::class.java)
            .setContentView(host, ViewGroup.LayoutParams(widthPx, heightPx))
        ShadowLooper.idleMainLooper(32, TimeUnit.MILLISECONDS) // the window takes it in
        // Robolectric's windows have no renderer, and say so.
        val window = ReflectionHelpers.getField<Any>(host, "mAttachInfo")
        ReflectionHelpers.setField(window, "mHardwareAccelerated", true)
        assertTrue(host.isHardwareAccelerated)
        repeat(4) { drawHardware() }
    }

    @Test
    fun whatIsOnTheGlassDoesNotShowThroughIt() {
        var x by signal(0f)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.size(200.dp, 40.dp).glass(style, shape))
                    Box(Modifier.size(200.dp, 40.dp).glass(style, shape)) {
                        Box(
                            Modifier.graphicsLayer { translationX = x }
                                .size(20.dp)
                                .background(0xFFFF0000.toInt())
                        )
                    }
                }
            }
            .use { app ->
                app.drawSettled()
                repeat(3) {
                    x += 5f
                    app.drawHardware()
                    assertFalse(app.isSeen(0, 1), "the pill is on this glass")
                    assertFalse(app.isSeen(0, 0), "and over this one")
                }
            }
    }

    @Test
    fun aChangeElsewhereOnThePageDoesNotShowThroughTheGlass() {
        var x by signal(0f)
        var y by signal(100f)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.graphicsLayer {
                                translationX = x
                                translationY = y
                            }
                            .size(20.dp)
                            .background(0xFFFF0000.toInt())
                    )
                    Box(Modifier.size(200.dp, 40.dp).glass(style, shape))
                }
            }
            .use { app ->
                app.drawSettled()
                x = 1f
                app.drawHardware()
                x = 2f
                app.drawHardware()
                assertFalse(app.isSeen(0, 1), "it moves below the glass")
                y = 10f
                app.drawHardware()
                assertTrue(app.isSeen(0, 1), "it came beneath the glass")
                y = 150f
                app.drawHardware()
                assertTrue(app.isSeen(0, 1), "it left: the glass still shows it")
                y = 151f
                app.drawHardware()
                assertFalse(app.isSeen(0, 1))
            }
    }

    @Test
    fun aMovedParentCarriesWhatIsInIt() {
        var y by signal(100f)
        var x by signal(0f)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.graphicsLayer { translationY = y }.size(100.dp, 20.dp)) {
                        Box(
                            Modifier.graphicsLayer { translationX = x }
                                .size(20.dp)
                                .background(0xFFFF0000.toInt())
                        )
                    }
                    Box(Modifier.size(200.dp, 40.dp).glass(style, shape))
                }
            }
            .use { app ->
                app.drawSettled()
                repeat(2) {
                    x += 1f
                    app.drawHardware()
                }
                assertFalse(app.isSeen(0, 1))
                y = 10f
                app.drawHardware()
                assertTrue(app.isSeen(0, 1), "the parent brought it beneath the glass")
                x += 1f
                app.drawHardware()
                assertTrue(app.isSeen(0, 1), "and there it moves by itself")
            }
    }

    @Test
    fun aLayoutCanChangeAnything() {
        var x by signal(0)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.height(20.dp).width { (20 + x).dp }.background(0xFFFF0000.toInt()))
                    Box(Modifier.size(200.dp, 40.dp).glass(style, shape))
                }
            }
            .use { app ->
                app.drawSettled()
                x = 9
                app.drawHardware()
                assertTrue(app.isSeen(0, 1))
            }
    }

    @Test
    fun glassOverGlassFollowsWhatTheLowerOneShows() {
        var x by signal(0f)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.graphicsLayer { translationX = x }
                            .size(20.dp)
                            .background(0xFFFF0000.toInt())
                    )
                    // Wide, and only at its far end beneath the second.
                    Box(Modifier.size(180.dp, 40.dp).glass(style, shape))
                    Box(Modifier.fillMaxSize().padding(start = 160.dp)) {
                        Box(Modifier.size(40.dp, 40.dp).glass(style, shape))
                    }
                    Box(Modifier.fillMaxSize().padding(top = 150.dp)) {
                        Box(Modifier.size(200.dp, 40.dp).glass(style, shape))
                    }
                }
            }
            .use { app ->
                app.drawSettled()
                x = 1f
                app.drawHardware()
                x = 2f
                app.drawHardware()
                assertTrue(app.isSeen(0, 1))
                assertTrue(app.isSeen(0, 2, 0), "the glass beneath it changed")
                assertFalse(app.isSeen(0, 3, 0), "the glass that changed is nowhere near")
            }
    }

    @Test
    fun aStillPageIsBlurredOnceForGlassThatMovesOverIt() {
        var y by signal(0f)
        var dim by signal(0.1f)
        var x by signal(0f)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize().background(PAGE)) {
                    Box(
                        Modifier.graphicsLayer { translationX = x }
                            .size(20.dp)
                            .background(0xFFFF0000.toInt())
                    )
                    Box(
                        Modifier.fillMaxSize().background(0xFF000000.toInt()).graphicsLayer {
                            alpha = dim
                        }
                    )
                    Box(Modifier.graphicsLayer { translationY = y }.size(100.dp)) {
                        Box(Modifier.size(100.dp, 40.dp).glass(style, shape))
                    }
                }
            }
            .use { app ->
                app.drawSettled()
                val glass = checkNotNull(app.root.child(0).child(2).child(0).glassSurface)
                fun step() {
                    y += 5f
                    dim += 0.05f
                    app.drawHardware()
                }
                step()
                assertTrue(glass.isWide && glass.isPictureNew, "on its way")
                repeat(8) {
                    step()
                    assertFalse(glass.isPictureNew, "the same page, darker and elsewhere")
                }
                x = 1f
                step()
                assertTrue(glass.isPictureNew && glass.isWide, "a change now and then")
                x = 2f
                step()
                assertTrue(glass.isPictureNew)
                assertFalse(glass.isWide, "a page that moves isn't blurred whole each time")
                repeat(7) { step() }
                assertFalse(glass.isWide)
                step()
                assertTrue(glass.isWide, "still again")
            }
    }

    @Test
    fun aSheetBlursItsPageOnceOnItsWayUp() {
        val state = SheetState(listOf(SheetDetent.Medium, SheetDetent.Large))
        headless(widthDp = 200, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize().background(PAGE)) {
                    Box(Modifier.size(20.dp).background(0xFFFF0000.toInt()))
                }
                SheetBase(state, onDismissRequest = { state.hide() }) {
                    Box(Modifier.fillMaxSize().glass(style, shape))
                }
            }
            .use { app ->
                app.drawSettled()
                state.show()
                flush()
                val places = HashSet<Float>()
                var blurs = 0
                repeat(20) {
                    app.frame(16L) // the glass's frame
                    val g = app.root.glassIn()
                    if (g != null && g.isActive) {
                        if (places.add(g.backdropRegion[1]) && g.isPictureNew) blurs++
                    }
                    app.draw() // that frame is drawn in software, and only hardware has layers
                }
                assertTrue(places.size > 8, "it was seen in ${places.size} places")
                assertTrue(blurs <= 3, "blurred $blurs times on its way")
            }
    }

    @Test
    fun aShadowThatKeepsChangingHasNoLayerUntilItRests() {
        var width by signal(100f)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.size({ width.dp }, { 50.dp }).glass(style, shape))
            }
            .use { app ->
                app.drawSettled()
                val glass = app.root.glassIn()!!
                app.draw()
                assertTrue(glass.isShadowKept, "at rest it's drawn once")
                repeat(3) {
                    width += 10f
                    app.drawHardware()
                }
                assertFalse(glass.isShadowKept, "a layer would be made anew for each size")
                app.draw()
                assertTrue(glass.isShadowKept, "at rest again")
            }
    }

    private fun LNode.glassIn(): GlassSurface? =
        glassSurface ?: children?.firstNotNullOfOrNull { it.glassIn() }

    @Test
    fun aScrimThatSomethingPaintsWithIsPartOfThePicture() {
        var y by signal(0f)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize().background(PAGE)) {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.size(20.dp).background(0xFFFF0000.toInt()))
                        Box(Modifier.fillMaxSize().background(0x52000000))
                    }
                    Box(Modifier.graphicsLayer { translationY = y }.size(100.dp)) {
                        Box(Modifier.size(100.dp, 40.dp).glass(style, shape))
                    }
                }
            }
            .use { app ->
                app.drawSettled()
                val glass = checkNotNull(app.root.child(0).child(1).child(0).glassSurface)
                y = 1f
                app.drawHardware()
                assertEquals(0, glass.beneath.veils.size, "it would be put on twice")
                assertSame(app.root.child(0).child(1), glass.beneath.until)
            }
    }

    @Test
    fun aPanelThatCarriesItsOwnBackgroundIsPartOfThePicture() {
        var y by signal(0f)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize().background(PAGE)) {
                    Box(
                        Modifier.graphicsLayer { translationY = y }
                            .size(100.dp)
                            .background(0xFF00FF00.toInt())
                    ) {
                        Box(Modifier.size(100.dp, 40.dp).glass(style, shape))
                    }
                }
            }
            .use { app ->
                app.drawSettled()
                val glass = checkNotNull(app.root.child(0).child(0).child(0).glassSurface)
                repeat(3) {
                    y += 5f
                    app.drawHardware()
                    assertTrue(glass.isPictureNew, "the panel's color moved over the page")
                }
            }
    }

    @Test
    fun aScrimThatOnlyFadesIsPutOnAgain() {
        var dim by signal(0.1f)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize().background(PAGE)) {
                    Box(
                        Modifier.fillMaxSize().background(0xFF000000.toInt()).graphicsLayer {
                            alpha = dim
                        }
                    )
                    Box(Modifier.size(100.dp, 40.dp).glass(style, shape))
                }
            }
            .use { app ->
                app.drawSettled()
                val glass = checkNotNull(app.root.child(0).child(1).glassSurface)
                assertFalse(glass.looksDifferent)
                dim = 0.5f
                app.drawHardware()
                assertTrue(glass.looksDifferent, "darker")
                assertFalse(glass.isPictureNew, "by the scrim alone")
                app.drawHardware()
                assertFalse(glass.looksDifferent)
            }
    }

    /** Android 13+, where moving glass draws nothing else again. The shaders don't get to run. */
    @Test
    @Config(sdk = [34])
    fun glassOverGlassFollowsTheLowerOnesShape() {
        var x by signal(0f)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.size(80.dp, 40.dp)
                            .glass({ style }, shape, morph = { translationX = x })
                    )
                    Box(Modifier.size(200.dp, 40.dp).glass(style, shape))
                }
            }
            .use { app ->
                app.settle()
                val registry = checkNotNull(app.host.glassRegistry)
                val page = app.root.child(0)
                val (lower, upper) = List(2) { checkNotNull(page.child(it).glassSurface) }
                fun look() {
                    for (g in listOf(lower, upper)) g.prepare(1f / 60f, 0f)
                    registry.findSeen()
                }
                look()
                runCatching { lower.render(1L) } // it takes its shape's move as shown
                repeat(2) { look() } // the first still sees that the glass was made
                assertFalse(upper.isSeen)
                x = 20f
                flush()
                look()
                assertTrue(upper.isSeen, "the glass beneath it slid")
            }
    }

    /**
     * Random layers, in each other, that move, turn, grow, fade and change color, beneath a scrim
     * that fades and glass that is carried around: on every frame the picture the glass keeps,
     * where it has slid to and with the scrim over it, has to be what is really beneath.
     */
    @Test
    fun theGlassShowsWhatIsBeneathIt() {
        var kept = 0
        var slid = 0
        var frames = 0
        repeat(80) { seed ->
            val random = Random(seed)
            val n = 5
            val props = List(n) { List(6) { signal(0f) } }
            val colors = List(n) { signal(random.nextInt() or 0xFF000000.toInt()) }
            val dim = signal(random.nextFloat())
            val carriedX = signal(0f)
            val carriedY = signal(0f)
            fun value(k: Int) =
                when (k) {
                    0,
                    1 -> random.nextInt(-40, 160).toFloat()
                    2 -> random.nextInt(0, 90).toFloat()
                    3 -> 0.3f + random.nextFloat() * 1.5f
                    4 -> if (random.nextInt(4) == 0) 0f else 1f
                    else -> random.nextInt(0, 30).toFloat() // drawn past the box
                }
            for (p in props) for (k in p.indices) p[k].value = value(k)
            fun layer(i: Int) =
                Modifier.graphicsLayer {
                        translationX = props[i][0].value
                        translationY = props[i][1].value
                        rotation = props[i][2].value
                        scaleX = props[i][3].value
                        alpha = props[i][4].value
                    }
                    .size(30.dp)
                    .drawBehind {
                        val past = props[i][5].value
                        drawRect(colors[i].value, -past, 0f, width, height)
                    }
            val scrim =
                Modifier.fillMaxSize().background(0xFF203040.toInt()).graphicsLayer {
                    alpha = dim.value
                }
            val carrier =
                Modifier.fillMaxSize().graphicsLayer {
                    translationX = carriedX.value
                    translationY = carriedY.value
                }
            headless(widthDp = 200, heightDp = 200, density = 1f) {
                    // A page that isn't opaque can't have its scrim put on after the blur.
                    val page = if (seed % 5 == 0) Modifier else Modifier.background(PAGE)
                    Box(Modifier.fillMaxSize().then(page)) {
                        Box(layer(0)) { Box(layer(1)) }
                        Box(Modifier.padding(start = 20.dp, top = 30.dp).then(layer(2))) {
                            Box(Modifier.size(20.dp)) { Box(layer(3)) }
                        }
                        // Painted after the scrim on half of the runs, so that it isn't a veil.
                        if (seed % 2 == 0) Box(scrim)
                        Box(layer(4))
                        if (seed % 2 == 1) Box(scrim)
                        Box(carrier) { Box(Modifier.size(90.dp, 50.dp).glass(style, shape)) }
                    }
                }
                .use { app ->
                    app.drawSettled()
                    val glass = app.root.child(0).child(4).child(0)
                    val surface = checkNotNull(glass.glassSurface)
                    fun painted(until: LNode, region: FloatArray): Bitmap {
                        val b = bitmap(region)
                        val c = Canvas(b)
                        c.translate(-region[0], -region[1])
                        surface.drawBefore(until, c, region)
                        return b
                    }
                    lateinit var picture: Bitmap
                    val at = FloatArray(4)
                    repeat(40) { step ->
                        // Most frames are a sheet's: it moves and its scrim fades, no more.
                        if (random.nextInt(6) > 0 && step > 0) {
                            carriedY.value += random.nextInt(-9, 10)
                            if (random.nextInt(4) == 0) carriedX.value += random.nextInt(-9, 10)
                            dim.value = random.nextFloat()
                        } else {
                            val i = random.nextInt(n)
                            val k = random.nextInt(7)
                            if (k == 6) colors[i].value = random.nextInt() or 0xFF000000.toInt()
                            else props[i][k].value = value(k)
                        }
                        app.drawHardware()
                        if (!surface.isActive) return@repeat // carried out of the window
                        frames++
                        if (surface.isPictureNew || step == 0) {
                            surface.picture.copyInto(at)
                            picture = painted(surface.beneath.until ?: glass, at)
                        } else {
                            kept++
                            if (surface.isWide) slid++
                        }
                        val region = surface.backdropRegion
                        val shown = bitmap(region)
                        val c = Canvas(shown)
                        c.drawBitmap(picture, at[0] - region[0], at[1] - region[1], null)
                        for (v in surface.beneath.veils.reversed()) c.drawColor(
                            v.veilColor(),
                            BlendMode.SRC_ATOP,
                        )
                        assertShows(painted(glass, region), shown, region, "seed $seed, step $step")
                    }
                }
        }
        assertTrue(kept > frames / 6, "only $kept of $frames frames kept the picture")
        assertTrue(slid > frames / 10, "only $slid of $frames frames slid over a still page")
    }

    /** Inside the 200 x 200 window: past its edges nothing shows. */
    private fun assertShows(truth: Bitmap, shown: Bitmap, region: FloatArray, at: String) {
        var wrong = 0
        for (y in 0 until truth.height) for (x in 0 until truth.width) {
            if (x + region[0] !in 0f..199f || y + region[1] !in 0f..199f) continue
            val a = truth.getPixel(x, y)
            val b = shown.getPixel(x, y)
            if (a == b) continue
            if ((0..24 step 8).any { abs((a ushr it and 255) - (b ushr it and 255)) > 24 }) wrong++
        }
        // A slanted edge is smoothed otherwise when it is drawn somewhere else: a pixel or two.
        assertTrue(wrong <= 4, "$at: $wrong pixels show something else than what is beneath")
    }

    private fun bitmap(region: FloatArray) =
        Bitmap.createBitmap(
            (region[2] - region[0]).toInt(),
            (region[3] - region[1]).toInt(),
            Bitmap.Config.ARGB_8888,
        )

    private companion object {
        const val PAGE = 0xFFE8E0D0.toInt()
    }
}
