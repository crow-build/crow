package crow.ui.test

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import crow.agent.bridge.AgentAction
import crow.agent.bridge.AgentBridge
import crow.agent.bridge.AgentKey
import crow.agent.bridge.AgentOp
import crow.agent.bridge.AgentPolicy
import crow.agent.bridge.AgentStep
import crow.agent.bridge.AgentStepRecord
import crow.agent.bridge.AgentStepRequest
import crow.agent.bridge.AgentTool
import crow.agent.bridge.AgentValue
import crow.agent.bridge.REDACTED_TEXT
import crow.agent.bridge.installAgentBridge
import crow.motion.Animatable
import crow.motion.CrowMotionSpi
import crow.motion.Motion
import crow.motion.MotionSpi
import crow.runtime.PasswordTransformation
import crow.runtime.TextState
import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.CrowSemanticsSpi
import crow.ui.DialogBase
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
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AgentBridgeB3Test {

    @Test
    fun allOperatorsAndFloatBoundaryToleranceWorkEndToEnd() {
        var gain by signal(0.2f)
        var muted by signal(false)
        var statusText by signal("Idle")
        var fieldError by signal<String?>(null)
        var triggered = 0

        headless {
            installAgentBridge()
            Column(Modifier.fillMaxSize()) {
                SliderBase(
                    value = gain,
                    onValueChange = { gain = it },
                    valueRange = 0f..1f,
                    modifier =
                        Modifier.fillMaxWidth().height(40.dp).semantics {
                            contentDescription = "Gain"
                        },
                    track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                    thumb = { Box(Modifier.size(16.dp, 16.dp)) },
                )
                SwitchBase(
                    checked = muted,
                    onCheckedChange = { muted = it },
                    modifier = Modifier.size(48.dp, 32.dp).semantics { contentDescription = "Mute" },
                ) {}
                ButtonBase(
                    onClick = { triggered++ },
                    modifier = Modifier.semantics { stateDescription { statusText } },
                ) {
                    Text("Trigger")
                }
                TextField(
                    state = TextState(""),
                    modifier =
                        Modifier.fillMaxWidth().height(44.dp).semantics {
                            label = "Email"
                            error { fieldError }
                        },
                )
            }
        }.use { app ->
            val agent = app.agent()

            // 1. Float boundary: 0.7f.toDouble() is 0.699999988...; >= 0.7 MUST succeed, > 0.7 MUST NOT.
            val geHandle =
                agent.start(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.7)),
                    ),
                    AgentStep("Trigger", AgentAction.Press()),
                )
            assertFalse(geHandle.isDone)
            gain = 0.7f
            app.frame()
            val geRes = geHandle.result()
            assertTrue(geRes.ok, geRes.error?.message)
            assertEquals(1, triggered)
            assertEquals(2, geRes.results.size)

            // 0.8f.toDouble() is 0.800000011...; > 0.8 must stay waiting until truly above 0.8.
            gain = 0.8f
            app.frame()
            val gtHandle =
                agent.start(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Gt, AgentValue.Number(0.8)),
                    )
                )
            app.frame()
            assertFalse(gtHandle.isDone, "0.8f must not spuriously satisfy > 0.8")
            gain = 0.85f
            app.frame()
            val gtRes = gtHandle.result()
            assertTrue(gtRes.ok, gtRes.error?.message)
            assertTrue(gtRes.changes.isEmpty(), "Wait-only act should report no agent changes")

            // 2. <= and < operators
            val leHandle =
                agent.start(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Le, AgentValue.Number(0.3)),
                    )
                )
            gain = 0.3f // 0.3f.toDouble() is 0.300000011...
            app.frame()
            assertTrue(leHandle.result().ok)

            val ltHandle =
                agent.start(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Lt, AgentValue.Number(0.3)),
                    )
                )
            app.frame()
            assertFalse(ltHandle.isDone, "0.3f must not satisfy < 0.3")
            gain = 0.25f
            app.frame()
            assertTrue(ltHandle.result().ok)

            // 3. == and != on booleans
            val eqHandle =
                agent.start(
                    AgentStep(
                        "Mute",
                        AgentAction.WaitUntil(AgentKey.Checked, AgentOp.Eq, AgentValue.Bool(true)),
                    )
                )
            muted = true
            app.frame()
            assertTrue(eqHandle.result().ok)

            val neHandle =
                agent.start(
                    AgentStep(
                        "Mute",
                        AgentAction.WaitUntil(AgentKey.Checked, AgentOp.Ne, AgentValue.Bool(true)),
                    )
                )
            muted = false
            app.frame()
            assertTrue(neHandle.result().ok)

            // 4. contains on stateDescription and on error transitioning from Null -> Text
            val containsStatus =
                agent.start(
                    AgentStep(
                        "Trigger",
                        AgentAction.WaitUntil(
                            AgentKey.Value,
                            AgentOp.Contains,
                            AgentValue.Text("Ready"),
                        ),
                    )
                )
            statusText = "Deck Ready"
            app.frame()
            assertTrue(containsStatus.result().ok)

            val containsErr =
                agent.start(
                    AgentStep(
                        "Email",
                        AgentAction.WaitUntil(
                            AgentKey.Error,
                            AgentOp.Contains,
                            AgentValue.Text("Network"),
                        ),
                    )
                )
            app.frame()
            assertFalse(containsErr.isDone, "Null error must not satisfy contains")
            fieldError = "Network timeout"
            app.frame()
            assertTrue(containsErr.result().ok)
        }
    }

    @Test
    fun midActWaitUntilUnresolvedTargetsAndBadArgsFailPreFlightWithoutRunningSteps() {
        var clicks = 0
        var gain by signal(0.2f)

        headless {
            installAgentBridge()
            Column(Modifier.fillMaxSize()) {
                ButtonBase(onClick = { clicks++ }) { Text("Counter") }
                SliderBase(
                    value = gain,
                    onValueChange = { gain = it },
                    valueRange = 0f..1f,
                    modifier =
                        Modifier.fillMaxWidth().height(40.dp).semantics {
                            contentDescription = "Gain"
                        },
                    track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                    thumb = { Box(Modifier.size(16.dp, 16.dp)) },
                )
            }
        }.use { app ->
            val agent = app.agent()

            // Mid-act waitUntil rejected BEFORE step 0 runs
            val midAct =
                agent.act(
                    AgentStep("Counter", AgentAction.Press()),
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.5)),
                    ),
                )
            assertFalse(midAct.ok)
            assertEquals(0, clicks, "Earlier step must not run when a mid-act waitUntil is present")
            assertEquals(1, midAct.error?.step)
            assertEquals(1, midAct.error?.notRun)
            assertTrue(midAct.error?.message?.contains("only come first") == true)

            // Also rejected via bridge.call JSON schema with located error
            val midJson =
                agent.call(
                    AgentTool.ACT,
                    """{"steps":[{"action":"press","target":"Counter"},{"action":"waitUntil","target":"Gain","key":"value","op":">=","value":0.5}]}""",
                )
            val midObj = assertIs<JsonValue.Obj>(JsonParser.parse(midJson).getOrThrow())
            assertEquals(JsonValue.Bool(false), midObj["ok"])
            assertTrue("\$.steps[1].action" in midJson, midJson)
            assertEquals(0, clicks)

            // Unresolved leading wait target fails immediately without suspending
            val missing =
                agent.act(
                    AgentStep(
                        "Nonexistent",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Eq, AgentValue.Number(1.0)),
                    ),
                    AgentStep("Counter", AgentAction.Press()),
                )
            assertFalse(missing.ok)
            assertEquals(0, missing.error?.step)
            assertEquals(1, missing.error?.notRun)
            assertEquals(0, clicks)

            // Invalid operator-value combinations rejected immediately
            val badNumeric =
                agent.act(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Text("high")),
                    )
                )
            assertFalse(badNumeric.ok)

            val badContains =
                agent.act(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(
                            AgentKey.Value,
                            AgentOp.Contains,
                            AgentValue.Number(1.0),
                        ),
                    )
                )
            assertFalse(badContains.ok)

            val badNaN =
                agent.act(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(
                            AgentKey.Value,
                            AgentOp.Eq,
                            AgentValue.Number(Double.NaN),
                        ),
                    )
                )
            assertFalse(badNaN.ok)

            // Bad follow-up argument rejected BEFORE entering the wait
            val badFollowUp =
                agent.act(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.9)),
                    ),
                    AgentStep("Gain", AgentAction.SetRange(80.0, 20.0)),
                )
            assertFalse(badFollowUp.ok)
            assertEquals(1, badFollowUp.error?.step)
        }
    }

    @Test
    fun multipleLeadingWaitsMustAllHoldSimultaneously() {
        var deckA by signal(0.1f)
        var syncLocked by signal(false)
        var goCount = 0

        headless {
            installAgentBridge()
            Column(Modifier.fillMaxSize()) {
                SliderBase(
                    value = deckA,
                    onValueChange = { deckA = it },
                    valueRange = 0f..1f,
                    modifier =
                        Modifier.fillMaxWidth().height(40.dp).semantics {
                            contentDescription = "Deck A"
                        },
                    track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                    thumb = { Box(Modifier.size(16.dp, 16.dp)) },
                )
                SwitchBase(
                    checked = syncLocked,
                    onCheckedChange = { syncLocked = it },
                    modifier =
                        Modifier.size(48.dp, 32.dp).semantics { contentDescription = "Sync Lock" },
                ) {}
                ButtonBase(onClick = { goCount++ }) { Text("Go") }
            }
        }.use { app ->
            val agent = app.agent()
            val handle =
                agent.start(
                    AgentStep(
                        "Deck A",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.5)),
                    ),
                    AgentStep(
                        "Sync Lock",
                        AgentAction.WaitUntil(AgentKey.Checked, AgentOp.Eq, AgentValue.Bool(true)),
                    ),
                    AgentStep("Go", AgentAction.Press()),
                )

            // Only condition 1 holds
            deckA = 0.7f
            app.frames(2)
            assertFalse(handle.isDone)
            assertEquals(0, goCount)

            // Condition 1 drops, condition 2 holds
            deckA = 0.2f
            syncLocked = true
            app.frames(2)
            assertFalse(handle.isDone)
            assertEquals(0, goCount)

            // Both hold simultaneously -> triggers!
            deckA = 0.6f
            app.frame()
            val res = handle.result()
            assertTrue(res.ok, res.error?.message)
            assertEquals(1, goCount)
            assertEquals(3, res.results.size)
            assertTrue(res.results.all { it.ok })
        }
    }

    @Test
    fun waitDoesNotHoldQueueJoinsFifoTailRechecksAtTurnAndDeadlineNeverResets() {
        var gain by signal(0.1f)
        val order = ArrayList<String>()
        var blockGate: CompletableDeferred<Boolean>? = null
        lateinit var bridgeRef: AgentBridge

        headless {
            val bridge =
                installAgentBridge(
                    AgentPolicy(
                        timeoutMillis = 1_000L,
                        allow = { req ->
                            if (req.component?.label == "Hold") {
                                val d = CompletableDeferred<Boolean>()
                                blockGate = d
                                d.await()
                            } else {
                                true
                            }
                        },
                    )
                )
            bridgeRef = bridge
            Column(Modifier.fillMaxSize()) {
                SliderBase(
                    value = gain,
                    onValueChange = { gain = it },
                    valueRange = 0f..1f,
                    modifier =
                        Modifier.fillMaxWidth().height(40.dp).semantics {
                            contentDescription = "Gain"
                        },
                    track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                    thumb = { Box(Modifier.size(16.dp, 16.dp)) },
                )
                ButtonBase(onClick = { order += "Hold" }) { Text("Hold") }
                ButtonBase(onClick = { order += "Normal" }) { Text("Normal") }
                ButtonBase(onClick = { order += "Waited" }) { Text("Waited") }
                ButtonBase(onClick = { order += "Interleaved" }) { Text("Interleaved") }
            }
        }.use { app ->
            val agent = app.agent()

            // 1. Waiting act does NOT hold the queue and does NOT set activeStep: other acts run freely.
            val waiting =
                agent.start(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.8)),
                    ),
                    AgentStep("Waited", AgentAction.Press()),
                )
            assertNull(bridgeRef.activeStep.peek())
            val interleaved = agent.act(AgentStep("Interleaved", AgentAction.Press()))
            assertTrue(interleaved.ok, interleaved.error?.message)
            assertEquals(listOf("Interleaved"), order)
            assertFalse(waiting.isDone)
            waiting.cancel()

            // 2. FIFO order & dip-while-queued doesn't matter (only re-check at turn does).
            order.clear()
            gain = 0.1f
            app.frame()
            val holdAct = agent.start(AgentStep("Hold", AgentAction.Press()))
            assertNotNull(blockGate)
            val secondNormal = agent.start(AgentStep("Normal", AgentAction.Press()))
            val queuedWait =
                agent.start(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.8)),
                    ),
                    AgentStep("Waited", AgentAction.Press()),
                )

            // Condition becomes true -> queuedWait joins tail AFTER secondNormal.
            gain = 0.9f
            app.frames(2)
            assertFalse(queuedWait.isDone)

            // Dip to 0.1 and recover to 0.9 BEFORE queuedWait's turn arrives.
            gain = 0.1f
            app.frame()
            gain = 0.9f
            app.frame()

            // Release Hold -> FIFO runs Hold, then Normal, then Waited!
            assertNotNull(blockGate).complete(true)
            assertTrue(holdAct.result().ok)
            assertTrue(secondNormal.result().ok)
            val waitedRes = queuedWait.result()
            assertTrue(waitedRes.ok, waitedRes.error?.message)
            assertEquals(listOf("Hold", "Normal", "Waited"), order)

            // 3. Stale condition at turn leaves queue and goes back to watching with NON-RESETTING deadline!
            order.clear()
            gain = 0.1f
            app.frame()
            blockGate = null
            val hold2 = agent.start(AgentStep("Hold", AgentAction.Press()))
            assertNotNull(blockGate)
            val flappingWait =
                agent.start(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.8)),
                    ),
                    AgentStep("Waited", AgentAction.Press()),
                )

            // Advance 400ms, satisfy so it joins the queue
            app.frame(dtMillis = 400L)
            gain = 0.9f
            app.frames(2)

            // Advance 200ms (total 600ms), drop Gain back to 0.2, and release Hold so flappingWait gets its turn!
            app.frame(dtMillis = 200L)
            gain = 0.2f
            app.frame(dtMillis = 0L)
            assertNotNull(blockGate).complete(true)
            assertTrue(hold2.result().ok)
            app.frame(dtMillis = 0L)

            // Re-check failed -> left the queue! Normal act can run immediately without blocking.
            assertFalse(flappingWait.isDone)
            assertTrue(agent.act(AgentStep("Normal", AgentAction.Press())).ok)
            assertEquals(listOf("Hold", "Normal"), order)

            // Advance 450ms (total > 1000ms budget, though < 1000ms since re-watching) -> MUST time out!
            app.frame(dtMillis = 450L)
            assertTrue(flappingWait.isDone, "Deadline must never reset after leaving queue")
            val timeoutRes = flappingWait.result()
            assertFalse(timeoutRes.ok)
            assertTrue(timeoutRes.error?.message?.contains("Timed out after 1000ms") == true, timeoutRes.error?.message)
            assertEquals(listOf("Hold", "Normal"), order)

            // 4. Timeout while waiting in FIFO queue behind a long-running act
            gain = 0.9f
            app.frame()
            blockGate = null
            val longHold = agent.start(AgentStep("Hold", AgentAction.Press()))
            val queuedTimeout =
                agent.start(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.8)),
                    ),
                    AgentStep("Waited", AgentAction.Press()),
                )
            app.frame(dtMillis = 1_100L)
            assertTrue(queuedTimeout.isDone, "Wait queued behind slow act must still honor deadline")
            val qRes = queuedTimeout.result()
            assertFalse(qRes.ok)
            assertTrue(qRes.error?.message?.contains("Timed out after 1000ms") == true, qRes.error?.message)
            assertNotNull(blockGate).complete(true)
            assertTrue(longHold.result().ok)
        }
    }

    @Test
    fun modalInertnessHoldsOffUntilCloseAndDetachmentFailsImmediately() {
        var gain by signal(0.1f)
        var modalOpen by signal(false)
        var showGain by signal(true)
        var triggered = 0

        headless {
            installAgentBridge(AgentPolicy(timeoutMillis = 2_000L))
            Box(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize()) {
                    if (showGain) {
                        SliderBase(
                            value = gain,
                            onValueChange = { gain = it },
                            valueRange = 0f..1f,
                            modifier =
                                Modifier.fillMaxWidth().height(40.dp).semantics {
                                    contentDescription = "Gain"
                                },
                            track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                            thumb = { Box(Modifier.size(16.dp, 16.dp)) },
                        )
                    }
                    ButtonBase(onClick = { triggered++ }) { Text("Trigger") }
                }
                DialogBase(open = modalOpen, onDismissRequest = { modalOpen = false }) {
                    Text("Modal Open")
                }
            }
        }.use { app ->
            val agent = app.agent()

            // 1. Modal opens -> watched node becomes inert -> value reaches target -> does NOT fire yet!
            val handle =
                agent.start(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.8)),
                    ),
                    AgentStep("Trigger", AgentAction.Press()),
                )
            modalOpen = true
            app.settle()
            gain = 0.9f
            app.frames(4)
            assertFalse(handle.isDone, "Wait must hold off while watched node is inert under modal")
            assertEquals(0, triggered)

            // Modal closes -> condition still holds -> fires cleanly!
            modalOpen = false
            app.settle()
            val res = handle.result()
            assertTrue(res.ok, res.error?.message)
            assertEquals(1, triggered)

            // 2. Staying inert past timeout produces clear inert timeout error
            gain = 0.1f
            app.frame()
            val inertTimeout =
                agent.start(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.8)),
                    )
                )
            modalOpen = true
            app.settle()
            gain = 0.9f
            app.frame(dtMillis = 2_100L)
            assertTrue(inertTimeout.isDone)
            val inertRes = inertTimeout.result()
            assertFalse(inertRes.ok)
            assertTrue(
                inertRes.error?.message?.contains("inert under a modal") == true,
                inertRes.error?.message,
            )
            modalOpen = false
            app.settle()

            // 3. Detachment ends wait AT ONCE (no waiting for 2_000ms timeout!)
            gain = 0.1f
            app.frame()
            val detachHandle =
                agent.start(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.8)),
                    ),
                    AgentStep("Trigger", AgentAction.Press()),
                )
            showGain = false
            app.frames(2)
            assertTrue(detachHandle.isDone, "Detached watched node must fail wait immediately")
            val detachRes = detachHandle.result()
            assertFalse(detachRes.ok)
            assertTrue(
                detachRes.error?.message?.contains("disappeared while waiting") == true,
                detachRes.error?.message,
            )
            assertEquals(1, detachRes.error?.notRun)
        }
    }

    @Test
    fun approvalRunsAtStepTimeWithWaitedForAndPersonFirstStillApplies() {
        var gain by signal(0.1f)
        var showDanger by signal(false)
        var dangerCount = 0
        val requests = ArrayList<AgentStepRequest>()
        var approvalGate: CompletableDeferred<Boolean>? = null

        headless {
            installAgentBridge(
                AgentPolicy(
                    allow = { req ->
                        requests += req
                        if (req.confirm != null) {
                            val d = CompletableDeferred<Boolean>()
                            approvalGate = d
                            d.await()
                        } else {
                            true
                        }
                    }
                )
            )
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                SliderBase(
                    value = gain,
                    onValueChange = { gain = it },
                    valueRange = 0f..1f,
                    modifier =
                        Modifier.fillMaxWidth().height(40.dp).semantics {
                            contentDescription = "Gain"
                        },
                    track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                    thumb = { Box(Modifier.size(16.dp, 16.dp)) },
                )
                if (showDanger) {
                    ButtonBase(
                        onClick = { dangerCount++ },
                        modifier =
                            Modifier.size(180.dp, 48.dp).semantics {
                                agentConfirm("Deletes track")
                            },
                    ) {
                        Text("Delete")
                    }
                }
            }
        }.use { app ->
            val agent = app.agent()
            val waitStep =
                AgentStep(
                    "Gain",
                    AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.8)),
                )

            // Delete button does not exist yet when act starts!
            val handle = agent.start(waitStep, AgentStep("Delete", AgentAction.Press()))
            app.frames(2)
            assertTrue(requests.isEmpty(), "allow must never be called up front while waiting")

            // Mount Delete and satisfy wait -> now allow is called with waitedFor!
            showDanger = true
            gain = 0.85f
            app.frames(2)
            assertEquals(1, requests.size)
            assertEquals("Deletes track", requests[0].confirm)
            assertEquals(listOf(waitStep), requests[0].waitedFor)
            assertFalse(handle.isDone)

            assertNotNull(approvalGate).complete(true)
            val res = handle.result()
            assertTrue(res.ok, res.error?.message)
            assertEquals(1, dangerCount)

            // Person-first protection when a finger is down as follow-up step runs
            gain = 0.1f
            app.frame()
            val fingerHandle = agent.start(waitStep, AgentStep("Delete", AgentAction.Press()))
            val btnBounds = app.find("Delete")
            val downTime = SystemClock.uptimeMillis()
            val down =
                MotionEvent.obtain(
                    downTime,
                    downTime,
                    MotionEvent.ACTION_DOWN,
                    btnBounds.centerX * app.density,
                    btnBounds.centerY * app.density,
                    0,
                )
            app.host.dispatchTouchEvent(down)
            down.recycle()

            gain = 0.9f
            app.frames(2)
            val fingerRes = fingerHandle.result()
            assertFalse(fingerRes.ok)
            assertTrue(
                fingerRes.error?.message?.contains("Someone is using Delete") == true,
                fingerRes.error?.message,
            )
            assertEquals(1, dangerCount)

            val up =
                MotionEvent.obtain(
                    downTime,
                    downTime + 10,
                    MotionEvent.ACTION_UP,
                    btnBounds.centerX * app.density,
                    btnBounds.centerY * app.density,
                    0,
                )
            app.host.dispatchTouchEvent(up)
            up.recycle()
            app.frame(0)
        }
    }

    @Test
    fun secretTargetsNeverLeakOraclesBeforeOrDuringWaitAndAuditRedactsValues() {
        val secretState = TextState("s3cr3t-token")
        val dynamicState = TextState("public-text")
        val audit = ArrayList<AgentStepRecord>()

        headless {
            installAgentBridge(AgentPolicy(onStep = { audit += it }))
            Column(Modifier.fillMaxSize()) {
                TextField(
                    state = secretState,
                    keyboardOptions = KeyboardOptions(type = KeyboardType.Password),
                    modifier =
                        Modifier.fillMaxWidth().height(44.dp).semantics {
                            label = "API Key"
                            agentSecret()
                        },
                )
                TextField(
                    state = dynamicState,
                    modifier = Modifier.fillMaxWidth().height(44.dp).semantics { label = "Note" },
                )
                Box(Modifier.semantics { agentHidden() }) {
                    ButtonBase(onClick = {}) { Text("Hidden Control") }
                }
            }
        }.use { app ->
            val agent = app.agent()

            // Every operator on a secret key fails identically ("Can't inspect a secret") — no oracle!
            val probes =
                listOf(
                    AgentAction.WaitUntil(AgentKey.Value, AgentOp.Eq, AgentValue.Text("s3cr3t-token")),
                    AgentAction.WaitUntil(AgentKey.Value, AgentOp.Eq, AgentValue.Text("wrong-guess")),
                    AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ne, AgentValue.Text("s3cr3t-token")),
                    AgentAction.WaitUntil(AgentKey.Value, AgentOp.Contains, AgentValue.Text("s3cr3t")),
                    AgentAction.WaitUntil(AgentKey.Value, AgentOp.Eq, AgentValue.Text(REDACTED_TEXT)),
                    AgentAction.WaitUntil(AgentKey.Error, AgentOp.Contains, AgentValue.Text("err")),
                )
            val messages = HashSet<String>()
            for (probe in probes) {
                val r = agent.act(AgentStep("API Key", probe))
                assertFalse(r.ok)
                val msg = assertNotNull(r.error?.message)
                assertTrue(msg.contains("Can't inspect a secret"), msg)
                assertFalse("s3cr3t" in msg, "Secret value leaked in error: $msg")
                messages += msg
            }
            assertEquals(1, messages.size, "Matching and non-matching secret probes must produce identical errors")

            // Audit records must NEVER store probed secret values!
            for (rec in audit) {
                val w = rec.step.action as? AgentAction.WaitUntil ?: continue
                assertEquals(AgentValue.Text(REDACTED_TEXT), w.value)
            }

            // agentHidden target fails as unresolved
            val hiddenRes =
                agent.act(
                    AgentStep(
                        "Hidden Control",
                        AgentAction.WaitUntil(AgentKey.Disabled, AgentOp.Eq, AgentValue.Bool(false)),
                    )
                )
            assertFalse(hiddenRes.ok)

            // Dynamic transition to password while waiting fails immediately with "Can't inspect a secret"
            val dynHandle =
                agent.start(
                    AgentStep(
                        "Note",
                        AgentAction.WaitUntil(
                            AgentKey.Value,
                            AgentOp.Contains,
                            AgentValue.Text("done"),
                        ),
                    )
                )
            var noteFieldNode: crow.ui.node.TextFieldNode? = null
            app.findAll { node ->
                if (node is crow.ui.node.TextFieldNode && node.state === dynamicState) {
                    noteFieldNode = node
                }
                false
            }
            assertNotNull(noteFieldNode).outputTransformation = PasswordTransformation
            app.frames(2)
            assertTrue(dynHandle.isDone)
            val dynRes = dynHandle.result()
            assertFalse(dynRes.ok)
            assertTrue(dynRes.error?.message?.contains("Can't inspect a secret") == true, dynRes.error?.message)
        }
    }

    @Test
    fun aStepSettlesWhileAppWorkKeepsRetargetingAndRelayingOut() {
        // App work running before and during the step: a level meter whose spring is retargeted
        // every frame, with a readout that changes (and so needs layout) every frame. Neither is
        // the step's work, so the step must not wait for it to end.
        val meter = Animatable(0f)
        var cued by signal(false)
        var loopFrames = 0

        headless {
            installAgentBridge()
            Column(Modifier.fillMaxSize()) {
                Text("Level ${(meter.value * 1000).toInt()}")
                SwitchBase(
                    checked = cued,
                    onCheckedChange = { cued = it },
                    modifier = Modifier.size(48.dp, 32.dp).semantics { contentDescription = "Cue" },
                ) {}
                // The step's own layout change, so its settle runs frames.
                if (cued) Text("Cued")
            }
        }.use { app ->
            val clock = checkNotNull(Motion.clock)
            fun loop() {
                clock.requestFrame {
                    if (loopFrames++ < 300) {
                        meter.animateTo((loopFrames % 7) / 7f)
                        loop()
                    }
                }
            }
            loop()
            app.frames(5)

            val handle = app.agent().start(AgentStep("Cue", AgentAction.SetChecked(true)))
            var frames = 0
            while (!handle.isDone && frames < 400) {
                app.frame()
                frames++
            }
            val res = handle.result()
            assertTrue(res.ok, res.error?.message)
            assertTrue(cued)
            assertTrue(frames < 30, "Step waited $frames frames on app work it didn't start")
            assertTrue(loopFrames < 300, "The app loop must still be running when the step settles")
        }
    }

    @Test
    fun aStepSettlesWhileAppWritesLandAfterEveryFrame() {
        // On a device the act runs on a Handler-backed main dispatcher (CrowDevAgent, a model
        // loop), so the settle resumes after its frame, behind the flush of app writes made in it
        // (Crow posts that flush). An app writing every frame (a timed fade) then always has a
        // layout pending when the settle looks. Posting both reproduces that order here.
        var level by signal(0)
        var cued by signal(false)
        var loopFrames = 0
        var bridge: AgentBridge? = null

        headless {
            bridge = installAgentBridge()
            Column(Modifier.fillMaxSize()) {
                Text("Level " + "|".repeat(level % 8)) // a meter whose width moves
                SwitchBase(
                    checked = cued,
                    onCheckedChange = { cued = it },
                    modifier = Modifier.size(48.dp, 32.dp).semantics { contentDescription = "Cue" },
                ) {}
                // The step's own layout change, so its settle runs frames.
                if (cued) Text("Cued")
            }
        }.use { app ->
            val clock = checkNotNull(Motion.clock)
            val main = Handler(Looper.getMainLooper())
            fun loop() {
                clock.requestFrame {
                    if (loopFrames++ < 300) {
                        val next = loopFrames
                        main.post {
                            level = next
                            flush()
                        }
                        loop()
                    }
                }
            }
            loop()
            app.frames(5)

            val result =
                CoroutineScope(
                        object : CoroutineDispatcher() {
                            override fun dispatch(
                                context: kotlin.coroutines.CoroutineContext,
                                block: Runnable,
                            ) {
                                main.post(block)
                            }
                        }
                    )
                    .async {
                    checkNotNull(bridge).act(listOf(AgentStep("Cue", AgentAction.SetChecked(true))))
                }
            var frames = 0
            while (!result.isCompleted && frames < 400) {
                app.frame()
                frames++
            }
            @OptIn(ExperimentalCoroutinesApi::class) val res = result.getCompleted()
            assertTrue(res.ok, res.error?.message)
            assertTrue(frames < 30, "Step waited $frames frames on app writes it didn't make")
            assertTrue(loopFrames < 300, "The app loop must still be running when the step settles")
        }
    }

    @Test
    fun aStepStillWaitsForASpringItRetargetsInItsHandler() {
        // The spring was in flight before the step, but the step's own handler retargets it, so
        // it is the step's work (AGENT-BRIDGE.md §6: retargets count).
        val drawer = Animatable(0f)
        headless {
            installAgentBridge()
            Column(Modifier.fillMaxSize()) {
                ButtonBase(onClick = { drawer.animateTo(0f) }) { Text("Close") }
            }
        }.use { app ->
            drawer.animateTo(1f)
            app.frames(3)
            assertTrue(drawer.isRunning)
            val res = app.agent().act(AgentStep("Close", AgentAction.Press()))
            assertTrue(res.ok, res.error?.message)
            assertFalse(drawer.isRunning, "The act returned before the spring its step retargeted")
        }
    }

    @OptIn(CrowMotionSpi::class, CrowSemanticsSpi::class)
    @Test
    fun cancellationOwnerCleanupIdleBlockingErrorAndChangesAttribution() {
        var mounted by signal(true)
        var gain by signal(0.1f)
        var muted by signal(false)

        headless {
            if (mounted) {
                installAgentBridge()
                Column(Modifier.fillMaxSize()) {
                    SliderBase(
                        value = gain,
                        onValueChange = { gain = it },
                        valueRange = 0f..1f,
                        modifier =
                            Modifier.fillMaxWidth().height(40.dp).semantics {
                                contentDescription = "Gain"
                            },
                        track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                        thumb = { Box(Modifier.size(16.dp, 16.dp)) },
                    )
                    SwitchBase(
                        checked = muted,
                        onCheckedChange = { muted = it },
                        modifier =
                            Modifier.size(48.dp, 32.dp).semantics { contentDescription = "Mute" },
                    ) {}
                }
            }
        }.use { app ->
            val agent = app.agent()

            // Blocking act() on an idle unmet wait points to agent.start
            val err = assertFailsWith<IllegalStateException> {
                agent.act(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.9)),
                    )
                )
            }
            assertTrue(err.message?.contains("agent.start") == true, err.message)
            assertFalse(MotionSpi.hasObservers)

            // Wait uses SemanticWindow.watch (no MotionSpi observer) and cleans up on cancel
            val cancelHandle =
                agent.start(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.9)),
                    )
                )
            assertFalse(MotionSpi.hasObservers)
            assertFalse(app.hasPendingWork(), "Idle wait must not poll frames")
            cancelHandle.cancel()
            assertTrue(cancelHandle.isDone)
            assertFalse(app.hasPendingWork())

            // App changes while waiting must NOT be misattributed to AgentActResult.changes
            val attrHandle =
                agent.start(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.8)),
                    ),
                    AgentStep("Mute", AgentAction.SetChecked(true)),
                )
            gain = 0.85f
            app.frame()
            val attrRes = attrHandle.result()
            assertTrue(attrRes.ok, attrRes.error?.message)
            assertTrue(
                attrRes.changes.none { it.label == "Gain" },
                "App-driven Gain change while waiting must not be attributed to Agent: ${attrRes.changes}",
            )
            assertTrue(
                attrRes.changes.any { it.label == "Mute" && it.key == AgentKey.Checked },
                "Follow-up Mute change must be reported in changes: ${attrRes.changes}",
            )

            // A finished wait detaches its watcher: with no subscribers, semantics versions stop
            // advancing (they only count while someone watches).
            val window = crow.ui.semanticWindowOf(app.host)
            val idleVersion = window.currentSemanticsVersion
            gain = 0.3f
            app.frame()
            assertEquals(idleVersion, window.currentSemanticsVersion, "Finished wait left a watcher attached")

            // Unmounting bridge owner cancels active wait cleanly
            gain = 0.1f
            app.frame()
            val disposeHandle =
                agent.start(
                    AgentStep(
                        "Gain",
                        AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.9)),
                    )
                )
            mounted = false
            app.frame()
            assertTrue(disposeHandle.isDone)
            val disposeRes = disposeHandle.result()
            assertFalse(disposeRes.ok)
            assertTrue(
                disposeRes.error?.message?.contains("disposed") == true,
                disposeRes.error?.message,
            )
        }
    }
}
