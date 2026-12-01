package crow.material3

import crow.color.withAlpha
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.dp
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.padding
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ButtonsTest {

    private fun collectNodes(root: LNode, predicate: (LNode) -> Boolean): List<LNode> {
        val out = ArrayList<LNode>()
        fun walk(n: LNode) {
            if (predicate(n)) out += n
            for (i in 0 until n.childCount) walk(n.child(i))
        }
        walk(root)
        return out
    }

    private fun findAncestor(node: LNode, predicate: (LNode) -> Boolean): LNode? {
        var cur: LNode? = node
        while (cur != null) {
            if (predicate(cur)) return cur
            cur = cur.parent
        }
        return null
    }

    @Test
    fun allFourButtonVariantsClickDisableRecolorLiveAndEnforceTouchTarget() {
        val scheme = lightColorScheme()
        val dark = darkColorScheme()
        var enabled by signal(true)
        var filledClicks = 0
        var tonalClicks = 0
        var outlinedClicks = 0
        var textClicks = 0
        val filledInteraction = Interaction()

        headless(widthDp = 360, heightDp = 400, density = 1f) {
                MaterialTheme(colorScheme = scheme) {
                    Column(Modifier.padding(16.dp)) {
                        Button(
                            onClick = { filledClicks++ },
                            enabled = enabled,
                            interaction = filledInteraction,
                        ) {
                            Text("Filled")
                        }
                        FilledTonalButton(onClick = { tonalClicks++ }, enabled = enabled) {
                            Text("Tonal")
                        }
                        OutlinedButton(onClick = { outlinedClicks++ }, enabled = enabled) {
                            Text("Outlined")
                        }
                        TextButton(onClick = { textClicks++ }, enabled = enabled) {
                            Text("TextBtn")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val filledText =
                    collectNodes(app.root) { it is TextNode && it.text == "Filled" }.first()
                        as TextNode
                val tonalText =
                    collectNodes(app.root) { it is TextNode && it.text == "Tonal" }.first()
                        as TextNode
                val outlinedText =
                    collectNodes(app.root) { it is TextNode && it.text == "Outlined" }.first()
                        as TextNode
                val textBtnText =
                    collectNodes(app.root) { it is TextNode && it.text == "TextBtn" }.first()
                        as TextNode

                val filledNode =
                    assertNotNull(findAncestor(filledText) { it.role == LNode.ROLE_BUTTON })
                val tonalNode =
                    assertNotNull(findAncestor(tonalText) { it.role == LNode.ROLE_BUTTON })
                val outlinedNode =
                    assertNotNull(findAncestor(outlinedText) { it.role == LNode.ROLE_BUTTON })
                val textBtnNode =
                    assertNotNull(findAncestor(textBtnText) { it.role == LNode.ROLE_BUTTON })

                // Enabled token colors.
                assertEquals(scheme.primary, filledNode.background)
                assertEquals(scheme.onPrimary, filledText.color)
                assertEquals(scheme.secondaryContainer, tonalNode.background)
                assertEquals(scheme.onSecondaryContainer, tonalText.color)
                assertEquals(scheme.outline, outlinedNode.borderColor)
                assertEquals(scheme.primary, outlinedText.color)
                assertEquals(scheme.primary, textBtnText.color)

                // Enabled clicks fire (and tapping 2 dp above a 40 dp button still hits via
                // minimumTouchTarget).
                val filledBounds = app.find("Filled")
                app.tap(filledBounds.centerX, filledBounds.centerY - 22f)
                app.tap("Tonal")
                app.tap("Outlined")
                app.tap("TextBtn")
                app.settle()
                assertEquals(1, filledClicks)
                assertEquals(1, tonalClicks)
                assertEquals(1, outlinedClicks)
                assertEquals(1, textClicks)

                // Live theme switch recolors in place.
                scheme.applyFrom(dark)
                app.settle()
                assertEquals(dark.primary, filledNode.background)
                assertEquals(dark.onPrimary, filledText.color)
                assertEquals(dark.secondaryContainer, tonalNode.background)
                assertEquals(dark.outline, outlinedNode.borderColor)

                // Disabling updates interaction, container/border/content tokens, and blocks
                // clicks.
                enabled = false
                app.settle()
                assertTrue(filledInteraction.has(Interaction.DISABLED))
                assertEquals(dark.onSurface.withAlpha(0.12f), filledNode.background)
                assertEquals(dark.onSurface.withAlpha(0.38f), filledText.color)
                assertEquals(dark.onSurface.withAlpha(0.12f), tonalNode.background)
                assertEquals(dark.onSurface.withAlpha(0.12f), outlinedNode.borderColor)
                assertEquals(dark.onSurface.withAlpha(0.38f), textBtnText.color)

                app.tap("Filled")
                app.tap("Tonal")
                app.tap("Outlined")
                app.tap("TextBtn")
                app.settle()
                assertEquals(1, filledClicks)
                assertEquals(1, tonalClicks)
                assertEquals(1, outlinedClicks)
                assertEquals(1, textClicks)
            }
    }
}
