package crow.agent

import crow.schema.Schemas
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** What the model sees (a window of recent exchanges) and the person's Stop (`RAVEN-R5C.md`). */
class AgentWindowAndStopTest {
    private fun runner(
        provider: ModelProvider,
        log: AgentEventLog = InMemoryAgentEventLog(),
        inbox: AgentInbox = InMemoryAgentInbox(),
        tools: AgentToolRegistry = AgentToolRegistry(),
        contextExchanges: Int = AgentRunner.DEFAULT_CONTEXT_EXCHANGES,
    ) =
        AgentRunner(
            agentId = "huginn",
            model = "test/model",
            systemPrompt = "You are Huginn.",
            provider = provider,
            tools = tools,
            eventLog = log,
            inbox = inbox,
            clock = TestAgentClock(),
            contextExchanges = contextExchanges,
        )

    /** A tool that always asks the person first. */
    private val askingTool =
        object : AgentTool<Unit> {
            override val name = "post"
            override val description = "Posts something"
            override val parameters = Schemas.objectOf<Unit> { construct {} }
            override val risk = ToolRisk.Destructive

            override suspend fun execute(args: Unit, context: ToolCallContext) =
                ToolExecutionResult("posted", provenance = Provenance.Trusted)
        }

    // --- the window ---------------------------------------------------------------------------

    @Test
    fun theWindowKeepsWholeRecentExchangesProperty() {
        val random = Random(7)
        fun size(m: ModelMessage) = m.content.length + m.toolCalls.sumOf { it.argumentsJson.length + it.name.length }
        fun exchangeStarts(list: List<ModelMessage>) =
            list.indices.filter { list[it].role == ModelRole.User && list.getOrNull(it - 1)?.role != ModelRole.User }
        repeat(1000) { seed ->
            val messages = ArrayList<ModelMessage>()
            var call = 0
            // A log may start mid-run, before any incoming message.
            if (random.nextInt(4) == 0) messages += ModelMessage(ModelRole.Assistant, "earlier")
            repeat(random.nextInt(0, 30)) {
                // Sometimes several incoming messages land together (one exchange).
                repeat(random.nextInt(1, 4)) { messages += ModelMessage(ModelRole.User, "u".repeat(random.nextInt(1, 40))) }
                repeat(random.nextInt(0, 4)) {
                    val id = "c${call++}"
                    messages +=
                        ModelMessage(ModelRole.Assistant, "", toolCalls = listOf(ModelToolCall(id, "t", "{}")))
                    messages += ModelMessage(ModelRole.Tool, "r".repeat(random.nextInt(1, 60)), toolCallId = id, toolName = "t")
                }
                if (random.nextBoolean()) messages += ModelMessage(ModelRole.Assistant, "a".repeat(random.nextInt(1, 40)))
            }
            val n = random.nextInt(1, 8)
            val maxChars = if (random.nextBoolean()) Int.MAX_VALUE else random.nextInt(1, 400)
            val window = AgentReplay.window(messages, n, maxChars)
            assertEquals(messages.takeLast(window.size), window, "seed $seed: not the latest")
            val all = exchangeStarts(messages)
            val kept = exchangeStarts(window)
            if (all.isEmpty()) assertEquals(messages, window, "seed $seed")
            else {
                // Starts on a whole exchange, never mid-burst.
                assertEquals(messages.size - window.size, all.first { it >= messages.size - window.size }, "seed $seed: mid-exchange")
                // The latest exchange is always there.
                assertTrue(kept.isNotEmpty(), "seed $seed: the latest exchange was dropped")
                assertTrue(kept.size <= n, "seed $seed: too many exchanges")
                // Within the size cap, unless only the latest exchange is left.
                val chars = window.sumOf(::size)
                assertTrue(kept.size == 1 || chars <= maxChars, "seed $seed: over the cap")
                // Maximal: one more exchange would break the count or the cap.
                if (kept.size < all.size) {
                    val next = all[all.size - kept.size - 1]
                    val bigger = messages.subList(next, messages.size)
                    assertTrue(kept.size == n || bigger.sumOf(::size) > maxChars, "seed $seed: dropped one that fit")
                }
            }
            // Every tool result's call is in the window too.
            val calls = window.flatMap { m -> m.toolCalls.map { it.id } }.toSet()
            assertTrue(window.filter { it.role == ModelRole.Tool }.all { it.toolCallId in calls }, "seed $seed")
        }
    }

