package crow.agent

import crow.schema.Schemas
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

private data class Query(val q: String)

private val querySchema =
    Schemas.objectOf<Query> {
        field("q", Query::q, Schemas.string())
        construct { m -> Query(m["q"] as String) }
    }

/** A ReadOnly lookup: R7 never asks for it on its own. */
private fun lookup(runs: AtomicInteger) =
    object : AgentTool<Query> {
        override val name = "lookup"
        override val description = "Looks something up"
        override val parameters = querySchema
        override val risk = ToolRisk.ReadOnly

        override suspend fun execute(args: Query, context: ToolCallContext): ToolExecutionResult {
            runs.incrementAndGet()
            return ToolExecutionResult("found ${args.q}", provenance = Provenance.Trusted)
        }
    }

private data class Pay(val amount: Int)

/** A payment: biometrics above 100 (`AlwaysAskCategory.Money`). */
private fun pay(runs: AtomicInteger) =
    object : AgentTool<Pay> {
        override val name = "pay"
        override val description = "Pays someone"
        override val parameters =
            Schemas.objectOf<Pay> {
                field("amount", Pay::amount, Schemas.int())
                construct { m -> Pay(m["amount"] as Int) }
            }
        override val risk = ToolRisk.SideEffect

        override fun callSafety(args: Pay): ToolCallSafety =
            if (args.amount > 100) ToolCallSafety(AlwaysAskCategory.Money) else ToolCallSafety()

        override suspend fun execute(args: Pay, context: ToolCallContext): ToolExecutionResult {
            runs.incrementAndGet()
            return ToolExecutionResult("paid ${args.amount}", provenance = Provenance.Trusted)
        }
    }

/**
 * A card button's `call_tool` ([InboxEvent.UiToolRequest], `RAVEN-R10.md` R10d) is settled like a
 * call the model made: R7's ladder decides whether it asks, a card built from outside content
 * always asks `Once` only, and the model's history stays a valid call-then-result pair.
 */
class AgentUiToolRequestTest {
    private class Rig(
        responses: List<ModelResponse>,
        val log: AgentEventLog = InMemoryAgentEventLog(),
        val inbox: AgentInbox = InMemoryAgentInbox(),
        val vault: SecretVault = EmptySecretVault,
        scope: AgentScope = AgentScope(),
    ) {
        val lookups = AtomicInteger()
        val payments = AtomicInteger()
        val provider = FakeModelProvider(responses)
        val runner =
            AgentRunner(
                agentId = "a1",
                model = "test/m",
                systemPrompt = "",
                provider = provider,
                tools = AgentToolRegistry(listOf(lookup(lookups), pay(payments))),
                eventLog = log,
                inbox = inbox,
                vault = vault,
                scope = scope,
                clock = TestAgentClock(),
            )

        fun tap(
            id: String,
            tool: String,
            args: String,
            tainted: Boolean = false,
            sources: List<String> = emptyList(),
        ) {
            inbox.enqueue(
                InboxEvent.UiToolRequest(
                    id = id,
                    toolName = tool,
                    argumentsJson = args,
                    uiTainted = tainted,
                    taintSources = sources,
                    createdAtMillis = 1L,
                )
            )
        }

        fun run(): AgentRunResult = runBlocking { runner.runPending() }

        fun toolResults(): List<AgentEvent.ToolResult> =
            log.readFrom(0L).map { it.event }.filterIsInstance<AgentEvent.ToolResult>()
    }

