package crow.ui.node

import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnnotatedText
import crow.ui.Modifier
import crow.ui.SelectableText
import crow.ui.Text
import crow.ui.buildAnnotatedText
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Links in [Text] and [SelectableText] reach users who don't tap a position on the text: each link
 * is an accessibility action (TalkBack's actions menu), kept in step with live text, and a click
 * without a pointer (TalkBack's double tap, a keyboard's Enter) never reuses an old tap's position.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AnnotatedTextLinksTest {

    private fun links(vararg pairs: Pair<String, String>): AnnotatedText = buildAnnotatedText {
        for ((i, p) in pairs.withIndex()) {
            if (i > 0) append(" and ")
            withLink(p.second) { append(p.first) }
        }
    }

    private fun info(app: HeadlessApp, node: LNode): AccessibilityNodeInfo {
        val provider = assertNotNull(app.host.accessibilityNodeProvider)
        provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
        return assertNotNull(provider.createAccessibilityNodeInfo(node.accessibilityId()))
    }

    private fun perform(app: HeadlessApp, node: LNode, action: Int): Boolean {
        val provider = assertNotNull(app.host.accessibilityNodeProvider)
        provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
        return provider.performAction(node.accessibilityId(), action, null)
    }

    private fun linkActions(app: HeadlessApp, node: LNode): Map<String, Int> =
        info(app, node)
            .actionList
            .filter { it.id >= 0x01000000 }
            .associate { it.label.toString() to it.id }

    @Test
    fun eachLinkIsAnAccessibilityActionThatFollowsLiveText() {
        var text by signal(links("Crow" to "https://crow.dev", "docs" to "https://crow.dev/docs"))
        val opened = ArrayList<String>()
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Text(text, modifier = Modifier, onLinkClick = { _, url -> opened += url })
            }
            .use { app ->
                app.settle()
                val node = app.root.child(0)
                val actions = linkActions(app, node)
                assertEquals(setOf("Crow", "docs"), actions.keys)
                perform(app, node, actions.getValue("docs"))
                assertEquals(listOf("https://crow.dev/docs"), opened)

                text = links("issues" to "https://crow.dev/issues")
                app.settle()
                val updated = linkActions(app, node)
                assertEquals(setOf("issues"), updated.keys)
                perform(app, node, updated.getValue("issues"))
                assertEquals(listOf("https://crow.dev/docs", "https://crow.dev/issues"), opened)
            }
    }

    @Test
    fun aClickWithoutAPointerNeverReusesAnOldTapPosition() {
        var text by signal(links("Crow" to "https://crow.dev", "docs" to "https://crow.dev/docs"))
        val opened = ArrayList<String>()
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                SelectableText(text, onLinkClick = { _, url -> opened += url })
            }
            .use { app ->
                app.settle()
                val node = app.root.child(0)
                val crow = app.find("Crow and docs")
                app.tap(crow.left + 2f, crow.top + crow.height / 2f) // on "Crow"
                app.settle()
                assertEquals(listOf("https://crow.dev"), opened)

                // TalkBack's double tap: two links, no position. Nothing opens (the actions offer
                // both).
                perform(app, node, AccessibilityNodeInfo.ACTION_CLICK)
                app.settle()
                assertEquals(listOf("https://crow.dev"), opened)

                // With one link, a click without a pointer opens it.
                text = links("docs" to "https://crow.dev/docs")
                app.settle()
                perform(app, node, AccessibilityNodeInfo.ACTION_CLICK)
                app.settle()
                assertEquals(listOf("https://crow.dev", "https://crow.dev/docs"), opened)
            }
    }

    @Test
    fun toStringIsTheText() {
        val t = links("Crow" to "https://crow.dev")
        assertEquals("Crow", t.toString())
        assertEquals("see Crow", "see $t")
    }
}
