package crow.ui.node

import crow.motion.Spring
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.DialogBase
import crow.ui.Modifier
import crow.ui.OverlayProperties
import crow.ui.PopupAlignment
import crow.ui.PopupBase
import crow.ui.ResolvedPlacement
import crow.ui.Text
import crow.ui.anchor
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.padding
import crow.ui.size
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * How overlays leave: content that draws its exit fades out with it, and an overlay that draws no
 * exit leaves at once instead of freezing on screen until an unseen spring settles (found on a
 * phone: menus and dialogs sat opaque for ~0.4 s, then vanished in one frame).
 */
@RunWith(RobolectricTestRunner::class)
class OverlayPresenceTest {

    private fun textNode(root: LNode, text: String): LNode? {
        if (root is TextNode && root.text.toString() == text) return root
        for (i in 0 until root.childCount) textNode(root.child(i), text)?.let {
            return it
        }
        return null
    }

    /** The smallest layer alpha and scale on [node]'s ancestors (where a transition draws). */
    private fun layerOf(node: LNode): FloatArray {
        var alpha = 1f
        var scale = 1f
        var ty = 0f
        var n: LNode? = node
        while (n != null) {
            val l = n.layerProperties()
            alpha = minOf(alpha, l[0])
            scale = minOf(scale, l[3])
            if (l[2] != 0f) ty = l[2]
            n = n.parent
        }
        return floatArrayOf(alpha, scale, ty)
    }

    @Test
    fun dialogContentFadesOutWithItsScrimInsteadOfPopping() {
        var show by signal(true)
        headless(widthDp = 320, heightDp = 480, density = 1f) {
                DialogBase(show, onDismissRequest = { show = false }) {
                    Box(Modifier.size(200.dp, 100.dp)) { Text("Body") }
                }
            }
            .use { app ->
                app.settle()
                val body = checkNotNull(textNode(app.root, "Body"))
                assertTrue(layerOf(body)[0] > 0.99f, "Open dialog content is opaque")

                show = false
                repeat(5) { app.frame(dtMillis = 16L) }
                val midAlpha = layerOf(body)[0]
                assertTrue(
                    midAlpha in 0.01f..0.95f,
                    "Mid-exit dialog content must be fading, alpha was $midAlpha",
                )

                app.settle()
                assertNull(
                    textNode(app.root, "Body"),
                    "The dialog leaves the tree once its exit settles",
                )
            }
    }

    @Test
    fun anOverlayThatDrawsNoExitLeavesOnTheFrameItCloses() {
        var show by signal(true)
        headless(widthDp = 320, heightDp = 480, density = 1f) {
                // No scrim and a transition that draws nothing: nothing reads the overlay's
                // progress.
                DialogBase(
                    show,
                    onDismissRequest = { show = false },
                    scrim = null,
                    transition = { Modifier },
                ) {
                    Box(Modifier.size(200.dp, 100.dp)) { Text("Bare") }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Bare"))

                show = false
                app.frame(dtMillis = 16L)
                // Not just inert: an exiting overlay is skipped by lookups but still in the tree
                // and drawn.
                assertNull(
                    textNode(app.root, "Bare"),
                    "Nothing animates its exit, so it must leave the tree at once",
                )
            }
    }

    @Test
    fun popupBaseFadesAndSlidesBackTowardItsAnchorByDefault() {
        var show by signal(true)
        val anchor = AnchorRef()
        headless(widthDp = 320, heightDp = 480, density = 1f) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.size(80.dp, 40.dp).anchor(anchor)) { Text("Anchor") }
                }
                PopupBase(show, anchor, onDismissRequest = { show = false }) {
                    Box(Modifier.size(120.dp, 60.dp)) { Text("Popup") }
                }
            }
            .use { app ->
                app.settle()
                val popup = checkNotNull(textNode(app.root, "Popup"))

                show = false
                repeat(4) { app.frame(dtMillis = 16L) }
                val (alpha, _, ty) = layerOf(popup).let { Triple(it[0], it[1], it[2]) }
                assertTrue(alpha in 0.01f..0.95f, "Mid-exit popup must be fading, alpha was $alpha")
                assertTrue(
                    ty < 0f,
                    "A popup below its anchor slides up toward it on exit, translationY was $ty",
                )

                app.settle()
                assertNull(
                    textNode(app.root, "Popup"),
                    "The popup leaves the tree once its exit settles",
                )
            }
    }

    @Test
    fun anOverlayInItsAnchorsPlaceHidesItUntilItHasLeft() {
        var show by signal(false)
        val anchor = AnchorRef()
        var placed: ResolvedPlacement? = null
        headless(widthDp = 320, heightDp = 480, density = 1f) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
                    Box(
                        Modifier.padding(top = 20.dp, end = 8.dp)
                            .size(40.dp)
                            .background(0xFF336699.toInt(), CircleShape)
                            .anchor(anchor)
                    ) {
                        Text("…")
                    }
                }
                PopupBase(
                    show,
                    anchor,
                    onDismissRequest = { show = false },
                    alignment = PopupAlignment.End,
                    gap = 8.dp,
                    margin = 12.dp,
                    coversAnchor = true,
                    transition = { overlay ->
                        renderEffect({ overlay.placement.value }) { p, _ -> placed = p }
                        Modifier
                    },
                ) {
                    Box(Modifier.size(200.dp, 120.dp)) { Text("Panel") }
                }
            }
            .use { app ->
                app.settle()
                val trigger = checkNotNull(anchor.node)
                assertFalse(trigger.isConcealed)

                show = true
                app.settle()
                val p = checkNotNull(placed)
                assertEquals(20, p.y, "from the anchor's top edge, over it, with no gap")
                assertEquals(320 - 12 - 200, p.x, "kept off the window's edge")
                assertEquals(listOf(40, 40), listOf(p.anchorWidth, p.anchorHeight))
                assertEquals(20f, p.anchorRadius, "a circle")
                assertTrue(trigger.isConcealed, "the overlay stands in for it")
                assertTrue(app.findOrNull("Panel") != null)

                show = false
                app.frame(dtMillis = 16L)
                app.frame(dtMillis = 16L)
                assertTrue(trigger.isConcealed, "still, while the overlay is on its way back")
                assertNotNull(textNode(app.root, "Panel"))
                app.settle()
                assertNull(textNode(app.root, "Panel"))
                assertFalse(trigger.isConcealed)
            }
    }

    @Test
    fun aBouncyOverlayGoesPastItsPlaceAndBack() {
        var show by signal(false)
        var most = 0f
        headless(widthDp = 320, heightDp = 480, density = 1f) {
                DialogBase(
                    show,
                    onDismissRequest = { show = false },
                    properties =
                        OverlayProperties(enter = Spring(300.milliseconds, bounce = 0.4f)),
                    transition = { overlay ->
                        renderEffect({ overlay.progress.value }) { p, _ -> most = maxOf(most, p) }
                        Modifier
                    },
                ) {
                    Text("Body")
                }
            }
            .use { app ->
                show = true
                app.settle()
                assertTrue(most > 1.02f, "the spring asked for, not the default: $most")
            }
    }
}
