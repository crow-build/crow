package crow.lens

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.anchor
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.node.LNode
import crow.ui.padding
import crow.ui.size
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Where a menu opens from, and how its items say what is chosen. */
@RunWith(RobolectricTestRunner::class)
class MenuMorphTest {
    private fun menuTop(coversAnchor: Boolean): Float {
        val anchor = AnchorRef()
        var top = 0f
        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LensTheme {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
                        Box(Modifier.padding(top = 100.dp, end = 12.dp)) {
                            Box(Modifier.size(44.dp).anchor(anchor)) { Text("More") }
                        }
                    }
                    Menu(true, anchor, onDismissRequest = {}, coversAnchor = coversAnchor) {
                        MenuItem("Share", onClick = {})
                    }
                }
            }
            .use { app ->
                app.settle()
                top = app.find("Share").top
            }
        return top
    }

    @Test
    fun aMenuTakesItsButtonsPlaceUnlessAskedToStandBeside() {
        assertTrue(menuTop(coversAnchor = true) in 100f..140f, "over the button")
        assertTrue(menuTop(coversAnchor = false) >= 152f, "below it, past the gap")
    }

    /** What the rows say about being chosen, in order. */
    private fun selections(node: LNode): List<Boolean> {
        if (node.role == LNode.ROLE_BUTTON) return listOf(node.selected)
        return (0 until node.childCount).flatMap { selections(node.child(it)) }
    }

    @Test
    fun aChoiceSaysWhetherItIsTheChosenOne() {
        val anchor = AnchorRef()
        var chosen by signal(0)
        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LensTheme {
                    Box(Modifier.size(44.dp).anchor(anchor)) { Text("More") }
                    Menu(true, anchor, onDismissRequest = {}) {
                        MenuItem("Small", onClick = {}, selected = chosen == 0)
                        MenuItem("Large", onClick = { chosen = 1 }, selected = chosen == 1)
                    }
                }
            }
            .use { app ->
                app.settle()
                val small = app.find("Small")
                val large = app.find("Large")
                assertEquals(small.left, large.left, "labels line up, checked or not")
                assertEquals(listOf(true, false), selections(app.root))
                chosen = 1
                app.settle()
                assertEquals(listOf(false, true), selections(app.root))
            }
    }
}
