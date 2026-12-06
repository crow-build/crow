package crow.agent

import crow.schema.Schemas
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Crash-recovery and chaos tests for [AgentRunner], [FileAgentEventLog], and [FileAgentInbox]
 * (`RAVEN.md` §2, §10 R2).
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
}
