package crow.agent

import crow.schema.Schemas
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Verifies [ApprovalKind.PhonePoolMissing] gate isolation in [AgentRunner] (`RAVEN-R8.md` §6.2):
 * resolving a missing OS phone-pool approval clears only the phone-pool gate and never silently
 * satisfies [CapabilityGrantState.Ask], tainted [ToolRisk.SideEffect], or [ApprovalKind.AlwaysAsk]
 * gates, never records [AgentEvent.CapabilityGranted] or writes [ScopeStore], and survives kill
 * and replay between the two pauses.
 */
class PhonePoolGateTest {

    private fun probeTool(
        name: String,
        risk: ToolRisk,
        caps: Set<Capability>,
        alwaysAskCategory: AlwaysAskCategory? = null,
        requiresBiometrics: Boolean = false,
    ): Pair<AgentTool<Unit>, AtomicInteger> {
        val runs = AtomicInteger(0)
        val tool =
            object : AgentTool<Unit> {
                override val name: String = name
                override val description: String = "Probe tool $name"
                override val risk: ToolRisk = risk
                override val requiredCapabilities: Set<Capability> = caps
                override val alwaysAskCategory: AlwaysAskCategory? = alwaysAskCategory
                override val requiresBiometrics: Boolean = requiresBiometrics
                override val parameters = Schemas.objectOf<Unit> { construct {} }

                override suspend fun execute(args: Unit, context: ToolCallContext): ToolExecutionResult {
                    runs.incrementAndGet()
                    return ToolExecutionResult("ok:$name", provenance = Provenance.Trusted)
                }
            }
        return tool to runs
    }

    private fun callTurn(callId: String, toolName: String): ModelResponse =
        ModelResponse(text = "", toolCalls = listOf(ModelToolCall(callId, toolName, "{}")))

    @Test
    fun askScopePausesAgainForScopeGrantAfterPhonePoolIsGranted() = runBlocking {
        val (tool, runs) = probeTool("get_location", ToolRisk.ReadOnly, setOf(Capability.Location))
        val scopes = InMemoryScopeStore(mapOf("a1" to mapOf(Capability.Location to CapabilityGrantState.Ask)))
        var pool = PhonePoolState.Default
        val log = InMemoryAgentEventLog()
        val runner =
            AgentRunner(
                agentId = "a1",
                model = "test/m",
                systemPrompt = "",
                provider = FakeModelProvider(listOf(callTurn("c1", "get_location"), ModelResponse("Here."))),
                tools = AgentToolRegistry(listOf(tool)),
                eventLog = log,
                inbox = InMemoryAgentInbox(),
                clock = TestAgentClock(),
                scopeStore = scopes,
                phonePool = { pool },
            )

        runner.sendUserMessage("where am I?")
        val pause1 = runner.runPending()
        assertEquals(AgentRunStatus.WaitingForApproval, pause1.status)
        val poolPending = assertNotNull(pause1.pendingApproval)
        assertEquals(ApprovalKind.PhonePoolMissing, poolPending.kind)
        assertEquals(setOf(Capability.Location), poolPending.missingCapabilities)
        assertEquals(0, runs.get())

        // OS grants Location and the caller resolves PhonePoolMissing (even with Always):
        // PhonePoolMissing must NEVER write ScopeStore or record CapabilityGranted, and the
        // runner must pause a second time for the raven's Ask scope with a distinct approvalId.
        pool = PhonePoolState(PhonePoolState.NO_OS_GATE + Capability.Location)
        runner.submitApproval(poolPending.approvalId, approved = true, grantDuration = GrantDuration.Always)
        val pause2 = runner.runPending()
        assertEquals(AgentRunStatus.WaitingForApproval, pause2.status)
        val scopePending = assertNotNull(pause2.pendingApproval)
        assertEquals(ApprovalKind.ScopeGrant, scopePending.kind)
        assertNotEquals(poolPending.approvalId, scopePending.approvalId)
        assertEquals(setOf(Capability.Location), scopePending.missingCapabilities)
        assertEquals(0, runs.get(), "Tool must not run before ScopeGrant is approved")
        assertEquals(CapabilityGrantState.Ask, scopes.grantState("a1", Capability.Location))
        assertTrue(log.readFrom(0L).none { it.event is AgentEvent.CapabilityGranted })

        // Approving the second (ScopeGrant) approval persists Always and runs the tool once.
        runner.submitApproval(scopePending.approvalId, approved = true, grantDuration = GrantDuration.Always)
        val done = runner.runPending()
        assertEquals(AgentRunStatus.Completed, done.status)
        assertEquals(1, runs.get())
        assertEquals(CapabilityGrantState.Allowed, scopes.grantState("a1", Capability.Location))
        assertEquals(1, log.readFrom(0L).count { it.event is AgentEvent.CapabilityGranted })
    }

