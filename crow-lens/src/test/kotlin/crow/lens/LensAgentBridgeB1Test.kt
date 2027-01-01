package crow.lens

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
class LensAgentBridgeB1Test {

    @Test
    fun agentOperatesLensControlsEndToEnd() {
        var switched by signal(false)
        var sliderVal by signal(0.3f)
        var rangeVal by signal(15f..75f)
        var selectedTab by signal("first")
        var menuOpen by signal(false)
        var menuPicked = ""
        var dialogOpen by signal(false)
        val anchorRef = AnchorRef()
        val noteState = TextState("")

        headless {
            LensTheme {
                Column(Modifier.fillMaxSize()) {
                    Switch(
                        checked = switched,
                        onCheckedChange = { switched = it },
                        modifier = Modifier.semantics { contentDescription = "Notifications" },
                    )
                    Slider(
                        value = sliderVal,
                        onValueChange = { sliderVal = it },
                        valueRange = 0f..1f,
                        modifier =
                            Modifier.fillMaxWidth().semantics { contentDescription = "Crossfader" },
                    )
                    RangeSlider(
                        value = rangeVal,
                        onValueChange = { rangeVal = it },
                        valueRange = 0f..100f,
                        modifier =
                            Modifier.fillMaxWidth().semantics {
                                contentDescription = "Filter band"
                            },
                    )
                    ListTextField(label = "Notes", state = noteState)
                    Tabs(
                        defaultValue = "first",
                        onValueChange = { selectedTab = it },
                    ) {
                        TabList(modifier = Modifier.semantics { contentDescription = "Decks" }) {
                            TabTrigger(value = "first", label = "Deck A")
                            TabTrigger(value = "second", label = "Deck B")
                        }
                    }
                    Button(
                        onClick = { menuOpen = true },
                        modifier = Modifier.anchor(anchorRef),
                    ) {
                        Text("Actions")
                    }
                    Menu(
                        open = menuOpen,
                        anchor = anchorRef,
                        onDismissRequest = { menuOpen = false },
                    ) {
                        MenuItem(
                            label = "Duplicate",
                            onClick = {
                                menuPicked = "duplicate"
                                menuOpen = false
                            },
                        )
                    }
                    Button(onClick = { dialogOpen = true }) { Text("Reset deck") }
                    AlertDialog(
                        open = dialogOpen,
                        onDismissRequest = { dialogOpen = false },
                        title = "Confirm reset",
                        message = "Proceed?",
                        confirm = "Reset",
                        onConfirm = { dialogOpen = false },
                    )
                }
            }
        }
            .use { app ->
                val agent = app.agent()
                val res =
                    agent.act(
                        AgentStep("Notifications", AgentAction.SetChecked(true)),
                        AgentStep("Crossfader", AgentAction.SetNumber(0.75)),
                        AgentStep("Filter band", AgentAction.SetRange(20.0, 80.0)),
                        AgentStep("Notes", AgentAction.SetText("Warm set")),
                        AgentStep("kind:tabList", AgentAction.Select("Deck B")),
                        AgentStep("Actions", AgentAction.Press()),
                        AgentStep("kind:menu", AgentAction.Select("Duplicate")),
                        AgentStep("Reset deck", AgentAction.Press()),
                        AgentStep("kind:dialog", AgentAction.Dismiss),
                        AgentStep(
                            "Notes",
                            AgentAction.Expect(AgentKey.Value, AgentValue.Text("Warm set")),
                        ),
                    )
                assertTrue(res.error?.message ?: "act failed", res.ok)
                assertTrue(switched)
                assertEquals(0.75f, sliderVal, 0.01f)
                assertEquals(20f, rangeVal.start, 0.01f)
                assertEquals(80f, rangeVal.endInclusive, 0.01f)
                assertEquals("Warm set", noteState.text)
                assertEquals("second", selectedTab)
                assertEquals("duplicate", menuPicked)
                assertFalse(menuOpen)
                assertFalse(dialogOpen)
            }
    }
}
