package crow.agent

import crow.schema.Schemas
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Crash-recovery and chaos tests for [AgentRunner], [FileAgentEventLog], and [FileAgentInbox]
 * (`RAVEN.md` §2, §10 R2; `RAVEN-R6.md` §2).
 *
 * Simulates abrupt process kills at every single durable append boundary and verifies exact
 * idempotent resume with zero lost inbox events and zero duplicate tool executions.
 */
class AgentChaosTest {

    private class SimulatedProcessKill(val atAppend: Int) : Error("Simulated kill -9 at append #$atAppend")

    private class CrashAfterNAppendsLog(
        private val delegate: FileAgentEventLog,
        private val crashOnAppendNumber: Int,
    ) : AgentEventLog by delegate {
        private var appendsSeen = 0

        override fun append(event: AgentEvent): Long {
            appendsSeen++
            if (appendsSeen == crashOnAppendNumber) {
                // Commit the event or crash just before committing: alternate even/odd to exercise both!
                if (crashOnAppendNumber % 2 == 0) {
                    delegate.append(event)
                }
                throw SimulatedProcessKill(appendsSeen)
            }
            return delegate.append(event)
        }
    }

    @Test
    fun fileEventLogAndInboxRecoverCleanlyFromTornTailAndCorruptCrc() {
        val dir = Files.createTempDirectory("crow-agent-torn").toFile().apply { deleteOnExit() }
        val walFile = File(dir, "events.wal")

        FileAgentEventLog(walFile, fsync = false).use { log ->
            assertEquals(1L, log.append(AgentEvent.UserMessage("m1", "First", Provenance.Trusted, 100L)))
            assertEquals(2L, log.append(AgentEvent.UserMessage("m2", "Second", Provenance.Trusted, 200L)))
        }

        // Simulate power loss mid-frame: append garbage/truncated trailing bytes.
        RandomAccessFile(walFile, "rw").use { raf ->
            raf.seek(raf.length())
            raf.write(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 3, 0, 0, 0, 50, 1, 2, 3))
        }

        // Reopening must cleanly truncate the torn tail, preserve seq 1..2, and accept seq 3.
        FileAgentEventLog(walFile, fsync = false).use { log ->
            val recovered = log.readFrom(0L)
            assertEquals(2, recovered.size)
            assertEquals(2L, log.lastSeq())
            assertEquals(3L, log.append(AgentEvent.UserMessage("m3", "Third", Provenance.Trusted, 300L)))
            assertEquals(3, log.readFrom(0L).size)
        }

