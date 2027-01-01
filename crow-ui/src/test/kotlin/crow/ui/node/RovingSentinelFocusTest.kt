package crow.ui.node

import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** How [FocusManager] hands Tab entry to a lazy roving group through its container (sentinel). */
@RunWith(RobolectricTestRunner::class)
class RovingSentinelFocusTest {

    private class Group(val takesOver: Boolean) : RovingGroupDelegate {
        var entries = 0

        override fun tabStopForEntry(forward: Boolean): LNode? = null

        override fun recoverFocusFrom(node: LNode, focusVisible: Boolean): Boolean = false

        override fun focusEdge(first: Boolean, fromKeyboard: Boolean): Boolean = false

        override fun onSentinelFocused(fromKeyboard: Boolean): Boolean {
            entries++
            return takesOver
        }
    }

    private fun HeadlessApp.node(desc: String): LNode {
        var out: LNode? = null
        findAll { node ->
            if (node.contentDescription == desc) out = node
            false
        }
        return checkNotNull(out) { "no node $desc" }
    }

    private fun run(group: Group, check: (focused: LNode?, before: LNode) -> Unit) {
        headless(widthDp = 240, heightDp = 160) {
                Column {
                    ButtonBase(onClick = {}, modifier = Modifier.contentDescription("Before")) {
                        Text("Before")
                    }
                    Box(Modifier.size(40.dp).contentDescription("List"))
                }
            }
            .use { app ->
                val before = app.node("Before")
                val list = app.node("List")
                list.rovingContainer = group
                app.host.focus.requestFocus(before, fromKeyboard = true)
                app.host.focus.requestFocus(list, fromKeyboard = true)
                assertEquals(1, group.entries)
                check(app.host.focus.focused, before)
            }
    }

    @Test
    fun aGroupThatTakesOverClearsTheOldFocusWhileItsItemLoads() =
        run(Group(takesOver = true)) { focused, _ -> assertNull(focused) }

    @Test
    fun aGroupThatDeclinesLeavesTheOldFocusAlone() =
        run(Group(takesOver = false)) { focused, before -> assertEquals(before, focused) }
}
