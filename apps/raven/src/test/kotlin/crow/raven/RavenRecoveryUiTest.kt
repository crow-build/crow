package crow.raven

import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.FakeModelProvider
import crow.agent.FileAgentEventLog
import crow.agent.ModelResponse
import crow.agent.ModelToolCall
import crow.agent.Provenance
import crow.lens.LensTheme
import crow.raven.connect.OpenRouterConnector
import crow.raven.conversation.ConversationScreen
import crow.raven.data.ChatMessage
import crow.raven.data.Conversation
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.raven.ravens.Ravens
import crow.signals.flush
import crow.ui.test.headless
import java.io.File
import java.nio.file.Files
import kotlin.test.assertNotNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What the person sees when a raven's run comes back after the app was closed. */
@RunWith(RobolectricTestRunner::class)
class RavenRecoveryUiTest {
    /**
     * The chat opens at once and draws the reply from the store as stopped; recovery finds its
     * waiting approval a moment later. The row must follow, or the raven waits for an answer
     * nobody can give.
     */
    @Test
    fun anApprovalRecoveredAfterTheChatIsDrawnCanStillBeAnswered() {
        val root = Files.createTempDirectory("recovery-ui").toFile()
        val ravens = Ravens(AgentDirectory(root))
        val raven = ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        val conversationId = Ravens.conversationId(raven.id)
        val call = ModelToolCall("c1", "sh", """{"command":"echo hi"}""")
        FileAgentEventLog(File(ravens.directory.home(raven.id).root, "events.wal"), fsync = false).use { log ->
            log.append(AgentEvent.RunStarted("run_1", listOf(1L), 1_000L))
            log.append(AgentEvent.UserMessage("u1", "Say hi", Provenance.Trusted, 1_010L))
            log.append(AgentEvent.AssistantMessage("run_1", "On it.", toolCalls = listOf(call), timestampMillis = 1_020L))
            log.append(AgentEvent.ToolCallRequested("run_1", "c1", "sh", call.argumentsJson, tainted = false, timestampMillis = 1_030L))
            log.append(
                AgentEvent.ApprovalRequested(
                    runId = "run_1",
                    approvalId = "apr_1",
                    callId = "c1",
                    toolName = "sh",
                    argumentsJson = call.argumentsJson,
                    reason = "Approval required",
                    tainted = false,
                    timestampMillis = 1_040L,
                )
            )
        }
        val chat =
            TestChat(
                ravens = ravens,
                provider = FakeModelProvider(listOf(ModelResponse("Said hi."))),
                io = Dispatchers.IO,
                recoverOnStart = false,
            )
        val conversation = Conversation(conversationId, "Huginn", 1L, 200L)
        chat.repository.saveMessage(
            ChatMessage("u1", conversationId, MessageRole.User, "Say hi", createdAtMs = 100L),
            conversation,
        )
        chat.repository.saveMessage(
            ChatMessage(
                id = "reply",
                conversationId = conversationId,
                role = MessageRole.Assistant,
                text = "On it.",
                status = MessageStatus.Streaming,
                createdAtMs = 200L,
                runId = "run_1",
            ),
            conversation,
        )
        try {
            chat.state.open(conversationId)
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = chat.process) {
                    LensTheme(dark = false) {
                        ConversationScreen(
                            state = chat.state,
                            ravens = ravens,
                            settings = chat.settings,
                            keys = chat.keys,
                            connector =
                                OpenRouterConnector(chat.keys.openRouter, CoroutineScope(Dispatchers.Unconfined)),
                            onOpenRavens = {},
                            onOpenMedia = {},
                            onOpenSettings = {},
                            onOpenImage = {},
                        )
                    }
                }
                .use { app ->
                    app.settle()
                    assertNotNull(app.findOrNull("Stopped"), "drawn before recovery")

                    checkNotNull(chat.ravenReplies).host.recoverOpenRuns()
                    val deadline = System.currentTimeMillis() + 10_000L
                    while (app.findOrNull("Allow") == null) {
                        check(System.currentTimeMillis() < deadline) { "the approval never appeared" }
                        flush()
                        app.frames(2)
                        Thread.sleep(5L)
                    }
                }
        } finally {
            chat.close()
            root.deleteRecursively()
        }
    }
}
