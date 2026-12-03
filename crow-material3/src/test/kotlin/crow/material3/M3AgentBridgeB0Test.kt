package crow.material3

import crow.runtime.TextState
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.Column
import crow.ui.CrowSemanticsSpi
import crow.ui.Modifier
import crow.ui.PaneKind
import crow.ui.Role
import crow.ui.SemanticNode
import crow.ui.SemanticWindow
import crow.ui.Text
import crow.ui.anchor
import crow.ui.fillMaxSize
import crow.ui.semanticWindow
import crow.ui.test.headless
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(CrowSemanticsSpi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M3AgentBridgeB0Test {

    private fun SemanticNode.findFirst(predicate: (SemanticNode) -> Boolean): SemanticNode? {
        if (predicate(this)) return this
        for (c in children) c.findFirst(predicate)?.let { return it }
        return null
    }

    @Test
    fun m3DropdownMenuTabRowAndTextFieldsExposeB0Semantics() {
        var expanded by signal(false)
        var selectedTab by signal(0)
        var isError by signal(true)
        val anchorRef = AnchorRef()
        val filledState = TextState("")
        val outlinedState = TextState("")
        lateinit var win: SemanticWindow

        headless {
            MaterialTheme {
                win = semanticWindow()
                Column(Modifier.fillMaxSize()) {
                    Button(
                        onClick = { expanded = true },
                        modifier = Modifier.anchor(anchorRef),
                    ) {
                        Text("More")
                    }
                    DropdownMenu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false },
                        anchor = anchorRef,
                    ) {
                        DropdownMenuItem(text = { Text("Share") }, onClick = { expanded = false })
                    }
                    PrimaryTabRow(selectedTabIndex = selectedTab) {
                        Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Home") })
                        Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("Feed") })
                    }
                    TextField(
                        state = filledState,
                        label = { Text("Project name") },
                        supportingText = { Text("Must not be empty") },
                        isError = isError,
                    )
                    OutlinedTextField(
                        state = outlinedState,
                        label = { Text("Handle") },
                        supportingText = { Text("Invalid handle") },
                        isError = isError,
                    )
                }
            }
        }.run {
            // Trigger has hasPopup + expanded
            val trigger = win.root().findFirst { it.text == "More" }!!
            assertTrue(trigger.hasPopup)
            assertEquals(false, trigger.expanded)

            // Open DropdownMenu -> PaneKind.Menu
            expanded = true
            flush()
            frame()
            assertNotNull(win.root().findFirst { it.paneKind == PaneKind.Menu })
            expanded = false
            flush()
            frame()

            // PrimaryTabRow has Role.TabList
            assertNotNull(win.root().findFirst { it.role == Role.TabList })

            // Filled & Outlined TextFields carry fieldLabel and error
            val filledNode = win.root().findFirst { it.fieldLabel == "Project name" }
            assertNotNull(filledNode)
            assertEquals("Must not be empty", filledNode!!.error)

            val outlinedNode = win.root().findFirst { it.fieldLabel == "Handle" }
            assertNotNull(outlinedNode)
            assertEquals("Invalid handle", outlinedNode!!.error)

            // Clearing isError removes error semantics
            isError = false
            flush()
            frame()
            assertNull(win.root().findFirst { it.fieldLabel == "Project name" }!!.error)
            assertNull(win.root().findFirst { it.fieldLabel == "Handle" }!!.error)
        }
    }
}