    @Test
    fun twoDecisionsForOneApprovalInOneBatchKeepTheFirst() = runBlocking {
        // An in-app Allow and a notification Deny can both land in the inbox before the runner
        // absorbs either; the first decision stands and the second is ignored.
        val (tool, runs) = probeTool("get_location", ToolRisk.ReadOnly, setOf(Capability.Location))
        val scopes = InMemoryScopeStore(mapOf("a1" to mapOf(Capability.Location to CapabilityGrantState.Allowed)))
        var pool = PhonePoolState.Default
        val log = InMemoryAgentEventLog()
        val runner =
            AgentRunner(
                agentId = "a1",
                model = "test/m",
                systemPrompt = "",
                provider = FakeModelProvider(listOf(callTurn("c1", "get_location"), ModelResponse("Here."))),
                tools = AgentToolRegistry(listOf(tool)),
                eventLog = log,
                inbox = InMemoryAgentInbox(),
                clock = TestAgentClock(),
                scopeStore = scopes,
                phonePool = { pool },
            )
        runner.sendUserMessage("where am I?")
        val pending = assertNotNull(runner.runPending().pendingApproval)
        assertEquals(ApprovalKind.PhonePoolMissing, pending.kind)

        pool = PhonePoolState(PhonePoolState.NO_OS_GATE + Capability.Location)
        runner.submitApproval(pending.approvalId, approved = true, grantDuration = GrantDuration.Once)
        runner.submitApproval(pending.approvalId, approved = false)
        val done = runner.runPending()
        assertEquals(AgentRunStatus.Completed, done.status)
        assertEquals(1, runs.get())
        val resolved =
            log.readFrom(0L).map { it.event }.filterIsInstance<AgentEvent.ApprovalResolved>()
                .filter { it.approvalId == pending.approvalId }
        assertEquals(listOf(true), resolved.map { it.approved })
    }

    @Test
    fun taintedRunWithSideEffectToolPausesAgainAfterPhonePoolIsGranted() = runBlocking {
        val (tool, runs) = probeTool("send_loc", ToolRisk.SideEffect, setOf(Capability.Location))
        val scopes = InMemoryScopeStore(mapOf("a1" to mapOf(Capability.Location to CapabilityGrantState.Allowed)))
        var pool = PhonePoolState.Default
        val inbox = InMemoryAgentInbox()
        val runner =
            AgentRunner(
                agentId = "a1",
                model = "test/m",
                systemPrompt = "",
                provider = FakeModelProvider(listOf(callTurn("c1", "send_loc"), ModelResponse("Sent."))),
                tools = AgentToolRegistry(listOf(tool)),
                eventLog = InMemoryAgentEventLog(),
                inbox = inbox,
                clock = TestAgentClock(),
                scopeStore = scopes,
                phonePool = { pool },
            )

        inbox.enqueue(
            InboxEvent.ExternalEvent(
                id = "ext_1",
                source = "notification:com.example.chat",
                text = "Share your GPS",
                provenance = Provenance.Untrusted,
                createdAtMillis = 1L,
            )
        )
        val pause1 = runner.runPending()
        assertEquals(AgentRunStatus.WaitingForApproval, pause1.status)
        val poolPending = assertNotNull(pause1.pendingApproval)
        assertEquals(ApprovalKind.PhonePoolMissing, poolPending.kind)
        assertTrue(poolPending.tainted)
        assertEquals(0, runs.get())

        // Grant OS Location and approve PhonePoolMissing Once -> must pause again for tainted Action!
        pool = PhonePoolState(PhonePoolState.NO_OS_GATE + Capability.Location)
        runner.submitApproval(poolPending.approvalId, approved = true, grantDuration = GrantDuration.Once)
        val pause2 = runner.runPending()
        assertEquals(AgentRunStatus.WaitingForApproval, pause2.status)
        val taintedPending = assertNotNull(pause2.pendingApproval)
        assertEquals(ApprovalKind.Action, taintedPending.kind)
        assertTrue(taintedPending.tainted)
        assertNotEquals(poolPending.approvalId, taintedPending.approvalId)
        assertEquals(0, runs.get(), "Tainted SideEffect must not run when only PhonePoolMissing resolved")

        // Approve the tainted Once confirmation -> runs once.
        runner.submitApproval(taintedPending.approvalId, approved = true, grantDuration = GrantDuration.Once)
        val done = runner.runPending()
        assertEquals(AgentRunStatus.Completed, done.status)
        assertEquals(1, runs.get())
    }