    @Test
    fun aCleanCardsReadOnlyCallRunsOnTheTapAndTheModelThenSeesAValidHistory() {
        val rig = Rig(listOf(ModelResponse(text = "Hi."), ModelResponse(text = "Found it.")))
        runBlocking { rig.runner.sendUserMessage("hello", id = "m1") }
        assertEquals(AgentRunStatus.Completed, rig.run().status)

        rig.tap("t1", "lookup", """{"q":"tea"}""")
        val result = rig.run()
        assertEquals(AgentRunStatus.Completed, result.status, result.error)
        assertEquals("Found it.", result.finalText)
        assertEquals(1, rig.lookups.get())

        // The model's next request holds the call, then its result: never an orphaned tool message.
        val messages = rig.provider.recordedRequests.last().messages
        val call = messages.indexOfFirst { m -> m.toolCalls.any { it.id == "ui_t1" } }
        assertTrue(call >= 0, messages.toString())
        assertEquals(ModelRole.Assistant, messages[call].role)
        assertEquals("lookup", messages[call].toolCalls.single().name)
        val reply = messages[call + 1]
        assertEquals(ModelRole.Tool, reply.role)
        assertEquals("ui_t1", reply.toolCallId)
        assertTrue("found tea" in reply.content, reply.content)
        assertValidHistory(messages)
        // And the wire payload carries the pair as OpenRouter expects it.
        val wire = rig.provider.formatWirePayload(rig.provider.recordedRequests.last())
        assertTrue(""""id":"ui_t1"""" in wire && """"tool_call_id":"ui_t1"""" in wire, wire)

        // The log marks both records as the card's.
        val events = rig.log.readFrom(0L).map { it.event }
        assertTrue(events.filterIsInstance<AgentEvent.AssistantMessage>().single { it.toolCalls.isNotEmpty() }.fromUi)
        assertTrue(events.filterIsInstance<AgentEvent.ToolCallRequested>().single().fromUi)
    }

    /** Every tool call is answered right after its assistant turn, and no result is orphaned. */
    private fun assertValidHistory(messages: List<ModelMessage>) {
        var open = emptySet<String>()
        for (m in messages) {
            when {
                m.role == ModelRole.Tool -> {
                    assertTrue(m.toolCallId in open, "orphaned or late result $m in $messages")
                    open = open - m.toolCallId!!
                }
                else -> {
                    assertTrue(open.isEmpty(), "calls $open left unanswered before $m in $messages")
                    open = m.toolCalls.map { it.id }.toSet()
                }
            }
        }
    }

    @Test
    fun twoTapsTogetherAreSettledOneAfterTheOther() {
        val rig = Rig(listOf(ModelResponse(text = "Done.")))
        rig.tap("t1", "lookup", """{"q":"tea"}""")
        rig.tap("t2", "lookup", """{"q":"cake"}""")
        assertEquals(AgentRunStatus.Completed, rig.run().status)
        assertEquals(2, rig.lookups.get())
        assertValidHistory(rig.provider.recordedRequests.single().messages)
    }

    @Test
    fun aTapDuringAnOpenApprovalWaitsForThatCallToSettle() {
        val rig = Rig(listOf(ModelResponse(text = "", toolCalls = listOf(ModelToolCall("c1", "pay", """{"amount":250}"""))), ModelResponse(text = "Done.")))
        runBlocking { rig.runner.sendUserMessage("pay the plumber") }
        val pending = assertNotNull(rig.run().pendingApproval)
        // The person taps a card while the payment waits, then denies the payment.
        rig.tap("t1", "lookup", """{"q":"tea"}""")
        assertEquals(AgentRunStatus.WaitingForApproval, rig.run().status)
        rig.runner.submitApproval(pending.approvalId, approved = false)
        val done = rig.run()
        assertEquals(AgentRunStatus.Completed, done.status, done.error)
        assertEquals(1, rig.lookups.get())
        assertEquals(0, rig.payments.get())
        assertValidHistory(rig.provider.recordedRequests.last().messages)
    }

    @Test
    fun aStoppedRunDropsItsQueuedTaps() {
        val log = InMemoryAgentEventLog()
        log.append(AgentEvent.RunStarted("run_1", emptyList(), 1L))
        log.append(AgentEvent.UiToolRequested("run_1", "t1", "lookup", "{}", tainted = false, taintSources = emptyList(), timestampMillis = 1L))
        assertEquals(1, AgentReplay.replay(log).queuedUiToolRequests.size)
        log.append(AgentEvent.RunStopped("run_1", partialText = "", timestampMillis = 2L))
        assertTrue(AgentReplay.replay(log).queuedUiToolRequests.isEmpty())
        assertTrue("t1" in AgentReplay.replay(log).absorbedEventIds)
    }

    @Test
    fun aTaintedCardAlwaysAsksOnceOnlyEvenForAReadOnlyToolAndNamesItsSources() {
        val rig = Rig(listOf(ModelResponse(text = "Done.")))
        rig.tap("t1", "lookup", """{"q":"tea"}""", tainted = true, sources = listOf("web:example.com"))
        val paused = rig.run()
        assertEquals(AgentRunStatus.WaitingForApproval, paused.status)
        val pending = assertNotNull(paused.pendingApproval)
        assertEquals(ApprovalKind.Action, pending.kind)
        assertTrue(pending.tainted)
        assertEquals(listOf("web:example.com"), pending.taintSources)
        assertEquals("lookup", pending.toolName)
        assertEquals("""{"q":"tea"}""", pending.argumentsJson)
        assertEquals(0, rig.lookups.get())

        // ForThisTask is refused by the harness: the call never runs.
        rig.runner.submitApproval(pending.approvalId, approved = true, grantDuration = GrantDuration.ForThisTask)
        assertEquals(AgentRunStatus.Completed, rig.run().status)
        assertEquals(0, rig.lookups.get())
        assertTrue(rig.toolResults().single().isError)
    }

    @Test
    fun aTaintedCardRunsOnceApprovedOnce() {
        val rig = Rig(listOf(ModelResponse(text = "Done.")))
        rig.tap("t1", "lookup", """{"q":"tea"}""", tainted = true, sources = listOf("notification:com.chat"))
        val pending = assertNotNull(rig.run().pendingApproval)
        rig.runner.submitApproval(pending.approvalId, approved = true)
        assertEquals(AgentRunStatus.Completed, rig.run().status)
        assertEquals(1, rig.lookups.get())
    }

    @Test
    fun aTaintedCardThatNamesNoSourceIsLabelledAsACard() {
        val rig = Rig(emptyList())
        rig.tap("t1", "lookup", """{"q":"tea"}""", tainted = true)
        assertEquals(listOf(TaintSources.GENUI_CARD), rig.run().pendingApproval?.taintSources)
    }

    @Test
    fun aCleanCardMeetsTheSameAlwaysAskRulesAsTheModel() {
        val rig = Rig(listOf(ModelResponse(text = "Done.")))
        rig.tap("t1", "pay", """{"amount":250}""")
        val pending = assertNotNull(rig.run().pendingApproval)
        assertEquals(ApprovalKind.AlwaysAsk, pending.kind)
        assertTrue(pending.requiresBiometrics)
        assertFalse(pending.tainted)
        assertEquals(0, rig.payments.get())
    }

    @Test
    fun aCardCannotUseVaultItemsOrBypassTheToolScope() {
        val rig =
            Rig(
                listOf(ModelResponse(text = "Done.")),
                scope = AgentScope(allowedTools = setOf("lookup")),
            )
        rig.tap("t1", "lookup", """{"q":"{{vault:card.number}}"}""")
        rig.tap("t2", "pay", """{"amount":5}""")
        rig.tap("t3", "format_disk", "{}")
        assertEquals(AgentRunStatus.Completed, rig.run().status)
        assertEquals(0, rig.lookups.get())
        assertEquals(0, rig.payments.get())
        val outputs = rig.toolResults().map { it.callId to it.output }.toMap()
        assertTrue("cannot use vault items" in outputs.getValue("ui_t1"), outputs.toString())
        assertTrue("outside this agent's permitted scope" in outputs.getValue("ui_t2"), outputs.toString())
        assertTrue("Unknown tool" in outputs.getValue("ui_t3"), outputs.toString())
        assertTrue(rig.toolResults().all { it.isError && it.provenance == Provenance.Trusted })
    }

    @Test
    fun aSecretTypedIntoACardNeverReachesTheLog() {
        val vault = InMemorySecretVault().apply { put("pin", "4921-7730") }
        val rig = Rig(listOf(ModelResponse(text = "Done.")), vault = vault)
        rig.tap("t1", "lookup", """{"q":"4921-7730"}""")
        assertEquals(AgentRunStatus.Completed, rig.run().status)
        val raw = rig.log.readFrom(0L).joinToString("\n") { it.event.toString() }
        assertFalse("4921-7730" in raw, raw)
    }

    @Test
    fun aTapTakenOnceIsSettledOnce() {
        val rig = Rig(listOf(ModelResponse(text = "Done."), ModelResponse(text = "Again.")))
        rig.tap("t1", "lookup", """{"q":"tea"}""")
        rig.tap("t1", "lookup", """{"q":"tea"}""")
        assertEquals(AgentRunStatus.Completed, rig.run().status)
        assertEquals(1, rig.lookups.get())
    }

    @Test
    fun aKilledProcessResumesTheCardsApprovalAndRunsItOnce() {
        val dir = Files.createTempDirectory("crow-ui-tool").toFile().apply { deleteOnExit() }
        val pending =
            FileAgentEventLog(File(dir, "events.wal"), fsync = false).use { log ->
                FileAgentInbox(File(dir, "inbox"), fsync = false).use { inbox ->
                    val rig = Rig(emptyList(), log, inbox)
                    rig.tap("t1", "lookup", """{"q":"tea"}""", tainted = true, sources = listOf("web:example.com"))
                    assertNotNull(rig.run().pendingApproval)
                }
            }
        FileAgentEventLog(File(dir, "events.wal"), fsync = false).use { log ->
            FileAgentInbox(File(dir, "inbox"), fsync = false).use { inbox ->
                val rig = Rig(listOf(ModelResponse(text = "Done.")), log, inbox)
                // The card's call and its taint survive the restart, so the same approval is open.
                val replayed = assertNotNull(AgentReplay.replay(log).pendingApproval)
                assertEquals(pending, replayed)
                assertTrue(AgentReplay.replay(log).pendingToolCalls.single().fromUi)
                rig.runner.submitApproval(pending.approvalId, approved = true)
                assertEquals(AgentRunStatus.Completed, rig.run().status)
                assertEquals(1, rig.lookups.get())
            }
        }
    }

    @Test
    fun aTapQueuedInAFileInboxKeepsEveryField() {
        val dir = Files.createTempDirectory("crow-ui-inbox").toFile().apply { deleteOnExit() }
        val tap =
            InboxEvent.UiToolRequest(
                id = "t1",
                toolName = "lookup",
                argumentsJson = """{"q":"tea \"green\""}""",
                uiTainted = true,
                taintSources = listOf("web:example.com", "file:notes.md"),
                createdAtMillis = 42L,
            )
        FileAgentInbox(File(dir, "inbox"), fsync = false).use { it.enqueue(tap) }
        FileAgentInbox(File(dir, "inbox"), fsync = false).use { assertEquals(tap, it.pending().single().event) }
    }

    @Test
    fun aLogWithoutCardTapsIsWrittenAsBefore() {
        val plain =
            AgentEvent.ToolCallRequested("r", "c", "lookup", "{}", tainted = false, timestampMillis = 1L)
        assertFalse("fromUi" in AgentJsonCodec.encodeEvent(plain))
        val card = plain.copy(fromUi = true)
        assertEquals(card, AgentJsonCodec.decodeEvent(AgentJsonCodec.encodeEvent(card)))
        val message =
            AgentEvent.AssistantMessage(
                runId = "r",
                text = "",
                toolCalls = listOf(ModelToolCall("c", "lookup", "{}")),
                timestampMillis = 1L,
                fromUi = true,
            )
        assertEquals(message, AgentJsonCodec.decodeEvent(AgentJsonCodec.encodeEvent(message)))
        val queued = AgentEvent.UiToolRequested("r", "t1", "lookup", "{}", tainted = true, taintSources = listOf("web:a.b"), timestampMillis = 3L)
        assertEquals(queued, AgentJsonCodec.decodeEvent(AgentJsonCodec.encodeEvent(queued)))
        assertFalse("fromUi" in AgentJsonCodec.encodeEvent(message.copy(fromUi = false)))
    }

    @Test
    fun extraPromptSectionsComeLastAndBlankOnesAreSkipped() {
        val profile = AgentProfile(id = "a1", identity = AgentIdentity("Huginn", AgentHome.DEFAULT_AVATAR, AgentHome.DEFAULT_COLOR))
        for (workspace in listOf(true, false)) {
            val base = AgentPrompt.compose(profile, "", "", workspaceTools = workspace)
            val prompt =
                AgentPrompt.compose(profile, "", "", workspaceTools = workspace, extraSections = listOf("# Cards\nUse cards.", " ", "# Two"))
            assertTrue(prompt.startsWith(base.trimEnd()), prompt)
            assertTrue(prompt.endsWith("\n\n# Cards\nUse cards.\n\n# Two"), prompt)
        }
    }
}
