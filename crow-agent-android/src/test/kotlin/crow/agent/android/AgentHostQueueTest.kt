package crow.agent.android

import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.AgentRunStatus
import crow.agent.AgentTool
import crow.agent.AgentToolRegistry
import crow.agent.FakeModelProvider
import crow.agent.FileAgentEventLog
import crow.agent.InboxEvent
import crow.agent.ModelProvider
import crow.agent.ModelRequest
import crow.agent.ModelResponse
import crow.agent.ModelStreamEvent
import crow.agent.ModelToolCall
import crow.agent.Provenance
import crow.agent.TestAgentClock
import crow.agent.ToolCallContext
import crow.agent.ToolExecutionResult
import crow.agent.ToolRisk
import crow.runtime.TestProcessHost
import crow.schema.Schemas
import crow.signals.SignalInspection
import crow.signals.flush
import crow.signals.subscriberCount
import crow.system.power
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Deterministic tests verifying the moved `RAVEN-R5C.md` §7 per-agent serial queue semantics and
 * lifecycle guarantees in [AgentHost] (`RAVEN-R6.md` §1).
 */
class AgentHostQueueTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    private fun createDirectory(
        root: File = tempDir("agent-host-queue"),
        vararg names: String = arrayOf("Huginn"),
    ): Pair<AgentDirectory, List<AgentProfile>> {
        val dir = AgentDirectory(root)
        val profiles =
            names.mapIndexed { idx, name ->
                dir.create(
                    AgentProfile(
                        id = "",
                        identity = AgentIdentity(name = name, avatar = "🐦‍⬛", color = 0),
                        primary = idx == 0,
                    )
                )
            }
        return dir to profiles
    }

    /** A blocking provider turn that only exits when [release] completes (like a blocked socket). */
    private class Gate {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        suspend fun hold(reply: String = "late"): ModelResponse {
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            return ModelResponse(text = reply)
        }
    }

    /** Controlled dispatcher wrapping [Dispatchers.IO] that holds dispatched tasks until [open]. */
    private class HeldDispatcher : CoroutineDispatcher() {
        @Volatile var held: Boolean = false
        private val waiting = ConcurrentLinkedQueue<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (held) waiting += block else Dispatchers.IO.dispatch(context, block)
        }

        fun open() {
            held = false
            while (true) {
                val next = waiting.poll() ?: break
                Dispatchers.IO.dispatch(EmptyCoroutineContext, next)
            }
        }
    }

    private fun awaitCondition(
        timeoutMs: Long = 10_000L,
        message: () -> String = { "Condition not met within ${timeoutMs}ms" },
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            flush()
            if (predicate()) return
            check(System.currentTimeMillis() < deadline, message)
            Thread.sleep(2)
        }
    }

    private fun drainBriefly() = repeat(25) {
        flush()
        Thread.sleep(2)
    }

    private fun readEvents(dir: AgentDirectory, agentId: String): List<AgentEvent> {
        val file = File(dir.home(agentId).root, "events.wal")
        if (!file.isFile) return emptyList()
        return FileAgentEventLog(file, fsync = false).use { log -> log.readFrom(0L).map { it.event } }
    }

    private fun dummyTool(
        name: String = "note",
        risk: ToolRisk = ToolRisk.ReadOnly,
        requiresApproval: Boolean = risk == ToolRisk.Destructive,
        onExecute: suspend (String, ToolCallContext) -> ToolExecutionResult = { value, _ ->
            ToolExecutionResult("ok:$value", provenance = Provenance.Trusted)
        },
    ): AgentTool<String> =
        object : AgentTool<String> {
            override val name: String = name
            override val description: String = "Test tool $name"
            override val parameters =
                Schemas.objectOf<String> {
                    field("v", { it }, Schemas.string())
                    construct { m -> m["v"] as String }
                }
            override val risk: ToolRisk = risk
            override val requiresApproval: Boolean = requiresApproval

            override suspend fun execute(
                args: String,
                context: ToolCallContext,
            ): ToolExecutionResult = onExecute(args, context)
        }

    // --- serial per-agent & concurrent across agents ----------------------------------------------

    @Test
    fun rapidStartAndStopOnOneAgentNeverInterleavesTheLog() {
        TestProcessHost().use { process ->
            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            val tool = dummyTool("echo")
            val provider =
                FakeModelProvider { req, idx ->
                    val calls = req.messages.flatMap { it.toolCalls }.map { it.id }.toSet()
                    val answered = req.messages.mapNotNull { it.toolCallId }.toSet()
                    check(calls == answered) { "Unanswered tool calls in request $idx: $calls vs $answered" }
                    delay(2)
                    if (idx % 2 == 0) {
                        ModelResponse("", toolCalls = listOf(ModelToolCall("c$idx", "echo", """{"v":"$idx"}""")))
                    } else {
                        ModelResponse("ok $idx")
                    }
                }
            val settled = ConcurrentLinkedQueue<AgentRunStatus>()
            val errors = ConcurrentLinkedQueue<Throwable>()

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = {
                        AgentRuntimeConfig(
                            model = "test/m",
                            provider = provider,
                            tools = AgentToolRegistry(listOf(tool)),
                        )
                    },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
                .use { host ->
                    host.onRunEvent { _, ev ->
                        when (ev) {
                            is AgentHostEvent.RunSettled -> settled += ev.result.status
                            is AgentHostEvent.Error -> errors += ev.error
                            else -> Unit
                        }
                    }
                    repeat(15) { i ->
                        host.enqueue(
                            id,
                            InboxEvent.UserMessage("u$i", "message $i", createdAtMillis = i.toLong()),
                        )
                        if (i % 3 != 0) Thread.sleep((i % 4).toLong())
                        host.stop(id)
                    }
                    val beforeFinal = settled.size
                    host.enqueue(
                        id,
                        InboxEvent.UserMessage("final", "finish up", createdAtMillis = 100L),
                    )
                    awaitCondition {
                        host.observe(id).peek()?.status == AgentRunStatus.Completed &&
                            settled.size > beforeFinal
                    }
                    assertTrue(errors.isEmpty(), "Unexpected host errors: $errors")
                    assertFalse(AgentRunStatus.Failed in settled, "No run should fail: $settled")
                }
        }
    }

    @Test
    fun differentAgentsRunConcurrentlyWithoutBlockingEachOther() {
        TestProcessHost().use { process ->
            val (dir, profiles) = createDirectory(names = arrayOf("Huginn", "Muninn"))
            val huginn = profiles[0].id
            val muninn = profiles[1].id
            val gate = Gate()

            val huginnProvider = FakeModelProvider { _, _ -> gate.hold("huginn done") }
            val muninnProvider = FakeModelProvider(listOf(ModelResponse("muninn fast")))

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { agentId ->
                        AgentRuntimeConfig(
                            model = "test/m",
                            provider = if (agentId == huginn) huginnProvider else muninnProvider,
                        )
                    },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
                .use { host ->
                    host.enqueue(huginn, InboxEvent.UserMessage("h1", "slow", createdAtMillis = 1L))
                    awaitCondition { gate.entered.isCompleted }

                    // Muninn runs and completes while Huginn is still blocked at the gate.
                    host.enqueue(muninn, InboxEvent.UserMessage("m1", "fast", createdAtMillis = 2L))
                    awaitCondition { host.observe(muninn).peek()?.status == AgentRunStatus.Completed }
                    assertEquals("muninn fast", host.observe(muninn).peek()?.streamingText)
                    assertEquals(AgentRunStatus.Running, host.observe(huginn).peek()?.status)

                    gate.release.complete(Unit)
                    awaitCondition { host.observe(huginn).peek()?.status == AgentRunStatus.Completed }
                    assertEquals("huginn done", host.observe(huginn).peek()?.streamingText)
                }
        }
    }

    // --- Stop & ATOMIC queue ordering -------------------------------------------------------------

    @Test
    fun stoppedRunFinishesLastWritesBeforeNextRunTouchesLog() {
        TestProcessHost().use { process ->
            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            val gate = Gate()
            val provider =
                FakeModelProvider { _, idx ->
                    if (idx == 0) gate.hold("late") else ModelResponse("second")
                }

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
                .use { host ->
                    host.enqueue(id, InboxEvent.UserMessage("u1", "one", createdAtMillis = 1L))
                    awaitCondition { gate.entered.isCompleted }

                    host.stop(id)
                    host.enqueue(id, InboxEvent.UserMessage("u2", "two", createdAtMillis = 2L))
                    drainBriefly()
                    assertEquals(
                        1,
                        provider.recordedRequests.size,
                        "Next run must wait until stopped run finishes its last writes",
                    )

                    gate.release.complete(Unit)
                    awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed }
                    assertEquals("second", host.observe(id).peek()?.streamingText)
                    val lastRequestText =
                        provider.recordedRequests.last().messages.joinToString("\n") { it.content }
                    assertFalse("late" in lastRequestText, "Stopped run's late response must not land")
                }
        }
    }

    @Test
    fun turnStoppedBeforeIoStartsStillWaitsForPreviousTurn() {
        TestProcessHost().use { process ->
            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            val io = HeldDispatcher()
            val gate = Gate()
            val provider =
                FakeModelProvider { _, idx ->
                    if (idx == 0) gate.hold("late") else ModelResponse("reply $idx")
                }

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = io,
                )
                .use { host ->
                    host.enqueue(id, InboxEvent.UserMessage("u1", "one", createdAtMillis = 1L))
                    awaitCondition { gate.entered.isCompleted }

                    host.stop(id)
                    io.held = true
                    host.enqueue(id, InboxEvent.UserMessage("u2", "two", createdAtMillis = 2L))
                    // Stopped before io ever starts Run 2 (exercises CoroutineStart.ATOMIC).
                    host.stop(id)
                    host.enqueue(id, InboxEvent.UserMessage("u3", "three", createdAtMillis = 3L))
                    io.open()
                    drainBriefly()
                    assertEquals(
                        1,
                        provider.recordedRequests.size,
                        "Run 3 ran while stopped Run 1 still owned the log",
                    )

                    gate.release.complete(Unit)
                    awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed }
                    assertEquals("reply 1", host.observe(id).peek()?.streamingText)
                }
        }
    }

    @Test
    fun turnStoppedWhileWaitingKeepsItsPlaceInQueue() {
        TestProcessHost().use { process ->
            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            val gate = Gate()
            val provider =
                FakeModelProvider { _, idx ->
                    if (idx == 0) gate.hold("late") else ModelResponse("reply $idx")
                }

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
                .use { host ->
                    host.enqueue(id, InboxEvent.UserMessage("u1", "one", createdAtMillis = 1L))
                    awaitCondition { gate.entered.isCompleted }

                    host.stop(id)
                    host.enqueue(id, InboxEvent.UserMessage("u2", "two", createdAtMillis = 2L))
                    host.stop(id)
                    host.enqueue(id, InboxEvent.UserMessage("u3", "three", createdAtMillis = 3L))
                    drainBriefly()
                    assertEquals(1, provider.recordedRequests.size)

                    gate.release.complete(Unit)
                    awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed }
                    assertEquals("reply 1", host.observe(id).peek()?.streamingText)
                }
        }
    }

    @Test
    fun stopNeverPerformsDiskIoOnCallerThreadEvenWhenPausedForApproval() {
        TestProcessHost().use { process ->
            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            val io = HeldDispatcher()
            val dangerous = dummyTool("rm_file", risk = ToolRisk.Destructive, requiresApproval = true)
            val provider =
                FakeModelProvider(
                    listOf(
                        ModelResponse("", toolCalls = listOf(ModelToolCall("c1", "rm_file", """{"v":"x"}""")))
                    )
                )

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = {
                        AgentRuntimeConfig(
                            model = "test/m",
                            provider = provider,
                            tools = AgentToolRegistry(listOf(dangerous)),
                        )
                    },
                    scope = process.owner.coroutineScope,
                    io = io,
                )
                .use { host ->
                    host.enqueue(id, InboxEvent.UserMessage("u1", "delete it", createdAtMillis = 1L))
                    awaitCondition {
                        host.observe(id).peek()?.status == AgentRunStatus.WaitingForApproval
                    }

                    // Hold IO so any disk write during stop() would have to come from the caller thread.
                    io.held = true
                    host.stop(id)
                    val eventsBeforeIo = readEvents(dir, id)
                    assertFalse(
                        eventsBeforeIo.last() is AgentEvent.RunStopped,
                        "stop() must not write RunStopped synchronously on the caller thread",
                    )

                    io.open()
                    awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Stopped }
                    val eventsAfterIo = readEvents(dir, id)
                    assertTrue(
                        eventsAfterIo.last() is AgentEvent.RunStopped,
                        "Expected RunStopped after io drained: ${eventsAfterIo.last()}",
                    )
                }
        }
    }

    @Test
    fun startFreshAndImmediateMessageKeepStrictOrder() {
        TestProcessHost().use { process ->
            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            val gate = Gate()
            val provider =
                FakeModelProvider { _, idx ->
                    if (idx == 0) gate.hold("late") else ModelResponse("fresh")
                }

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
                .use { host ->
                    host.enqueue(id, InboxEvent.UserMessage("u1", "swordfish", createdAtMillis = 1L))
                    awaitCondition { gate.entered.isCompleted }

                    host.startFresh(id)
                    host.enqueue(id, InboxEvent.UserMessage("u2", "two", createdAtMillis = 2L))
                    gate.release.complete(Unit)

                    awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed }
                    assertEquals("fresh", host.observe(id).peek()?.streamingText)
                    val lastReq =
                        provider.recordedRequests.last().messages.joinToString("\n") { it.content }
                    assertFalse("swordfish" in lastReq, "Start fresh must precede the next message")
                    assertTrue("two" in lastReq)
                }
        }
    }

    // --- forget, close, and closed-slot rejection -------------------------------------------------

    @Test
    fun forgetDrainsClosesThenCallsCallbackEvenIfHostClosesMeanwhile() {
        val process = TestProcessHost()
        val (dir, profiles) = createDirectory(names = arrayOf("Huginn", "Muninn"))
        val other = profiles[1].id
        val gate = Gate()
        val provider = FakeModelProvider { _, _ -> gate.hold() }

        val host =
            AgentHost(
                process = process,
                directory = dir,
                factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
            )

        host.enqueue(other, InboxEvent.UserMessage("u1", "hello", createdAtMillis = 1L))
        awaitCondition { gate.entered.isCompleted }

        val callbackRan = AtomicBoolean(false)
        val callbackLatch = CountDownLatch(1)
        val homeDir = dir.home(other).root
        assertTrue(homeDir.exists())

        host.forget(other) {
            dir.delete(other)
            callbackRan.set(true)
            callbackLatch.countDown()
        }

        // While the stopped run is still draining, the slot rejects new work and then() has not run.
        drainBriefly()
        assertFalse(callbackRan.get(), "forget callback ran before the active run drained")
        assertTrue(homeDir.exists(), "Agent folder deleted while run still held the log")
        assertFailsWith<IllegalStateException> {
            host.enqueue(other, InboxEvent.UserMessage("u2", "rejected", createdAtMillis = 2L))
        }
        assertFailsWith<IllegalStateException> { host.wake(other) }
        assertFailsWith<IllegalStateException> { host.startFresh(other) }

        // Close the host and dispose the process scope while forget is still draining.
        host.close()
        process.close()

        // Unblock the stopped run: forget's NonCancellable+io continuation must still close and run then().
        gate.release.complete(Unit)
        assertTrue(callbackLatch.await(10, TimeUnit.SECONDS), "forget callback never ran after close")
        assertFalse(homeDir.exists(), "Agent folder was not deleted after drain + close")
    }

    @Test
    fun closedHostAndClosedSlotRejectWork() {
        TestProcessHost().use { process ->
            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            val provider = FakeModelProvider(listOf(ModelResponse("hi")))

            val host =
                AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
            host.close()
            // Second close is an idempotent no-op.
            host.close()

            assertFailsWith<IllegalStateException> {
                host.enqueue(id, InboxEvent.UserMessage("u1", "after close", createdAtMillis = 1L))
            }
            assertFailsWith<IllegalStateException> { host.wake(id) }
            assertFailsWith<IllegalStateException> { host.startFresh(id) }
            assertTrue(provider.recordedRequests.isEmpty())

            // Directly verify AgentSlot rejects log/inbox access after close().
            val slot = AgentSlot(id, dir.home(id).root, fsync = false)
            slot.close()
            assertTrue(slot.closed)
            assertFailsWith<IllegalStateException> { slot.events() }
            assertFailsWith<IllegalStateException> { slot.inbox() }
        }
    }

    @Test
    fun closingHostAfterStopWaitsForRunStoppedBeforeClosingLog() {
        TestProcessHost().use { process ->
            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            val gate = Gate()
            val provider = FakeModelProvider { _, _ -> gate.hold() }

            val host =
                AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )

            host.enqueue(id, InboxEvent.UserMessage("u1", "one", createdAtMillis = 1L))
            awaitCondition { gate.entered.isCompleted }

            host.stop(id)
            host.close()
            gate.release.complete(Unit)

            awaitCondition { readEvents(dir, id).lastOrNull() is AgentEvent.RunStopped }
        }
    }

    // --- mid-run steering, observation, reactive cleanup, error isolation -------------------------

    @Test
    fun midRunEnqueueSteersActiveRunWithoutOpeningASecondRun() {
        TestProcessHost().use { process ->
            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            val toolEntered = CompletableDeferred<Unit>()
            val toolRelease = CompletableDeferred<Unit>()
            val stepTool =
                dummyTool("step") { _, _ ->
                    toolEntered.complete(Unit)
                    toolRelease.await()
                    ToolExecutionResult("step-done", provenance = Provenance.Trusted)
                }

            val provider =
                FakeModelProvider { req, idx ->
                    when (idx) {
                        0 -> ModelResponse("", toolCalls = listOf(ModelToolCall("c1", "step", """{"v":"1"}""")))
                        else -> {
                            val sawSteer = req.messages.any { it.content == "make it brief" }
                            ModelResponse(if (sawSteer) "brief answer" else "missed steer")
                        }
                    }
                }
            val startedRuns = ConcurrentLinkedQueue<String>()

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = {
                        AgentRuntimeConfig(
                            model = "test/m",
                            provider = provider,
                            tools = AgentToolRegistry(listOf(stepTool)),
                        )
                    },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
                .use { host ->
                    host.onRunEvent { _, ev ->
                        if (ev is AgentHostEvent.RunStarted) startedRuns += ev.runId
                    }
                    host.enqueue(id, InboxEvent.UserMessage("u1", "start", createdAtMillis = 1L))
                    awaitCondition { toolEntered.isCompleted }

                    // Steer while tool is executing: lands on inboxTail immediately and is absorbed
                    // at AgentRunner's safe point before the second model turn.
                    host.enqueue(id, InboxEvent.UserMessage("u2", "make it brief", createdAtMillis = 2L))
                    // Give inboxTail a moment to persist before releasing the tool.
                    drainBriefly()
                    toolRelease.complete(Unit)

                    awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed }
                    drainBriefly()
                    assertEquals("brief answer", host.observe(id).peek()?.streamingText)
                    assertEquals(listOf("run_1"), startedRuns.toList())
                }
        }
    }

    @Test
    fun aWakeTurnThatStartsBeforeLaunchReturnsStillRuns() {
        // Unconfined io starts the turn inside launch(), before launch returns: the same order a
        // busy Dispatchers.IO thread can produce. The turn must already have its ActiveRun.
        TestProcessHost().use { process ->
            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            val provider = FakeModelProvider(listOf(ModelResponse("ran")))
            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.Unconfined,
                )
                .use { host ->
                    val errors = ConcurrentLinkedQueue<Throwable>()
                    host.onRunEvent { _, ev -> if (ev is AgentHostEvent.Error) errors += ev.error }
                    host.enqueue(id, InboxEvent.UserMessage("u1", "go", createdAtMillis = 1L))
                    awaitCondition(message = { "errors=$errors" }) {
                        host.observe(id).peek()?.status == AgentRunStatus.Completed
                    }
                    assertEquals("ran", host.observe(id).peek()?.streamingText)
                    assertTrue(errors.isEmpty(), "$errors")
                }
        }
    }

    @Test
    fun stopMidStreamKeepsWhatWasAlreadyShownInRunStopped() {
        TestProcessHost().use { process ->
            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            val streamed = CompletableDeferred<Unit>()
            val provider =
                object : ModelProvider {
                    override val providerId = "stream"
                    override val endpoint = "test://stream"

                    override fun formatWirePayload(request: ModelRequest): String =
                        """{"model":"${request.model}","messages":${request.messages.size}}"""

                    override suspend fun complete(
                        request: ModelRequest,
                        onStream: ((ModelStreamEvent) -> Unit)?,
                    ): ModelResponse {
                        onStream?.invoke(ModelStreamEvent.TextDelta("Half an answer"))
                        streamed.complete(Unit)
                        awaitCancellation()
                    }
                }
            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
                .use { host ->
                    host.enqueue(id, InboxEvent.UserMessage("u1", "go", createdAtMillis = 1L))
                    awaitCondition { streamed.isCompleted }

                    host.stop(id)
                    awaitCondition { readEvents(dir, id).any { it is AgentEvent.RunStopped } }

                    // The runner's own stop records the text the person already saw; a bare cancel
                    // would leave the run for the host to close with nothing.
                    val stopped = readEvents(dir, id).filterIsInstance<AgentEvent.RunStopped>()
                    assertEquals(listOf("Half an answer"), stopped.map { it.partialText })
                }
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun observeTracksStreamingAndToolCallsAndCloseDisposesPowerSubscriber() {
        TestProcessHost().use { process ->
            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            val tool = dummyTool("lookup")
            val streamingProvider =
                object : ModelProvider {
                    override val providerId = "stream"
                    override val endpoint = "test://stream"
                    private val turn = AtomicInteger(0)

                    override fun formatWirePayload(request: ModelRequest): String =
                        """{"model":"${request.model}","messages":${request.messages.size}}"""

                    override suspend fun complete(
                        request: ModelRequest,
                        onStream: ((ModelStreamEvent) -> Unit)?,
                    ): ModelResponse =
                        if (turn.getAndIncrement() == 0) {
                            val response =
                                ModelResponse(
                                    text = "Checking.",
                                    reasoning = "thinking ",
                                    toolCalls = listOf(ModelToolCall("c1", "lookup", """{"v":"tea"}""")),
                                )
                            onStream?.invoke(ModelStreamEvent.ReasoningDelta("thinking "))
                            onStream?.invoke(ModelStreamEvent.TextDelta("Checking."))
                            onStream?.invoke(ModelStreamEvent.Completed(response))
                            response
                        } else {
                            val response = ModelResponse(text = "Found tea.")
                            onStream?.invoke(ModelStreamEvent.TextDelta("Found tea."))
                            onStream?.invoke(ModelStreamEvent.Completed(response))
                            response
                        }
                }

            val host =
                AgentHost(
                    process = process,
                    directory = dir,
                    factory = {
                        AgentRuntimeConfig(
                            model = "test/m",
                            provider = streamingProvider,
                            tools = AgentToolRegistry(listOf(tool)),
                        )
                    },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                    clock = TestAgentClock(initialMillis = 1000L),
                )
            flush()
            assertEquals(1, subscriberCount(process.power.thermalStatus))

            val events = ArrayList<AgentHostEvent>()
            val unsubscribe = host.onRunEvent { _, ev -> events += ev }

            assertNull(host.observe(id).peek())
            host.enqueue(id, InboxEvent.UserMessage("u1", "Find tea", createdAtMillis = 1000L))
            awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed }

            val live = assertNotNull(host.observe(id).peek())
            assertEquals("run_1", live.runId)
            assertEquals("Checking.\n\nFound tea.", live.streamingText)
            assertEquals("thinking ", live.streamingReasoning)
            assertEquals(
                listOf(AgentToolCallState("c1", "lookup", """{"v":"tea"}""", AgentToolCallStatus.Done)),
                live.toolCalls,
            )
            assertTrue(events.any { it is AgentHostEvent.RunStarted && !it.resumed })
            assertTrue(events.any { it is AgentHostEvent.Stream })
            assertTrue(events.any { it is AgentHostEvent.Logged })
            assertTrue(events.any { it is AgentHostEvent.RunSettled })

            unsubscribe()
            host.close()
            flush()
            assertEquals(0, subscriberCount(process.power.thermalStatus))
        }
    }

    @Test
    fun brokenLogEmitsErrorEventWithoutCrashingHost() {
        TestProcessHost().use { process ->
            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            // Turn events.wal into a directory so opening FileAgentEventLog fails.
            File(dir.home(id).root, "events.wal").mkdirs()

            val errorRef = AtomicReference<Throwable?>()
            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = FakeModelProvider()) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
                .use { host ->
                    host.onRunEvent { _, ev ->
                        if (ev is AgentHostEvent.Error) errorRef.set(ev.error)
                    }
                    host.enqueue(id, InboxEvent.UserMessage("u1", "hi", createdAtMillis = 1L))
                    awaitCondition { errorRef.get() != null }
                    assertNotNull(errorRef.get())
                }
        }
    }
}
