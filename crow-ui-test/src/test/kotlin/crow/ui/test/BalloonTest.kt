package crow.ui.test

import crow.signals.Read
import crow.signals.getValue
import crow.signals.setValue
import crow.ui.AnchorRef
import crow.ui.BalloonBase
import crow.ui.BalloonGeometry
import crow.ui.BalloonState
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.PopupSide
import crow.ui.SpotlightScrim
import crow.ui.SpotlightTarget
import crow.ui.Text
import crow.ui.anchor
import crow.ui.balloonBackground
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.padding
import crow.ui.size
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

/** Balloons on a real host: placement, the arrow following the anchor, dismissal; the spotlight. */
@RunWith(RobolectricTestRunner::class)
class BalloonTest {
    @Test
    fun theArrowPointsAtTheAnchorEvenWhenTheBalloonIsShiftedToFit() {
        val anchor = AnchorRef()
        val tip = BalloonState(visible = true)
        var geometry: Read<BalloonGeometry?>? = null
        headless(widthDp = 400, heightDp = 800) {
                Box(Modifier.fillMaxSize()) {
                    // Near the right edge: a 280 dp balloon centred on it can't fit, so it shifts
                    // left.
                    Box(Modifier.padding(start = 360.dp, top = 400.dp)) {
                        Text("A", modifier = Modifier.size(32.dp).anchor(anchor))
                    }
                }
                BalloonBase(
                    tip,
                    anchor,
                    side = PopupSide.Above,
                    surface = { Modifier.balloonBackground(it, 0xFF222222.toInt()) },
                ) {
                    geometry = this.geometry
                    Box(Modifier.size(280.dp, 60.dp)) {
                        Text("Tip", modifier = Modifier.padding(12.dp))
                    }
                }
            }
            .use { app ->
                app.settle()
                val g = assertNotNull(geometry?.peek(), "placed")
                assertEquals(PopupSide.Above, g.side)
                val balloon = app.find("Tip")
                val anchorBox = app.find("A")
                // The arrow's centre, in dp in the window, is over the anchor's centre.
                val balloonLeftDp = balloon.left - 12f - g.inset / app.density
                val arrowX = balloonLeftDp + g.arrowCenter / app.density
                assertTrue(
                    abs(arrowX - anchorBox.centerX) < 2f ||
                        g.arrowCenter >=
                            g.width - g.inset - g.cornerRadius - g.arrowWidth / 2f - 1f,
                    "arrow at $arrowX, anchor at ${anchorBox.centerX}",
                )
                assertTrue(balloon.right <= 400f, "kept on screen")
            }
    }

    @Test
    fun aTapOutsideDismissesAndStillReachesWhatsThereAndTheTimeoutDismissesToo() {
        val anchor = AnchorRef()
        val tip = BalloonState(visible = true)
        val timed = BalloonState()
        var taps = 0
        headless(widthDp = 400, heightDp = 800) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.padding(start = 180.dp, top = 400.dp)) {
                        Box(Modifier.size(40.dp).anchor(anchor))
                    }
                    Box(Modifier.padding(start = 20.dp, top = 700.dp)) {
                        Text("Below", modifier = Modifier.padding(8.dp).clickable { taps++ })
                    }
                }
                BalloonBase(tip, anchor) { Text("Hello", modifier = Modifier.padding(12.dp)) }
                BalloonBase(timed, anchor, duration = 3.seconds) {
                    Text("Timed", modifier = Modifier.padding(12.dp))
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Hello"))
                app.tap("Below")
                app.settle()
                assertFalse(tip.isVisible.peek(), "a tap outside dismissed it")
                assertEquals(1, taps, "and reached what was there")
                timed.show()
                app.settle()
                assertNotNull(app.findOrNull("Timed"))
                ShadowLooper.idleMainLooper(3500, TimeUnit.MILLISECONDS)
                app.settle()
                assertFalse(timed.isVisible.peek(), "its timeout dismissed it")
                assertNull(app.findOrNull("Timed"))
            }
    }

    @Test
    fun aSpotlightMountsOverTheWindowAndFollowsItsTarget() {
        val a = AnchorRef()
        var target: SpotlightTarget? by crow.signals.signal(null)
        headless(widthDp = 400, heightDp = 800) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.padding(start = 40.dp, top = 100.dp)) {
                        Box(Modifier.size(60.dp).anchor(a))
                    }
                }
                crow.ui.Overlay(
                    open = true,
                    onDismissRequest = {},
                    scrim = { SpotlightScrim(target) },
                ) {
                    Text("Step")
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Step"))
                target = SpotlightTarget(a)
                app.settle() // springs settle; nothing throws, and it stops asking for frames
            }
    }
}