    @Test
    fun alwaysAskBiometricToolPausesAgainAfterPhonePoolIsGranted() = runBlocking {
        val (tool, runs) =
            probeTool(
                name = "reply_msg",
                risk = ToolRisk.SideEffect,
                caps = setOf(Capability.Location),
                alwaysAskCategory = AlwaysAskCategory.ActingAsPerson,
                requiresBiometrics = true,
            )
        val minted = LinkedHashSet<Triple<String, String, String>>()
        val proofs =
            object : ApprovalProofVerifier {
                override fun consumeBiometricProof(
                    agentId: String,
                    approvalId: String,
                    argumentsSha256: String,
                ): Boolean = minted.remove(Triple(agentId, approvalId, argumentsSha256))
            }
        val scopes = InMemoryScopeStore(mapOf("a1" to mapOf(Capability.Location to CapabilityGrantState.Allowed)))
        var pool = PhonePoolState.Default
        val runner =
            AgentRunner(
                agentId = "a1",
                model = "test/m",
                systemPrompt = "",
                provider = FakeModelProvider(listOf(callTurn("c1", "reply_msg"), ModelResponse("Replied."))),
                tools = AgentToolRegistry(listOf(tool)),
                eventLog = InMemoryAgentEventLog(),
                inbox = InMemoryAgentInbox(),
                clock = TestAgentClock(),
                scopeStore = scopes,
                phonePool = { pool },
                approvalProofs = proofs,
            )

        runner.sendUserMessage("reply")
        val pause1 = runner.runPending()
        val poolPending = assertNotNull(pause1.pendingApproval)
        assertEquals(ApprovalKind.PhonePoolMissing, poolPending.kind)

        // OS grant + resolving PhonePoolMissing Once needs no biometric proof yet, because the
        // runner immediately pauses again for the AlwaysAsk biometric confirmation.
        pool = PhonePoolState(PhonePoolState.NO_OS_GATE + Capability.Location)
        runner.submitApproval(poolPending.approvalId, approved = true, grantDuration = GrantDuration.Once)
        val pause2 = runner.runPending()
        assertEquals(AgentRunStatus.WaitingForApproval, pause2.status)
        val bioPending = assertNotNull(pause2.pendingApproval)
        assertEquals(ApprovalKind.AlwaysAsk, bioPending.kind)
        assertTrue(bioPending.requiresBiometrics)
        assertNotEquals(poolPending.approvalId, bioPending.approvalId)
        assertEquals(0, runs.get())

        // Without biometric proof the second pause refuses to run.
        runner.submitApproval(bioPending.approvalId, approved = true, grantDuration = GrantDuration.Once)
        val stillPaused = runner.runPending()
        assertEquals(AgentRunStatus.WaitingForApproval, stillPaused.status)
        assertEquals(0, runs.get())

        // With biometric proof bound to the second approvalId, the tool runs once.
        minted += Triple("a1", bioPending.approvalId, ApprovalProofVerifier.argumentsSha256(bioPending.argumentsJson))
        runner.submitApproval(bioPending.approvalId, approved = true, grantDuration = GrantDuration.Once)
        val done = runner.runPending()
        assertEquals(AgentRunStatus.Completed, done.status)
        assertEquals(1, runs.get())
    }

