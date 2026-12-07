package crow.agent

import crow.schema.Schemas
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Always-ask categories and biometric approval proofs in [AgentRunner] (`RAVEN-R7.md` §5): a call
 * that needs biometrics runs only after a single-use in-memory proof bound to the exact call, so a
 * forged, replayed, or post-kill decision asks again instead of running.
 */
class AgentBiometricApprovalTest {

    private data class Pay(val amount: Int)

    private val paySchema =
        Schemas.objectOf<Pay> {
            field("amount", Pay::amount, Schemas.int())
            construct { m -> Pay(m["amount"] as Int) }
        }

    /** A payment tool: Money above 100, an ordinary scope-gated call at or below it. */
    private fun payTool(runs: AtomicInteger): AgentTool<Pay> =
        object : AgentTool<Pay> {
            override val name = "pay"
            override val description = "Pays someone"
            override val parameters = paySchema
            override val risk = ToolRisk.SideEffect
            override val requiredCapabilities = setOf(Capability.WorkspaceWrite)

            override fun callSafety(args: Pay): ToolCallSafety =
                if (args.amount > 100) ToolCallSafety(AlwaysAskCategory.Money) else ToolCallSafety()

            override suspend fun execute(args: Pay, context: ToolCallContext): ToolExecutionResult {
                runs.incrementAndGet()
                return ToolExecutionResult("paid ${args.amount}", provenance = Provenance.Trusted)
            }
        }

    /** Single-use proofs keyed by the exact call, like the Android gate minus the clock. */
    private class Proofs : ApprovalProofVerifier {
        val minted = LinkedHashSet<Triple<String, String, String>>()
        val consumed = ArrayList<Triple<String, String, String>>()

        fun mint(agentId: String, pending: PendingApproval) {
            minted +=
                Triple(
                    agentId,
                    pending.approvalId,
                    ApprovalProofVerifier.argumentsSha256(pending.argumentsJson),
                )
        }

        override fun consumeBiometricProof(
            agentId: String,
            approvalId: String,
            argumentsSha256: String,
        ): Boolean {
            val key = Triple(agentId, approvalId, argumentsSha256)
            return minted.remove(key).also { if (it) consumed += key }
        }
    }

    private val allowed =
        InMemoryScopeStore(mapOf("a1" to mapOf(Capability.WorkspaceWrite to CapabilityGrantState.Allowed)))

    private fun payTurn(amount: Int, callId: String = "c1") =
        ModelResponse(
            text = "",
            toolCalls = listOf(ModelToolCall(callId, "pay", """{"amount":$amount}""")),
        )

    private fun runner(
        runs: AtomicInteger,
        proofs: ApprovalProofVerifier?,
        log: AgentEventLog = InMemoryAgentEventLog(),
        inbox: AgentInbox = InMemoryAgentInbox(),
        responses: List<ModelResponse> = listOf(payTurn(250), ModelResponse(text = "Done.")),
        scopes: ScopeStore = allowed,
    ) =
        AgentRunner(
            agentId = "a1",
            model = "test/m",
            systemPrompt = "",
            provider = FakeModelProvider(responses),
            tools = AgentToolRegistry(listOf(payTool(runs))),
            eventLog = log,
            inbox = inbox,
            clock = TestAgentClock(),
            scopeStore = scopes,
            approvalProofs = proofs,
        )

    @Test
    fun aMoneyCallAsksForBiometricsEvenWhenItsScopeIsAllowedAndTheRunIsClean() = runBlocking {
        val runs = AtomicInteger()
        val r = runner(runs, Proofs())
        r.sendUserMessage("pay the plumber")
        val paused = r.runPending()
        assertEquals(AgentRunStatus.WaitingForApproval, paused.status)
        val pending = assertNotNull(paused.pendingApproval)
        assertEquals(ApprovalKind.AlwaysAsk, pending.kind)
        assertEquals(AlwaysAskCategory.Money, pending.alwaysAskCategory)
        assertTrue(pending.requiresBiometrics)
        assertFalse(pending.tainted)
        assertEquals(0, runs.get())
        // Replay carries the same request.
        assertEquals(pending, AgentReplay.replay(r.eventLog).pendingApproval)
    }

