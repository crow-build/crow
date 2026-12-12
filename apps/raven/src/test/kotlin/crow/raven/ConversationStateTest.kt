package crow.raven

import crow.raven.backend.ChatBackend
import crow.raven.backend.ChatRequest
import crow.raven.backend.ChatStreamEvent
import crow.raven.backend.ChatTurn
import crow.raven.backend.FakeBackend
import crow.raven.backend.StreamHandle
import crow.raven.conversation.LiveMessage
import crow.raven.data.BackendMode
import crow.raven.data.ChatEffort
import crow.raven.data.ChatErrorKind
import crow.raven.data.ChatMessage
import crow.raven.data.ChatModelOption
import crow.raven.data.Conversation
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.raven.data.openChatStore
import crow.signals.flush
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The open conversation and its replies, with [FakeBackend] (no network, no keys). */
class ConversationStateTest {

    /** A backend the test drives by hand, from any thread. */
    private class ManualBackend : ChatBackend {
        var emit: ((ChatStreamEvent) -> Unit)? = null
        var cancelled = 0

        override fun stream(
            request: ChatRequest,
            onEvent: (ChatStreamEvent) -> Unit,
        ): StreamHandle {
            emit = onEvent
            return StreamHandle { cancelled++ }
        }
    }

    @Test
    fun streamsAndPersistsAcrossAProcessRestart() {
        val dir = Files.createTempDirectory("raven-store").toFile()
        try {
            val first = TestChat(store = openChatStore(dir, asyncWrites = false))
            assertTrue(first.send("Explain Crow signals"))
            assertFalse(first.state.isStreaming.peek())
            val convId = assertNotNull(first.state.activeConversationId.peek())
            val msgs = first.state.messages.peek()
            assertEquals(listOf(MessageRole.User, MessageRole.Assistant), msgs.map { it.role })
            assertEquals(MessageStatus.Complete, msgs[1].status.peek())
            assertTrue(msgs[1].thinking.peek().isNotEmpty(), "thinking is captured")
            assertTrue(msgs[1].text.peek().contains("Explain Crow signals"))
            first.close()

            val second = TestChat(store = openChatStore(dir, asyncWrites = false))
            assertEquals("Explain Crow signals", second.state.conversations.peek().single().title)
            second.state.open(convId)
            val restored = second.state.messages.peek()
            assertEquals(2, restored.size)
            assertEquals(MessageStatus.Complete, restored[1].status.peek())

            second.state.delete(convId)
            assertTrue(second.state.conversations.peek().isEmpty())
            assertTrue(second.repository.loadMessages(convId).isEmpty())
            second.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun stopKeepsThePartialReplyAndDropsLateEvents() {
        val backend = ManualBackend()
        val chat = TestChat(chat = backend)
        assertTrue(chat.send("Write a long essay"))
        assertTrue(chat.state.isStreaming.peek())
        val convId = assertNotNull(chat.state.activeConversationId.peek())
        val sink = assertNotNull(backend.emit)
        sink(ChatStreamEvent.ThinkingDelta("Planning…"))
        sink(ChatStreamEvent.TextDelta("First part "))
        sink(ChatStreamEvent.TextDelta("of reply."))
        flush()
        val reply = chat.state.messages.peek().last()
        assertEquals("First part of reply.", reply.text.peek())

        chat.state.stop()
        assertFalse(chat.state.isStreaming.peek())
        flush()
        assertEquals(1, backend.cancelled)
        assertEquals(MessageStatus.Stopped, reply.status.peek())

        sink(ChatStreamEvent.TextDelta(" STALE"))
        sink(ChatStreamEvent.Completed("end_turn"))
        flush()
        assertEquals("First part of reply.", reply.text.peek())
        assertEquals(MessageStatus.Stopped, reply.status.peek())

        val saved = chat.repository.loadMessages(convId)
        assertEquals("First part of reply.", saved[1].text)
        assertEquals(MessageStatus.Stopped, saved[1].status)
    }

    @Test
    fun tokensFromABackendThreadLandOnlyInAFlush() {
        val backend = ManualBackend()
        val chat = TestChat(chat = backend)
        chat.send("Hi")
        val reply = chat.state.messages.peek().last()
        val worker = Thread {
            assertNotNull(backend.emit)(ChatStreamEvent.TextDelta("from a worker"))
        }
        worker.start()
        worker.join()
        assertEquals("", reply.text.peek(), "the backend thread must not write the signal itself")
        flush()
        assertEquals("from a worker", reply.text.peek())
    }

    @Test
    fun theThinkCueStreamsLongReasoningInSmallDeltasBeforeTheAnswer() {
        val events = ArrayList<ChatStreamEvent>()
        FakeBackend(synchronous = true).stream(
            ChatRequest(
                apiKey = "",
                modelId = "fake",
                effort = ChatEffort.High,
                messages = listOf(ChatTurn(MessageRole.User, "trigger:think")),
            )
        ) { events += it }
        val thinking = events.filterIsInstance<ChatStreamEvent.ThinkingDelta>()
        assertTrue(thinking.size > 100, "a long think arrives in many deltas, not ${thinking.size}")
        assertTrue(thinking.all { it.delta.length <= 12 })
        val firstText = events.indexOfFirst { it is ChatStreamEvent.TextDelta }
        assertTrue(firstText > events.indexOfLast { it is ChatStreamEvent.ThinkingDelta })
        assertTrue(events.last() is ChatStreamEvent.Completed)
    }

    @Test
    fun errorsRefusalsAndMissingKey() {
        val fake = FakeBackend(synchronous = true)
        val chat = TestChat(chat = fake)

        chat.send("trigger:auth")
        var reply = chat.state.messages.peek().last()
        assertEquals(ChatErrorKind.Auth, reply.errorKind.peek())
        assertTrue(reply.errorMessage.peek().orEmpty().contains("Settings"))

        chat.send("trigger:rate")
        assertEquals(ChatErrorKind.RateLimit, chat.state.messages.peek().last().errorKind.peek())

        fake.scriptedResponses.addLast(
            listOf(
                ChatStreamEvent.TextDelta("Partial before classifier…"),
                ChatStreamEvent.Refused("cyber", "Blocked by policy."),
            )
        )
        chat.send("refuse me")
        reply = chat.state.messages.peek().last()
        assertEquals(MessageStatus.Refused, reply.status.peek())
        assertEquals("", reply.text.peek(), "text before a mid-stream refusal is discarded")
        assertTrue(reply.errorMessage.peek().orEmpty().contains("cyber"))

        val noKey = TestChat(chat = fake, backend = BackendMode.OpenRouter)
        val calls = fake.recordedRequests.size
        noKey.send("Hello without key")
        assertEquals(calls, fake.recordedRequests.size, "no request without a key")
        assertEquals(ChatErrorKind.MissingKey, noKey.state.messages.peek().last().errorKind.peek())
    }

    @Test
    fun retryReplacesTheLastReplyOnlyWhenItDidNotComplete() {
        val fake = FakeBackend(synchronous = true)
        val chat = TestChat(chat = fake)
        chat.send("First")
        val completed = chat.state.messages.peek().last()
        assertFalse(
            chat.state.retry(completed.id),
            "a complete reply is never regenerated (one log)",
        )

        fake.scriptedResponses.addLast(listOf(ChatStreamEvent.Refused("cyber", null)))
        chat.send("Second")
        val refused = chat.state.messages.peek().last()
        assertFalse(chat.state.retry(completed.id), "only the last reply can be retried")

        fake.scriptedResponses.addLast(
            listOf(ChatStreamEvent.TextDelta("Clean answer"), ChatStreamEvent.Completed("end_turn"))
        )
        assertTrue(chat.state.retry(refused.id))
        flush()
        val messages = chat.state.messages.peek()
        assertEquals(4, messages.size, "the refused reply is replaced, not kept beside the new one")
        assertEquals("Clean answer", messages.last().text.peek())
        assertNull(messages.last().errorMessage.peek())
        val convId = assertNotNull(chat.state.activeConversationId.peek())
        assertEquals(messages.map { it.id }, chat.repository.loadMessages(convId).map { it.id })
    }

    @Test
    fun aReplyLeftStreamingByAKilledProcessOpensAsStopped() {
        val chat = TestChat()
        val conversation = Conversation("c", "Title", 1L, 1L)
        chat.repository.saveMessage(
            ChatMessage("q", "c", MessageRole.User, "Hi", createdAtMs = 1L),
            conversation,
        )
        chat.repository.saveMessage(
            ChatMessage(
                "a",
                "c",
                MessageRole.Assistant,
                "Half",
                status = MessageStatus.Streaming,
                createdAtMs = 2L,
            ),
            conversation,
        )
        chat.state.open("c")
        assertEquals(MessageStatus.Stopped, chat.state.messages.peek().last().status.peek())
        assertFalse(chat.state.isStreaming.peek())
    }

    @Test
    fun requestsUseGptLunaAtHighEffortAndReplayOnlyFinishedText() {
        val fake = FakeBackend(synchronous = true)
        val chat = TestChat(chat = fake)
        chat.send("First question")
        fake.scriptedResponses.addLast(listOf(ChatStreamEvent.TextDelta("Half an answ")))
        chat.send("Second question")
        chat.state.stop()
        chat.send("Go on")

        val last = fake.recordedRequests.last()
        assertEquals("openai/gpt-6-luna", last.modelId)
        assertEquals(ChatEffort.High, last.effort)
        assertEquals(
            listOf(
                MessageRole.User,
                MessageRole.Assistant,
                MessageRole.User,
                MessageRole.Assistant,
                MessageRole.User,
            ),
            last.messages.map { it.role },
        )
        assertEquals(
            "Half an answ",
            last.messages[3].text,
            "a stopped reply replays its partial text",
        )
        assertEquals(ChatModelOption.GptLuna, ChatModelOption.Default)
    }

    @Test
    fun aFinishedTurnNeverCancelsItsBackend() {
        val backend = ManualBackend()
        val chat = TestChat(chat = backend)
        chat.send("Hi")
        val sink = assertNotNull(backend.emit)
        sink(ChatStreamEvent.TextDelta("Hello"))
        sink(ChatStreamEvent.Completed("end_turn"))
        flush()
        assertEquals(MessageStatus.Complete, chat.state.messages.peek().last().status.peek())
        assertEquals(
            0,
            backend.cancelled,
            "cancelling a finished request would send fal a needless cancel",
        )
    }

    @Test
    fun closingTheRunnerSavesTheRunningReplyAsStopped() {
        val backend = ManualBackend()
        val chat = TestChat(chat = backend)
        chat.send("Long one")
        assertNotNull(backend.emit)(ChatStreamEvent.TextDelta("Part"))
        flush()
        chat.runner.close()
        flush()
        val convId = assertNotNull(chat.state.activeConversationId.peek())
        assertEquals(MessageStatus.Stopped, chat.repository.loadMessages(convId).last().status)
        assertEquals("Part", chat.repository.loadMessages(convId).last().text)
    }

    @Test
    fun retryIsRefusedWhileAReplyRuns() {
        val backend = ManualBackend()
        val chat = TestChat(chat = backend)
        chat.send("Hi")
        val streaming = chat.state.messages.peek().last()
        assertFalse(chat.state.retry(streaming.id), "a running reply can't be retried")
        assertTrue(chat.state.isStreaming.peek())
    }

    @Test
    fun requestTurnsMergeSameRoleTurnsAndEndOnTheUser() {
        fun m(role: MessageRole, text: String, status: MessageStatus = MessageStatus.Complete) =
            crow.raven.conversation.LiveMessage(
                "x$text",
                "c",
                role,
                0L,
                initialText = text,
                initialStatus = status,
            )
        val turns =
            crow.raven.conversation.Turns.requestTurns(
                listOf(
                    m(
                        MessageRole.Assistant,
                        "leading reply",
                    ), // dropped: the list starts with the user
                    m(MessageRole.User, "a"),
                    m(
                        MessageRole.Assistant,
                        "",
                        MessageStatus.Error,
                    ), // empty failure: sends nothing
                    m(MessageRole.User, "b"), // merged with "a"
                    m(MessageRole.Assistant, "answer"),
                    m(MessageRole.Assistant, "streaming", MessageStatus.Streaming), // left out
                )
            )
        assertEquals(
            listOf(MessageRole.User),
            turns.map { it.role },
            "a trailing assistant turn is stripped",
        )
        assertEquals("a\n\nb", turns.single().text)
    }

    @Test
    fun checkingTheVisibleReceiptDoesNotWalkTheConversation() {
        val chat = TestChat()
        try {
            val reply =
                LiveMessage(
                    "reply",
                    "chat",
                    MessageRole.Assistant,
                    1L,
                    initialStatus = MessageStatus.Streaming,
                )
            val user = LiveMessage("user", "chat", MessageRole.User, 0L)
            val history =
                object : AbstractList<LiveMessage>() {
                    var reads = 0
                    override val size = 10_000

                    override fun get(index: Int): LiveMessage {
                        reads++
                        return when (index) {
                            lastIndex -> reply
                            lastIndex - 1 -> user
                            else -> LiveMessage("old-$index", "chat", MessageRole.User, 0L)
                        }
                    }
                }
            chat.state.messages.value = history
            history.reads = 0
            assertFalse(chat.state.isUserMessageSeenAt(history.lastIndex - 1))
            reply.thinking.value = "Thinking"
            assertTrue(chat.state.isUserMessageSeenAt(history.lastIndex - 1))
            assertEquals(2, history.reads, "one neighboring reply per check")
        } finally {
            chat.close()
        }
    }

    @Test
    fun isUserMessageSeenStaysFalseOnMissingKeyAndNetworkFailureAndTurnsTrueOnResponse() {
        val fake = FakeBackend(synchronous = true)
        val noKey = TestChat(chat = fake, backend = BackendMode.OpenRouter)
        noKey.send("Hello without key")
        val missingKeyUser = noKey.state.messages.peek().first()
        assertFalse(
            noKey.state.isUserMessageSeen(missingKeyUser.id),
            "MissingKey preflight failure must keep user message Sent, not Seen",
        )

        val backend = ManualBackend()
        val chat = TestChat(chat = backend)
        chat.send("Waiting for response")
        val pendingUser = chat.state.messages.peek().first()
        assertFalse(
            chat.state.isUserMessageSeen(pendingUser.id),
            "Before any model token/thinking arrives, user message is Sent, not Seen",
        )
        assertNotNull(backend.emit)(ChatStreamEvent.ThinkingDelta("Thinking..."))
        flush()
        assertTrue(
            chat.state.isUserMessageSeen(pendingUser.id),
            "Once thinking streams from the model, user message becomes Seen",
        )
    }

    @Test
    fun stoppingMidThoughtPreservesMeasuredThinkingDuration() {
        var nowMs = 10_000L
        val backend = ManualBackend()
        val chat = TestChat(chat = backend, customClock = { nowMs })
        chat.send("Think carefully")
        assertNotNull(backend.emit)(ChatStreamEvent.ThinkingDelta("Considering step 1..."))
        flush()
        nowMs += 4_000L
        chat.state.stop()
        flush()
        val stopped = chat.state.messages.peek().last()
        assertEquals(MessageStatus.Stopped, stopped.status.peek())
        assertEquals(
            4,
            stopped.thinkingDurationSeconds.peek(),
            "stopping mid-thought must preserve measured thinking duration",
        )
    }
}
