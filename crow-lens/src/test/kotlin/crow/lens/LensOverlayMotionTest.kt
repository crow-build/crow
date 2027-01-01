package crow.lens

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.anchor
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.size
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Lens's Menu and AlertDialog draw their exits (they used to sit opaque, then vanish). */
@RunWith(RobolectricTestRunner::class)
class LensOverlayMotionTest {

    private fun textNode(root: LNode, text: String): LNode? {
        if (root is TextNode && root.text.toString() == text) return root
        for (i in 0 until root.childCount) textNode(root.child(i), text)?.let {
            return it
        }
        return null
    }

    /** The nearest ancestor of [node] with a layer transform (where the transition draws). */
    private fun layerOf(node: LNode): FloatArray {
        var n: LNode? = node
        while (n != null) {
            val l = n.layerProperties()
            if (l[0] != 1f || l[3] != 1f) return l
            n = n.parent
        }
        return floatArrayOf(1f, 0f, 0f, 1f, 1f, 0f)
    }

    /** How opaque [node] is drawn, through every layer above it. */
    private fun alphaOf(node: LNode): Float =
        generateSequence(node) { it.parent }.fold(1f) { a, n -> a * n.layerProperties()[0] }

    @Test
    fun menuShrinksBackIntoItsAnchorAndFadesOnDismiss() {
        var open by signal(true)
        val anchor = AnchorRef()
        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LensTheme {
                    Column(Modifier.fillMaxSize()) {
                        Box(Modifier.size(80.dp, 40.dp).anchor(anchor)) { Text("More") }
                    }
                    Menu(open = open, anchor = anchor, onDismissRequest = { open = false }) {
                        MenuItem(label = "Share", onClick = {})
                    }
                }
            }
            .use { app ->
                app.settle()
                val item = checkNotNull(textNode(app.root, "Share"))
                assertEquals(
                    1f,
                    layerOf(item)[3],
                    "An open menu is drawn at full size (glass isn't scaled at rest)",
                )

                open = false
                repeat(7) { app.frame(dtMillis = 16L) }
                val l = layerOf(item)
                assertTrue(l[0] in 0.01f..0.95f, "Mid-exit menu must be fading, alpha was ${l[0]}")
                assertTrue(
                    l[3] in 0.86f..0.99f,
                    "Mid-exit, what's on the menu shrinks with it, scale was ${l[3]}",
                )
                assertTrue(l[1] < -1f, "and goes back to its button with the glass, by ${l[1]}")

                app.settle()
                assertNull(textNode(app.root, "Share"), "The menu leaves once its exit settles")
            }
    }

    @Test
    fun alertScalesInOnOpenButOnlyFadesOnDismiss() {
        var open by signal(false)
        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LensTheme {
                    AlertDialog(
                        open = open,
                        onDismissRequest = { open = false },
                        title = "Delete?",
                        message = "Gone.",
                        confirm = "Delete",
                        onConfirm = {},
                    )
                }
            }
            .use { app ->
                app.settle()
                open = true
                repeat(3) { app.frame(dtMillis = 16L) }
                val title = checkNotNull(textNode(app.root, "Delete?"))
                val entering = layerOf(title)
                assertTrue(
                    entering[3] > 1f,
                    "The alert settles in from slightly larger, scale was ${entering[3]}",
                )

                app.settle()
                open = false
                repeat(4) { app.frame(dtMillis = 16L) }
                val exiting = layerOf(title)
                assertTrue(
                    alphaOf(title) in 0.01f..0.95f,
                    "Mid-exit alert must be fading, alpha was ${alphaOf(title)}",
                )
                assertTrue(
                    exiting[3] in 1f..1.03f,
                    "The alert fades on dismiss with only a hint of growing, by ${exiting[3]}",
                )

                app.settle()
                assertNull(textNode(app.root, "Delete?"))
            }
    }
}
