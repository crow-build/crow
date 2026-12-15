package crow.ui.test

import crow.agent.bridge.AgentAction
import crow.agent.bridge.AgentPolicy
import crow.agent.bridge.AgentResolveResult
import crow.agent.bridge.AgentStep
import crow.agent.bridge.createPrivateAgentBridge
import crow.agent.bridge.installAgentBridge
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.DialogBase
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.semantics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AgentBridgeWaitForTest {
    @Test
    fun waitForMatchesAppearingPlainTextWithFoldingAndDisappearingText() {
        var showWelcome by signal(false)
        var showSpinner by signal(true)
        var clicks by signal(0)

        headless {
                installAgentBridge(AgentPolicy(timeoutMillis = 2_000L))
                Column {
                    if (showSpinner) {
                        Text("Loading…")
                    }
                    if (showWelcome) {
                        Text("Région prête")
                        ButtonBase(onClick = { clicks++ }) { Text("Continue") }
                    }
                }
            }
            .use { app ->
                app.settle()
                val agent = app.agent()

                // 1. Wait for plain static text (diacritic-folded) to appear, then press Continue.
                val handle =
                    agent.start(
                        listOf(
                            AgentStep("", AgentAction.WaitFor(text = "Region prete")),
                            AgentStep("Continue", AgentAction.Press()),
                        )
                    )
                app.frame(16)
                assertFalse(handle.isDone, "waitFor must stay pending until text appears")

                showWelcome = true
                app.settle()
                val res = handle.result()
                assertTrue(res.ok, "waitFor should succeed once text appears: ${res.error?.message}")
                assertEquals(1, clicks)

                // 2. Wait for Loading… to disappear (`absent = true`).
                val disappearHandle =
                    agent.start(
                        listOf(AgentStep("", AgentAction.WaitFor(text = "Loading", absent = true)))
                    )
                app.frame(16)
                assertFalse(disappearHandle.isDone)

                showSpinner = false
                app.settle()
                val res2 = disappearHandle.result()
                assertTrue(res2.ok, "waitFor(absent=true) should fire once text disappears")
            }
    }

    @Test
    fun waitForSkipsSecretAndHiddenSubtreesAndRespectsModalInertnessAndLeadingOnlyRule() {
        var modalOpen by signal(true)
        var showTarget by signal(false)

        headless {
                installAgentBridge(AgentPolicy(timeoutMillis = 500L))
                Column {
                    Column(Modifier.semantics { agentSecret() }) { Text("TopSecretToken") }
                    Column(Modifier.semantics { agentHidden() }) { Text("HiddenRecoveryCode") }
                    if (showTarget) {
                        Text("ReadyNow")
                    }
                    ButtonBase(onClick = {}) { Text("Action") }
                    DialogBase(open = modalOpen, onDismissRequest = { modalOpen = false }) {
                        ButtonBase(onClick = { modalOpen = false }) { Text("Close") }
                    }
                }
            }
            .use { app ->
                app.settle()
                val agent = app.agent()

                // 1. Secret and hidden text must NEVER satisfy waitFor (times out cleanly).
                val secretWait =
                    agent.start(listOf(AgentStep("", AgentAction.WaitFor(text = "TopSecretToken"))))
                app.frame(600)
                val secretRes = secretWait.result()
                assertFalse(secretRes.ok, "waitFor must never match agentSecret text")

                val hiddenWait =
                    agent.start(
                        listOf(AgentStep("", AgentAction.WaitFor(text = "HiddenRecoveryCode")))
                    )
                app.frame(600)
                assertFalse(hiddenWait.result().ok, "waitFor must never match agentHidden text")

                // 2. Leading-only rule: waitFor after a non-wait step fails pre-flight.
                val badPos =
                    agent.act(
                        listOf(
                            AgentStep("Close", AgentAction.Press()),
                            AgentStep("", AgentAction.WaitFor(text = "ReadyNow")),
                        )
                    )
                assertFalse(badPos.ok)
                assertTrue(
                    "first in an act" in badPos.error?.message.orEmpty(),
                    badPos.error?.message,
                )

                // 3. Inert under modal: ReadyNow appears behind modal -> waitFor holds off until modal closes!
                val modalWait =
                    agent.start(listOf(AgentStep("", AgentAction.WaitFor(text = "ReadyNow"))))
                showTarget = true
                app.frame(100)
                assertFalse(modalWait.isDone, "waitFor must not fire while match is inert under modal")

                modalOpen = false
                app.settle()
                val modalRes = modalWait.result()
                assertTrue(
                    modalRes.ok,
                    "waitFor must fire once modal closes: ${modalRes.error?.message}",
                )
            }
    }

    @Test
    fun waitForWorksViaJsonToolCallAndResolveBoundsReturnsPixelRect() {
        headless {
                Column {
                    ButtonBase(onClick = {}) { Text("Launch") }
                    Column(Modifier.semantics { agentHidden() }) {
                        ButtonBase(onClick = {}) { Text("Ghost") }
                    }
                }
            }
            .use { app ->
                app.settle()
                val bridge =
                    createPrivateAgentBridge(
                        window = app.semanticWindow,
                        policy = AgentPolicy(timeoutMillis = 1_000L),
                        maxSettleFrames = 125,
                        useWallClockDeadlines = false,
                    )
                val jsonRes = runBlocking {
                    bridge.call(
                        "agent_act",
                        """{"steps":[{"action":"waitFor","kind":"button","text":"Launch"}]}""",
                    )
                }
                assertTrue("\"ok\":true" in jsonRes, jsonRes)

                val bounds = bridge.resolveBounds("Launch")
                assertTrue(bounds is AgentResolveResult.Found, "Expected Found bounds, got: $bounds")
                assertTrue(bounds.boundsRight > bounds.boundsLeft)
                assertTrue(bounds.boundsBottom > bounds.boundsTop)

                val ghost = bridge.resolveBounds("Ghost")
                assertTrue(ghost is AgentResolveResult.Failed, "Hidden node must fail resolveBounds")
            }
    }
}