    @Test
    fun aSmallPaymentStaysAnOrdinaryScopedCall() = runBlocking {
        val runs = AtomicInteger()
        val r = runner(runs, Proofs(), responses = listOf(payTurn(20), ModelResponse(text = "Done.")))
        r.sendUserMessage("pay 20")
        assertEquals(AgentRunStatus.Completed, r.runPending().status)
        assertEquals(1, runs.get())
    }

    @Test
    fun aValidProofRunsTheCallOnceAndIsConsumed() = runBlocking {
        val runs = AtomicInteger()
        val proofs = Proofs()
        val r = runner(runs, proofs)
        r.sendUserMessage("pay")
        val pending = assertNotNull(r.runPending().pendingApproval)
        proofs.mint("a1", pending)
        r.submitApproval(pending.approvalId, approved = true)
        assertEquals(AgentRunStatus.Completed, r.runPending().status)
        assertEquals(1, runs.get())
        assertEquals(1, proofs.consumed.size)
        assertTrue(proofs.minted.isEmpty())
    }

    @Test
    fun anApprovalWithoutAProofNeverRunsTheCallAndAsksAgain() = runBlocking {
        for (verifier in listOf<ApprovalProofVerifier?>(null, Proofs())) {
            val runs = AtomicInteger()
            val r = runner(runs, verifier)
            r.sendUserMessage("pay")
            val pending = assertNotNull(r.runPending().pendingApproval)
            r.submitApproval(pending.approvalId, approved = true)
            val again = r.runPending()
            assertEquals(AgentRunStatus.WaitingForApproval, again.status)
            assertEquals(pending.approvalId, again.pendingApproval?.approvalId)
            assertEquals(0, runs.get())
            assertTrue(r.inbox.pending().isEmpty(), "the forged decision is used up, not retried")
            assertTrue(
                AgentReplay.replay(r.eventLog).resolvedApprovals.isEmpty(),
                "nothing records the call as approved",
            )
        }
    }

    @Test
    fun aProofForAnotherCallOrAnotherApprovalIsRefused() = runBlocking {
        val runs = AtomicInteger()
        val proofs = Proofs()
        val r = runner(runs, proofs)
        r.sendUserMessage("pay")
        val pending = assertNotNull(r.runPending().pendingApproval)
        proofs.mint("a1", pending.copy(argumentsJson = """{"amount":1}"""))
        proofs.mint("a1", pending.copy(approvalId = "apr_other"))
        proofs.mint("a2", pending)
        r.submitApproval(pending.approvalId, approved = true)
        assertEquals(AgentRunStatus.WaitingForApproval, r.runPending().status)
        assertEquals(0, runs.get())
        assertEquals(3, proofs.minted.size)
    }

    @Test
    fun aDecisionLeftByAKilledProcessAsksAgainInTheNextOne() = runBlocking {
        val dir = Files.createTempDirectory("crow-bio-kill").toFile().apply { deleteOnExit() }
        val runs = AtomicInteger()
        val before = Proofs()
        val pending =
            FileAgentEventLog(File(dir, "events.wal"), fsync = false).use { log ->
                FileAgentInbox(File(dir, "inbox"), fsync = false).use { inbox ->
                    val r = runner(runs, before, log, inbox)
                    r.sendUserMessage("pay")
                    val p = assertNotNull(r.runPending().pendingApproval)
                    // The person passes the prompt and the decision is queued, then the process dies
                    // before the runner absorbs it.
                    before.mint("a1", p)
                    r.submitApproval(p.approvalId, approved = true)
                    p
                }
            }
        FileAgentEventLog(File(dir, "events.wal"), fsync = false).use { log ->
            FileAgentInbox(File(dir, "inbox"), fsync = false).use { inbox ->
                val after = Proofs()
                val r = runner(runs, after, log, inbox, responses = listOf(ModelResponse(text = "Done.")))
                val again = r.runPending()
                assertEquals(AgentRunStatus.WaitingForApproval, again.status)
                assertEquals(pending.approvalId, again.pendingApproval?.approvalId)
                assertEquals(0, runs.get())

                after.mint("a1", assertNotNull(again.pendingApproval))
                r.submitApproval(pending.approvalId, approved = true)
                assertEquals(AgentRunStatus.Completed, r.runPending().status)
                assertEquals(1, runs.get())
            }
        }
    }

