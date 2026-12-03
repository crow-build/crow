package crow.material3

import crow.agent.bridge.AgentAction
import crow.agent.bridge.AgentKey
import crow.agent.bridge.AgentStep
import crow.agent.bridge.AgentValue
import crow.runtime.TextState
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.anchor
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.semantics
import crow.ui.test.agent
import crow.ui.test.headless
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M3AgentBridgeB1Test {

    @Test
    fun agentOperatesMaterial3ControlsEndToEnd() {
        var switched by signal(false)
        var sliderVal by signal(0.25f)
        var rangeVal by signal(20f..80f)
        var selectedTab by signal(0)
        var menuOpen by signal(false)
        var menuPicked = ""
        var dialogOpen by signal(false)
        val anchorRef = AnchorRef()
        val nameState = TextState("")

        headless {
            MaterialTheme {
                Column(Modifier.fillMaxSize()) {
                    Switch(
                        checked = switched,
                        onCheckedChange = { switched = it },
                        modifier = Modifier.semantics { contentDescription = "Dark mode" },
                    )
                    Slider(
                        value = sliderVal,
                        onValueChange = { sliderVal = it },
                        valueRange = 0f..1f,
                        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Brightness" },
                    )
                    RangeSlider(
                        value = rangeVal,
                        onValueChange = { rangeVal = it },
                        valueRange = 0f..100f,
                        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Budget" },
                    )
                    OutlinedTextField(
                        state = nameState,
                        label = { Text("Project name") },
                    )
                    PrimaryTabRow(
                        selectedTabIndex = selectedTab,
                        modifier = Modifier.semantics { contentDescription = "Sections" },
                    ) {
                        Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Home") })
                        Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("Settings") })
                    }
                    Button(
                        onClick = { menuOpen = true },
                        modifier = Modifier.anchor(anchorRef),
                    ) {
                        Text("More")
                    }
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false },
                        anchor = anchorRef,
                    ) {
                        DropdownMenuItem(
                            text = { Text("Export") },
                            onClick = {
                                menuPicked = "export"
                                menuOpen = false
                            },
                        )
                    }
                    Button(onClick = { dialogOpen = true }) { Text("Open alert") }
                    if (dialogOpen) {
                        AlertDialog(
                            onDismissRequest = { dialogOpen = false },
                            title = { Text("Confirm") },
                            text = { Text("Proceed with update?") },
                            confirmButton = {
                                Button(onClick = { dialogOpen = false }) { Text("OK") }
                            },
                        )
                    }
                }
            }
        }.use { app ->
            val agent = app.agent()
            val res =
                agent.act(
                    AgentStep("Dark mode", AgentAction.SetChecked(true)),
                    AgentStep("Brightness", AgentAction.SetNumber(0.8)),
                    AgentStep("Budget", AgentAction.SetRange(10.0, 90.0)),
                    AgentStep("Project name", AgentAction.SetText("Atlas")),
                    AgentStep("kind:tabList", AgentAction.Select("Settings")),
                    // Two-step menu flow: press trigger, then select from open menu
                    AgentStep("More", AgentAction.Press()),
                    AgentStep("kind:menu", AgentAction.Select("Export")),
                    // Dialog open and dismiss
                    AgentStep("Open alert", AgentAction.Press()),
                    AgentStep("kind:dialog", AgentAction.Dismiss),
                    AgentStep("Project name", AgentAction.Expect(AgentKey.Value, AgentValue.Text("Atlas"))),
                )
            assertTrue(res.error?.message ?: "act failed", res.ok)
            assertTrue(switched)
            assertEquals(0.8f, sliderVal, 0.01f)
            assertEquals(10f, rangeVal.start, 0.01f)
            assertEquals(90f, rangeVal.endInclusive, 0.01f)
            assertEquals("Atlas", nameState.text)
            assertEquals(1, selectedTab)
            assertEquals("export", menuPicked)
            assertFalse(menuOpen)
            assertFalse(dialogOpen)
        }
    }
}