    @Test
    fun requestsCarryOnlyTheLatestExchanges() = runBlocking {
        val provider = FakeModelProvider(handler = { _, i -> ModelResponse(text = "reply $i") })
        val agent = runner(provider, contextExchanges = 2)
        for (text in listOf("one", "two", "three")) {
            agent.sendUserMessage(text)
            agent.runPending()
        }
        val sent = provider.recordedRequests.last().messages
        assertEquals(listOf("You are Huginn.", "two", "reply 1", "three"), sent.map { it.content })
        // The log still has everything.
        assertEquals(6, agent.replayState().messages.size)
    }

    // --- Stop ---------------------------------------------------------------------------------

    @Test
    fun stopEndsTheRunKeepsWhatStreamedAndNeverResumes() = runBlocking {
        val log = InMemoryAgentEventLog()
        val inbox = InMemoryAgentInbox()
        val streaming = CompletableDeferred<Unit>()
        val stalls =
            object : ModelProvider {
                override val providerId = "stall"
                override val endpoint = "fake://stall"

                override fun formatWirePayload(request: ModelRequest): String =
                    OpenRouterProvider.buildRequestJson(request, stream = true)

                override suspend fun complete(
                    request: ModelRequest,
                    onStream: ((ModelStreamEvent) -> Unit)?,
                ): ModelResponse {
                    onStream?.invoke(ModelStreamEvent.TextDelta("Half a tho"))
                    streaming.complete(Unit)
                    awaitCancellation()
                }
            }
        val agent = runner(stalls, log, inbox)
        agent.sendUserMessage("Think hard")
        val run = launch { agent.runPending() }
        streaming.await()
        agent.stop()
        run.join()

        val last = log.readFrom(0).last().event
        assertEquals(AgentEvent.RunStopped("run_1", "Half a tho", (last as AgentEvent.RunStopped).timestampMillis), last)
        assertEquals(AgentRunStatus.Stopped, agent.status)

        // A new runner over the same log (a restart) doesn't resume it.
        val provider = FakeModelProvider(listOf(ModelResponse(text = "Fresh answer")))
        val restarted = runner(provider, log, inbox)
        assertEquals(AgentRunStatus.Stopped, restarted.replayState().status)
        assertEquals(AgentRunStatus.Stopped, restarted.runPending().status)
        assertTrue(provider.recordedRequests.isEmpty(), "a stopped run resumed")

        // The next message starts a new run that sees what was said before the stop.
        restarted.sendUserMessage("Go on", id = "msg_after_stop")
        val next = restarted.runPending()
        assertEquals(AgentRunStatus.Completed, next.status)
        assertEquals("run_2", next.runId)
        val sent = provider.recordedRequests.single().messages.map { it.role to it.content }
        assertEquals(
            listOf(
                ModelRole.System to "You are Huginn.",
                ModelRole.User to "Think hard",
                ModelRole.Assistant to "Half a tho",
                ModelRole.User to "Go on",
            ),
            sent,
        )
    }