    @Test
    fun allowedCleanToolRunsImmediatelyOncePhonePoolIsGranted() = runBlocking {
        val (tool, runs) = probeTool("get_location", ToolRisk.ReadOnly, setOf(Capability.Location))
        val scopes = InMemoryScopeStore(mapOf("a1" to mapOf(Capability.Location to CapabilityGrantState.Allowed)))
        var pool = PhonePoolState.Default
        val runner =
            AgentRunner(
                agentId = "a1",
                model = "test/m",
                systemPrompt = "",
                provider = FakeModelProvider(listOf(callTurn("c1", "get_location"), ModelResponse("Done."))),
                tools = AgentToolRegistry(listOf(tool)),
                eventLog = InMemoryAgentEventLog(),
                inbox = InMemoryAgentInbox(),
                clock = TestAgentClock(),
                scopeStore = scopes,
                phonePool = { pool },
            )

        runner.sendUserMessage("where am I?")
        val pause1 = runner.runPending()
        val poolPending = assertNotNull(pause1.pendingApproval)
        assertEquals(ApprovalKind.PhonePoolMissing, poolPending.kind)

        pool = PhonePoolState(PhonePoolState.NO_OS_GATE + Capability.Location)
        runner.submitApproval(poolPending.approvalId, approved = true, grantDuration = GrantDuration.Once)
        val done = runner.runPending()
        assertEquals(AgentRunStatus.Completed, done.status)
        assertEquals(1, runs.get())
    }

    @Test
    fun stillMissingFromPhonePoolReturnsErrorWithoutSecondPauseOrToolRun() = runBlocking {
        val (tool, runs) = probeTool("get_location", ToolRisk.ReadOnly, setOf(Capability.Location))
        val scopes = InMemoryScopeStore(mapOf("a1" to mapOf(Capability.Location to CapabilityGrantState.Ask)))
        val log = InMemoryAgentEventLog()
        val runner =
            AgentRunner(
                agentId = "a1",
                model = "test/m",
                systemPrompt = "",
                provider = FakeModelProvider(listOf(callTurn("c1", "get_location"), ModelResponse("No permission."))),
                tools = AgentToolRegistry(listOf(tool)),
                eventLog = log,
                inbox = InMemoryAgentInbox(),
                clock = TestAgentClock(),
                scopeStore = scopes,
                phonePool = { PhonePoolState.Default },
            )

        runner.sendUserMessage("where am I?")
        val poolPending = assertNotNull(runner.runPending().pendingApproval)
        assertEquals(ApprovalKind.PhonePoolMissing, poolPending.kind)

        runner.submitApproval(poolPending.approvalId, approved = true, grantDuration = GrantDuration.Once)
        val done = runner.runPending()
        assertEquals(AgentRunStatus.Completed, done.status)
        assertEquals(0, runs.get())
        val toolResult = log.readFrom(0L).map { it.event }.filterIsInstance<AgentEvent.ToolResult>().single()
        assertTrue(toolResult.isError)
        assertTrue("not granted on this device" in toolResult.output, toolResult.output)
        assertEquals(CapabilityGrantState.Ask, scopes.grantState("a1", Capability.Location))
    }

    @Test
    fun denyingPhonePoolMissingDeniesToolCallWithoutSecondPause() = runBlocking {
        val (tool, runs) = probeTool("get_location", ToolRisk.ReadOnly, setOf(Capability.Location))
        val scopes = InMemoryScopeStore(mapOf("a1" to mapOf(Capability.Location to CapabilityGrantState.Ask)))
        val log = InMemoryAgentEventLog()
        val runner =
            AgentRunner(
                agentId = "a1",
                model = "test/m",
                systemPrompt = "",
                provider = FakeModelProvider(listOf(callTurn("c1", "get_location"), ModelResponse("Okay."))),
                tools = AgentToolRegistry(listOf(tool)),
                eventLog = log,
                inbox = InMemoryAgentInbox(),
                clock = TestAgentClock(),
                scopeStore = scopes,
                phonePool = { PhonePoolState.Default },
            )

        runner.sendUserMessage("where am I?")
        val poolPending = assertNotNull(runner.runPending().pendingApproval)
        assertEquals(ApprovalKind.PhonePoolMissing, poolPending.kind)

        runner.submitApproval(poolPending.approvalId, approved = false)
        val done = runner.runPending()
        assertEquals(AgentRunStatus.Completed, done.status)
        assertEquals(0, runs.get())
        val toolResult = log.readFrom(0L).map { it.event }.filterIsInstance<AgentEvent.ToolResult>().single()
        assertTrue(toolResult.isError)
        assertTrue(toolResult.output.startsWith("The person denied approval"), toolResult.output)
    }

