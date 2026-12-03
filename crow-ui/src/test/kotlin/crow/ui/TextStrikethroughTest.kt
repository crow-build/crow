package crow.ui

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.test.headless
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TextStrikethroughTest {

    private fun textNodes(
        root: LNode,
        out: MutableList<TextNode> = mutableListOf(),
    ): List<TextNode> {
        if (root is TextNode) out += root
        for (i in 0 until root.childCount) textNodes(root.child(i), out)
        return out
    }

    private fun snapshotBytes(app: crow.ui.test.HeadlessApp): ByteArray {
        val file = File.createTempFile("strike-", ".png")
        try {
            return app.png(file).readBytes()
        } finally {
            file.delete()
        }
    }

    @Test
    fun textStyleFactoryForwardsStrikethrough() {
        val style = TextStyle(fontSize = 16.sp, strikethrough = true)
        assertTrue(style.strikethrough)
        assertFalse(TextStyle(fontSize = 16.sp).strikethrough)
    }

    @Test
    fun singleLineStrikethroughTogglesLiveAndChangesRenderedPixels() {
        var done by signal(false)
        val plainStyle = TextStyle(fontSize = 20.sp, color = 0xFF000000.toInt())
        val strikeStyle = plainStyle.copy(strikethrough = true)

        headless(widthDp = 240, heightDp = 120, density = 1f) {
                Column(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()).padding(12.dp)) {
                    Text(
                        "Buy milk",
                        style = if (done) strikeStyle else plainStyle,
                    )
                    Text(
                        "Control",
                        style = plainStyle,
                    )
                }
            }
            .use { app ->
                app.settle()
                val nodes = textNodes(app.root)
                assertEquals(2, nodes.size)
                assertFalse(nodes[0].style.paint.isStrikeThruText)
                assertFalse(nodes[1].style.paint.isStrikeThruText)
                val beforePng = snapshotBytes(app)

                done = true
                app.settle()
                assertTrue(
                    nodes[0].style.paint.isStrikeThruText,
                    "single-line Text must enable STRIKE_THRU_TEXT_FLAG when strikethrough = true",
                )
                assertFalse(
                    nodes[1].style.paint.isStrikeThruText,
                    "sibling with non-strikethrough style must stay unaffected",
                )
                val afterPng = snapshotBytes(app)
                assertFalse(
                    beforePng.contentEquals(afterPng),
                    "single-line strikethrough = true must draw a visible strike line (must not be dropped by MeasuredText fast path)",
                )

                done = false
                app.settle()
                assertFalse(nodes[0].style.paint.isStrikeThruText)
                val restoredPng = snapshotBytes(app)
                assertTrue(
                    beforePng.contentEquals(restoredPng),
                    "toggling strikethrough back to false must restore original rendering",
                )
            }
    }

    @Test
    fun multiLineStrikethroughTogglesLiveAndChangesRenderedPixels() {
        var done by signal(false)
        val plainStyle = TextStyle(fontSize = 20.sp, color = 0xFF000000.toInt())
        val strikeStyle = plainStyle.copy(strikethrough = true)

        headless(widthDp = 240, heightDp = 120, density = 1f) {
                Column(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()).padding(12.dp)) {
                    Text(
                        "Line one\nLine two",
                        style = if (done) strikeStyle else plainStyle,
                    )
                }
            }
            .use { app ->
                app.settle()
                val node = textNodes(app.root).single()
                assertFalse(node.style.paint.isStrikeThruText)
                val beforePng = snapshotBytes(app)

                done = true
                app.settle()
                assertTrue(node.style.paint.isStrikeThruText)
                val afterPng = snapshotBytes(app)
                assertFalse(
                    beforePng.contentEquals(afterPng),
                    "multi-line strikethrough = true must visually draw strike lines",
                )
            }
    }
}