    @Test
    fun aStopRequestedFromAnotherThreadEndsTheWakeUpOnItsOwn() = runBlocking {
        val log = InMemoryAgentEventLog()
        val streaming = CompletableDeferred<Unit>()
        val stalls =
            object : ModelProvider {
                override val providerId = "stall"
                override val endpoint = "fake://stall"

                override fun formatWirePayload(request: ModelRequest): String =
                    OpenRouterProvider.buildRequestJson(request, stream = true)

                override suspend fun complete(
                    request: ModelRequest,
                    onStream: ((ModelStreamEvent) -> Unit)?,
                ): ModelResponse {
                    onStream?.invoke(ModelStreamEvent.TextDelta("Half a tho"))
                    streaming.complete(Unit)
                    awaitCancellation()
                }
            }
        val agent = runner(stalls, log)
        agent.sendUserMessage("Think hard")
        val run = launch(Dispatchers.Default) { agent.runPending() }
        streaming.await()
        val requester = Thread { agent.requestStop() }.apply { start() }
        requester.join()
        // A request that doesn't reach the wake-up leaves it waiting forever.
        withTimeout(10_000) { run.join() }
        val last = log.readFrom(0).last().event
        assertEquals("Half a tho", (last as AgentEvent.RunStopped).partialText)
        assertEquals(AgentRunStatus.Stopped, agent.status)
    }