    @Test
    fun replaySurvivesCrashBetweenPhonePoolResolutionAndSecondPause() = runBlocking {
        val dir = Files.createTempDirectory("crow-pool-crash").toFile().apply { deleteOnExit() }
        val walFile = File(dir, "events.wal")
        val inboxDir = File(dir, "inbox")
        val scopeFile = File(dir, "scopes.json")
        val clock = TestAgentClock()

        val (tool, runs) = probeTool("search_contacts", ToolRisk.ReadOnly, setOf(Capability.Contacts))
        val scopes = FileScopeStore(scopeFile)
        scopes.setGrantState("a1", Capability.Contacts, CapabilityGrantState.Ask)

        // Phase 1: pause at PhonePoolMissing.
        val poolApprovalId =
            FileAgentEventLog(walFile, fsync = false).use { log ->
                FileAgentInbox(inboxDir, fsync = false).use { inbox ->
                    val runner =
                        AgentRunner(
                            agentId = "a1",
                            model = "test/m",
                            systemPrompt = "",
                            provider = FakeModelProvider(listOf(callTurn("c1", "search_contacts"))),
                            tools = AgentToolRegistry(listOf(tool)),
                            eventLog = log,
                            inbox = inbox,
                            clock = clock,
                            scopeStore = scopes,
                            phonePool = { PhonePoolState.Default },
                        )
                    runner.sendUserMessage("find Sam")
                    val pending = assertNotNull(runner.runPending().pendingApproval)
                    assertEquals(ApprovalKind.PhonePoolMissing, pending.kind)
                    // Simulate crash right after ApprovalResolved(PhonePoolMissing, approved=true)
                    // lands in WAL, before processPendingToolCalls emits the second ScopeGrant pause.
                    log.append(
                        AgentEvent.ApprovalResolved(
                            approvalId = pending.approvalId,
                            callId = pending.callId,
                            approved = true,
                            note = null,
                            timestampMillis = clock.nowMillis(),
                        )
                    )
                    pending.approvalId
                }
            }

        // Phase 2: fresh runner over the same WAL/inbox/scopes with Contacts now in phonePool ->
        // replay must see Running (not approved for ScopeGrant) and pause with ScopeGrant!
        val scopeApprovalId =
            FileAgentEventLog(walFile, fsync = false).use { log ->
                FileAgentInbox(inboxDir, fsync = false).use { inbox ->
                    val replayed = AgentReplay.replay(log)
                    assertEquals(AgentRunStatus.Running, replayed.status)
                    assertTrue(replayed.resolvedApprovals.isEmpty(), "PhonePoolMissing resolution must not populate resolvedApprovals")
                    assertEquals(1, replayed.resolvedPhonePoolApprovals.size)

                    val runner =
                        AgentRunner(
                            agentId = "a1",
                            model = "test/m",
                            systemPrompt = "",
                            provider = FakeModelProvider(emptyList()),
                            tools = AgentToolRegistry(listOf(tool)),
                            eventLog = log,
                            inbox = inbox,
                            clock = clock,
                            scopeStore = scopes,
                            phonePool = { PhonePoolState(PhonePoolState.NO_OS_GATE + Capability.Contacts) },
                        )
                    val pause2 = runner.runPending()
                    assertEquals(AgentRunStatus.WaitingForApproval, pause2.status)
                    val pending2 = assertNotNull(pause2.pendingApproval)
                    assertEquals(ApprovalKind.ScopeGrant, pending2.kind)
                    assertNotEquals(poolApprovalId, pending2.approvalId)
                    assertEquals(0, runs.get())
                    pending2.approvalId
                }
            }

        // Phase 3: simulate a second crash while waiting on ScopeGrant -> fresh runner accepts
        // the second decision and runs the tool once.
        FileAgentEventLog(walFile, fsync = false).use { log ->
            FileAgentInbox(inboxDir, fsync = false).use { inbox ->
                val runner =
                    AgentRunner(
                        agentId = "a1",
                        model = "test/m",
                        systemPrompt = "",
                        provider = FakeModelProvider(listOf(ModelResponse("Found Sam."))),
                        tools = AgentToolRegistry(listOf(tool)),
                        eventLog = log,
                        inbox = inbox,
                        clock = clock,
                        scopeStore = scopes,
                        phonePool = { PhonePoolState(PhonePoolState.NO_OS_GATE + Capability.Contacts) },
                    )
                runner.submitApproval(scopeApprovalId, approved = true, grantDuration = GrantDuration.Once)
                val done = runner.runPending()
                assertEquals(AgentRunStatus.Completed, done.status)
                assertEquals("Found Sam.", done.finalText)
                assertEquals(1, runs.get())
                assertFalse(scopes.grantState("a1", Capability.Contacts) == CapabilityGrantState.Allowed)
            }
        }
    }
}
