package crow.raven

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.AgentRunStatus
import crow.agent.FakeModelProvider
import crow.agent.FileAgentEventLog
import crow.agent.InboxEvent
import crow.agent.MessageTime
import crow.agent.ModelProvider
import crow.agent.ModelRequest
import crow.agent.ModelResponse
import crow.agent.ModelStreamEvent
import crow.agent.ModelToolCall
import crow.agent.Provenance
import crow.agent.android.AgentHost
import crow.inject.createGraph
import crow.raven.backend.ChatBackend
import crow.raven.backend.ChatBackends
import crow.raven.backend.ChatRequest
import crow.raven.backend.ChatStreamEvent
import crow.raven.backend.FakeBackend
import crow.raven.backend.FakeImageBackend
import crow.raven.backend.ImageBackend
import crow.raven.backend.ImageEvent
import crow.raven.backend.ImageRequest
import crow.raven.backend.StreamHandle
import crow.raven.data.BackendMode
import crow.raven.data.ChatKeys
import crow.raven.data.ChatMessage
import crow.raven.data.ChatSettings
import crow.raven.data.Conversation
import crow.raven.data.ConversationRepository
import crow.raven.data.ImageStore
import crow.raven.data.InMemoryApiKeyStore
import crow.raven.data.MediaItem
import crow.raven.data.MediaRepository
import crow.raven.data.MessageCodec
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.raven.data.ReplyStep
import crow.raven.data.StepState
import crow.raven.data.openChatStore
import crow.raven.ravens.RavenReplies
import crow.raven.ravens.Ravens
import crow.runtime.TestProcessHost
import crow.signals.flush
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.store.StoreCodecs
import crow.system.Constraints
import crow.system.FakeForeground
import crow.system.FakeNotifications
import crow.system.FakeProcessExit
import crow.system.FakeWork
import crow.system.ForegroundProcessKey
import crow.system.ForegroundType
import crow.system.Importance
import crow.system.LastExitProcessKey
import crow.system.Network
import crow.system.ProcessExit
import crow.system.ProcessExitReason
import crow.system.WorkProcessKey
import crow.system.WorkSchedule
import crow.system.WorkStatus
import crow.system.foreground
import crow.system.notifications
import crow.system.work
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric & headless UI tests proving Raven R6b2 guarantees (`RAVEN-R6.md` §§1–3):
 * - `RavenReplies` app adapter over `AgentHost` (`runId` bubble matching, resumed reply with
 *   dropped unlogged partial text, rebuilt durable steps, `"Resuming…"` indicator, same bubble,
 *   off-screen persistence with `store.flushDisk()`, force-stop staying `Stopped`).
 * - Mid-run composer steering (one button for raven conversations: Stop, turning into Send once
 *   text is typed; legacy `TurnRunner` chats keep Stop for the whole reply).
 * - Single `specialUse` foreground service lifecycle, raven names, `stoppable = true`, and
 *   `ForegroundStart.NotAllowed` expedited `Work` fallback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RavenR6b2Test {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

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

    private fun readEvents(ravens: Ravens, ravenId: String): List<AgentEvent> =
        FileAgentEventLog(File(ravens.directory.home(ravenId).root, "events.wal"), fsync = false).use {
            log ->
            log.readFrom(0L).map { it.event }
        }

    private fun seedOpenTwoStepRun(
        ravens: Ravens,
        ravenId: String,
        runId: String = "run_1",
        lastEventMs: Long = 10_000L,
    ) {
        val wal = File(ravens.directory.home(ravenId).root, "events.wal")
        FileAgentEventLog(wal, fsync = false).use { log ->
            log.append(AgentEvent.RunStarted(runId, listOf(1L), lastEventMs - 50L))
            log.append(AgentEvent.UserMessage("u1", "Do two steps", Provenance.Trusted, lastEventMs - 40L))
            log.append(
                AgentEvent.AssistantMessage(
                    runId = runId,
                    text = "Step 1 noted.",
                    toolCalls =
                        listOf(
                            ModelToolCall(
                                "c1",
                                "write",
                                """{"path":"memory/s1.md","content":"step1"}""",
                            )
                        ),
                    timestampMillis = lastEventMs - 30L,
                )
            )
            log.append(
                AgentEvent.ToolCallRequested(
                    runId = runId,
                    callId = "c1",
                    toolName = "write",
                    argumentsJson = """{"path":"memory/s1.md","content":"step1"}""",
                    tainted = false,
                    timestampMillis = lastEventMs - 20L,
                )
            )
            log.append(
                AgentEvent.ToolCallStarted(
                    runId = runId,
                    callId = "c1",
                    toolName = "write",
                    timestampMillis = lastEventMs - 10L,
                )
            )
            log.append(
                AgentEvent.ToolResult(
                    runId = runId,
                    callId = "c1",
                    toolName = "write",
                    output = "Wrote memory/s1.md",
                    isError = false,
                    provenance = Provenance.Trusted,
                    timestampMillis = lastEventMs,
                )
            )
        }
    }

    // --- 1. runId codec & resumed reply after kill ------------------------------------------------

    @Test
    fun messageCodecPreservesRunIdAndDecodesLegacyRecordsWithoutRunId() {
        val legacyEncoded =
            StoreCodecs.packFields(
                listOf("m1", "raven:huginn", "Assistant", "hi", "", "Complete", "", "", "100", "", "", "", "", "")
            )
        val legacyDecoded = MessageCodec.decode(legacyEncoded)
        assertNull(legacyDecoded.runId)

        val tagged =
            ChatMessage(
                id = "m2",
                conversationId = "raven:huginn",
                role = MessageRole.Assistant,
                text = "Working",
                status = MessageStatus.Streaming,
                createdAtMs = 200L,
                runId = "run_3",
            )
        assertEquals("run_3", MessageCodec.decode(MessageCodec.encode(tagged)).runId)
    }

    @Test
    fun resumedRunMatchesBubbleByRunIdDropsPartialTextRebuildsStepsShowsResumingAndStreamsIntoSameBubble() {
        val root = tempDir("r6b2-resume")
        val ravens = Ravens(AgentDirectory(root))
        val primary = ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        val convId = Ravens.conversationId(primary.id)
        seedOpenTwoStepRun(ravens, primary.id, runId = "run_1", lastEventMs = 10_000L)

        // Pre-kill store holds the bubble tagged with runId = "run_1", including unlogged partial
        // text from Turn 2 that never reached events.wal and a stale Running step.
        val store = ReactiveStore(InMemoryStoreBackend())
        val repo = ConversationRepository(store)
        val conv = Conversation(convId, "Huginn", 1L, 10_000L)
        repo.saveMessage(ChatMessage("u1", convId, MessageRole.User, "Do two steps", createdAtMs = 100L), conv)
        repo.saveMessage(
            ChatMessage(
                id = "bubble-1",
                conversationId = convId,
                role = MessageRole.Assistant,
                text = "Step 1 noted.\n\nUnlogged partial text that must drop",
                status = MessageStatus.Streaming,
                createdAtMs = 200L,
                steps = listOf(ReplyStep("Save memory/s1.md", StepState.Running)),
                runId = "run_1",
            ),
            conv,
        )

        val process = TestProcessHost()
        process.put(
            LastExitProcessKey,
            FakeProcessExit(ProcessExit(ProcessExitReason.Signaled, timestampMillis = 11_000L)),
        )
        val enteredTurn2 = CompletableDeferred<Unit>()
        val releaseTurn2 = CompletableDeferred<Unit>()
        val streamingProvider =
            object : ModelProvider {
                override val providerId = "test"
                override val endpoint = "test://resume"

                override fun formatWirePayload(request: ModelRequest): String =
                    """{"model":"${request.model}","messages":${request.messages.size}}"""

                override suspend fun complete(
                    request: ModelRequest,
                    onStream: ((ModelStreamEvent) -> Unit)?,
                ): ModelResponse {
                    enteredTurn2.complete(Unit)
                    releaseTurn2.await()
                    val resp = ModelResponse(text = "Step 2 finished.")
                    onStream?.invoke(ModelStreamEvent.TextDelta("Step 2 finished."))
                    onStream?.invoke(ModelStreamEvent.Completed(resp))
                    return resp
                }
            }

        val chat =
            TestChat(
                store = store,
                ravens = ravens,
                provider = streamingProvider,
                io = Dispatchers.IO,
                process = process,
                recoverOnStart = true,
            )
        try {
            chat.state.open(convId)
            awaitCondition { enteredTurn2.isCompleted }
            awaitCondition {
                chat.state.messages.peek().lastOrNull()?.resuming?.peek() == true
            }

            // Must match the EXISTING bubble-1 (single assistant bubble), drop unlogged partial
            // text, keep durable Turn 1 text, rebuild durable step as Done, and show "Resuming…".
            val assistantsWhileResuming =
                chat.state.messages.peek().filter { it.role == MessageRole.Assistant }
            assertEquals(1, assistantsWhileResuming.size, "Must reuse the single bubble by runId")
            val live = assistantsWhileResuming.single()
            assertEquals("bubble-1", live.id)
            assertEquals("run_1", live.runId.peek())
            assertEquals("Step 1 noted.", live.text.peek(), "Unlogged partial text must be dropped")
            assertEquals(
                listOf(ReplyStep("Save memory/s1.md", StepState.Done, "c1")),
                live.steps.peek(),
            )
            assertTrue(live.resuming.peek(), "Must show Resuming… until new deltas arrive")
            assertEquals(MessageStatus.Streaming, live.status.peek())

            // Release Turn 2: new delta clears "Resuming…" and streams into the SAME bubble-1.
            releaseTurn2.complete(Unit)
            awaitCondition { live.status.peek() == MessageStatus.Complete }
            assertFalse(live.resuming.peek())
            assertEquals("Step 1 noted.\n\nStep 2 finished.", live.text.peek())
            assertEquals(
                1,
                chat.repository.loadMessages(convId).count { it.role == MessageRole.Assistant },
                "Persisted store must keep exactly one assistant bubble for run_1",
            )
            assertEquals("bubble-1", chat.repository.loadMessages(convId).last().id)
        } finally {
            chat.close()
        }
    }

    @Test
    fun messageSentBeforeRecoveryStartsSteersTheResumedRunInsteadOfOpeningASecondBubble() {
        // Found on a real phone: Raven crashed mid-run, and the cold start carried a new message
        // (a deep link here; a notification's inline reply in real use). The message opened a
        // pending bubble before AgentHost resumed run_1; run_1 then bound to that pending bubble,
        // the stored run_1 bubble stayed behind, and the list held one id twice (LazyColumn crash).
        val root = tempDir("r6b2-resume-race")
        val ravens = Ravens(AgentDirectory(root))
        val primary = ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        val convId = Ravens.conversationId(primary.id)
        seedOpenTwoStepRun(ravens, primary.id, runId = "run_1", lastEventMs = 10_000L)

        val store = ReactiveStore(InMemoryStoreBackend())
        val repo = ConversationRepository(store)
        val conv = Conversation(convId, "Huginn", 1L, 10_000L)
        repo.saveMessage(ChatMessage("u1", convId, MessageRole.User, "Do two steps", createdAtMs = 100L), conv)
        repo.saveMessage(
            ChatMessage(
                id = "bubble-1",
                conversationId = convId,
                role = MessageRole.Assistant,
                text = "Step 1 noted.",
                status = MessageStatus.Streaming,
                createdAtMs = 200L,
                runId = "run_1",
            ),
            conv,
        )

        val process = TestProcessHost()
        process.put(
            LastExitProcessKey,
            FakeProcessExit(ProcessExit(ProcessExitReason.Crash, timestampMillis = 11_000L)),
        )
        val provider = FakeModelProvider(listOf(ModelResponse("Both done.")))
        val chat =
            TestChat(
                store = store,
                ravens = ravens,
                provider = provider,
                io = Dispatchers.IO,
                process = process,
                recoverOnStart = false,
            )
        try {
            chat.state.open(convId)
            assertTrue(chat.send("Also note step 3"))
            awaitCondition {
                chat.repository.loadMessages(convId).any {
                    it.runId == "run_1" && it.status == MessageStatus.Complete
                }
            }
            val shown = chat.state.messages.peek()
            assertEquals(shown.map { it.id }.distinct(), shown.map { it.id }, "No message may show twice")
            val assistants = shown.filter { it.role == MessageRole.Assistant }
            assertEquals(listOf("bubble-1"), assistants.map { it.id }, "The resumed run keeps its own bubble")
            assertEquals(MessageStatus.Complete, assistants.single().status.peek())
            assertEquals(
                listOf("bubble-1"),
                chat.repository.loadMessages(convId).filter { it.role == MessageRole.Assistant }.map { it.id },
                "The store keeps exactly one assistant bubble for run_1",
            )
            assertTrue(
                readEvents(ravens, primary.id).any {
                    it is AgentEvent.UserMessage && it.text == "Also note step 3"
                },
                "The new message steers the resumed run",
            )
        } finally {
            chat.close()
        }
    }

    @Test
    fun resumedRunCreatesBubbleWhenKillBeatTheInitialSave() {
        val root = tempDir("r6b2-resume-nosave")
        val ravens = Ravens(AgentDirectory(root))
        val primary = ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        val convId = Ravens.conversationId(primary.id)
        seedOpenTwoStepRun(ravens, primary.id, runId = "run_1", lastEventMs = 10_000L)

        // Only the user message reached the store before kill -9 (no assistant bubble saved yet).
        val store = ReactiveStore(InMemoryStoreBackend())
        val repo = ConversationRepository(store)
        val conv = Conversation(convId, "Huginn", 1L, 10_000L)
        repo.saveMessage(ChatMessage("u1", convId, MessageRole.User, "Do two steps", createdAtMs = 100L), conv)

        val process = TestProcessHost()
        process.put(
            LastExitProcessKey,
            FakeProcessExit(ProcessExit(ProcessExitReason.Crash, timestampMillis = 11_000L)),
        )
        val provider = FakeModelProvider(listOf(ModelResponse("Recovered cleanly.")))
        val chat =
            TestChat(
                store = store,
                ravens = ravens,
                provider = provider,
                io = Dispatchers.IO,
                process = process,
                recoverOnStart = true,
            )
        try {
            chat.state.open(convId)
            awaitCondition {
                chat.repository.loadMessages(convId).lastOrNull()?.let {
                    it.role == MessageRole.Assistant && it.status == MessageStatus.Complete
                } == true
            }
            val msgs = chat.state.messages.peek()
            assertEquals(2, msgs.size)
            val reply = msgs.last()
            assertEquals("run_1", reply.runId.peek())
            assertEquals("Step 1 noted.\n\nRecovered cleanly.", reply.text.peek())
            assertEquals(listOf(ReplyStep("Save memory/s1.md", StepState.Done, "c1")), reply.steps.peek())
        } finally {
            chat.close()
        }
    }

    @Test
    fun aResumedRunThatTakesInATimerIsNotTaggedAsTimerWoken() {
        val root = tempDir("r6c-resume-timer")
        val ravens = Ravens(AgentDirectory(root))
        val primary = ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        val convId = Ravens.conversationId(primary.id)
        seedOpenTwoStepRun(ravens, primary.id, runId = "run_1", lastEventMs = 10_000L)

        val process = TestProcessHost()
        process.put(
            LastExitProcessKey,
            FakeProcessExit(ProcessExit(ProcessExitReason.Crash, timestampMillis = 11_000L)),
        )
        val provider = FakeModelProvider(listOf(ModelResponse("Recovered cleanly.")))
        val chat =
            TestChat(
                ravens = ravens,
                provider = provider,
                io = Dispatchers.IO,
                process = process,
                recoverOnStart = false,
            )
        try {
            val replies = checkNotNull(chat.ravenReplies)
            // A timer waits in the inbox; the resumed run (led by the person's message before the
            // kill) takes it in at its next safe point.
            replies.host.enqueue(
                agentId = primary.id,
                event =
                    InboxEvent.TimerFired(
                        timerId = "tmr_1",
                        label = "Chime",
                        payload = "Ping",
                        createdAtMillis = 10_500L,
                    ),
                wake = false,
            )
            chat.state.open(convId)
            replies.host.recoverOpenRuns()
            awaitCondition {
                chat.repository.loadMessages(convId).lastOrNull()?.let {
                    it.role == MessageRole.Assistant && it.status == MessageStatus.Complete
                } == true
            }
            val events = readEvents(ravens, primary.id)
            assertTrue(
                events.any { it is AgentEvent.SystemNote && it.text.startsWith("[Timer: Chime]") },
                "the resumed run took the timer in",
            )
            val reply = chat.state.messages.peek().last()
            assertEquals("run_1", reply.runId.peek())
            assertNull(reply.timerLabel.peek(), "the person's message led this run, not the timer")
        } finally {
            chat.close()
        }
    }

    @Test
    fun forceStopLeavesOpenRunStoppedAndUpdatesMatchedBubble() {
        val root = tempDir("r6b2-force-stop")
        val ravens = Ravens(AgentDirectory(root))
        val primary = ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        val convId = Ravens.conversationId(primary.id)
        seedOpenTwoStepRun(ravens, primary.id, runId = "run_1", lastEventMs = 10_000L)

        val store = ReactiveStore(InMemoryStoreBackend())
        val repo = ConversationRepository(store)
        val conv = Conversation(convId, "Huginn", 1L, 10_000L)
        repo.saveMessage(ChatMessage("u1", convId, MessageRole.User, "Do two steps", createdAtMs = 100L), conv)
        repo.saveMessage(
            ChatMessage(
                id = "bubble-fs",
                conversationId = convId,
                role = MessageRole.Assistant,
                text = "Step 1 noted.",
                status = MessageStatus.Streaming,
                createdAtMs = 200L,
                runId = "run_1",
            ),
            conv,
        )

        val process = TestProcessHost()
        process.put(
            LastExitProcessKey,
            FakeProcessExit(ProcessExit(ProcessExitReason.UserRequested, timestampMillis = 12_000L)),
        )
        val provider = FakeModelProvider(listOf(ModelResponse("must not run")))
        val chat =
            TestChat(
                store = store,
                ravens = ravens,
                provider = provider,
                io = Dispatchers.IO,
                process = process,
                recoverOnStart = true,
            )
        try {
            chat.state.open(convId)
            awaitCondition {
                chat.repository.loadMessages(convId).lastOrNull()?.status == MessageStatus.Stopped
            }
            assertTrue(provider.recordedRequests.isEmpty(), "Force-stopped run must not resume")
            assertEquals(
                1,
                chat.repository.loadMessages(convId).count { it.role == MessageRole.Assistant },
            )
            assertEquals("bubble-fs", chat.state.messages.peek().last().id)
            assertEquals(MessageStatus.Stopped, chat.state.messages.peek().last().status.peek())
            assertFalse(chat.state.isStreaming.peek())
        } finally {
            chat.close()
        }
    }

    // --- 2. Switching ravens (detach) & off-screen persistence with store.flushDisk() ------------

    @Test
    fun switchingRavensDoesNotStopRunAndPersistsOffScreenWithFlushDisk() {
        val root = tempDir("r6b2-offscreen")
        val storeDir = tempDir("r6b2-store")
        val ravens = Ravens(AgentDirectory(root))
        val huginn = ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        val muninn = ravens.create(AgentProfile(id = "", identity = AgentIdentity("Muninn", "🦉", 0)))
        val huginnConv = Ravens.conversationId(huginn.id)
        val muninnConv = Ravens.conversationId(muninn.id)

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val provider =
            FakeModelProvider { _, _ ->
                entered.complete(Unit)
                release.await()
                ModelResponse("Finished off-screen!")
            }

        // File-backed store with asyncWrites = true so only store.flushDisk() flushes immediately.
        val store = openChatStore(storeDir, asyncWrites = true)
        val chat =
            TestChat(
                store = store,
                ravens = ravens,
                provider = provider,
                io = Dispatchers.IO,
            )
        try {
            chat.state.open(huginnConv)
            assertTrue(chat.send("Work in background"))
            awaitCondition { entered.isCompleted }
            assertTrue(chat.state.isStreaming.peek())

            // Switch to Muninn: detaches Huginn without stopping Huginn's run!
            chat.state.open(muninnConv)
            assertFalse(chat.state.isStreaming.peek(), "Muninn is idle while Huginn runs")
            assertEquals(
                AgentRunStatus.Running,
                chat.ravenReplies?.host?.observe(huginn.id)?.peek()?.status,
            )

            // Complete Huginn while Muninn is open -> persists + calls store.flushDisk() off-screen.
            release.complete(Unit)
            awaitCondition {
                chat.repository.loadMessages(huginnConv).lastOrNull()?.status ==
                    MessageStatus.Complete
            }
            assertEquals(
                "Finished off-screen!",
                chat.repository.loadMessages(huginnConv).last().text,
            )

            // Verify store.flushDisk() actually persisted to disk without closing the store.
            openChatStore(storeDir, asyncWrites = false).use { reopened ->
                val diskMsgs = ConversationRepository(reopened).loadMessages(huginnConv)
                assertEquals("Finished off-screen!", diskMsgs.last().text)
                assertEquals(MessageStatus.Complete, diskMsgs.last().status)
            }

            // Reopening Huginn shows the completed reply.
            chat.state.open(huginnConv)
            assertEquals("Finished off-screen!", chat.state.messages.peek().last().text.peek())
        } finally {
            chat.close()
        }
    }

    // --- 3. Mid-run steering & Composer UI (raven vs legacy) --------------------------------------

    @Test
    fun midRunSendSavesUserMessageAndSteersActiveRavenRun() {
        val root = tempDir("r6b2-steer")
        val ravens = Ravens(AgentDirectory(root))
        val primary = ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        val convId = Ravens.conversationId(primary.id)

        val turn1Entered = CompletableDeferred<Unit>()
        val releaseTurn1 = CompletableDeferred<Unit>()
        val provider =
            FakeModelProvider { req, idx ->
                when (idx) {
                    0 -> {
                        turn1Entered.complete(Unit)
                        releaseTurn1.await()
                        ModelResponse(
                            text = "Checking.",
                            toolCalls =
                                listOf(
                                    ModelToolCall(
                                        "c1",
                                        "write",
                                        """{"path":"memory/draft.md","content":"v1"}""",
                                    )
                                ),
                        )
                    }
                    else -> {
                        val sawSteer = req.messages.any { MessageTime.unstamped(it.content) == "make it brief" }
                        ModelResponse(if (sawSteer) "Brief answer." else "Missed steer.")
                    }
                }
            }

        val chat = TestChat(ravens = ravens, provider = provider, io = Dispatchers.IO)
        try {
            chat.state.open(convId)
            assertTrue(chat.send("Write a note"))
            awaitCondition { turn1Entered.isCompleted }
            assertTrue(chat.state.isStreaming.peek())
            assertTrue(chat.state.canSteer.peek())

            // Mid-run steering: Send succeeds while streaming, saves user message, and steers run_1.
            assertTrue(chat.send("make it brief"))
            assertTrue(
                chat.repository.loadMessages(convId).any {
                    it.role == MessageRole.User && it.text == "make it brief"
                },
                "Steering user message must be persisted",
            )
            releaseTurn1.complete(Unit)
            awaitCondition { !chat.state.isStreaming.peek() }

            // Steering stays in the same run; the rest of the reply continues in a new bubble below
            // the steering message, so the conversation reads in order.
            val saved = chat.repository.loadMessages(convId)
            assertEquals(
                listOf(MessageRole.User, MessageRole.Assistant, MessageRole.User, MessageRole.Assistant),
                saved.map { it.role },
            )
            assertEquals(listOf("run_1", "run_1"), saved.filter { it.role == MessageRole.Assistant }.map { it.runId })
            assertEquals("Checking.", saved[1].text)
            assertEquals("Brief answer.", saved[3].text)
        } finally {
            chat.close()
        }
    }

    @Test
    fun headlessComposerShowsOneButtonStopUntilTypingThenSendForRavenRunAndOnlyStopForLegacyChat() {
        val store = ReactiveStore(InMemoryStoreBackend())
        val root = tempDir("r6b2-composer-ui")
        val mediaDir = tempDir("r6b2-composer-media")
        val ravens = Ravens(AgentDirectory(root)).apply {
            createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gatedLegacy =
            object : ChatBackend {
                override fun stream(
                    request: ChatRequest,
                    onEvent: (ChatStreamEvent) -> Unit,
                ): StreamHandle {
                    return StreamHandle {}
                }
            }
        val gatedRavenProvider =
            FakeModelProvider { req, idx ->
                if (idx == 0) {
                    entered.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    ModelResponse(
                        text = "",
                        toolCalls =
                            listOf(
                                ModelToolCall(
                                    "c1",
                                    "write",
                                    """{"path":"memory/x.md","content":"x"}""",
                                )
                            ),
                    )
                } else {
                    val steered = req.messages.any { MessageTime.unstamped(it.content) == "steer me" }
                    ModelResponse(if (steered) "Steered!" else "Not steered")
                }
            }

        val process = TestProcessHost()
        val settings = ChatSettings(store, BackendMode.Fake)
        val keys = ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore())
        val backends = ChatBackends(gatedLegacy, gatedLegacy, FakeImageBackend(synchronous = true), FakeImageBackend(synchronous = true))
        val images = ImageStore(MediaRepository(store), mediaDir)
        val repository = ConversationRepository(store)
        val replies =
            RavenReplies(
                process = process,
                ravens = ravens,
                repository = repository,
                store = store,
                settings = settings,
                keys = keys,
                backends = backends,
                images = images,
                io = Dispatchers.IO,
                providers = { gatedRavenProvider },
            )
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ConversationRepository>(repository)
                replace<ChatSettings>(settings)
                replace<ChatKeys>(keys)
                replace<Ravens>(ravens)
                replace<ChatBackends>(backends)
                replace<ImageStore>(images)
                replace<RavenReplies>(replies)
            }

        try {
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    RavenRoot(graph)
                }
                .use { app ->
                    app.settle()
                    fun findNode(matches: (String?, AccessibilityNodeInfo) -> Boolean): Pair<Rect, AccessibilityNodeInfo>? =
                        findVisibleNode(app, matches)

                    // 1. Start a raven run: one button, Stop, while the composer is empty.
                    graph.conversation.send("Start long task")
                    awaitCondition { entered.isCompleted }
                    app.frames(4)

                    assertNotNull(
                        findNode { label, info -> info.isClickable && label == "Stop" },
                        "Stop shows during an active raven run",
                    )
                    assertNull(findNode { label, _ -> label == "Send" }, "Send never shows beside Stop")

                    // Type non-blank text -> the same button becomes Send, to steer the run.
                    val editor =
                        checkNotNull(findNode { _, info -> info.isEditable }) { "No composer field" }
                    app.tap(editor.first.exactCenterX() / app.density, editor.first.exactCenterY() / app.density)
                    app.frames(2)
                    app.type("steer me")
                    app.frames(2)

                    val sendEnabledDuringRaven =
                        checkNotNull(findNode { label, _ -> label == "Send" })
                    assertTrue(sendEnabledDuringRaven.second.isEnabled, "Send must be enabled for non-blank text")
                    assertNull(findNode { label, _ -> label == "Stop" }, "Stop never shows beside Send")

                    // Tapping Send steers the active run.
                    app.tap(
                        sendEnabledDuringRaven.first.exactCenterX() / app.density,
                        sendEnabledDuringRaven.first.exactCenterY() / app.density,
                    )
                    app.frames(4)
                    release.complete(Unit)
                    awaitCondition { !graph.conversation.isStreaming.peek() }
                    app.frames(4)
                    assertEquals("Steered!", graph.conversation.messages.peek().filter { it.role == MessageRole.Assistant }.last().text.peek())

                    // 2. Legacy non-raven TurnRunner chat keeps the single Stop button while streaming.
                    val legacyId = "legacy-chat-1"
                    repository.saveConversation(Conversation(legacyId, "Old chat", 1L, 1L))
                    graph.conversation.open(legacyId)
                    app.frames(4)
                    assertTrue(graph.conversation.send("Legacy prompt"))
                    app.frames(4)
                    assertTrue(graph.conversation.isStreaming.peek())
                    assertFalse(graph.conversation.canSteer.peek())
                    assertFalse(graph.conversation.send("cannot steer legacy"))
                    assertNotNull(findNode { label, info -> info.isClickable && label == "Stop" })
                    assertNull(findNode { label, _ -> label == "Send" }, "Legacy chat hides Send while streaming")
                    graph.conversation.stop()
                    app.frames(2)
                }
        } finally {
            graph.close()
            process.close()
        }
    }

    // --- 4. Foreground service in Raven & NotAllowed fallback -------------------------------------

    @Test
    fun ravenForegroundServiceUsesSpecialUseStatusChannelRavenNamesAndStopAll() {
        val root = tempDir("r6b2-fgs-names")
        val ravens = Ravens(AgentDirectory(root))
        val huginn = ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        val muninn = ravens.create(AgentProfile(id = "", identity = AgentIdentity("Muninn", "🦉", 0)))

        val process = TestProcessHost()
        val fakeFg = assertIs<FakeForeground>(process.foreground)
        val fakeNotifs = assertIs<FakeNotifications>(process.notifications)

        val huginnEntered = CompletableDeferred<Unit>()
        val muninnEntered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val provider =
            FakeModelProvider { req, _ ->
                if ("h-go" in req.messages.last().content) huginnEntered.complete(Unit)
                if ("m-go" in req.messages.last().content) muninnEntered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                ModelResponse("done")
            }

        val chat = TestChat(ravens = ravens, provider = provider, io = Dispatchers.IO, process = process)
        try {
            val statusChannel = fakeNotifs.channels["raven:status"]
            assertNotNull(statusChannel, "raven:status notification channel must be registered")
            assertEquals(Importance.Low, statusChannel.importance)

            chat.state.open(Ravens.conversationId(huginn.id))
            chat.send("h-go")
            awaitCondition { huginnEntered.isCompleted && fakeFg.activeTasks.size == 1 }
            val task = fakeFg.activeTasks.single()
            assertEquals("raven:status", task.id)
            assertEquals(ForegroundType.SpecialUse, task.type)
            assertTrue(task.stoppable)
            assertEquals("Huginn is working…", task.notification.text)

            // Switch to Muninn and start a second concurrent raven run.
            chat.state.open(Ravens.conversationId(muninn.id))
            chat.send("m-go")
            awaitCondition { muninnEntered.isCompleted }
            awaitCondition { fakeFg.notificationFor("raven:status")?.text == "2 ravens working…" }

            // User taps Stop on the foreground notification -> stops ALL ravens cleanly.
            assertTrue(fakeFg.stopByUser("raven:status"))
            release.complete(Unit)
            awaitCondition {
                val host = checkNotNull(chat.ravenReplies).host
                host.observe(huginn.id).peek()?.status == AgentRunStatus.Stopped &&
                    host.observe(muninn.id).peek()?.status == AgentRunStatus.Stopped
            }
            awaitCondition { fakeFg.activeTasks.isEmpty() }
        } finally {
            chat.close()
        }
    }

    @Test
    fun ravenForegroundNotAllowedFallsBackToExpeditedWorkAndCompletesReply() {
        val root = tempDir("r6b2-fgs-not-allowed")
        val ravens = Ravens(AgentDirectory(root))
        val huginn = ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        val convId = Ravens.conversationId(huginn.id)

        val process = TestProcessHost(initialForeground = false)
        val fakeFg = FakeForeground(process, initialStartAllowed = false)
        val fakeWork = FakeWork(process)
        process.put(ForegroundProcessKey, fakeFg)
        process.put(WorkProcessKey, fakeWork)

        val provider = FakeModelProvider(listOf(ModelResponse("Finished via expedited fallback.")))
        val chat = TestChat(ravens = ravens, provider = provider, io = Dispatchers.IO, process = process)
        try {
            chat.state.open(convId)
            chat.send("Hello from background")

            val workName = AgentHost.expeditedWorkName(huginn.id)
            assertTrue(fakeFg.activeTasks.isEmpty())
            assertEquals(WorkStatus.Scheduled, process.work.status(workName).peek())
            val job = assertNotNull(fakeWork.pendingWork.firstOrNull { it.name == workName })
            assertEquals(WorkSchedule.Once(expedited = true), job.schedule)
            assertEquals(Constraints(network = Network.Connected), job.constraints)

            fakeWork.advanceBy(Duration.ZERO)
            awaitCondition {
                chat.repository.loadMessages(convId).lastOrNull()?.let {
                    it.role == MessageRole.Assistant && it.status == MessageStatus.Complete
                } == true
            }
            assertEquals(
                "Finished via expedited fallback.",
                chat.repository.loadMessages(convId).last().text,
            )
        } finally {
            chat.close()
        }
    }

    // --- 5. ImageTool.recoverAfterInterrupt -------------------------------------------------------

    @Test
    fun imageToolRecoverAfterInterruptReusesLandedArtifactWithoutRegenerating() {
        val root = tempDir("r6b2-img-recover")
        val mediaDir = tempDir("r6b2-img-media")
        val ravens = Ravens(AgentDirectory(root))
        val huginn = ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        val convId = Ravens.conversationId(huginn.id)

        // Seed events.wal with generate_image started (seq 3 = AssistantMessage -> idempotencyKey "run_1:3:c1")
        // but killed right after the PNG landed on disk and before ToolResult reached events.wal.
        val wal = File(ravens.directory.home(huginn.id).root, "events.wal")
        var assistantSeq = 0L
        FileAgentEventLog(wal, fsync = false).use { log ->
            log.append(AgentEvent.RunStarted("run_1", listOf(1L), 100L))
            log.append(AgentEvent.UserMessage("u1", "Draw a crow", Provenance.Trusted, 101L))
            assistantSeq =
                log.append(
                    AgentEvent.AssistantMessage(
                        runId = "run_1",
                        text = "",
                        toolCalls = listOf(ModelToolCall("c1", "generate_image", """{"prompt":"a crow"}""")),
                        timestampMillis = 102L,
                    )
                )
            log.append(
                AgentEvent.ToolCallRequested(
                    runId = "run_1",
                    callId = "c1",
                    toolName = "generate_image",
                    argumentsJson = """{"prompt":"a crow"}""",
                    tainted = false,
                    timestampMillis = 103L,
                )
            )
            log.append(AgentEvent.ToolCallStarted("run_1", "c1", "generate_image", 104L))
        }

        val store = ReactiveStore(InMemoryStoreBackend())
        val images = ImageStore(MediaRepository(store), mediaDir)
        val artifact = RavenReplies.imageArtifactFile(images, "run_1:$assistantSeq:c1")
        artifact.parentFile?.mkdirs()
        artifact.writeBytes(byteArrayOf(9, 8, 7, 6))
        images.media.add(
            MediaItem(
                id = "img-1",
                threadId = convId,
                messageId = "bubble-img",
                prompt = "a crow",
                model = "test",
                width = 512,
                height = 512,
                path = artifact.absolutePath,
                createdAtMs = 105L,
            )
        )
        val repo = ConversationRepository(store)
        val conv = Conversation(convId, "Huginn", 1L, 105L)
        repo.saveMessage(ChatMessage("u1", convId, MessageRole.User, "Draw a crow", createdAtMs = 101L), conv)
        repo.saveMessage(
            ChatMessage(
                id = "bubble-img",
                conversationId = convId,
                role = MessageRole.Assistant,
                text = "",
                status = MessageStatus.Streaming,
                createdAtMs = 102L,
                runId = "run_1",
            ),
            conv,
        )

        val imageCalls = AtomicInteger(0)
        val countingImageBackend =
            object : ImageBackend {
                override fun generate(
                    request: ImageRequest,
                    onEvent: (ImageEvent) -> Unit,
                ): StreamHandle {
                    imageCalls.incrementAndGet()
                    return StreamHandle {}
                }
            }
        val process = TestProcessHost()
        process.put(
            LastExitProcessKey,
            FakeProcessExit(ProcessExit(ProcessExitReason.Signaled, timestampMillis = 200L)),
        )
        val provider = FakeModelProvider(listOf(ModelResponse("Enjoy your crow.")))
        val chat =
            TestChat(
                store = store,
                images = images,
                imageBackend = countingImageBackend,
                ravens = ravens,
                provider = provider,
                io = Dispatchers.IO,
                process = process,
                recoverOnStart = true,
            )
        try {
            chat.state.open(convId)
            awaitCondition {
                chat.repository.loadMessages(convId).lastOrNull()?.status == MessageStatus.Complete
            }
            assertEquals(0, imageCalls.get(), "Recovered image artifact must not charge/generate twice")
            assertEquals("Enjoy your crow.", chat.state.messages.peek().last().text.peek())
            assertTrue(
                provider.recordedRequests.single().messages.any {
                    "The image is made" in it.content
                }
            )
        } finally {
            chat.close()
        }
    }

    @Test
    fun fakeBackendTwoStepCueRunsBothToolsOffline() {
        val root = tempDir("r6b2-twostep-cue")
        val ravens = Ravens(AgentDirectory(root))
        val huginn = ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        val convId = Ravens.conversationId(huginn.id)
        val chat = TestChat(ravens = ravens, provider = null, io = Dispatchers.IO)
        try {
            chat.state.open(convId)
            assertTrue(chat.send("trigger:twostep 0"))
            awaitCondition {
                chat.repository.loadMessages(convId).lastOrNull()?.let {
                    it.role == MessageRole.Assistant && it.status == MessageStatus.Complete
                } == true
            }
            val ws = ravens.directory.home(huginn.id).workspace
            assertEquals("step1", File(ws, "memory/step1.txt").readText())
            assertEquals("step2", File(ws, "memory/step2.txt").readText())
            val reply = chat.repository.loadMessages(convId).last()
            assertEquals("run_1", reply.runId)
            assertTrue("Both steps finished." in reply.text, reply.text)
            assertEquals(
                listOf(
                    "Save memory/step1.txt" to StepState.Done,
                    "Save memory/step2.txt" to StepState.Done,
                ),
                reply.steps.map { it.title to it.state },
            )
        } finally {
            chat.close()
        }
    }

    @Test
    fun recoveredWaitingForApprovalStepShowsAsRunningNotFailedAndFinishedRunKeepsStoredSteps() {
        val root = tempDir("r8a0-approval-step-recover")
        val ravens = Ravens(AgentDirectory(root))
        val primary = ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        val convId = Ravens.conversationId(primary.id)

        val wal = File(ravens.directory.home(primary.id).root, "events.wal")
        FileAgentEventLog(wal, fsync = false).use { log ->
            log.append(AgentEvent.RunStarted("run_1", listOf(1L), 1_000L))
            log.append(AgentEvent.UserMessage("u1", "Save note and run command", Provenance.Trusted, 1_010L))
            log.append(
                AgentEvent.AssistantMessage(
                    runId = "run_1",
                    text = "Checking now.",
                    toolCalls =
                        listOf(
                            ModelToolCall("c1", "write", """{"path":"memory/s1.md","content":"ok"}"""),
                            ModelToolCall("c2", "sh", """{"command":"echo hi"}"""),
                        ),
                    timestampMillis = 1_020L,
                )
            )
            log.append(
                AgentEvent.ToolCallRequested(
                    runId = "run_1",
                    callId = "c1",
                    toolName = "write",
                    argumentsJson = """{"path":"memory/s1.md","content":"ok"}""",
                    tainted = false,
                    timestampMillis = 1_030L,
                )
            )
            log.append(AgentEvent.ToolCallStarted("run_1", "c1", "write", 1_035L))
            log.append(
                AgentEvent.ToolResult(
                    runId = "run_1",
                    callId = "c1",
                    toolName = "write",
                    output = "Wrote memory/s1.md",
                    isError = false,
                    provenance = Provenance.Trusted,
                    timestampMillis = 1_040L,
                )
            )
            log.append(
                AgentEvent.ToolCallRequested(
                    runId = "run_1",
                    callId = "c2",
                    toolName = "sh",
                    argumentsJson = """{"command":"echo hi"}""",
                    tainted = false,
                    timestampMillis = 1_050L,
                )
            )
            log.append(
                AgentEvent.ApprovalRequested(
                    runId = "run_1",
                    approvalId = "apr_1",
                    callId = "c2",
                    toolName = "sh",
                    argumentsJson = """{"command":"echo hi"}""",
                    reason = "Approval required",
                    tainted = false,
                    timestampMillis = 1_060L,
                )
            )
        }

        val backend = InMemoryStoreBackend()
        val preCrashRepo = ConversationRepository(ReactiveStore(backend))
        val conv = Conversation(convId, "Huginn", 1L, 1_060L)
        // Finished older run with a stored Running step: must keep its decoded Failed step.
        preCrashRepo.saveMessage(
            ChatMessage(
                id = "bubble-finished",
                conversationId = convId,
                role = MessageRole.Assistant,
                text = "Stopped earlier.",
                status = MessageStatus.Stopped,
                createdAtMs = 50L,
                steps = listOf(ReplyStep("Save memory/old.md", StepState.Running)),
                runId = "run_0",
            ),
            conv,
        )
        preCrashRepo.saveMessage(
            ChatMessage("u1", convId, MessageRole.User, "Save note and run command", createdAtMs = 100L),
            conv,
        )
        preCrashRepo.saveMessage(
            ChatMessage(
                id = "bubble-1",
                conversationId = convId,
                role = MessageRole.Assistant,
                text = "Checking now.",
                status = MessageStatus.Streaming,
                createdAtMs = 200L,
                steps =
                    listOf(
                        ReplyStep("Save memory/s1.md", StepState.Done),
                        ReplyStep("Run echo hi", StepState.Running),
                    ),
                runId = "run_1",
            ),
            conv,
        )

        // Fresh ReactiveStore over the persisted backend simulates cold restart decode.
        val store = ReactiveStore(backend)
        val repo = ConversationRepository(store)
        val decodedBeforeRecovery = repo.loadMessages(convId).last { it.id == "bubble-1" }
        assertEquals(StepState.Failed, decodedBeforeRecovery.steps.last().state)

        val provider = FakeModelProvider(listOf(ModelResponse("Command finished.")))
        val chat =
            TestChat(
                store = store,
                ravens = ravens,
                provider = provider,
                io = Dispatchers.IO,
                recoverOnStart = true,
            )
        try {
            chat.state.open(convId)
            awaitCondition {
                chat.state.messages.peek().lastOrNull { it.id == "bubble-1" }?.approval?.peek() != null
            }

            val finishedBubble = chat.state.messages.peek().single { it.id == "bubble-finished" }
            assertEquals(
                listOf(StepState.Failed),
                finishedBubble.steps.peek().map { it.state },
                "Finished run must keep its decoded stored steps",
            )

            val live = chat.state.messages.peek().single { it.id == "bubble-1" }
            assertEquals(MessageStatus.Streaming, live.status.peek())
            assertEquals(
                listOf(
                    ReplyStep("Save memory/s1.md", StepState.Done, "c1"),
                    ReplyStep("Run echo hi", StepState.Running, "c2"),
                ),
                live.steps.peek(),
                "Recovered awaiting-approval step must show as Running with its callId, not Failed",
            )

            // Approving transitions the recovered step cleanly to Done.
            checkNotNull(chat.ravenReplies).answer(convId, approved = true)
            awaitCondition { live.status.peek() == MessageStatus.Complete }
            assertEquals(
                listOf(StepState.Done, StepState.Done),
                live.steps.peek().map { it.state },
            )
        } finally {
            chat.close()
        }
    }

    @Test
    fun wakingRecoveredApprovalRunDirectlyIntoRunningRebuildsStepsFromHost() {
        val root = tempDir("r8a0-approval-direct-wake")
        val ravens = Ravens(AgentDirectory(root))
        val primary = ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        val convId = Ravens.conversationId(primary.id)

        val wal = File(ravens.directory.home(primary.id).root, "events.wal")
        FileAgentEventLog(wal, fsync = false).use { log ->
            log.append(AgentEvent.RunStarted("run_1", listOf(1L), 1_000L))
            log.append(AgentEvent.UserMessage("u1", "Run echo", Provenance.Trusted, 1_010L))
            log.append(
                AgentEvent.AssistantMessage(
                    runId = "run_1",
                    text = "",
                    toolCalls = listOf(ModelToolCall("c1", "sh", """{"command":"echo hi"}""")),
                    timestampMillis = 1_020L,
                )
            )
            log.append(
                AgentEvent.ToolCallRequested(
                    runId = "run_1",
                    callId = "c1",
                    toolName = "sh",
                    argumentsJson = """{"command":"echo hi"}""",
                    tainted = false,
                    timestampMillis = 1_030L,
                )
            )
            log.append(
                AgentEvent.ApprovalRequested(
                    runId = "run_1",
                    approvalId = "apr_1",
                    callId = "c1",
                    toolName = "sh",
                    argumentsJson = """{"command":"echo hi"}""",
                    reason = "Approval required",
                    tainted = false,
                    timestampMillis = 1_040L,
                )
            )
        }

        val backend = InMemoryStoreBackend()
        val preCrashRepo = ConversationRepository(ReactiveStore(backend))
        val conv = Conversation(convId, "Huginn", 1L, 1_040L)
        preCrashRepo.saveMessage(ChatMessage("u1", convId, MessageRole.User, "Run echo", createdAtMs = 100L), conv)
        preCrashRepo.saveMessage(
            ChatMessage(
                id = "bubble-1",
                conversationId = convId,
                role = MessageRole.Assistant,
                text = "",
                status = MessageStatus.Streaming,
                createdAtMs = 200L,
                steps = listOf(ReplyStep("Run echo hi", StepState.Running)),
                runId = "run_1",
            ),
            conv,
        )
        val store = ReactiveStore(backend)
        assertEquals(
            StepState.Failed,
            ConversationRepository(store).loadMessages(convId).last { it.id == "bubble-1" }.steps.single().state,
        )

        val enteredModel = CompletableDeferred<Unit>()
        val releaseModel = CompletableDeferred<Unit>()
        val provider =
            object : ModelProvider {
                override val providerId = "test"
                override val endpoint = "test://wake"

                override fun formatWirePayload(request: ModelRequest): String = "{}"

                override suspend fun complete(
                    request: ModelRequest,
                    onStream: ((ModelStreamEvent) -> Unit)?,
                ): ModelResponse {
                    enteredModel.complete(Unit)
                    releaseModel.await()
                    val resp = ModelResponse(text = "Done.")
                    onStream?.invoke(ModelStreamEvent.TextDelta("Done."))
                    onStream?.invoke(ModelStreamEvent.Completed(resp))
                    return resp
                }
            }

        val chat =
            TestChat(
                store = store,
                ravens = ravens,
                provider = provider,
                io = Dispatchers.IO,
                recoverOnStart = false,
            )
        try {
            chat.state.open(convId)
            // Wake directly via ApprovalDecision (as happens on cold start from notification action).
            checkNotNull(chat.ravenReplies).host.enqueue(
                agentId = primary.id,
                event =
                    InboxEvent.ApprovalDecision(
                        approvalId = "apr_1",
                        approved = true,
                        createdAtMillis = 2_000L,
                    ),
                wake = true,
            )
            awaitCondition { enteredModel.isCompleted }
            val live = chat.state.messages.peek().single { it.id == "bubble-1" }
            assertEquals(
                listOf(ReplyStep("Run echo hi", StepState.Done, "c1")),
                live.steps.peek(),
                "Waking directly into Running must rebuild steps from live.toolCalls so ToolResult marks Done",
            )
            releaseModel.complete(Unit)
            awaitCondition { live.status.peek() == MessageStatus.Complete }
        } finally {
            chat.close()
        }
    }

    private fun findVisibleNode(
        app: HeadlessApp,
        matches: (label: String?, info: AccessibilityNodeInfo) -> Boolean,
    ): Pair<Rect, AccessibilityNodeInfo>? {
        val provider = checkNotNull(app.host.accessibilityNodeProvider)
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        fun search(virtualId: Int): Pair<Rect, AccessibilityNodeInfo>? {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return null
            val label =
                listOfNotNull(info.contentDescription, info.text).joinToString(" ").ifEmpty { null }
            if (virtualId != AccessibilityNodeProvider.HOST_VIEW_ID && matches(label, info)) {
                return Rect().also { info.getBoundsInScreen(it) } to info
            }
            for (i in 0 until info.childCount) {
                val childId = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                if (childId != AccessibilityNodeProvider.HOST_VIEW_ID) {
                    search(childId)?.let { return it }
                }
            }
            return null
        }
        return search(AccessibilityNodeProvider.HOST_VIEW_ID)
    }
}