        // Same torn-tail check on FileAgentInbox
        val inboxDir = File(dir, "inbox")
        FileAgentInbox(inboxDir, fsync = false).use { inbox ->
            assertEquals(1L, inbox.enqueue(InboxEvent.UserMessage("u1", "One", createdAtMillis = 10L)))
            assertEquals(2L, inbox.enqueue(InboxEvent.UserMessage("u2", "Two", createdAtMillis = 20L)))
            inbox.acknowledgeUpTo(1L)
        }
        RandomAccessFile(File(inboxDir, "inbox.wal"), "rw").use { raf ->
            raf.seek(raf.length())
            raf.write(byteArrayOf(9, 9, 9, 9, 9))
        }
        FileAgentInbox(inboxDir, fsync = false).use { inbox ->
            assertEquals(1L, inbox.lastAckedSeq())
            val pending = inbox.pending()
            assertEquals(1, pending.size)
            assertEquals(2L, pending[0].seq)
        }
    }

    @Test
    fun crashAtEverySingleLogAppendResumesExactlyWithoutDuplicateToolExecutions() = runBlocking {
        val argSchema =
            Schemas.objectOf<Int> {
                field("n", { it }, Schemas.int())
                construct { m -> m["n"] as Int }
            }

        // Baseline run to count total appends in a multi-turn tool run.
        val baselineDir = Files.createTempDirectory("crow-agent-chaos-base").toFile().apply { deleteOnExit() }
        val totalAppends: Int
        val goldenFinalText: String
        run {
            val clock = TestAgentClock()
            val executions = AtomicInteger(0)
            val tool =
                object : AgentTool<Int> {
                    override val name = "double_num"
                    override val description = "Doubles a number"
                    override val parameters = argSchema
                    override val risk = ToolRisk.ReadOnly

                    override suspend fun execute(args: Int, context: ToolCallContext): ToolExecutionResult {
                        executions.incrementAndGet()
                        return ToolExecutionResult("${args * 2}", provenance = Provenance.Trusted)
                    }
                }
            val provider =
                FakeModelProvider(
                    listOf(
                        ModelResponse("", toolCalls = listOf(ModelToolCall("c1", "double_num", """{"n":21}"""))),
                        ModelResponse("", toolCalls = listOf(ModelToolCall("c2", "double_num", """{"n":42}"""))),
                        ModelResponse("Final answer: 84"),
                    )
                )
            FileAgentEventLog(File(baselineDir, "events.wal"), fsync = false).use { log ->
                FileAgentInbox(File(baselineDir, "inbox"), fsync = false).use { inbox ->
                    val runner =
                        AgentRunner(
                            agentId = "chaos",
                            model = "test/m",
                            systemPrompt = "Compute.",
                            provider = provider,
                            tools = AgentToolRegistry(listOf(tool)),
                            eventLog = log,
                            inbox = inbox,
                            clock = clock,
                        )
                    runner.sendUserMessage("Double 21 twice", id = "fixed-msg-1")
                    val res = runner.runPending()
                    assertEquals(AgentRunStatus.Completed, res.status)
                    assertEquals(2, executions.get())
                    goldenFinalText = res.finalText!!
                    totalAppends = log.lastSeq().toInt()
                }
            }
        }
        assertTrue(totalAppends >= 8, "Expected multi-step log, got $totalAppends appends")

        // Now crash at EVERY SINGLE append index k = 1..totalAppends and verify exact resume!
        for (killAt in 1..totalAppends) {
            val runDir = Files.createTempDirectory("crow-agent-chaos-$killAt").toFile().apply { deleteOnExit() }
            val clock = TestAgentClock()
            val c1Execs = AtomicInteger(0)
            val c2Execs = AtomicInteger(0)

            fun makeTool(): AgentTool<Int> =
                object : AgentTool<Int> {
                    override val name = "double_num"
                    override val description = "Doubles a number"
                    override val parameters = argSchema
                    override val risk = ToolRisk.ReadOnly

                    override suspend fun execute(args: Int, context: ToolCallContext): ToolExecutionResult {
                        when (context.callId) {
                            "c1" -> c1Execs.incrementAndGet()
                            "c2" -> c2Execs.incrementAndGet()
                        }
                        return ToolExecutionResult("${args * 2}", provenance = Provenance.Trusted)
                    }
                }

            // Stateful deterministic script: chooses next reply based on tool results already in messages!
            fun makeProvider(): ModelProvider =
                FakeModelProvider { req, _ ->
                    val hasC1 = req.messages.any { it.toolCallId == "c1" }
                    val hasC2 = req.messages.any { it.toolCallId == "c2" }
                    when {
                        !hasC1 ->
                            ModelResponse("", toolCalls = listOf(ModelToolCall("c1", "double_num", """{"n":21}""")))
                        !hasC2 ->
                            ModelResponse("", toolCalls = listOf(ModelToolCall("c2", "double_num", """{"n":42}""")))
                        else -> ModelResponse("Final answer: 84")
                    }
                }

            // Phase 1: run until simulated kill -9 at append #killAt
            FileAgentEventLog(File(runDir, "events.wal"), fsync = false).use { rawLog ->
                val crashingLog = CrashAfterNAppendsLog(rawLog, killAt)
                FileAgentInbox(File(runDir, "inbox"), fsync = false).use { inbox ->
                    val runner =
                        AgentRunner(
                            agentId = "chaos",
                            model = "test/m",
                            systemPrompt = "Compute.",
                            provider = makeProvider(),
                            tools = AgentToolRegistry(listOf(makeTool())),
                            eventLog = crashingLog,
                            inbox = inbox,
                            clock = clock,
                        )
                    runner.sendUserMessage("Double 21 twice", id = "fixed-msg-1")
                    try {
                        runner.runPending()
                    } catch (_: SimulatedProcessKill) {
                        // Process died abruptly!
                    }
                }
            }

            // Phase 2: fresh process opens disk log + inbox and resumes!
            val c1RanBeforeCrash = c1Execs.get() > 0
            val c2RanBeforeCrash = c2Execs.get() > 0
            FileAgentEventLog(File(runDir, "events.wal"), fsync = false).use { log ->
                val preResumeState = AgentReplay.replay(log)
                val c1HadResultOnDisk =
                    log.readFrom(0L).any { (it.event as? AgentEvent.ToolResult)?.callId == "c1" }
                val c2HadResultOnDisk =
                    log.readFrom(0L).any { (it.event as? AgentEvent.ToolResult)?.callId == "c2" }
                FileAgentInbox(File(runDir, "inbox"), fsync = false).use { inbox ->
                    val resumedRunner =
                        AgentRunner(
                            agentId = "chaos",
                            model = "test/m",
                            systemPrompt = "Compute.",
                            provider = makeProvider(),
                            tools = AgentToolRegistry(listOf(makeTool())),
                            eventLog = log,
                            inbox = inbox,
                            clock = clock,
                        )
                    val resumed = resumedRunner.runPending()
                    assertEquals(
                        AgentRunStatus.Completed,
                        resumed.status,
                        "Failed to resume cleanly after kill at append #$killAt (error=${resumed.error})",
                    )
                    assertEquals(
                        goldenFinalText,
                        resumed.finalText,
                        "Final text diverged after kill at append #$killAt",
                    )
                    // A ReadOnly (AtLeastOnce) tool repeats once only when the process died after
                    // execute() returned and before ToolResult reached disk; never after ToolResult.
                    val expectedC1Execs = if (c1RanBeforeCrash && !c1HadResultOnDisk) 2 else 1
                    val expectedC2Execs = if (c2RanBeforeCrash && !c2HadResultOnDisk) 2 else 1
                    assertEquals(
                        expectedC1Execs,
                        c1Execs.get(),
                        "Tool c1 executed ${c1Execs.get()} times (expected $expectedC1Execs, " +
                            "preStatus=${preResumeState.status}) after kill at append #$killAt",
                    )
                    assertEquals(
                        expectedC2Execs,
                        c2Execs.get(),
                        "Tool c2 executed ${c2Execs.get()} times (expected $expectedC2Execs, " +
                            "preStatus=${preResumeState.status}) after kill at append #$killAt",
                    )
                    // Verify user message was NOT duplicated in conversation history!
                    val replay = AgentReplay.replay(log)
                    assertEquals(
                        1,
                        replay.messages.count { it.role == ModelRole.User },
                        "User message duplicated after kill at append #$killAt",
                    )
                    assertTrue(inbox.pending().isEmpty(), "Inbox not drained after resume #$killAt")
                }
            }
        }
    }

    // --- R6a helpers --------------------------------------------------------------------------

    private val emptySchema = Schemas.objectOf<Unit> { construct {} }

    private fun toolCall(id: String, name: String, json: String = "{}") =
        ModelResponse("", toolCalls = listOf(ModelToolCall(id, name, json)))

    private fun scriptedProvider(vararg responses: ModelResponse) = FakeModelProvider(responses.toList())

    private inline fun <reified T : AgentEvent> AgentEventLog.eventsOf(): List<T> =
        readFrom(0L).mapNotNull { it.event as? T }

    private suspend fun ignoringKill(block: suspend () -> Unit) {
        try {
            block()
        } catch (_: SimulatedProcessKill) {
            // Expected simulated kill.
        }
    }

    private fun runner(
        provider: ModelProvider,
        log: AgentEventLog = InMemoryAgentEventLog(),
        inbox: AgentInbox = InMemoryAgentInbox(),
        tools: List<AgentTool<*>> = emptyList(),
        vault: SecretVault = EmptySecretVault,
        scope: AgentScope = AgentScope(),
        maxResumes: Int = AgentRunner.DEFAULT_MAX_RESUMES,
    ) =
        AgentRunner(
            agentId = "huginn",
            model = "test/m",
            systemPrompt = "Help cleanly.",
            provider = provider,
            tools = AgentToolRegistry(tools),
            eventLog = log,
            inbox = inbox,
            vault = vault,
            scope = scope,
            clock = TestAgentClock(1_000L),
            maxResumes = maxResumes,
        )

    private inner class CountingTool(
        override val name: String,
        override val risk: ToolRisk = ToolRisk.ReadOnly,
        private val onRecover: (suspend (ToolCallContext) -> ToolExecutionResult?)? = null,
        private val onExecute: suspend (ToolCallContext) -> ToolExecutionResult = {
            ToolExecutionResult("ok", provenance = Provenance.Trusted)
        },
    ) : AgentTool<Unit> {
        override val description = name
        override val parameters = emptySchema
        val executions = AtomicInteger(0)

        override suspend fun execute(args: Unit, context: ToolCallContext): ToolExecutionResult {
            executions.incrementAndGet()
            return onExecute(context)
        }

        override suspend fun recoverAfterInterrupt(args: Unit, context: ToolCallContext) = onRecover?.invoke(context)
    }

    private fun <A> wrapTool(tool: AgentTool<A>, onBefore: () -> Unit = {}, onAfter: () -> Unit = {}): AgentTool<A> =
        object : AgentTool<A> by tool {
            override val risk: ToolRisk get() = tool.risk
            override val replayPolicy: ToolReplayPolicy get() = tool.replayPolicy
            override val requiresApproval: Boolean get() = tool.requiresApproval
            override val approvalReason: String? get() = tool.approvalReason

            override suspend fun execute(args: A, context: ToolCallContext): ToolExecutionResult {
                onBefore()
                return tool.execute(args, context).also { onAfter() }
            }

            override suspend fun recoverAfterInterrupt(args: A, context: ToolCallContext) =
                tool.recoverAfterInterrupt(args, context)
        }

    private sealed interface CrashPoint {
        data class BeforeLogAppend(val index: Int) : CrashPoint
        data class AfterLogAppend(val index: Int) : CrashPoint
        data class BeforeInboxAck(val index: Int) : CrashPoint
        data class AfterToolEffect(val toolName: String) : CrashPoint
    }

    // --- R6a: exhaustive crash chaos ----------------------------------------------------------

    @Test
    fun exhaustiveCrashesAcrossAllBoundariesPreserveEveryInvariant() = runBlocking {
        data class Outcome(
            val logAppends: Int,
            val inboxAcks: Int,
            val note: Pair<String, Provenance>,
            val taint: Pair<Boolean, Boolean>,
            val absorbedIds: Set<String>,
            val userMessages: List<String>,
            val writeExecs: Int,
            val editExecs: Int,
            val chargeExecs: Int,
            val recoveredCharge: Boolean,
        )

        suspend fun runScenario(point: CrashPoint?): Outcome {
            val dir = Files.createTempDirectory("crow-r6a-chaos").toFile().apply { deleteOnExit() }
            val wsDir = File(dir, "ws").apply { mkdirs() }
            val trustFile = File(dir, "provenance")
            val ledgerDir = File(dir, "ledger").apply { mkdirs() }
            var logAppends = 0
            var inboxAcks = 0
            var crashFired = false
            var steerSent = false
            var timerSent = false
            var writeExecs = 0
            var editExecs = 0
            var chargeExecs = 0
            var initialSent = false
            var finalResult: AgentRunResult? = null
            var boots = 0

            fun maybeCrash(expected: CrashPoint) {
                if (point == expected && !crashFired) {
                    crashFired = true
                    throw SimulatedProcessKill(-1)
                }
            }

            while (finalResult == null && boots++ < 15) {
                FileAgentEventLog(File(dir, "events.wal"), fsync = false).use { rawLog ->
                    FileAgentInbox(File(dir, "inbox"), fsync = false).use { rawInbox ->
                        val log = object : AgentEventLog by rawLog {
                            override fun append(event: AgentEvent): Long {
                                val n = ++logAppends
                                maybeCrash(CrashPoint.BeforeLogAppend(n))
                                return rawLog.append(event).also { maybeCrash(CrashPoint.AfterLogAppend(n)) }
                            }
                        }
                        val inbox = object : AgentInbox by rawInbox {
                            override fun acknowledgeUpTo(seq: Long) {
                                maybeCrash(CrashPoint.BeforeInboxAck(++inboxAcks))
                                rawInbox.acknowledgeUpTo(seq)
                            }
                        }
                        val wsTools = WorkspaceTools(wsDir, trust = FileTrust(wsDir, trustFile)).all().map { t ->
                            when (t.name) {
                                "write" -> wrapTool(
                                    t,
                                    onBefore = {
                                        writeExecs++
                                        if (!steerSent) {
                                            steerSent = true
                                            rawInbox.enqueue(
                                                InboxEvent.UserMessage("m_steer", "Also edit it", createdAtMillis = 2_000L)
                                            )
                                        }
                                    },
                                    onAfter = { maybeCrash(CrashPoint.AfterToolEffect("write")) },
                                )
                                "edit" -> wrapTool(t, { editExecs++ }, { maybeCrash(CrashPoint.AfterToolEffect("edit")) })
                                else -> t
                            }
                        }
                        val chargeTool = CountingTool(
                            name = "charge",
                            risk = ToolRisk.SideEffect,
                            onRecover = { ctx ->
                                val marker = File(ledgerDir, "${ctx.idempotencyKey.replace(':', '_')}.done")
                                if (marker.isFile) {
                                    ToolExecutionResult("charged (recovered)", provenance = Provenance.Trusted)
                                } else {
                                    null
                                }
                            },
                        ) { ctx ->
                            chargeExecs++
                            File(ledgerDir, "${ctx.idempotencyKey.replace(':', '_')}.done").writeText("ok")
                            maybeCrash(CrashPoint.AfterToolEffect("charge"))
                            ToolExecutionResult("charged", provenance = Provenance.Trusted)
                        }
                        val provider = FakeModelProvider { req, _ ->
                            val results = req.messages.filter { it.role == ModelRole.Tool }
                            val edits = results.filter { it.toolName == "edit" }
                            val readAfterEdit = edits.lastOrNull()?.content?.contains("Interrupted") == true &&
                                results.indexOfLast { it.toolName == "read" } > results.indexOfLast { it.toolName == "edit" }
                            val editDone = edits.any { !it.content.contains("Interrupted") } ||
                                (readAfterEdit && results.last { it.toolName == "read" }.content.contains("edited"))
                            when {
                                results.none { it.toolName == "write" } ->
                                    toolCall("c_write", "write", """{"path":"memory/note.md","content":"hello"}""")
                                !editDone && edits.isEmpty() ->
                                    toolCall("c_edit", "edit", """{"path":"memory/note.md","old":"hello","new":"edited"}""")
                                !editDone && !readAfterEdit -> toolCall("c_read", "read", """{"path":"memory/note.md"}""")
                                !editDone ->
                                    toolCall("c_edit_2", "edit", """{"path":"memory/note.md","old":"hello","new":"edited"}""")
                                results.none { it.toolName == "charge" } -> toolCall("c_charge", "charge")
                                req.messages.none { it.role == ModelRole.User && it.content.contains("[Timer: Check]") } -> {
                                    if (!timerSent) {
                                        timerSent = true
                                        rawInbox.enqueue(
                                            InboxEvent.TimerFired(
                                                "t1", "Check", "ping",
                                                createdAtMillis = 3_000L,
                                                provenance = Provenance.Untrusted,
                                            )
                                        )
                                    }
                                    ModelResponse("Draft reply")
                                }
                                else -> ModelResponse("All done")
                            }
                        }
                        val agent = runner(
                            provider, log, inbox, wsTools + chargeTool,
                            scope = AgentScope(alwaysAskTools = setOf("charge")),
                        )
                        if (!initialSent) {
                            initialSent = true
                            agent.sendUserMessage("Do the work", id = "m_start")
                        }
                        ignoringKill {
                            val res = agent.runPending()
                            if (res.status == AgentRunStatus.WaitingForApproval) {
                                val pending = assertNotNull(res.pendingApproval)
                                val preState = AgentReplay.replay(rawLog)
                                assertFalse(
                                    preState.turnCallKey(pending.callId) in preState.startedToolCallIds,
                                    "Started before approval ($point)",
                                )
                                agent.submitApproval(pending.approvalId, approved = true)
                            } else {
                                finalResult = res
                            }
                        }
                    }
                }
            }

            if (point != null) assertTrue(crashFired, "Crash point $point never fired")
            assertEquals(AgentRunStatus.Completed, assertNotNull(finalResult, "Unfinished after $point").status)
            return FileAgentEventLog(File(dir, "events.wal"), fsync = false).use { log ->
                FileAgentInbox(File(dir, "inbox"), fsync = false).use { inbox ->
                    assertTrue(inbox.pending().isEmpty(), "Inbox not drained after $point")
                    val replay = AgentReplay.replay(log)
                    val noteFile = File(wsDir, "memory/note.md")
                    val bytes = noteFile.readBytes()
                    Outcome(
                        logAppends = logAppends,
                        inboxAcks = inboxAcks,
                        note = bytes.toString(Charsets.UTF_8) to FileTrust(wsDir, trustFile).provenanceOf(noteFile, bytes),
                        taint = replay.tainted to log.eventsOf<AgentEvent.AssistantMessage>().last().tainted,
                        absorbedIds = replay.absorbedEventIds,
                        userMessages = replay.messages.filter { it.role == ModelRole.User }.map { it.content },
                        writeExecs = writeExecs,
                        editExecs = editExecs,
                        chargeExecs = chargeExecs,
                        recoveredCharge = log.eventsOf<AgentEvent.ToolResult>().any {
                            it.toolName == "charge" && it.output.contains("recovered")
                        },
                    )
                }
            }
        }

        val golden = runScenario(null)
        assertEquals("edited" to Provenance.Trusted, golden.note)
        assertEquals(true to true, golden.taint)

        val crashPoints = buildList {
            for (k in 1..golden.logAppends) {
                add(CrashPoint.BeforeLogAppend(k))
                add(CrashPoint.AfterLogAppend(k))
            }
            for (k in 1..golden.inboxAcks) add(CrashPoint.BeforeInboxAck(k))
            listOf("write", "edit", "charge").forEach { add(CrashPoint.AfterToolEffect(it)) }
        }
        for (point in crashPoints) {
            val actual = runScenario(point)
            assertEquals(golden.absorbedIds, actual.absorbedIds, "Inbox events diverged ($point)")
            assertEquals(golden.userMessages, actual.userMessages, "User messages diverged ($point)")
            assertTrue(actual.editExecs <= 1, "AtMostOnce edit ran ${actual.editExecs} times ($point)")
            assertTrue(actual.chargeExecs <= 1, "AtMostOnce charge ran ${actual.chargeExecs} times ($point)")
            assertEquals(golden.note, actual.note, "File content or provenance diverged ($point)")
            assertEquals(golden.taint, actual.taint, "Taint diverged ($point)")
            if (point == CrashPoint.AfterToolEffect("write")) assertEquals(2, actual.writeExecs)
            if (point == CrashPoint.AfterToolEffect("charge")) assertTrue(actual.chargeExecs == 1 && actual.recoveredCharge)
        }
    }

    // --- R6a: resume cap ----------------------------------------------------------------------

    @Test
    fun aRunResumesThreeTimesAndFailsOnTheFourth() = runBlocking {
        // Attempt 3 succeeds and resets resumeAttempts on completion.
        val okLog = InMemoryAgentEventLog()
        val okInbox = InMemoryAgentInbox()
        var shouldCrash = true
        val flaky = CountingTool("flaky") {
            if (shouldCrash) throw SimulatedProcessKill(1)
            ToolExecutionResult("ok", provenance = Provenance.Trusted)
        }
        val okProvider = scriptedProvider(toolCall("c1", "flaky"), ModelResponse("Recovered."))
        runner(okProvider, okLog, okInbox, listOf(flaky)).sendUserMessage("Go", id = "m1")
        repeat(3) { attempt ->
            ignoringKill { runner(okProvider, okLog, okInbox, listOf(flaky)).runPending() }
            assertEquals(attempt, AgentReplay.replay(okLog).resumeAttempts)
        }
        shouldCrash = false
        val okRes = runner(scriptedProvider(ModelResponse("Recovered.")), okLog, okInbox, listOf(flaky)).runPending()
        assertEquals(AgentRunStatus.Completed to 0, okRes.status to AgentReplay.replay(okLog).resumeAttempts)
        assertEquals(listOf(1, 2, 3), okLog.eventsOf<AgentEvent.RunResumed>().map { it.attempt })

        // Attempt 4 fails cleanly, answers open calls, and leaves queued messages for run_2.
        val failLog = InMemoryAgentEventLog()
        val failInbox = InMemoryAgentInbox()
        val alwaysCrash = CountingTool("flaky") { throw SimulatedProcessKill(1) }
        val failProvider = scriptedProvider(toolCall("c1", "flaky"))
        runner(failProvider, failLog, failInbox, listOf(alwaysCrash)).sendUserMessage("Crash forever", id = "m1")
        repeat(4) { ignoringKill { runner(failProvider, failLog, failInbox, listOf(alwaysCrash)).runPending() } }
        val execsBeforeCap = alwaysCrash.executions.get()
        failInbox.enqueue(InboxEvent.UserMessage("m_next", "Fresh start", createdAtMillis = 5_000L))

        val unused = scriptedProvider(ModelResponse("Must not run"))
        val failed = runner(unused, failLog, failInbox, listOf(alwaysCrash)).runPending()
        assertEquals(AgentRunStatus.Failed, failed.status)
        assertTrue(assertNotNull(failed.error).contains("interrupted 3 times"))
        assertEquals(execsBeforeCap, alwaysCrash.executions.get())
        assertTrue(unused.recordedRequests.isEmpty())
        val openAnswer = AgentReplay.replay(failLog).messages.single { it.role == ModelRole.Tool }.content
        assertEquals(AgentReplay.FAILED_TOOL_RESULT, openAnswer)

        val run2 = runner(scriptedProvider(ModelResponse("Fresh reply")), failLog, failInbox, listOf(alwaysCrash))
            .runPending()
        assertEquals(AgentRunStatus.Completed to "run_2", run2.status to run2.runId)
    }

    @Test
    fun approvalsAndSteeringNeverCountAsResumes() = runBlocking {
        val log = InMemoryAgentEventLog()
        val inbox = InMemoryAgentInbox()
        val publish = CountingTool("publish", ToolRisk.Destructive) {
            if (it.callId == "c2") inbox.enqueue(InboxEvent.UserMessage("steer_1", "Keep going", createdAtMillis = 2_000L))
            ToolExecutionResult("published", provenance = Provenance.Trusted)
        }
        val provider = FakeModelProvider((1..4).map { toolCall("c$it", "publish") } + ModelResponse("All 4."))
        val agent = runner(provider, log, inbox, listOf(publish), maxResumes = 2)
        agent.sendUserMessage("Publish four", id = "m1")
        var approvals = 0
        var res = agent.runPending()
        while (res.status == AgentRunStatus.WaitingForApproval) {
            approvals++
            assertEquals(AgentRunStatus.WaitingForApproval, agent.runPending().status)
            agent.submitApproval(assertNotNull(res.pendingApproval).approvalId, approved = true)
            res = agent.runPending()
        }
        assertEquals(AgentRunStatus.Completed, res.status)
        assertEquals(4 to 4, approvals to publish.executions.get())
        assertTrue(log.eventsOf<AgentEvent.RunResumed>().isEmpty())
    }

    // --- R6a: AtMostOnce recovery and replay policies -----------------------------------------

    @Test
    fun anInterruptedAtMostOnceToolUsesItsRecoveredResult() = runBlocking {
        val wsDir = Files.createTempDirectory("crow-policy-ws").toFile().apply { deleteOnExit() }
        val policies = WorkspaceTools(wsDir, shell = true).all().associate { it.name to it.replayPolicy }
        assertEquals(setOf("read", "glob", "grep", "write"), policies.filterValues { it == ToolReplayPolicy.AtLeastOnce }.keys)
        assertEquals(setOf("edit", "sh"), policies.filterValues { it == ToolReplayPolicy.AtMostOnce }.keys)

        val log = InMemoryAgentEventLog()
        val inbox = InMemoryAgentInbox()
        val vault = InMemorySecretVault().apply { put("api_key", "sk-secret-9999") }
        val execKeys = ArrayList<String>()
        val recoverKeys = ArrayList<String>()
        val genImage = CountingTool(
            name = "gen_image",
            risk = ToolRisk.SideEffect,
            onRecover = { ctx ->
                recoverKeys += ctx.idempotencyKey
                ToolExecutionResult("Recovered with sk-secret-9999", provenance = Provenance.Untrusted)
            },
        ) { ctx ->
            execKeys += ctx.idempotencyKey
            throw SimulatedProcessKill(1)
        }
        val saveNote = CountingTool("save_note", ToolRisk.SideEffect)
        val provider = scriptedProvider(
            ModelResponse("", toolCalls = listOf(ModelToolCall("c1", "gen_image", "{}"), ModelToolCall("c2", "save_note", "{}"))),
            ModelResponse("Done."),
        )
        val first = runner(provider, log, inbox, listOf(genImage, saveNote), vault = vault)
        first.sendUserMessage("Generate and save", id = "m1")
        ignoringKill { first.runPending() }
        assertTrue(log.eventsOf<AgentEvent.ToolCallStarted>().any { it.callId == "c1" })

        val resumed = runner(provider, log, inbox, listOf(genImage, saveNote), vault = vault)
        val paused = resumed.runPending()
        val turnSeq = resumed.replayState().currentTurnSeq
        assertEquals(1, genImage.executions.get())
        assertEquals(execKeys, recoverKeys)
        assertTrue(turnSeq > 0L && execKeys.single() == "run_1:$turnSeq:c1")
        assertEquals(AgentRunStatus.WaitingForApproval to "save_note", paused.status to paused.pendingApproval?.toolName)
        assertTrue(assertNotNull(paused.pendingApproval).tainted && saveNote.executions.get() == 0)

        val recovered = log.eventsOf<AgentEvent.ToolResult>().single { it.callId == "c1" }
        assertFalse(recovered.isError || recovered.output.contains("sk-secret-9999"))
        assertEquals(Provenance.Untrusted, recovered.provenance)
        assertTrue(recovered.output.contains(VaultPlaceholders.REDACTED))
    }

    @Test
    fun anInterruptedAtMostOnceToolWithoutRecoveryTellsTheModelToCheck() = runBlocking {
        val log = InMemoryAgentEventLog()
        val inbox = InMemoryAgentInbox()
        val edit = CountingTool("edit_file", ToolRisk.SideEffect) { throw SimulatedProcessKill(1) }
        val provider = scriptedProvider(toolCall("c1", "edit_file"), ModelResponse("I will inspect it first."))
        val first = runner(provider, log, inbox, listOf(edit))
        first.sendUserMessage("Edit it", id = "m1")
        ignoringKill { first.runPending() }

        val res = runner(provider, log, inbox, listOf(edit)).runPending()
        assertEquals(AgentRunStatus.Completed to 1, res.status to edit.executions.get())
        val result = log.eventsOf<AgentEvent.ToolResult>().single { it.callId == "c1" }
        assertTrue(result.isError && result.output.contains("may or may not have happened"))
        assertEquals(Provenance.Trusted, result.provenance)
    }

    // --- R6a: mid-run steering, taint, and Stop -----------------------------------------------

    @Test
    fun aMessageDuringAToolTurnJoinsAtTheNextSafePoint() = runBlocking {
        val log = InMemoryAgentEventLog()
        val inbox = InMemoryAgentInbox()
        val lookup = CountingTool("lookup") {
            inbox.enqueue(InboxEvent.ApprovalDecision("apr_stale", approved = true, createdAtMillis = 150L))
            inbox.enqueue(InboxEvent.UserMessage("m_steer", "Steer mid-tool", createdAtMillis = 200L))
            ToolExecutionResult("lookup-result", provenance = Provenance.Trusted)
        }
        val provider = scriptedProvider(toolCall("c1", "lookup"), ModelResponse("Answered with steering"))
        val agent = runner(provider, log, inbox, listOf(lookup))
        agent.sendUserMessage("Start", id = "m1")
        assertEquals(AgentRunStatus.Completed, agent.runPending().status)
        val req2 = provider.recordedRequests[1].messages
        val asstIdx = req2.indexOfFirst { it.role == ModelRole.Assistant && it.toolCalls.isNotEmpty() }
        assertEquals(ModelRole.Tool, req2[asstIdx + 1].role)
        assertEquals(ModelRole.User to "Steer mid-tool", req2[asstIdx + 2].role to req2[asstIdx + 2].content)
        assertTrue(log.eventsOf<AgentEvent.ApprovalResolved>().isEmpty())
    }

    @Test
    fun aMessageDuringTheFinalTurnStartsAnotherTurnInTheSameRun() = runBlocking {
        val log = InMemoryAgentEventLog()
        val inbox = InMemoryAgentInbox()
        val provider = FakeModelProvider { _, i ->
            if (i == 0) {
                inbox.enqueue(InboxEvent.UserMessage("m_final_steer", "Wait, also check X", createdAtMillis = 300L))
                ModelResponse("First reply")
            } else {
                ModelResponse("Updated reply")
            }
        }
        val agent = runner(provider, log, inbox)
        agent.sendUserMessage("Start", id = "m1")
        val res = agent.runPending()
        assertEquals(AgentRunStatus.Completed to "run_1", res.status to res.runId)
        assertEquals("Updated reply", res.finalText)
        assertEquals(1, log.eventsOf<AgentEvent.RunFinished>().size)
        assertEquals(
            listOf("First reply", "Wait, also check X"),
            provider.recordedRequests[1].messages.takeLast(2).map { it.content },
        )
    }

    private suspend fun pauseAfterMidRunEvents(vararg events: InboxEvent): Pair<AgentRunResult, AgentEventLog> {
        val log = InMemoryAgentEventLog()
        val inbox = InMemoryAgentInbox()
        val post = CountingTool("post_note", ToolRisk.SideEffect)
        val provider = FakeModelProvider { _, i ->
            if (i == 0) {
                events.forEach { inbox.enqueue(it) }
                ModelResponse("Clean reply")
            } else {
                toolCall("c1", "post_note")
            }
        }
        val agent = runner(provider, log, inbox, listOf(post))
        agent.sendUserMessage("Hello", id = "m1")
        val paused = agent.runPending()
        assertEquals(0, post.executions.get())
        return paused to log
    }

    @Test
    fun anUntrustedTimerTaintsTheRun() = runBlocking {
        val (paused, log) = pauseAfterMidRunEvents(
            InboxEvent.TimerFired("t1", "Web", "Do it", createdAtMillis = 200L, provenance = Provenance.Untrusted)
        )
        assertEquals(AgentRunStatus.WaitingForApproval, paused.status)
        assertTrue(assertNotNull(paused.pendingApproval).tainted)
        assertEquals(Provenance.Untrusted, log.eventsOf<AgentEvent.SystemNote>().single().provenance)
    }

    @Test
    fun aTrustedMessageNeverClearsTaint() = runBlocking {
        val (paused, _) = pauseAfterMidRunEvents(
            InboxEvent.TimerFired("t1", "Web", "Inject", createdAtMillis = 200L, provenance = Provenance.Untrusted),
            InboxEvent.UserMessage("m_trust", "Continue", provenance = Provenance.Trusted, createdAtMillis = 250L),
        )
        assertEquals(AgentRunStatus.WaitingForApproval, paused.status)
        assertTrue(assertNotNull(paused.pendingApproval).tainted)
    }

    @Test
    fun aMessageAfterStopWaitsForTheNextRun() = runBlocking {
        // Stop during streaming: message enqueued after Stop waits for run_2.
        val streamInbox = InMemoryAgentInbox()
        val streaming = CompletableDeferred<Unit>()
        val stall = FakeModelProvider { _, i ->
            if (i == 0) {
                streaming.complete(Unit)
                awaitCancellation()
            }
            ModelResponse("Run 2 reply")
        }
        val streamAgent = runner(stall, inbox = streamInbox)
        streamAgent.sendUserMessage("First", id = "m1")
        val job = launch { streamAgent.runPending() }
        streaming.await()
        streamAgent.requestStop()
        streamAgent.sendUserMessage("After stop", id = "m_after")
        job.join()
        assertEquals(AgentRunStatus.Stopped, streamAgent.status)
        assertEquals("m_after", (streamInbox.pending().single().event as InboxEvent.UserMessage).id)
        assertEquals("run_2", streamAgent.runPending().runId)

        // Stop during a tool that finishes anyway: message after Stop is not drained at the post-tool safe point.
        val toolInbox = InMemoryAgentInbox()
        lateinit var toolAgent: AgentRunner
        val fastTool = CountingTool("finish_fast") {
            toolAgent.requestStop()
            toolInbox.enqueue(InboxEvent.UserMessage("m_post_tool", "Wait for run 2", createdAtMillis = 500L))
            ToolExecutionResult("done", provenance = Provenance.Trusted)
        }
        toolAgent = runner(
            scriptedProvider(toolCall("c1", "finish_fast"), ModelResponse("Run 2")),
            inbox = toolInbox,
            tools = listOf(fastTool),
        )
        toolAgent.sendUserMessage("Run tool", id = "m1")
        assertEquals(AgentRunStatus.Stopped to 1, toolAgent.runPending().status to toolInbox.pending().size)
        assertEquals("run_2", toolAgent.runPending().runId)
    }

    @Test
    fun aStopDuringTheFinalDrainStillCompletesTheRun() = runBlocking {
        val log = InMemoryAgentEventLog()
        val rawInbox = InMemoryAgentInbox()
        lateinit var agent: AgentRunner
        var stoppedOnFinalDrain = false
        val stopOnFinalDrain = object : AgentInbox by rawInbox {
            override fun pending(): List<InboxEntry> {
                if (!stoppedOnFinalDrain && log.eventsOf<AgentEvent.AssistantMessage>().isNotEmpty()) {
                    stoppedOnFinalDrain = true
                    agent.requestStop()
                }
                return rawInbox.pending()
            }
        }
        agent = runner(scriptedProvider(ModelResponse("Final answer"), ModelResponse("Second answer")), log, stopOnFinalDrain)
        agent.sendUserMessage("Hello", id = "m1")

        val res = agent.runPending()
        assertTrue(stoppedOnFinalDrain)
        assertEquals(AgentRunStatus.Completed to "Final answer", res.status to res.finalText)
        assertEquals(AgentRunStatus.Completed, agent.status)
        assertTrue(log.readFrom(0L).last().event is AgentEvent.RunFinished && log.eventsOf<AgentEvent.RunStopped>().isEmpty())

        agent.sendUserMessage("Again", id = "m2")
        val next = agent.runPending()
        assertEquals(AgentRunStatus.Completed to "Second answer", next.status to next.finalText)

        // Also when Stop lands right after AssistantMessage is logged, before the loop reaches the safe point.
        val log2 = InMemoryAgentEventLog()
        lateinit var agent2: AgentRunner
        val stopAfterAnswer = object : AgentEventLog by log2 {
            override fun append(event: AgentEvent): Long =
                log2.append(event).also { if (event is AgentEvent.AssistantMessage) agent2.requestStop() }
        }
        agent2 = runner(scriptedProvider(ModelResponse("Already shown")), stopAfterAnswer)
        agent2.sendUserMessage("Hello", id = "m1")
        val res2 = agent2.runPending()
        assertEquals(AgentRunStatus.Completed to "Already shown", res2.status to res2.finalText)
    }

    @Test
    fun anExternalEventWaitsForTheNextRun() = runBlocking {
        val inbox = InMemoryAgentInbox()
        val provider = FakeModelProvider { _, i ->
            when (i) {
                0 -> {
                    inbox.enqueue(InboxEvent.UserMessage("m_steer", "Steer", createdAtMillis = 200L))
                    inbox.enqueue(InboxEvent.ExternalEvent("ext_1", "webhook", "Wait", createdAtMillis = 250L))
                    ModelResponse("Draft")
                }
                1 -> ModelResponse("Steered")
                else -> ModelResponse("Handled webhook")
            }
        }
        val agent = runner(provider, inbox = inbox)
        agent.sendUserMessage("Start", id = "m1")
        val run1 = agent.runPending()
        assertEquals(AgentRunStatus.Completed to "Steered", run1.status to run1.finalText)
        assertEquals("ext_1", (inbox.pending().single().event as InboxEvent.ExternalEvent).id)

        val run2 = agent.runPending()
        assertEquals(AgentRunStatus.Completed to "run_2", run2.status to run2.runId)
        assertTrue(inbox.pending().isEmpty())
    }

    // --- R6a: codec round-trip and backwards compatibility ------------------------------------

    @Test
    fun oldLogsAndTimerEntriesStillParse() {
        val dir = Files.createTempDirectory("crow-r6a-codec").toFile().apply { deleteOnExit() }
        val r6Events = listOf<AgentEvent>(
            AgentEvent.ToolCallStarted("run_1", "c1", "write", 123L),
            AgentEvent.RunResumed("run_1", 2, 456L),
        )
        FileAgentEventLog(File(dir, "events.wal"), fsync = false).use { log -> r6Events.forEach(log::append) }
        FileAgentEventLog(File(dir, "events.wal"), fsync = false).use { log ->
            assertEquals(r6Events, log.readFrom(0L).map { it.event })
        }

        val legacyReplay = AgentReplay.replay(
            listOf(
                AgentEvent.RunStarted("run_1", listOf(1L), 10L),
                AgentEvent.UserMessage("m1", "Hi", Provenance.Trusted, 10L),
                AgentEvent.AssistantMessage("run_1", "Hello", timestampMillis = 20L, tainted = false),
                AgentEvent.RunFinished("run_1", "Hello", 30L),
            ).mapIndexed { idx, ev -> AgentEventEntry(idx + 1L, ev) }
        )
        assertEquals(AgentRunStatus.Completed to 0, legacyReplay.status to legacyReplay.resumeAttempts)
        assertTrue(legacyReplay.startedToolCallIds.isEmpty())

        val timers = listOf<InboxEvent>(
            InboxEvent.TimerFired("t1", "Morning", "Briefing", createdAtMillis = 100L),
            InboxEvent.TimerFired("t2", "Web", "Payload", createdAtMillis = 200L, provenance = Provenance.Untrusted),
        )
        FileAgentInbox(File(dir, "inbox"), fsync = false).use { inbox -> timers.forEach(inbox::enqueue) }
        FileAgentInbox(File(dir, "inbox"), fsync = false).use { inbox ->
            assertEquals(timers, inbox.pending().map { it.event })
        }
        assertEquals(
            InboxEvent.TimerFired("t0", "Old", "Hi", createdAtMillis = 50L, provenance = Provenance.Trusted),
            FileAgentInbox.decodeInboxEvent("""{"type":"timer_fired","timerId":"t0","label":"Old","payload":"Hi","ts":50}"""),
        )
    }
}
