package crow.lens

import crow.runtime.TextState
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.ChangeOrigin
import crow.ui.Column
import crow.ui.CrowSemanticsSpi
import crow.ui.Modifier
import crow.ui.PaneKind
import crow.ui.Role
import crow.ui.SemanticAction
import crow.ui.SemanticNode
import crow.ui.SemanticWindow
import crow.ui.Text
import crow.ui.anchor
import crow.ui.changeOrigin
import crow.ui.fillMaxSize
import crow.ui.semanticWindow
import crow.ui.semantics
import crow.ui.test.headless
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(CrowSemanticsSpi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LensAgentBridgeB0Test {

    private fun SemanticNode.findFirst(predicate: (SemanticNode) -> Boolean): SemanticNode? {
        if (predicate(this)) return this
        for (c in children) c.findFirst(predicate)?.let {
            return it
        }
        return null
    }

    @Test
    fun lensMenuDialogTabsAndFieldsExposeB0SemanticsAndSyncOrigin() {
        var menuOpen by signal(false)
        var dialogOpen by signal(false)
        val menuAnchor = AnchorRef()
        val tabOrigins = ArrayList<Pair<String, ChangeOrigin>>()
        val emailState = TextState("")
        val noteState = TextState("")
        var fieldError: String? by signal("Required")
        lateinit var win: SemanticWindow

        headless {
            LensTheme {
                win = semanticWindow()
                Column(Modifier.fillMaxSize()) {
                    Button(
                        onClick = { menuOpen = true },
                        modifier = Modifier.anchor(menuAnchor),
                    ) {
                        Text("Actions")
                    }
                    Menu(
                        open = menuOpen,
                        anchor = menuAnchor,
                        onDismissRequest = { menuOpen = false },
                    ) {
                        MenuItem(label = "Rename", onClick = { menuOpen = false })
                    }
                    AlertDialog(
                        open = dialogOpen,
                        onDismissRequest = { dialogOpen = false },
                        title = "Confirm reset",
                        message = "Proceed?",
                        confirm = "Reset",
                        onConfirm = { dialogOpen = false },
                    )
                    Tabs(
                        defaultValue = "first",
                        onValueChange = { v -> tabOrigins += v to changeOrigin() },
                    ) {
                        TabList(Modifier.semantics { contentDescription = "Demo Tabs" }) {
                            TabTrigger(value = "first", label = "First")
                            TabTrigger(value = "second", label = "Second")
                        }
                    }
                    Input(state = emailState, error = fieldError)
                    ListTextField(label = "Notes", state = noteState)
                }
            }
        }
            .run {
                // Trigger has hasPopup + expanded = false
                val trigger = win.root().findFirst { it.text == "Actions" }!!
                assertTrue(trigger.hasPopup)
                assertEquals(false, trigger.expanded)

                // Open menu -> PaneKind.Menu + expanded = true
                menuOpen = true
                flush()
                frame()
                assertNotNull(win.root().findFirst { it.paneKind == PaneKind.Menu })
                assertEquals(true, win.root().findFirst { it.text == "Actions" }!!.expanded)
                menuOpen = false
                flush()
                frame()

                // Open AlertDialog -> PaneKind.Dialog + title
                dialogOpen = true
                flush()
                frame()
                val dlg = win.root().findFirst { it.paneKind == PaneKind.Dialog }
                assertNotNull(dlg)
                assertEquals("Confirm reset", dlg!!.paneTitle)
                dialogOpen = false
                flush()
                frame()

                // Tabs: TabList has Role.TabList + caller semantics, and onValueChange fires
                // synchronously with Agent origin
                val tabList = win.root().findFirst { it.role == Role.TabList }
                assertNotNull(tabList)
                assertEquals("Demo Tabs", tabList!!.contentDescription)
                val secondTab =
                    win.root().findFirst { it.role == Role.Tab && it.text == "Second" }!!
                assertTrue(win.perform(secondTab.id, SemanticAction.Click))
                assertEquals(listOf("second" to ChangeOrigin.Agent), tabOrigins)

                // Input carries error; ListTextField carries label
                val errored = win.root().findFirst { it.error == "Required" }
                assertNotNull(errored)
                val labeled = win.root().findFirst { it.fieldLabel == "Notes" }
                assertNotNull(labeled)
            }
    }
}
