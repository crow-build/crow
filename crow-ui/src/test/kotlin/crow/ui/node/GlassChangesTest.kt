package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RenderNode
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.GlassStyle
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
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
import kotlin.random.Random
import kotlin.test.assertFalse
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
        Robolectric.setupActivity(android.app.Activity::class.java).setContentView(host)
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
    fun glassCarriedOverAStillPageShowsAnotherPartOfIt() {
        var y by signal(0f)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.size(20.dp).background(0xFFFF0000.toInt()))
                    Box(Modifier.graphicsLayer { translationY = y }.size(100.dp)) {
                        Box(Modifier.size(100.dp, 40.dp).glass(style, shape))
                    }
                }
            }
            .use { app ->
                app.drawSettled()
                repeat(3) {
                    y += 5f
                    app.drawHardware()
                    assertTrue(app.isSeen(0, 1, 0))
                }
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
     * Random layers, in each other, that move, turn, grow, fade and change color: whenever a pixel
     * beneath the glass differs from the last frame, the glass must have drawn again.
     */
    @Test
    fun noChangeBeneathTheGlassIsMissed() {
        var skipped = 0
        var changes = 0
        repeat(60) { seed ->
            val random = Random(seed)
            val n = 5
            val props = List(n) { List(6) { signal(0f) } }
            val colors = List(n) { signal(random.nextInt() or 0xFF000000.toInt()) }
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
            headless(widthDp = 200, heightDp = 200, density = 1f) {
                    Box(Modifier.fillMaxSize()) {
                        Box(layer(0)) { Box(layer(1)) }
                        Box(Modifier.padding(start = 20.dp, top = 30.dp).then(layer(2))) {
                            Box(Modifier.size(20.dp)) { Box(layer(3)) }
                        }
                        Box(Modifier.size(90.dp, 50.dp).glass(style, shape))
                        Box(layer(4))
                    }
                }
                .use { app ->
                    app.drawSettled()
                    val page = app.root.child(0)
                    val glass = page.child(2)
                    val surface = checkNotNull(glass.glassSurface)
                    fun beneath(): Bitmap {
                        val r = surface.backdropRegion
                        val b = Bitmap.createBitmap(r.width(), r.height(), Bitmap.Config.ARGB_8888)
                        val c = Canvas(b)
                        c.translate(-r[0], -r[1])
                        page.drawBeneathChild(c, 0f, 0f, glass, FloatArray(2))
                        return b
                    }
                    var was = beneath()
                    repeat(25) { step ->
                        repeat(random.nextInt(1, 3)) {
                            val i = random.nextInt(n)
                            val k = random.nextInt(7)
                            if (k == 6) colors[i].value = random.nextInt() or 0xFF000000.toInt()
                            else props[i][k].value = value(k)
                        }
                        app.drawHardware()
                        val now = beneath()
                        changes++
                        if (!surface.isSeen) {
                            skipped++
                            assertTrue(
                                was.sameAs(now),
                                "seed $seed, step $step: a change was missed",
                            )
                        }
                        was = now
                    }
                }
        }
        assertTrue(skipped > changes / 10, "only $skipped of $changes frames left the glass alone")
    }

    private fun FloatArray.width() = (this[2] - this[0]).toInt()

    private fun FloatArray.height() = (this[3] - this[1]).toInt()
}
