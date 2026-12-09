package crow.showcase

import crow.agent.bridge.AgentChange
import crow.agent.bridge.AgentTool
import crow.agent.bridge.REDACTED_TEXT
import crow.inject.createGraph
import crow.motion.CrowMotionSpi
import crow.motion.MotionSpi
import crow.runtime.TestProcessHost
import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.showcase.data.DataSourceMode
import crow.showcase.data.MockWeatherRepository
import crow.showcase.data.WeatherRepository
import crow.signals.SignalInspection
import crow.signals.subscriberCount
import crow.ui.test.agent
import crow.ui.test.assertAgentReady
import crow.ui.test.headless
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * End-to-end headless verification of the B2 Agent Mixer demo in `apps/showcase`, driven purely
 * through [crow.agent.bridge.AgentBridge.call] with scripted JSON tool calls.
 */
@OptIn(SignalInspection::class, CrowMotionSpi::class)
@RunWith(RobolectricTestRunner::class)
class AgentMixerDemoTest {

    private fun testGraph(): ShowcaseGraph {
        val process = TestProcessHost()
        val graph =
            createGraph<ShowcaseGraph>(process) {
                replace<WeatherRepository>(MockWeatherRepository())
            }
        graph.store.dataSourceMode.value = DataSourceMode.LocalMock
        return graph
    }