    @Test
    fun forThisTaskAndAlwaysAreRefusedEvenWithAProof() = runBlocking {
        for (duration in listOf(GrantDuration.ForThisTask, GrantDuration.Always)) {
            val runs = AtomicInteger()
            val proofs = Proofs()
            val scopes =
                InMemoryScopeStore(mapOf("a1" to mapOf(Capability.WorkspaceWrite to CapabilityGrantState.Ask)))
            val r = runner(runs, proofs, scopes = scopes)
            r.sendUserMessage("pay")
            val pending = assertNotNull(r.runPending().pendingApproval)
            assertEquals(setOf(Capability.WorkspaceWrite), pending.missingCapabilities)
            proofs.mint("a1", pending)
            r.submitApproval(pending.approvalId, approved = true, grantDuration = duration)
            val done = r.runPending()
            assertEquals(AgentRunStatus.Completed, done.status, "$duration")
            assertEquals(0, runs.get(), "$duration")
            assertEquals(CapabilityGrantState.Ask, scopes.grantState("a1", Capability.WorkspaceWrite))
            assertTrue(
                r.eventLog.readFrom().map { it.event }.none { it is AgentEvent.CapabilityGranted },
                "$duration records no grant",
            )
        }
    }

    @Test
    fun aBiometricCallPausedForThePhonePoolStillRefusesWiderGrants() = runBlocking {
        val runs = AtomicInteger()
        val proofs = Proofs()
        var pool = PhonePoolState.Default.copy(granted = PhonePoolState.Default.granted - Capability.WorkspaceWrite)
        val r =
            AgentRunner(
                agentId = "a1",
                model = "test/m",
                systemPrompt = "",
                provider = FakeModelProvider(listOf(payTurn(250), ModelResponse(text = "Done."))),
                tools = AgentToolRegistry(listOf(payTool(runs))),
                eventLog = InMemoryAgentEventLog(),
                inbox = InMemoryAgentInbox(),
                clock = TestAgentClock(),
                scopeStore =
                    InMemoryScopeStore(mapOf("a1" to mapOf(Capability.WorkspaceWrite to CapabilityGrantState.Ask))),
                phonePool = { pool },
                approvalProofs = proofs,
            )
        r.sendUserMessage("pay")
        val pending = assertNotNull(r.runPending().pendingApproval)
        assertEquals(ApprovalKind.PhonePoolMissing, pending.kind)
        assertTrue(pending.requiresBiometrics)
        pool = PhonePoolState.Default
        proofs.mint("a1", pending)
        r.submitApproval(pending.approvalId, approved = true, grantDuration = GrantDuration.ForThisTask)
        r.runPending()
        assertEquals(0, runs.get())
        assertTrue(r.eventLog.readFrom().none { it.event is AgentEvent.CapabilityGranted })
    }

    @Test
    fun aDenialQueuedAfterAnUnprovenApprovalStillCounts() = runBlocking {
        val runs = AtomicInteger()
        val r = runner(runs, Proofs())
        r.sendUserMessage("pay")
        val pending = assertNotNull(r.runPending().pendingApproval)
        r.submitApproval(pending.approvalId, approved = true)
        r.submitApproval(pending.approvalId, approved = false)
        assertEquals(AgentRunStatus.Completed, r.runPending().status)
        assertEquals(0, runs.get())
        assertEquals(false, AgentReplay.replay(r.eventLog).resolvedApprovals.values.single().approved)
    }

    @Test
    fun denyingNeedsNoProof() = runBlocking {
        val runs = AtomicInteger()
        val r = runner(runs, proofs = null)
        r.sendUserMessage("pay")
        val pending = assertNotNull(r.runPending().pendingApproval)
        r.submitApproval(pending.approvalId, approved = false)
        assertEquals(AgentRunStatus.Completed, r.runPending().status)
        assertEquals(0, runs.get())
        val result = r.eventLog.readFrom().map { it.event }.filterIsInstance<AgentEvent.ToolResult>().single()
        assertTrue(result.output.startsWith("The person denied approval"), result.output)
    }

