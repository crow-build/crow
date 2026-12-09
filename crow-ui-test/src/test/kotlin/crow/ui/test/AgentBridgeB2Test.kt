package crow.ui.test

import crow.agent.bridge.AgentAction
import crow.agent.bridge.AgentBridge
import crow.agent.bridge.AgentChange
import crow.agent.bridge.AgentKey
import crow.agent.bridge.AgentPolicy
import crow.agent.bridge.AgentSnapshot
import crow.agent.bridge.AgentStep
import crow.agent.bridge.AgentTool
import crow.agent.bridge.AgentValue
import crow.agent.bridge.REDACTED_TEXT
import crow.agent.bridge.installAgentBridge
import crow.motion.CrowMotionSpi
import crow.motion.MotionSpi
import crow.runtime.TextState
import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.ChangeOrigin
import crow.ui.Column
import crow.ui.CrowSemanticsSpi
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.Modifier
import crow.ui.SliderBase
import crow.ui.SwitchBase
import crow.ui.Text
import crow.ui.TextField
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.semantics
import crow.ui.size
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AgentBridgeB2Test {

    @Test
    fun toolsExposeSchemasAndCallDrivesSnapshotQueryActAndReturnsLocatedErrors() {
        var muted by signal(false)
        var gain by signal(0.25f)
        val secretState = TextState("initial-secret")
        var resetCount = 0

        headless {
            installAgentBridge()
            Column(Modifier.fillMaxSize()) {
                Text("Mixer", modifier = Modifier.semantics { heading() })
                SwitchBase(
                    checked = muted,
                    onCheckedChange = { muted = it },
                    modifier = Modifier.size(48.dp, 32.dp).semantics { contentDescription = "Mute" },
                ) {}
                SliderBase(
                    value = gain,
                    onValueChange = { gain = it },
                    valueRange = 0f..1f,
                    steps = 3,
                    modifier =
                        Modifier.fillMaxWidth().height(40.dp).semantics {
                            contentDescription = "Gain"
                        },
                    track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                    thumb = { Box(Modifier.size(16.dp, 16.dp)) },
                )
                TextField(
                    state = secretState,
                    keyboardOptions = KeyboardOptions(type = KeyboardType.Password),
                    modifier =
                        Modifier.fillMaxWidth().height(44.dp).semantics {
                            label = "API Key"
                            agentSecret()
                        },
                )
                ButtonBase(
                    onClick = { resetCount++ },
                    modifier = Modifier.semantics { agentConfirm("Resets mixer") },
                ) {
                    Text("Reset")
                }
            }
        }.use { app ->
            val agent = app.agent()
            val tools = agent.bridge.tools
            assertEquals(
                listOf(AgentTool.SNAPSHOT, AgentTool.QUERY, AgentTool.ACT),
                tools.map { it.name },
            )
            for (t in tools) {
                assertTrue(t.description.isNotBlank())
                assertIs<JsonValue.Obj>(JsonParser.parse(t.parametersJsonSchema).getOrThrow())
            }

            // 1. agent_snapshot via call()
            val snapRaw = agent.call(AgentTool.SNAPSHOT, "{}")
            val snapObj = assertIs<JsonValue.Obj>(JsonParser.parse(snapRaw).getOrThrow())
            assertEquals(JsonValue.Bool(true), snapObj["ok"])
            assertEquals(JsonValue.Str("screen"), snapObj["source"])
            assertFalse("initial-secret" in snapRaw, "Secret must never appear in snapshot JSON")
            assertTrue(REDACTED_TEXT in snapRaw)

            // 2. agent_query via call()
            val queryRaw = agent.call(AgentTool.QUERY, """{"kind":"slider","within":"Mixer"}""")
            val queryObj = assertIs<JsonValue.Obj>(JsonParser.parse(queryRaw).getOrThrow())
            assertEquals(JsonValue.Bool(true), queryObj["ok"])
            val comps = assertIs<JsonValue.Arr>(queryObj["components"])
            assertEquals(1, comps.elements.size)
            assertEquals(
                JsonValue.Str("Gain"),
                assertIs<JsonValue.Obj>(comps.elements[0])["label"],
            )

            // 3. agent_act via call() — multiple steps with snapping + secret setText + expect
            val actRaw =
                agent.call(
                    AgentTool.ACT,
                    """
                    {
                      "steps": [
                        {"action": "setChecked", "target": "Mute", "checked": true},
                        {"action": "setNumber", "target": "Gain", "value": 0.72},
                        {"action": "setText", "target": "API Key", "text": "sk-new-secret"},
                        {"action": "expect", "target": "Gain", "key": "value", "value": 0.75}
                      ]
                    }
                    """
                        .trimIndent(),
                )
            val actObj = assertIs<JsonValue.Obj>(JsonParser.parse(actRaw).getOrThrow())
            assertEquals(JsonValue.Bool(true), actObj["ok"], actRaw)
            assertEquals(JsonValue.Str("screen"), actObj["source"])
            assertTrue(muted)
            assertEquals(0.75f, gain, 0.001f)
            assertEquals("sk-new-secret", secretState.text)
            assertFalse("sk-new-secret" in actRaw, "Secret value must never echo in act result JSON")

            // 4. Marked step without allow fails cleanly inside JSON (never throws)
            val deniedRaw =
                agent.call(
                    AgentTool.ACT,
                    """{"steps":[{"action":"press","target":"Reset"},{"action":"setChecked","target":"Mute","checked":false}]}""",
                )
            val deniedObj = assertIs<JsonValue.Obj>(JsonParser.parse(deniedRaw).getOrThrow())
            assertEquals(JsonValue.Bool(false), deniedObj["ok"])
            val errObj = assertIs<JsonValue.Obj>(deniedObj["error"])
            assertEquals(JsonValue.Number.of(0), errObj["step"])
            assertEquals(JsonValue.Number.of(1), errObj["notRun"])
            assertTrue("Needs a person" in assertIs<JsonValue.Str>(errObj["message"]).value)
            assertEquals(0, resetCount)
            assertTrue(muted, "Second step must not have run after first failed")

            // 5. Bad JSON & unknown tools return JSON errors without throwing
            val unknownTool = agent.call("does_not_exist", "{}")
            assertEquals(
                JsonValue.Bool(false),
                assertIs<JsonValue.Obj>(JsonParser.parse(unknownTool).getOrThrow())["ok"],
            )
            val badArgs =
                agent.call(
                    AgentTool.ACT,
                    """{"steps":[{"action":"setNumber","target":"Gain","value":"not-a-number"}]}""",
                )
            val badObj = assertIs<JsonValue.Obj>(JsonParser.parse(badArgs).getOrThrow())
            assertEquals(JsonValue.Bool(false), badObj["ok"])
            assertTrue("\$.steps[0].value" in badArgs, badArgs)
        }
    }

    @OptIn(CrowMotionSpi::class, CrowSemanticsSpi::class)
    @Test
    fun subscribeTracksPersonAgentAndAppOriginsRedactsSecretsHidesHiddenAndCleansUp() {
        var muted by signal(false)
        var secretField = TextState("top-secret")
        var hiddenToggle by signal(false)
        var noopClicks = 0

        headless {
            installAgentBridge()
            Column(Modifier.fillMaxSize()) {
                SwitchBase(
                    checked = muted,
                    onCheckedChange = { muted = it },
                    modifier = Modifier.size(64.dp, 40.dp).semantics { contentDescription = "Mute" },
                ) {
                    Text(if (muted) "Muted" else "Live")
                }
                ButtonBase(onClick = { noopClicks++ }) { Text("Ping") }
                TextField(
                    state = secretField,
                    modifier =
                        Modifier.fillMaxWidth().height(40.dp).semantics {
                            label = "Token"
                            agentSecret()
                        },
                )
                Box(Modifier.semantics { agentHidden() }) {
                    SwitchBase(
                        checked = hiddenToggle,
                        onCheckedChange = { hiddenToggle = it },
                        modifier =
                            Modifier.size(48.dp, 32.dp).semantics {
                                contentDescription = "HiddenSwitch"
                            },
                    ) {}
                }
            }
        }.use { app ->
            val agent = app.agent()
            val bridge = agent.bridge

            // Zero idle overhead before subscribing
            assertFalse(MotionSpi.hasObservers)

            val received = ArrayList<AgentChange>()
            val sub = bridge.subscribe { change -> received += change }
            assertTrue(MotionSpi.hasObservers)

            // 1. Agent change -> ChangeOrigin.Agent
            val r1 = agent.act(AgentStep("Mute", AgentAction.SetChecked(true)))
            assertTrue(r1.ok, r1.error?.message)
            app.settle()
            val c1 = received.lastOrNull { it.label == "Mute" && it.key == AgentKey.Checked }
            assertNotNull(c1, "Expected AgentChange for Mute; got $received")
            assertEquals(AgentSnapshot.SOURCE_SCREEN, c1.source)
            assertEquals(AgentValue.Bool(false), c1.before)
            assertEquals(AgentValue.Bool(true), c1.after)
            assertEquals(ChangeOrigin.Agent, c1.origin)

            // 2. Person change (real touch tap) -> ChangeOrigin.Person
            received.clear()
            app.tap("Mute")
            app.settle()
            val c2 = received.lastOrNull { it.label == "Mute" && it.key == AgentKey.Checked }
            assertNotNull(c2, "Expected Person AgentChange for Mute; got $received")
            assertEquals(AgentValue.Bool(true), c2.before)
            assertEquals(AgentValue.Bool(false), c2.after)
            assertEquals(ChangeOrigin.Person, c2.origin)

            // 3. No-op Person tap followed by App signal mutation MUST report ChangeOrigin.App!
            received.clear()
            app.tap("Ping")
            app.settle()
            assertEquals(1, noopClicks)
            assertTrue(received.isEmpty())

            muted = true
            app.settle()
            val c3 = received.lastOrNull { it.label == "Mute" && it.key == AgentKey.Checked }
            assertNotNull(c3, "Expected App AgentChange for Mute; got $received")
            assertEquals(AgentValue.Bool(false), c3.before)
            assertEquals(AgentValue.Bool(true), c3.after)
            assertEquals(ChangeOrigin.App, c3.origin)

            // 4. Secret edit and agentHidden mutation produce ZERO subscribe entries!
            received.clear()
            secretField.setText("brand-new-secret-value")
            hiddenToggle = true
            app.settle()
            assertTrue(
                received.isEmpty(),
                "Secret and agentHidden mutations must never emit subscribe entries; got $received",
            )

            // 5. Re-entrant dispose inside callback is safe and stops watching cleanly
            var secondaryHits = 0
            lateinit var selfDisposing: crow.signals.Disposable
            selfDisposing =
                bridge.subscribe {
                    secondaryHits++
                    selfDisposing.dispose()
                }
            muted = false
            app.settle()
            assertEquals(1, secondaryHits)
            muted = true
            app.settle()
            assertEquals(1, secondaryHits, "Disposed subscriber must not receive further events")

            // 6. Disposing last subscriber restores zero observers
            sub.dispose()
            sub.dispose() // idempotent
            assertFalse(MotionSpi.hasObservers)

            received.clear()
            muted = false
            app.settle()
            assertTrue(received.isEmpty())
        }
    }

    @Test
    fun activeStepAndActiveComponentFollowRefTargetDuringSuspendingAllowAndClearAfter() {
        var gate: CompletableDeferred<Boolean>? = null
        var confirmedClicks = 0
        var activeObservedLabel: String? = null
        var activeObservedRef: String? = null
        lateinit var bridgeRef: AgentBridge

        headless {
            val bridge =
                installAgentBridge(
                    AgentPolicy(
                        allow = { req ->
                            if (req.confirm != null) {
                                val d = CompletableDeferred<Boolean>()
                                gate = d
                                d.await()
                            } else {
                                true
                            }
                        }
                    )
                )
            bridgeRef = bridge
            Column(Modifier.fillMaxSize()) {
                ButtonBase(
                    onClick = { confirmedClicks++ },
                    modifier = Modifier.semantics { agentConfirm("Clears everything") },
                ) {
                    Text("Reset")
                }
                Text(
                    if (bridge.activeComponent.value != null) {
                        "ACTIVE:${bridge.activeComponent.value?.label}"
                    } else {
                        "IDLE"
                    }
                )
            }
        }.use { app ->
            val agent = app.agent()
            assertNull(bridgeRef.activeStep.peek())
            assertNull(bridgeRef.activeComponent.peek())
            assertNotNull(app.findOrNull("IDLE"))

            val resetRef = agent.snapshot().components.first { it.label == "Reset" }.ref

            // Call by ref (`cN`) — activeComponent STILL resolves to label "Reset"!
            val handle =
                agent.startCall(
                    AgentTool.ACT,
                    """{"steps":[{"action":"press","target":"$resetRef"}]}""",
                )
            assertFalse(handle.isDone)
            assertNotNull(gate)
            activeObservedLabel = bridgeRef.activeComponent.peek()?.label
            activeObservedRef = bridgeRef.activeComponent.peek()?.ref
            assertEquals("Reset", activeObservedLabel)
            assertEquals(resetRef, activeObservedRef)
            assertEquals(resetRef, bridgeRef.activeStep.peek()?.target)
            assertNotNull(app.findOrNull("ACTIVE:Reset"), app.dump())

            // Approve and finish
            val activeGate = assertNotNull(gate)
            activeGate.complete(true)
            val reply = handle.result()
            val obj = assertIs<JsonValue.Obj>(JsonParser.parse(reply).getOrThrow())
            assertEquals(JsonValue.Bool(true), obj["ok"], reply)
            assertEquals(1, confirmedClicks)
            assertNull(bridgeRef.activeStep.peek())
            assertNull(bridgeRef.activeComponent.peek())
            app.frame()
            assertNotNull(app.findOrNull("IDLE"), app.dump())
        }
    }

    @Test
    fun ownerCleanupDisposesBridgeWatchersAutomatically() {
        var mounted by signal(true)
        var captured: AgentBridge? = null

        headless {
            if (mounted) {
                val b = installAgentBridge()
                captured = b
                ButtonBase(onClick = {}) { Text("Stay") }
            }
        }.use { app ->
            val bridge = assertNotNull(captured)
            bridge.subscribe { _ -> }
            @OptIn(CrowMotionSpi::class)
            assertTrue(MotionSpi.hasObservers)

            mounted = false
            app.frame()
            @OptIn(CrowMotionSpi::class)
            assertFalse(MotionSpi.hasObservers, "Owner cleanup must detach bridge's MotionSpi observer")
        }
    }
}