    @Test
    fun scriptedModelToolCallsDriveMixerDemoEndToEndWithSecretsAndLensApprovalSheet() {
        val graph = testGraph()
        val store = graph.store
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f) {
                    ShowcaseRoot(graph = graph, initialTarget = "mixer")
                }
                .use { app ->
                    app.settle()
                    // 1. Verify Mixer tab is 100% agent-ready
                    app.assertAgentReady()

                    val agent = app.agent()
                    val bridge = agent.bridge
                    assertEquals(
                        listOf(AgentTool.SNAPSHOT, AgentTool.QUERY, AgentTool.ACT),
                        bridge.tools.map { it.name },
                    )

                    val observedChanges = ArrayList<AgentChange>()
                    val sub = bridge.subscribe { observedChanges += it }
                    try {
                        // 2. Snapshot & query via bridge.call
                        val snapJson = agent.call(AgentTool.SNAPSHOT, "{}")
                        val snapObj = assertIs<JsonValue.Obj>(JsonParser.parse(snapJson).getOrThrow())
                        assertEquals(JsonValue.Bool(true), snapObj["ok"], snapJson)
                        assertEquals(JsonValue.Str("screen"), snapObj["source"])
                        assertTrue("\"Crossfader\"" in snapJson && "\"Reset\"" in snapJson, snapJson)

                        val slidersJson = agent.call(AgentTool.QUERY, """{"kind":"slider"}""")
                        val slidersObj =
                            assertIs<JsonValue.Obj>(JsonParser.parse(slidersJson).getOrThrow())
                        val sliderComps = assertIs<JsonValue.Arr>(slidersObj["components"])
                        assertEquals(5, sliderComps.elements.size, slidersJson)

                        // 3. Drive continuous & stepped sliders + toggles via scripted agent_act JSON
                        val mixReply =
                            agent.call(
                                AgentTool.ACT,
                                """
                                {
                                  "steps": [
                                    {"action": "setNumber", "target": "Crossfader", "value": 0.80},
                                    {"action": "setNumber", "target": "Master Gain", "value": 85},
                                    {"action": "setNumber", "target": "Deck A Tempo", "value": 133},
                                    {"action": "setNumber", "target": "EQ Low", "value": 5.6},
                                    {"action": "setNumber", "target": "EQ High", "value": -3.8},
                                    {"action": "setChecked", "target": "Deck B Cue", "checked": true},
                                    {"action": "setChecked", "target": "Master Mute", "checked": true},
                                    {"action": "expect", "target": "Deck A Tempo", "key": "value", "value": 135},
                                    {"action": "expect", "target": "EQ Low", "key": "value", "value": 6},
                                    {"action": "expect", "target": "EQ High", "key": "value", "value": -4},
                                    {"action": "expect", "target": "Master Mute", "key": "checked", "value": true}
                                  ]
                                }
                                """
                                    .trimIndent(),
                            )
                        val mixObj = assertIs<JsonValue.Obj>(JsonParser.parse(mixReply).getOrThrow())
                        assertEquals(JsonValue.Bool(true), mixObj["ok"], mixReply)
                        assertNotNull(app.findOrNull("135 BPM"), app.dump())
                        assertNotNull(app.findOrNull("+6 dB"), app.dump())
                        assertNotNull(app.findOrNull("-4 dB"), app.dump())
                        assertTrue(
                            observedChanges.any { it.label == "Master Mute" },
                            "Expected subscribe to observe Master Mute change: $observedChanges",
                        )

                        // 4. Switch to Presets tab, audit agent-readiness, scroll to far preset, apply it
                        val presetReply =
                            agent.call(
                                AgentTool.ACT,
                                """
                                {
                                  "steps": [
                                    {"action": "select", "target": "Console Tabs", "item": "Presets"}
                                  ]
                                }
                                """
                                    .trimIndent(),
                            )
                        assertEquals(
                            JsonValue.Bool(true),
                            assertIs<JsonValue.Obj>(JsonParser.parse(presetReply).getOrThrow())["ok"],
                            presetReply,
                        )
                        app.assertAgentReady()

                        val scrollAndPick =
                            agent.call(
                                AgentTool.ACT,
                                """
                                {
                                  "steps": [
                                    {"action": "scrollTo", "target": "Preset List", "item": "Sunrise Ambient"},
                                    {"action": "press", "target": "Sunrise Ambient"},
                                    {"action": "select", "target": "Console Tabs", "item": "Mixer"},
                                    {"action": "expect", "target": "Crossfader", "key": "value", "value": 0.75},
                                    {"action": "expect", "target": "Deck A Tempo", "key": "value", "value": 85},
                                    {"action": "expect", "target": "Master Mute", "key": "checked", "value": false}
                                  ]
                                }
                                """
                                    .trimIndent(),
                            )
                        assertEquals(
                            JsonValue.Bool(true),
                            assertIs<JsonValue.Obj>(JsonParser.parse(scrollAndPick).getOrThrow())["ok"],
                            scrollAndPick,
                        )
                        assertNotNull(app.findOrNull("Preset: Sunrise Ambient"), app.dump())

                        // 5. Switch to Settings tab, audit readiness, fill agentSecret API key, verify zero leaks/oracles
                        val toSettings =
                            agent.call(
                                AgentTool.ACT,
                                """{"steps":[{"action":"select","target":"Console Tabs","item":"Settings"}]}""",
                            )
                        assertEquals(
                            JsonValue.Bool(true),
                            assertIs<JsonValue.Obj>(JsonParser.parse(toSettings).getOrThrow())["ok"],
                            toSettings,
                        )
                        app.assertAgentReady()
                        assertNotNull(app.findOrNull("No key set"), app.dump())

                        observedChanges.clear()
                        val testSecret = "sk-or-test-key-never-leak"
                        val setKeyReply =
                            agent.call(
                                AgentTool.ACT,
                                """{"steps":[{"action":"setText","target":"OpenRouter API Key","text":"$testSecret"}]}""",
                            )
                        val setKeyObj =
                            assertIs<JsonValue.Obj>(JsonParser.parse(setKeyReply).getOrThrow())
                        assertEquals(JsonValue.Bool(true), setKeyObj["ok"], setKeyReply)
                        assertFalse(testSecret in setKeyReply, "API key leaked in act reply!")
                        assertNotNull(app.findOrNull("Key configured"), app.dump())
                        assertTrue(
                            app.findAll { node ->
                                node !is crow.ui.node.TextFieldNode &&
                                    ((node as? crow.ui.node.TextNode)
                                        ?.text
                                        ?.toString()
                                        ?.contains(testSecret) == true ||
                                        node.contentDescription?.contains(testSecret) == true)
                            }.isEmpty(),
                            "API key leaked into a non-field Text node on screen!\n${app.dump()}",
                        )
                        assertTrue(
                            observedChanges.isEmpty(),
                            "Editing secret API key must produce zero subscribe changes: $observedChanges",
                        )

                        val settingsSnap = agent.call(AgentTool.SNAPSHOT, "{}")
                        assertFalse(testSecret in settingsSnap, "API key leaked in snapshot JSON!")
                        assertTrue(REDACTED_TEXT in settingsSnap, settingsSnap)

                        val probeSecret = agent.call(AgentTool.QUERY, """{"text":"sk-or-test"}""")
                        val probeComps =
                            assertIs<JsonValue.Arr>(
                                assertIs<JsonValue.Obj>(JsonParser.parse(probeSecret).getOrThrow())[
                                    "components"
                                ]
                            )
                        assertEquals(0, probeComps.elements.size, "Secret query must match nothing")

                        val inspectSecret =
                            agent.call(
                                AgentTool.ACT,
                                """{"steps":[{"action":"expect","target":"OpenRouter API Key","key":"value","value":"$testSecret"}]}""",
                            )
                        assertEquals(
                            JsonValue.Bool(false),
                            assertIs<JsonValue.Obj>(JsonParser.parse(inspectSecret).getOrThrow())["ok"],
                        )
                        assertTrue("Can't inspect a secret" in inspectSecret, inspectSecret)

                        // 6. Switch back to Mixer, trigger agentConfirm "Reset" -> Lens approval sheet
                        val backToMixer =
                            agent.call(
                                AgentTool.ACT,
                                """{"steps":[{"action":"select","target":"Console Tabs","item":"Mixer"}]}""",
                            )
                        assertEquals(
                            JsonValue.Bool(true),
                            assertIs<JsonValue.Obj>(JsonParser.parse(backToMixer).getOrThrow())["ok"],
                        )

                        // 6a. Deny via Lens approval sheet -> Reset does not run; activeStep tracks Reset then clears
                        val resetJson = """{"steps":[{"action":"press","target":"Reset"}]}"""
                        val denyHandle = agent.startCall(AgentTool.ACT, resetJson)
                        app.settle()
                        assertFalse(denyHandle.isDone)
                        assertEquals("Reset", bridge.activeComponent.peek()?.label)
                        assertNotNull(app.findOrNull("Confirm agent action"), app.dump())
                        assertNotNull(
                            app.findOrNull("Resets all mixer faders, toggles, and presets to defaults"),
                            app.dump(),
                        )
                        assertTrue(
                            "\"Agent: Reset\"" in app.dump(),
                            "Expected status badge to show activeStep while modal sheet is open:\n${app.dump()}",
                        )
                        app.tap("Cancel")
                        val denyReply = denyHandle.result()
                        val denyObj =
                            assertIs<JsonValue.Obj>(JsonParser.parse(denyReply).getOrThrow())
                        assertEquals(JsonValue.Bool(false), denyObj["ok"], denyReply)
                        assertTrue("The person said no" in denyReply, denyReply)
                        assertNull(bridge.activeStep.peek())
                        assertNotNull(app.findOrNull("Preset: Sunrise Ambient"), app.dump())

                        // 6b. Approve via Lens approval sheet -> sheet closes, settles, Reset runs!
                        val approveHandle = agent.startCall(AgentTool.ACT, resetJson)
                        app.settle()
                        assertFalse(approveHandle.isDone)
                        assertEquals("Reset", bridge.activeComponent.peek()?.label)
                        app.tap("Approve")
                        val approveReply = approveHandle.result()
                        val approveObj =
                            assertIs<JsonValue.Obj>(JsonParser.parse(approveReply).getOrThrow())
                        assertEquals(JsonValue.Bool(true), approveObj["ok"], approveReply)
                        assertNull(bridge.activeStep.peek())
                        assertNull(bridge.activeComponent.peek())
                        assertNotNull(app.findOrNull("Preset: Default"), app.dump())
                        assertNotNull(app.findOrNull("120 BPM"), app.dump())
                    } finally {
                        sub.dispose()
                    }

                    // 7. Pop back to Explore cleanly
                    assertTrue(app.back())
                    app.settle()
                    assertNotNull(app.findOrNull("Crow Showcase"), app.dump())
                }