    @Test
    fun aDestructiveToolIsIrreversibleAndATapApprovesIt() = runBlocking {
        val runs = AtomicInteger()
        val wipe =
            object : AgentTool<Unit> {
                override val name = "wipe"
                override val description = "Deletes everything"
                override val parameters = Schemas.objectOf<Unit> { construct {} }
                override val risk = ToolRisk.Destructive

                override suspend fun execute(args: Unit, context: ToolCallContext): ToolExecutionResult {
                    runs.incrementAndGet()
                    return ToolExecutionResult("wiped", provenance = Provenance.Trusted)
                }
            }
        assertEquals(AlwaysAskCategory.Irreversible, wipe.alwaysAskCategory)
        assertFalse(wipe.requiresBiometrics)
        val r =
            AgentRunner(
                agentId = "a1",
                model = "test/m",
                systemPrompt = "",
                provider =
                    FakeModelProvider(
                        listOf(
                            ModelResponse(text = "", toolCalls = listOf(ModelToolCall("c1", "wipe", "{}"))),
                            ModelResponse(text = "Done."),
                        )
                    ),
                tools = AgentToolRegistry(listOf(wipe)),
                eventLog = InMemoryAgentEventLog(),
                inbox = InMemoryAgentInbox(),
                clock = TestAgentClock(),
            )
        r.sendUserMessage("wipe")
        val pending = assertNotNull(r.runPending().pendingApproval)
        assertEquals(AlwaysAskCategory.Irreversible, pending.alwaysAskCategory)
        assertFalse(pending.requiresBiometrics)
        r.submitApproval(pending.approvalId, approved = true)
        assertEquals(AgentRunStatus.Completed, r.runPending().status)
        assertEquals(1, runs.get())
    }

    @Test
    fun approvalRequestsKeepTheirCategoryThroughTheCodecAndOldRecordsDecode() {
        val event =
            AgentEvent.ApprovalRequested(
                approvalId = "apr_1",
                runId = "run_1",
                callId = "c1",
                toolName = "pay",
                argumentsJson = """{"amount":250}""",
                reason = "Pay 250",
                tainted = false,
                timestampMillis = 7L,
                kind = ApprovalKind.AlwaysAsk,
                alwaysAskCategory = AlwaysAskCategory.Money,
                requiresBiometrics = true,
            )
        assertEquals(event, AgentJsonCodec.decodeEvent(AgentJsonCodec.encodeEvent(event)))

        val legacy =
            AgentJsonCodec.decodeEvent(
                """{"type":"approval_requested","approvalId":"apr_1","runId":"run_1","callId":"c1",""" +
                    """"toolName":"pay","argumentsJson":"{}","reason":"r","tainted":false,"ts":1}"""
            ) as AgentEvent.ApprovalRequested
        assertNull(legacy.alwaysAskCategory)
        assertFalse(legacy.requiresBiometrics)

        val future =
            AgentJsonCodec.decodeEvent(
                """{"type":"approval_requested","approvalId":"apr_1","runId":"run_1","callId":"c1",""" +
                    """"toolName":"pay","argumentsJson":"{}","reason":"r","tainted":false,"ts":1,""" +
                    """"alwaysAskCategory":"Teleport","requiresBiometrics":true}"""
            ) as AgentEvent.ApprovalRequested
        assertNull(future.alwaysAskCategory)
        assertTrue(future.requiresBiometrics, "an unknown category never drops the biometric demand")
    }