    @Test
    fun aStopRequestedBetweenWakeUpsEndsTheOpenRunOnTheNext() = runBlocking {
        val log = InMemoryAgentEventLog()
        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse(text = "", toolCalls = listOf(ModelToolCall("call_1", "post", "{}"))),
                    ModelResponse(text = "", toolCalls = listOf(ModelToolCall("call_2", "post", "{}"))),
                    ModelResponse(text = "Okay."),
                    ModelResponse(text = "Hello again."),
                )
            )
        val agent = runner(provider, log, tools = AgentToolRegistry(listOf(askingTool)))
        agent.sendUserMessage("Post it")
        assertEquals(AgentRunStatus.WaitingForApproval, agent.runPending().status)
        val before = log.readFrom(0).size
        agent.requestStop()
        assertEquals(before, log.readFrom(0).size, "a requested Stop wrote to the log")
        assertEquals(AgentRunStatus.Stopped, agent.runPending().status)
        assertTrue(log.readFrom(0).last().event is AgentEvent.RunStopped)

        // A request that lands as a wake-up starts takes nothing from the inbox: an answer to the
        // stopped run is never logged, and a message waiting with it starts the next run.
        agent.sendUserMessage("Post it again")
        assertEquals(AgentRunStatus.WaitingForApproval, agent.runPending().status)
        val paused = checkNotNull(agent.replayState().pendingApproval)
        agent.submitApproval(paused.approvalId, approved = true)
        agent.sendUserMessage("Never mind", id = "msg_never_mind")
        agent.requestStop()
        assertEquals(AgentRunStatus.Stopped, agent.runPending().status)
        assertTrue(log.readFrom(0).none { it.event is AgentEvent.ApprovalResolved })
        assertEquals("run_3", agent.runPending().runId)
        assertTrue(provider.recordedRequests.last().messages.any { it.content == "Never mind" })

        // With no run open, a request is spent on nothing: the next message runs.
        agent.requestStop()
        agent.sendUserMessage("Hi")
        assertEquals(AgentRunStatus.Completed, agent.runPending().status)
    }

    @Test
    fun stoppingARunPausedForApprovalAnswersItsCall() = runBlocking {
        val log = InMemoryAgentEventLog()
        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse(text = "", toolCalls = listOf(ModelToolCall("call_1", "post", "{}"))),
                    ModelResponse(text = "OK, I won't."),
                )
            )
        val agent = runner(provider, log, tools = AgentToolRegistry(listOf(askingTool)))
        agent.sendUserMessage("Post it")
        val paused = agent.runPending()
        assertEquals(AgentRunStatus.WaitingForApproval, paused.status)
        agent.stop()
        assertEquals(AgentRunStatus.Stopped, agent.status)
        assertTrue(log.readFrom(0).last().event is AgentEvent.RunStopped)

        // A late approval does nothing: no new run, no model call, and the call never runs.
        agent.submitApproval(paused.pendingApproval!!.approvalId, approved = true)
        val late = agent.runPending()
        assertEquals(AgentRunStatus.Stopped, late.status)
        assertEquals(1, provider.recordedRequests.size)
        assertTrue(log.readFrom(0).last().event is AgentEvent.RunStopped)
        assertTrue(agent.inbox.pending().isEmpty())
        assertFalse(log.readFrom(0).any { (it.event as? AgentEvent.ToolResult)?.output == "posted" })

        // The next request answers the cut-off call, so providers accept the history.
        agent.sendUserMessage("Never mind")
        agent.runPending()
        val sent = provider.recordedRequests.last().messages
        val toolResult = sent.single { it.role == ModelRole.Tool }
        assertEquals("call_1", toolResult.toolCallId)
        assertEquals(AgentReplay.STOPPED_TOOL_RESULT, toolResult.content)
    }

    /** A tool that blocks until cancelled, or, when [finishAnyway], finishes once cancelled. */
    private fun slowTool(started: CompletableDeferred<Unit>, finishAnyway: Boolean) =
        object : AgentTool<Unit> {
            override val name = "fetch"
            override val description = "Fetches something slowly"
            override val parameters = Schemas.objectOf<Unit> { construct {} }
            override val risk = ToolRisk.ReadOnly

            override suspend fun execute(args: Unit, context: ToolCallContext): ToolExecutionResult {
                started.complete(Unit)
                if (!finishAnyway) awaitCancellation()
                // Work that can't be interrupted (a write in flight) completes despite the Stop.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    kotlinx.coroutines.delay(50)
                }
                return ToolExecutionResult("fetched", provenance = Provenance.Trusted)
            }
        }

    private fun stopDuringTool(finishAnyway: Boolean): List<ModelMessage> = runBlocking {
        val log = InMemoryAgentEventLog()
        val started = CompletableDeferred<Unit>()
        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse(text = "Let me look.", toolCalls = listOf(ModelToolCall("call_1", "fetch", "{}"))),
                    ModelResponse(text = "Sure."),
                )
            )
        val agent = runner(provider, log, tools = AgentToolRegistry(listOf(slowTool(started, finishAnyway))))
        agent.sendUserMessage("Look it up")
        val run = launch { agent.runPending() }
        started.await()
        agent.stop()
        run.join()
        val stopped = log.readFrom(0).last().event as AgentEvent.RunStopped
        // The text before the call is already logged as the assistant's message, not as partial.
        assertEquals("", stopped.partialText)
        agent.sendUserMessage("Thanks", id = "msg_thanks")
        assertEquals(AgentRunStatus.Completed, agent.runPending().status)
        provider.recordedRequests.last().messages
    }

    @Test
    fun aToolCutOffByStopIsAnsweredAsNotRun() {
        val sent = stopDuringTool(finishAnyway = false)
        val tool = sent.single { it.role == ModelRole.Tool }
        assertEquals("call_1" to AgentReplay.STOPPED_TOOL_RESULT, tool.toolCallId to tool.content)
        assertEquals(ModelRole.User to "Thanks", sent.last().role to sent.last().content)
    }

    @Test
    fun aToolThatFinishedBeforeTheStopKeepsItsResult() {
        val sent = stopDuringTool(finishAnyway = true)
        val tool = sent.single { it.role == ModelRole.Tool }
        assertEquals("call_1" to "fetched", tool.toolCallId to tool.content)
    }

    @Test
    fun aFailedRunAnswersItsOpenCalls() = runBlocking {
        val log = InMemoryAgentEventLog()
        var calls = 0
        val provider =
            object : ModelProvider {
                override val providerId = "flaky"
                override val endpoint = "fake://flaky"

                override fun formatWirePayload(request: ModelRequest): String =
                    OpenRouterProvider.buildRequestJson(request, stream = true)
                val requests = ArrayList<ModelRequest>()

                override suspend fun complete(
                    request: ModelRequest,
                    onStream: ((ModelStreamEvent) -> Unit)?,
                ): ModelResponse {
                    requests += request
                    return when (calls++) {
                        0 -> ModelResponse(text = "", toolCalls = listOf(ModelToolCall("call_1", "post", "{}")))
                        else -> ModelResponse(text = "Done.")
                    }
                }
            }
        val agent = runner(provider, log, tools = AgentToolRegistry(listOf(askingTool)))
        agent.sendUserMessage("Post it")
        val paused = agent.runPending()
        assertEquals(AgentRunStatus.WaitingForApproval, paused.status)
        // The run dies while it waits (here: the log records a failure, as a crash handler would).
        log.append(AgentEvent.RunFailed(paused.runId, "boom", 1))
        assertEquals(AgentRunStatus.Failed, agent.replayState().status)

        agent.sendUserMessage("Try again later", id = "msg_later")
        assertEquals(AgentRunStatus.Completed, agent.runPending().status)
        val tool = provider.requests.last().messages.single { it.role == ModelRole.Tool }
        assertEquals("call_1" to AgentReplay.FAILED_TOOL_RESULT, tool.toolCallId to tool.content)
    }

    @Test
    fun aStopThatLandsWhileTheRunPausesStillEndsIt() = runBlocking {
        val log = InMemoryAgentEventLog()
        lateinit var agent: AgentRunner
        // Asked for its reason while the run is pausing, after its last suspension point.
        val stopsWhilePausing =
            object : AgentTool<Unit> {
                override val name = "post"
                override val description = "Posts something"
                override val parameters = Schemas.objectOf<Unit> { construct {} }
                override val risk = ToolRisk.Destructive
                override val approvalReason: String
                    get() = "Post it?".also { agent.stop() }

                override suspend fun execute(args: Unit, context: ToolCallContext) =
                    ToolExecutionResult("posted", provenance = Provenance.Trusted)
            }
        val provider =
            FakeModelProvider(listOf(ModelResponse(text = "", toolCalls = listOf(ModelToolCall("call_1", "post", "{}")))))
        agent = runner(provider, log, tools = AgentToolRegistry(listOf(stopsWhilePausing)))
        agent.sendUserMessage("Post it")
        val result = agent.runPending()
        assertEquals(AgentRunStatus.Stopped, result.status)
        assertEquals(AgentRunStatus.Stopped, agent.status)
        assertTrue(log.readFrom(0).last().event is AgentEvent.RunStopped)
    }

    @Test
    fun aStopAsTheReplyArrivesEndsTheRunAndDoesNotLinger() = runBlocking {
        val log = InMemoryAgentEventLog()
        lateinit var agent: AgentRunner
        var calls = 0
        val provider =
            object : ModelProvider {
                override val providerId = "p"
                override val endpoint = "fake://p"

                override fun formatWirePayload(request: ModelRequest): String =
                    OpenRouterProvider.buildRequestJson(request, stream = true)

                override suspend fun complete(request: ModelRequest, onStream: ((ModelStreamEvent) -> Unit)?): ModelResponse {
                    if (calls++ == 0) agent.stop() // pressed just as the reply arrived
                    return ModelResponse(text = "Reply ${calls}", finishReason = "stop")
                }
            }
        agent = runner(provider, log)
        agent.sendUserMessage("One")
        // The person pressed Stop before seeing it: the reply isn't kept.
        assertEquals(AgentRunStatus.Stopped, agent.runPending().status)
        assertFalse(log.readFrom(0).any { it.event is AgentEvent.AssistantMessage })
        // The next message isn't stopped by a leftover request.
        agent.sendUserMessage("Two", id = "msg_two")
        assertEquals(AgentRunStatus.Completed, agent.runPending().status)
        assertEquals("Reply 2", agent.replayState().lastFinalText)
    }

    @Test
    fun aStopNeverRecordsTextFromAnEarlierRun() = runBlocking {
        val log = InMemoryAgentEventLog()
        lateinit var agent: AgentRunner
        var runs = 0
        val provider =
            object : ModelProvider {
                override val providerId = "p"
                override val endpoint = "fake://p"

                override fun formatWirePayload(request: ModelRequest): String =
                    OpenRouterProvider.buildRequestJson(request, stream = true)

                override suspend fun complete(request: ModelRequest, onStream: ((ModelStreamEvent) -> Unit)?): ModelResponse {
                    onStream?.invoke(ModelStreamEvent.TextDelta("from run one"))
                    throw ModelProviderException("cut", kind = ModelErrorKind.Network)
                }
            }
        agent =
            AgentRunner(
                agentId = "huginn",
                model = "test/model",
                systemPrompt = "",
                provider = provider,
                eventLog = log,
                inbox = InMemoryAgentInbox(),
                clock = TestAgentClock(),
                // The second run is stopped before it calls the model.
                systemPromptSource = { TrustedText("You are Huginn.").also { if (++runs == 2) agent.stop() } },
            )
        agent.sendUserMessage("One")
        assertEquals(AgentRunStatus.Failed, agent.runPending().status)
        agent.sendUserMessage("Two", id = "msg_two")
        assertEquals(AgentRunStatus.Stopped, agent.runPending().status)
        assertEquals("", (log.readFrom(0).last().event as AgentEvent.RunStopped).partialText)
    }

    /** Calls [onRead] once, on the next read: a hook into the moment a wake-up holds the lock. */
    private class HookedLog(private val log: AgentEventLog = InMemoryAgentEventLog()) : AgentEventLog by log {
        var onRead: (() -> Unit)? = null

        override fun readFrom(afterSeq: Long): List<AgentEventEntry> {
            onRead?.also { onRead = null }?.invoke()
            return log.readFrom(afterSeq)
        }
    }

    @Test
    fun aStopWhileAWakeUpIsStartingEndsTheRunItWouldResume() = runBlocking {
        val log = HookedLog()
        val provider =
            FakeModelProvider(listOf(ModelResponse(text = "", toolCalls = listOf(ModelToolCall("call_1", "post", "{}")))))
        val agent = runner(provider, log, tools = AgentToolRegistry(listOf(askingTool)))
        agent.sendUserMessage("Post it")
        val paused = agent.runPending()
        agent.submitApproval(paused.pendingApproval!!.approvalId, approved = true)
        // Stop lands after the wake-up took the lock, before it started the run.
        log.onRead = { agent.stop() }
        assertEquals(AgentRunStatus.Stopped, agent.runPending().status)
        assertTrue(log.readFrom(0).last().event is AgentEvent.RunStopped)
        assertFalse(log.readFrom(0).any { (it.event as? AgentEvent.ToolResult)?.output == "posted" })
    }

    @Test
    fun aStopWithNoRunOpenDoesntStopTheNextMessage() = runBlocking {
        val log = HookedLog()
        val provider =
            FakeModelProvider(listOf(ModelResponse(text = "", toolCalls = listOf(ModelToolCall("call_1", "post", "{}")))))
        val agent = runner(provider, log, tools = AgentToolRegistry(listOf(askingTool)))
        agent.sendUserMessage("Post it")
        log.onRead = { agent.stop() } // late: the last run had already ended
        assertEquals(AgentRunStatus.WaitingForApproval, agent.runPending().status)
        assertFalse(log.readFrom(0).any { it.event is AgentEvent.RunStopped })
    }

    @Test
    fun aStopAndTheCallerGoingAwayTogetherRecordTheStopAndCancelTheCaller() = runBlocking {
        val log = InMemoryAgentEventLog()
        val streaming = CompletableDeferred<Unit>()
        val stalls =
            object : ModelProvider {
                override val providerId = "stall"
                override val endpoint = "fake://stall"

                override fun formatWirePayload(request: ModelRequest): String =
                    OpenRouterProvider.buildRequestJson(request, stream = true)

                override suspend fun complete(request: ModelRequest, onStream: ((ModelStreamEvent) -> Unit)?): ModelResponse {
                    streaming.complete(Unit)
                    awaitCancellation()
                }
            }
        val agent = runner(stalls, log)
        agent.sendUserMessage("Hello")
        var carriedOn = false
        val run = launch {
            agent.runPending()
            carriedOn = true
        }
        streaming.await()
        agent.stop()
        run.cancel()
        run.join()
        assertTrue(log.readFrom(0).last().event is AgentEvent.RunStopped)
        assertFalse(carriedOn, "a cancelled caller carried on")
    }

    @Test
    fun aStopWithNothingOpenChangesNothing() = runBlocking {
        val log = InMemoryAgentEventLog()
        val agent = runner(FakeModelProvider(listOf(ModelResponse(text = "Hi"))), log)
        agent.stop()
        assertTrue(log.readFrom(0).isEmpty())
        agent.sendUserMessage("Hello")
        assertEquals(AgentRunStatus.Completed, agent.runPending().status)
    }

    @Test
    fun aCancelledRunWithoutStopResumes() = runBlocking {
        val log = InMemoryAgentEventLog()
        val inbox = InMemoryAgentInbox()
        val streaming = CompletableDeferred<Unit>()
        val stalls =
            object : ModelProvider {
                override val providerId = "stall"
                override val endpoint = "fake://stall"

                override fun formatWirePayload(request: ModelRequest): String =
                    OpenRouterProvider.buildRequestJson(request, stream = true)

                override suspend fun complete(
                    request: ModelRequest,
                    onStream: ((ModelStreamEvent) -> Unit)?,
                ): ModelResponse {
                    streaming.complete(Unit)
                    awaitCancellation()
                }
            }
        val agent = runner(stalls, log, inbox)
        agent.sendUserMessage("Hello")
        val run = launch { agent.runPending() }
        streaming.await()
        run.cancel() // the process going away, not the person's Stop
        run.join()
        assertFalse(log.readFrom(0).any { it.event is AgentEvent.RunStopped })
        val provider = FakeModelProvider(listOf(ModelResponse(text = "Hi")))
        val resumed = runner(provider, log, inbox).runPending()
        assertEquals(AgentRunStatus.Completed, resumed.status)
        assertEquals("run_1", resumed.runId)
    }

    @Test
    fun aStoppedRunSurvivesTheFileLog() {
        val dir = kotlin.io.path.createTempDirectory("crow-stop").toFile()
        FileAgentEventLog(java.io.File(dir, "log")).use { it.append(AgentEvent.RunStopped("run_1", "partial", 5)) }
        FileAgentEventLog(java.io.File(dir, "log")).use {
            assertEquals(AgentEvent.RunStopped("run_1", "partial", 5), it.readFrom(0).single().event)
        }
    }

    // --- cancels reported as failures (v3 code review) -------------------------------------------

    @Test
    fun aStopThatAProviderReportsAsANetworkFailureIsStillAStop() = runBlocking {
        // OpenRouter's socket closes under a Stop, and the read fails with an I/O error.
        val provider =
            object : ModelProvider {
                override val providerId = "socket"
                override val endpoint = "test://socket"

                override fun formatWirePayload(request: ModelRequest): String =
                    OpenRouterProvider.buildRequestJson(request, stream = true)

                override suspend fun complete(request: ModelRequest, onStream: ((ModelStreamEvent) -> Unit)?): ModelResponse {
                    onStream?.invoke(ModelStreamEvent.TextDelta("Hel"))
                    try {
                        awaitCancellation()
                    } catch (_: kotlinx.coroutines.CancellationException) {
                        throw ModelProviderException("Socket closed", kind = ModelErrorKind.Network)
                    }
                }
            }
        val log = InMemoryAgentEventLog()
        val agent = runner(provider, log)
        agent.sendUserMessage("Hello")
        val result = agent.runPending { if (it is ModelStreamEvent.TextDelta) agent.stop() }
        assertEquals(AgentRunStatus.Stopped, result.status)
        assertEquals("Hel", log.readFrom(0).firstNotNullOf { it.event as? AgentEvent.RunStopped }.partialText)
        assertFalse(log.readFrom(0).any { it.event is AgentEvent.RunFailed })
    }

    @Test
    fun aToolThatFailsBecauseItWasStoppedIsAnsweredAsNotRun() = runBlocking {
        lateinit var agent: AgentRunner
        val tool =
            object : AgentTool<Unit> {
                override val name = "download"
                override val description = "Downloads a file"
                override val parameters = Schemas.objectOf<Unit> { construct {} }

                override suspend fun execute(args: Unit, context: ToolCallContext): ToolExecutionResult {
                    agent.stop()
                    try {
                        awaitCancellation()
                    } catch (_: kotlinx.coroutines.CancellationException) {
                        throw java.io.IOException("Stream closed")
                    }
                }
            }
        val log = InMemoryAgentEventLog()
        val provider = FakeModelProvider(listOf(ModelResponse(text = "", toolCalls = listOf(ModelToolCall("c1", "download", "{}")))))
        agent = runner(provider, log, tools = AgentToolRegistry(listOf(tool)))
        agent.sendUserMessage("Get it")
        assertEquals(AgentRunStatus.Stopped, agent.runPending().status)
        assertFalse(log.readFrom(0).any { it.event is AgentEvent.ToolResult })
        val answered = agent.replayState().messages.single { it.role == ModelRole.Tool }
        assertEquals(AgentReplay.STOPPED_TOOL_RESULT, answered.content)
    }

    @Test
    fun stoppingACleanPausedRunAfterATaintedOneRecordsItClean() = runBlocking {
        val log = InMemoryAgentEventLog()
        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse(text = "Read it."),
                    ModelResponse(text = "", toolCalls = listOf(ModelToolCall("c1", "post", "{}"))),
                )
            )
        val agent = runner(provider, log, tools = AgentToolRegistry(listOf(askingTool)))
        agent.sendUserMessage("From a web page", provenance = Provenance.Untrusted)
        assertEquals(AgentRunStatus.Completed, agent.runPending().status)
        agent.startFresh()
        agent.sendUserMessage("Post it")
        assertEquals(AgentRunStatus.WaitingForApproval, agent.runPending().status)
        agent.stop()
        assertFalse(log.readFrom(0).last { it.event is AgentEvent.RunStopped }.let { (it.event as AgentEvent.RunStopped).tainted })
    }

    @Test
    fun aReplyThatArrivesAfterAStopIsNotLogged() = runBlocking {
        // A provider that notices the Stop only when its read returns.
        val provider =
            object : ModelProvider {
                override val providerId = "slow"
                override val endpoint = "test://slow"

                override fun formatWirePayload(request: ModelRequest): String =
                    OpenRouterProvider.buildRequestJson(request, stream = true)

                override suspend fun complete(request: ModelRequest, onStream: ((ModelStreamEvent) -> Unit)?): ModelResponse {
                    onStream?.invoke(ModelStreamEvent.TextDelta("Hel"))
                    return ModelResponse(text = "Hello, all of it.")
                }
            }
        val log = InMemoryAgentEventLog()
        val agent = runner(provider, log)
        agent.sendUserMessage("Hello")
        val result = agent.runPending { if (it is ModelStreamEvent.TextDelta) agent.stop() }
        assertEquals(AgentRunStatus.Stopped, result.status)
        assertFalse(log.readFrom(0).any { it.event is AgentEvent.AssistantMessage })
        assertEquals("Hel", log.readFrom(0).firstNotNullOf { it.event as? AgentEvent.RunStopped }.partialText)
    }

    @Test
    fun textThatStreamsAfterAStopIsNotKept() = runBlocking {
        val provider =
            object : ModelProvider {
                override val providerId = "chatty"
                override val endpoint = "test://chatty"

                override fun formatWirePayload(request: ModelRequest): String =
                    OpenRouterProvider.buildRequestJson(request, stream = true)

                override suspend fun complete(request: ModelRequest, onStream: ((ModelStreamEvent) -> Unit)?): ModelResponse {
                    onStream?.invoke(ModelStreamEvent.TextDelta("Hel"))
                    onStream?.invoke(ModelStreamEvent.TextDelta("lo"))
                    awaitCancellation()
                }
            }
        val log = InMemoryAgentEventLog()
        val agent = runner(provider, log)
        agent.sendUserMessage("Hello")
        agent.runPending { if ((it as? ModelStreamEvent.TextDelta)?.text == "Hel") agent.stop() }
        assertEquals("Hel", log.readFrom(0).firstNotNullOf { it.event as? AgentEvent.RunStopped }.partialText)
    }
}