            assertFalse(MotionSpi.hasObservers, "Closing mixer must leave zero MotionSpi observers")
            assertEquals(0, subscriberCount(store.darkTheme))
            assertEquals(0, subscriberCount(store.accentColor))
        } finally {
            graph.queryClient.close()
            graph.close()
        }
    }

    @Test
    fun timedCrossfadeWithScriptedWaitUntilTriggersMidFadeAndSurfacesWaitedForInApprovalSheet() {
        val graph = testGraph()
        val store = graph.store
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f) {
                    ShowcaseRoot(graph = graph, initialTarget = "mixer")
                }
                .use { app ->
                    app.settle()
                    app.assertAgentReady()
                    val agent = app.agent()

                    // 1. Start at Deck A (0.0) with Deck B Cue off, then launch timed crossfade to Deck B.
                    val prepReply =
                        agent.call(
                            AgentTool.ACT,
                            """
                            {
                              "steps": [
                                {"action": "setNumber", "target": "Crossfader", "value": 0.0},
                                {"action": "setChecked", "target": "Deck B Cue", "checked": false}
                              ]
                            }
                            """
                                .trimIndent(),
                        )
                    assertEquals(
                        JsonValue.Bool(true),
                        assertIs<JsonValue.Obj>(JsonParser.parse(prepReply).getOrThrow())["ok"],
                        prepReply,
                    )
                    assertNotNull(app.findOrNull("Fade Idle"), app.dump())

                    val startFadeReply =
                        agent.call(
                            AgentTool.ACT,
                            """{"steps":[{"action":"press","target":"Fade to Deck B"}]}""",
                        )
                    assertEquals(
                        JsonValue.Bool(true),
                        assertIs<JsonValue.Obj>(JsonParser.parse(startFadeReply).getOrThrow())["ok"],
                        startFadeReply,
                    )
                    assertNotNull(app.findOrNull("Fading to Deck B"), app.dump())

                    // Press must settle immediately while crossfader is still near 0.0 (mid-ramp!).
                    val startSnap =
                        assertIs<JsonValue.Obj>(
                            JsonParser.parse(agent.call(AgentTool.QUERY, """{"text":"Crossfader"}"""))
                                .getOrThrow()
                        )
                    val startCf =
                        assertNotNull(
                            assertIs<JsonValue.Number>(
                                    assertIs<JsonValue.Obj>(
                                        assertIs<JsonValue.Arr>(startSnap["components"]).elements.single()
                                    )["value"]
                                )
                                .asDoubleOrNull()
                        )
                    assertTrue(
                        startCf < 0.15,
                        "Expected press('Fade to Deck B') to return before fade finished; got $startCf",
                    )

                    // 2. waitUntil Crossfader >= 0.5, then turn on Deck B Cue mid-fade.
                    val midFadeReply =
                        agent.call(
                            AgentTool.ACT,
                            """
                            {
                              "steps": [
                                {"action": "waitUntil", "target": "Crossfader", "key": "value", "op": ">=", "value": 0.5},
                                {"action": "setChecked", "target": "Deck B Cue", "checked": true}
                              ]
                            }
                            """
                                .trimIndent(),
                        )
                    val midFadeObj =
                        assertIs<JsonValue.Obj>(JsonParser.parse(midFadeReply).getOrThrow())
                    assertEquals(JsonValue.Bool(true), midFadeObj["ok"], midFadeReply)

                    // The act returns while the fade is still running: the step waited for its own
                    // switch animation, not for the fade.
                    val midSnap =
                        assertIs<JsonValue.Obj>(
                            JsonParser.parse(agent.call(AgentTool.QUERY, """{"text":"Crossfader"}"""))
                                .getOrThrow()
                        )
                    val midCf =
                        assertNotNull(
                            assertIs<JsonValue.Number>(
                                    assertIs<JsonValue.Obj>(
                                        assertIs<JsonValue.Arr>(midSnap["components"]).elements.single()
                                    )["value"]
                                )
                                .asDoubleOrNull()
                        )
                    assertTrue(
                        midCf >= 0.5 && midCf < 0.99,
                        "Expected the act to return mid-fade, got $midCf",
                    )
                    val changesArr = assertIs<JsonValue.Arr>(midFadeObj["changes"])
                    assertTrue(
                        changesArr.elements.any {
                            assertIs<JsonValue.Obj>(it)["label"] == JsonValue.Str("Deck B Cue")
                        },
                        "Expected Deck B Cue in changes: $midFadeReply",
                    )
                    // The fade's progress while waiting isn't in changes (they start at the act's
                    // turn). Its progress while the step ran still is: telling concurrent app
                    // work apart needs per-node write origins (AGENT-BRIDGE.md, B3 limits).
                    val crossfaderChange =
                        changesArr.elements
                            .map { assertIs<JsonValue.Obj>(it) }
                            .singleOrNull { it["label"] == JsonValue.Str("Crossfader") }
                    if (crossfaderChange != null) {
                        val before =
                            assertNotNull(assertIs<JsonValue.Number>(crossfaderChange["before"]).asDoubleOrNull())
                        assertTrue(before >= 0.5, "Changes must start at the act's turn: $midFadeReply")
                    }

                    // 3. Conjunctive wait-only act for crossfade completion (Crossfader >= 0.99 AND Stop Fade disabled)
                    val finishReply =
                        agent.call(
                            AgentTool.ACT,
                            """
                            {
                              "steps": [
                                {"action": "waitUntil", "target": "Crossfader", "key": "value", "op": ">=", "value": 0.99},
                                {"action": "waitUntil", "target": "Stop Fade", "key": "disabled", "op": "==", "value": true}
                              ]
                            }
                            """
                                .trimIndent(),
                        )
                    assertEquals(
                        JsonValue.Bool(true),
                        assertIs<JsonValue.Obj>(JsonParser.parse(finishReply).getOrThrow())["ok"],
                        finishReply,
                    )
                    assertNotNull(app.findOrNull("Fade Idle"), app.dump())

                    // 4. Stop Fade freezes crossfader mid-way
                    assertEquals(
                        JsonValue.Bool(true),
                        assertIs<JsonValue.Obj>(
                            JsonParser.parse(
                                    agent.call(
                                        AgentTool.ACT,
                                        """{"steps":[{"action":"press","target":"Fade to Deck A"}]}""",
                                    )
                                )
                                .getOrThrow()
                        )["ok"],
                    )
                    val stopMidReply =
                        agent.call(
                            AgentTool.ACT,
                            """
                            {
                              "steps": [
                                {"action": "waitUntil", "target": "Crossfader", "key": "value", "op": "<=", "value": 0.6},
                                {"action": "press", "target": "Stop Fade"}
                              ]
                            }
                            """
                                .trimIndent(),
                        )
                    assertEquals(
                        JsonValue.Bool(true),
                        assertIs<JsonValue.Obj>(JsonParser.parse(stopMidReply).getOrThrow())["ok"],
                        stopMidReply,
                    )
                    app.frames(10)
                    assertNotNull(app.findOrNull("Fade Idle"), app.dump())

                    // 5. Fade to Deck A + waitUntil <= 0.4 + confirmed Reset -> approval sheet shows waitedFor at run time!
                    assertEquals(
                        JsonValue.Bool(true),
                        assertIs<JsonValue.Obj>(
                            JsonParser.parse(
                                    agent.call(
                                        AgentTool.ACT,
                                        """{"steps":[{"action":"press","target":"Fade to Deck A"}]}""",
                                    )
                                )
                                .getOrThrow()
                        )["ok"],
                    )
                    val waitResetHandle =
                        agent.startCall(
                            AgentTool.ACT,
                            """
                            {
                              "steps": [
                                {"action": "waitUntil", "target": "Crossfader", "key": "value", "op": "<=", "value": 0.4},
                                {"action": "press", "target": "Reset"}
                              ]
                            }
                            """
                                .trimIndent(),
                        )
                    // Immediately after starting, approval sheet MUST NOT be open yet!
                    assertNull(app.findOrNull("Confirm agent action"), app.dump())

                    // Advance frames deterministically until crossfade crosses 0.4 and opens the approval sheet
                    var opened = false
                    for (i in 0 until 150) {
                        app.frame()
                        if (app.findOrNull("Confirm agent action") != null) {
                            opened = true
                            break
                        }
                    }
                    assertTrue(opened, "Expected Lens approval sheet to open once Crossfader <= 0.4")
                    assertNotNull(
                        app.findOrNull("Triggered after: Crossfader value <= 0.4"),
                        app.dump(),
                    )
                    app.settle()
                    app.tap("Approve")
                    val resetReply = waitResetHandle.result()
                    assertEquals(
                        JsonValue.Bool(true),
                        assertIs<JsonValue.Obj>(JsonParser.parse(resetReply).getOrThrow())["ok"],
                        resetReply,
                    )
                    assertNotNull(app.findOrNull("Center"), app.dump())
                    assertNotNull(app.findOrNull("Fade Idle"), app.dump())

                    assertTrue(app.back())
                    app.settle()
                }

            assertFalse(MotionSpi.hasObservers, "Closing mixer must leave zero MotionSpi observers")
            assertEquals(0, subscriberCount(store.darkTheme))
            assertEquals(0, subscriberCount(store.accentColor))
        } finally {
            graph.queryClient.close()
            graph.close()
        }
    }
}