    @Test
    fun argumentsHashIsStableLowercaseHex() {
        val h = ApprovalProofVerifier.argumentsSha256("""{"amount":250}""")
        assertEquals(64, h.length)
        assertTrue(h.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(h, ApprovalProofVerifier.argumentsSha256("""{"amount":250}"""))
        assertFalse(h == ApprovalProofVerifier.argumentsSha256("""{"amount":251}"""))
    }

    @Test
    fun requiresApprovalDefaultsTrueWhenAlwaysAskCategoryOrBiometricsIsSet() {
        val moneyTool =
            object : AgentTool<Unit> {
                override val name = "charge"
                override val description = "Charges"
                override val parameters = Schemas.objectOf<Unit> { construct {} }
                override val risk = ToolRisk.SideEffect
                override val alwaysAskCategory = AlwaysAskCategory.Money

                override suspend fun execute(args: Unit, context: ToolCallContext) =
                    ToolExecutionResult("ok", provenance = Provenance.Trusted)
            }
        val bioOnlyTool =
            object : AgentTool<Unit> {
                override val name = "unlock"
                override val description = "Unlocks"
                override val parameters = Schemas.objectOf<Unit> { construct {} }
                override val risk = ToolRisk.SideEffect
                override val requiresBiometrics = true

                override suspend fun execute(args: Unit, context: ToolCallContext) =
                    ToolExecutionResult("ok", provenance = Provenance.Trusted)
            }
        val plainTool =
            object : AgentTool<Unit> {
                override val name = "note"
                override val description = "Notes"
                override val parameters = Schemas.objectOf<Unit> { construct {} }
                override val risk = ToolRisk.SideEffect

                override suspend fun execute(args: Unit, context: ToolCallContext) =
                    ToolExecutionResult("ok", provenance = Provenance.Trusted)
            }
        assertTrue(moneyTool.requiresApproval)
        assertTrue(bioOnlyTool.requiresApproval)
        assertFalse(plainTool.requiresApproval)
    }

    @Test
    fun dynamicNonBiometricAlwaysAskPausedAtPhonePoolMissingRefusesScopeEscalation() = runBlocking {
        val runs = AtomicInteger()
        val wipeByArg =
            object : AgentTool<Unit> {
                override val name = "bulk_delete"
                override val description = "Deletes"
                override val parameters = Schemas.objectOf<Unit> { construct {} }
                override val risk = ToolRisk.SideEffect
                override val requiredCapabilities = setOf(Capability.Location)

                override fun callSafety(args: Unit): ToolCallSafety =
                    ToolCallSafety(
                        alwaysAskCategory = AlwaysAskCategory.Irreversible,
                        requiresBiometrics = false,
                    )

                override suspend fun execute(args: Unit, context: ToolCallContext): ToolExecutionResult {
                    runs.incrementAndGet()
                    return ToolExecutionResult("wiped", provenance = Provenance.Trusted)
                }
            }
        val scopeStore =
            InMemoryScopeStore().apply {
                setGrantState("a1", Capability.Location, CapabilityGrantState.Ask)
            }
        var inPool = false
        val log = InMemoryAgentEventLog()
        val inbox = InMemoryAgentInbox()
        val runner =
            AgentRunner(
                agentId = "a1",
                model = "test/m",
                systemPrompt = "Help",
                provider =
                    FakeModelProvider(
                        listOf(
                            ModelResponse("", toolCalls = listOf(ModelToolCall("c1", "bulk_delete", "{}"))),
                            ModelResponse("Done."),
                        )
                    ),
                tools = AgentToolRegistry(listOf(wipeByArg)),
                eventLog = log,
                inbox = inbox,
                clock = TestAgentClock(),
                scopeStore = scopeStore,
                phonePool = {
                    if (inPool) PhonePoolState(setOf(Capability.Location))
                    else PhonePoolState(emptySet())
                },
            )

        runner.sendUserMessage("delete everything")
        val paused = runner.runPending()
        assertEquals(AgentRunStatus.WaitingForApproval, paused.status)
        val pending = assertNotNull(paused.pendingApproval)
        assertEquals(ApprovalKind.PhonePoolMissing, pending.kind)
        assertEquals(AlwaysAskCategory.Irreversible, pending.alwaysAskCategory)
        assertFalse(pending.requiresBiometrics)

        // Phone pool becomes available and an Always grant is submitted -> harness refuses wider grant!
        inPool = true
        runner.submitApproval(pending.approvalId, approved = true, grantDuration = GrantDuration.Always)
        val completed = runner.runPending()
        assertEquals(AgentRunStatus.Completed, completed.status)
        assertEquals(0, runs.get(), "refused Always grant must not execute the call")
        assertEquals(
            CapabilityGrantState.Ask,
            scopeStore.grantState("a1", Capability.Location),
            "non-biometric AlwaysAskCategory must never escalate scope to Always",
        )
        assertTrue(
            log.readFrom(0L).none { it.event is AgentEvent.CapabilityGranted },
            "non-biometric AlwaysAskCategory must not record CapabilityGranted",
        )
        assertTrue(
            log.readFrom(0L)
                .map { it.event }
                .filterIsInstance<AgentEvent.ApprovalResolved>()
                .single()
                .let { !it.approved },
            "wider grant on non-biometric AlwaysAskCategory must resolve as refused",
        )
    }
}
