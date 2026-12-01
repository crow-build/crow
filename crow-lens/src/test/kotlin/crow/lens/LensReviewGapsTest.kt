package crow.lens

import crow.runtime.TextState
import crow.signals.derived
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Column
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.padding
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Behavior the design systems round changed that no other test pinned (found by the maintainer's
 * mutants): Skeleton's reduced-motion tint after the move to `loopingPhase`, ToolbarButton's glass
 * ink on `ButtonBase`, and a disabled collapsed SearchField.
 */
@RunWith(RobolectricTestRunner::class)
class LensReviewGapsTest {

    private fun nodes(root: LNode, pred: (LNode) -> Boolean): List<LNode> {
        val out = ArrayList<LNode>()
        fun walk(n: LNode) {
            if (pred(n)) out += n
            for (i in 0 until n.childCount) walk(n.child(i))
        }
        walk(root)
        return out
    }

    private fun textColor(node: TextNode): Int {
        val f = TextNode::class.java.getDeclaredField("contentColor")
        f.isAccessible = true
        return f.getInt(node)
    }

    @Test
    fun skeletonHoldsTheSteadyReducedMotionTintLive() {
        val marker = 0xFF123456.toInt()
        headless(widthDp = 200, heightDp = 60, density = 1f) {
                LensTheme {
                    Skeleton(Modifier.fillMaxWidth().height(12.dp), color = marker)
                }
            }
            .use { app ->
                repeat(10) { app.frame(dtMillis = 32L) }
                val skeleton = nodes(app.root) { it.background == marker }.single()

                app.setReducedMotion(true)
                repeat(5) { app.frame(dtMillis = 32L) }
                assertEquals(
                    0.65f,
                    skeleton.layerProperties()[0],
                    1e-3f,
                    "Reduced motion must hold Skeleton at its steady 0.65 alpha",
                )
                repeat(10) { app.frame(dtMillis = 32L) }
                assertEquals(
                    0.65f,
                    skeleton.layerProperties()[0],
                    1e-3f,
                    "Skeleton must stay still while reduced motion is on",
                )
            }
    }

    @Test
    fun toolbarButtonContentFollowsGlassInkAcrossALiveThemeSwitch() {
        var dark by signal(false)
        headless(widthDp = 200, heightDp = 100, density = 1f) {
                LensTheme(dark = dark) {
                    // A surrounding content color must not leak onto glass: the button sets its own
                    // ink.
                    LocalContentColor(derived { 0xFFFF0000.toInt() }) {
                        Toolbar { ToolbarButton(onClick = {}) { Text("Go") } }
                    }
                }
            }
            .use { app ->
                app.settle()
                val label =
                    nodes(app.root) { it is TextNode && it.text.toString() == "Go" }.single()
                        as TextNode
                fun luminanceOf(argb: Int): Int =
                    ((argb ushr 16) and 0xFF) + ((argb ushr 8) and 0xFF) + (argb and 0xFF)

                val lightInk = textColor(label)
                assertTrue(
                    luminanceOf(lightInk) < 3 * 90,
                    "Light-mode glass ink must be dark, got 0x${lightInk.toUInt().toString(16)}",
                )
                dark = true
                app.settle()
                val darkInk = textColor(label)
                assertTrue(
                    luminanceOf(darkInk) > 3 * 180,
                    "Dark-mode glass ink must be light, got 0x${darkInk.toUInt().toString(16)}",
                )
            }
    }

    @Test
    fun disabledCollapsedSearchFieldDoesNotExpand() {
        val expanded = signal(false)
        var enabled by signal(false)
        headless(widthDp = 200, heightDp = 100, density = 1f) {
                LensTheme {
                    Column(Modifier.padding(8.dp)) {
                        SearchField(
                            state = TextState(""),
                            enabled = enabled,
                            expandFrom = Unit,
                            expanded = expanded,
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                app.tap("Search")
                app.settle()
                assertFalse(
                    expanded.value,
                    "A disabled collapsed SearchField must not expand on tap",
                )

                enabled = true
                app.settle()
                app.tap("Search")
                app.settle()
                assertTrue(expanded.value, "An enabled collapsed SearchField expands on tap")
            }
    }

    @Test
    fun switchTintAndAlertDialogStringsUpdateInPlace() {
        var tint by signal(0xFF2563EB.toInt())
        var title by signal("Delete?")
        var message by signal("Gone for good.")
        var confirm by signal("Delete")
        headless(widthDp = 320, heightDp = 480, density = 1f) {
                LensTheme {
                    Box(Modifier.padding(8.dp)) {
                        Switch(checked = true, onCheckedChange = {}, tint = tint)
                        AlertDialog(
                            open = true,
                            onDismissRequest = {},
                            title = title,
                            message = message,
                            confirm = confirm,
                            onConfirm = {},
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(
                    nodes(app.root) { it.background == 0xFF2563EB.toInt() }.isNotEmpty(),
                    "Checked Switch fills with its tint",
                )

                tint = 0xFF15803D.toInt()
                title = "Archive?"
                message = "You can restore it later."
                confirm = "Archive"
                app.settle()

                assertTrue(
                    nodes(app.root) { it.background == 0xFF15803D.toInt() }.isNotEmpty(),
                    "Switch tint must update live",
                )
                assertNotNull(app.findOrNull("Archive?"), "AlertDialog title must update live")
                assertNotNull(
                    app.findOrNull("You can restore it later."),
                    "AlertDialog message must update live",
                )
                assertNotNull(
                    app.findOrNull("Archive"),
                    "AlertDialog confirm label must update live",
                )
            }
    }
}
