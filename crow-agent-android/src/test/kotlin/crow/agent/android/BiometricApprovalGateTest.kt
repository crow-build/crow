package crow.agent.android

import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.AgentRunStatus
import crow.agent.AgentTool
import crow.agent.AgentToolRegistry
import crow.agent.AlwaysAskCategory
import crow.agent.ApprovalKind
import crow.agent.ApprovalProofVerifier
import crow.agent.FakeModelProvider
import crow.agent.InboxEvent
import crow.agent.ModelResponse
import crow.agent.ModelToolCall
import crow.agent.PendingApproval
import crow.agent.Provenance
import crow.agent.TestAgentClock
import crow.agent.ToolCallContext
import crow.agent.ToolExecutionResult
import crow.agent.ToolRisk
import crow.runtime.TestProcessHost
import crow.schema.Schemas
import crow.signals.flush
import crow.system.BiometricAvailability
import crow.system.BiometricRequest
import crow.system.BiometricResult
import crow.system.FakeBiometrics
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [BiometricApprovalGate]: a passed prompt becomes one short-lived proof for one exact call, and
 * [AgentHost] runs a biometric-required call only with it (`RAVEN-R7.md` §5).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BiometricApprovalGateTest {

    private val pending =
        PendingApproval(
            approvalId = "apr_run_1_t1_c1",
            runId = "run_1",
            callId = "c1",
            toolName = "pay",
            argumentsJson = """{"amount":250}""",
            reason = "Pay 250",
            tainted = false,
            kind = ApprovalKind.AlwaysAsk,
            alwaysAskCategory = AlwaysAskCategory.Money,
            requiresBiometrics = true,
        )

    private val hash = ApprovalProofVerifier.argumentsSha256(pending.argumentsJson)
    private val request = BiometricRequest(title = "Confirm payment")

    @Test
    fun aPassedPromptIsOneProofForThatCall() = runBlocking {
        val gate = BiometricApprovalGate(FakeBiometrics(), TestAgentClock())
        assertEquals(BiometricResult.Authenticated, gate.confirm("a1", pending, request))
        assertTrue(gate.consumeBiometricProof("a1", pending.approvalId, hash))
        assertFalse(gate.consumeBiometricProof("a1", pending.approvalId, hash), "used once")
    }

    @Test
    fun noPromptNoProof() = runBlocking {
        val fake = FakeBiometrics()
        val gate = BiometricApprovalGate(fake, TestAgentClock())
        fake.nextResults(BiometricResult.Cancelled, BiometricResult.Error(7, "Too many attempts"))
        assertEquals(BiometricResult.Cancelled, gate.confirm("a1", pending, request))
        assertIs<BiometricResult.Error>(gate.confirm("a1", pending, request))
        fake.setAvailability(BiometricAvailability.NoDeviceLock)
        assertIs<BiometricResult.Unavailable>(gate.confirm("a1", pending, request))
        assertFalse(gate.consumeBiometricProof("a1", pending.approvalId, hash))
    }

    @Test
    fun aProofIsBoundToItsAgentApprovalAndArguments() = runBlocking {
        val gate = BiometricApprovalGate(FakeBiometrics(), TestAgentClock())
        gate.confirm("a1", pending, request)
        assertFalse(gate.consumeBiometricProof("a2", pending.approvalId, hash))
        assertFalse(gate.consumeBiometricProof("a1", "apr_other", hash))
        assertFalse(gate.consumeBiometricProof("a1", pending.approvalId, ApprovalProofVerifier.argumentsSha256("{}")))
        // A mismatched look uses it up too.
        assertFalse(gate.consumeBiometricProof("a1", pending.approvalId, hash))
    }

    @Test
    fun aProofExpires() = runBlocking {
        val clock = TestAgentClock()
        val gate = BiometricApprovalGate(FakeBiometrics(), clock)
        gate.confirm("a1", pending, request)
        clock.advanceBy(BiometricApprovalGate.DEFAULT_VALIDITY_MILLIS - 1)
        assertTrue(gate.consumeBiometricProof("a1", pending.approvalId, hash))
        gate.confirm("a1", pending, request)
        clock.advanceBy(BiometricApprovalGate.DEFAULT_VALIDITY_MILLIS)
        assertFalse(gate.consumeBiometricProof("a1", pending.approvalId, hash))
    }

    @Test
    fun theHostRunsABiometricCallOnlyAfterTheGateConfirmsIt() {
        val root = Files.createTempDirectory("gate-host").toFile().apply { deleteOnExit() }
        val dir = AgentDirectory(root)
        val id =
            dir.create(
                    AgentProfile(id = "", identity = AgentIdentity(name = "Huginn", avatar = "🐦‍⬛", color = 0), primary = true)
                )
                .id
        val process = TestProcessHost()
        val runs = AtomicInteger()
        val pay =
            object : AgentTool<Unit> {
                override val name = "pay"
                override val description = "Pays"
                override val parameters = Schemas.objectOf<Unit> { construct {} }
                override val risk = ToolRisk.SideEffect
                override val alwaysAskCategory = AlwaysAskCategory.Money

                override suspend fun execute(args: Unit, context: ToolCallContext): ToolExecutionResult {
                    runs.incrementAndGet()
                    return ToolExecutionResult("paid", provenance = Provenance.Trusted)
                }
            }
        val gate = BiometricApprovalGate(FakeBiometrics(process))
        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse(text = "", toolCalls = listOf(ModelToolCall("c1", "pay", "{}"))),
                    ModelResponse(text = "Paid."),
                )
            )
        val host =
            AgentHost(
                process = process,
                directory = dir,
                factory =
                    AgentRuntimeFactory {
                        AgentRuntimeConfig(
                            model = "test/m",
                            provider = provider,
                            tools = AgentToolRegistry(listOf(pay)),
                        )
                    },
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                clock = TestAgentClock(),
                approvalProofs = gate,
            )
        fun await(predicate: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 10_000
            while (true) {
                flush()
                if (predicate()) return
                check(System.currentTimeMillis() < deadline) { "timed out" }
                Thread.sleep(10)
            }
        }
        val asks = AtomicInteger()
        host.onRunEvent { _, event ->
            if (event is AgentHostEvent.Logged && event.event is AgentEvent.ApprovalRequested) asks.incrementAndGet()
        }
        try {
            host.enqueue(id, InboxEvent.UserMessage(id = "u1", text = "pay", createdAtMillis = 100L))
            await { host.observe(id).peek()?.status == AgentRunStatus.WaitingForApproval }
            val asked = assertNotNull(host.observe(id).peek()?.pendingApproval)
            assertTrue(asked.requiresBiometrics)

            // A tap alone (or a forged inbox entry) leaves it waiting.
            host.enqueue(id, InboxEvent.ApprovalDecision(asked.approvalId, approved = true, createdAtMillis = 200L))
            await { asks.get() == 2 && host.observe(id).peek()?.status == AgentRunStatus.WaitingForApproval }
            assertEquals(0, runs.get())

            runBlocking { assertEquals(BiometricResult.Authenticated, gate.confirm(id, asked, request)) }
            host.enqueue(id, InboxEvent.ApprovalDecision(asked.approvalId, approved = true, createdAtMillis = 300L))
            await { host.observe(id).peek()?.status == AgentRunStatus.Completed }
            assertEquals(1, runs.get())
        } finally {
            host.close()
            process.close()
        }
    }
}
