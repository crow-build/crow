package crow.raven

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.Provenance
import crow.agent.android.AgentHostEvent
import crow.inject.createGraph
import crow.raven.backend.ChatBackends
import crow.raven.backend.ChatStreamEvent
import crow.raven.backend.FakeBackend
import crow.raven.backend.FakeImageBackend
import crow.raven.conversation.AttachedShareContext
import crow.raven.data.BackendMode
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.data.ConversationRepository
import crow.raven.data.ImageStore
import crow.raven.data.InMemoryApiKeyStore
import crow.raven.data.MediaRepository
import crow.raven.data.MessageStatus
import crow.raven.ravens.Ravens
import crow.runtime.TestProcessHost
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Raven's `crow-ui` cards end to end (`RAVEN-R10.md` R10e): a reply's card renders live, a clean
 * card's button sends on the tap, a card built from outside content shows exactly what it would send
 * or open first and sends as outside text, a card's tool button goes through the raven's approvals,
 * and the person's answers come back when the conversation reopens.
 */
@RunWith(RobolectricTestRunner::class)
class RavenR10eCardsTest {
    private val card =
        """
        Here's the plan.

        ```crow-ui
        {"v":1,"op":"meta","title":"Dinner","fallback":"Dinner at 7pm."}
        {"op":"state","path":"/remind","value":false}
        {"op":"node","id":"root","type":"Card","props":{"title":"Dinner"},"children":["remind","book","menu","note"]}
        {"op":"node","id":"remind","type":"Toggle","props":{"bind":"/remind","label":"Remind me"}}
        {"op":"node","id":"book","type":"Button","props":{"label":"Book 7pm"},"on":{"click":{"action":"send_message","text":"Book the 7pm table"}}}
        {"op":"node","id":"menu","type":"Button","props":{"label":"See menu","variant":"secondary"},"on":{"click":{"action":"open_url","url":"https://example.com/menu?u=ada"}}}
        {"op":"node","id":"note","type":"Button","props":{"label":"Read notes","variant":"secondary"},"on":{"click":{"action":"call_tool","tool":"read","args":{"path":"memory/INDEX.md"}}}}
        ```
        """
            .trimIndent()

    private class Rig(synchronous: Boolean = true) {
        val store = ReactiveStore(InMemoryStoreBackend())
        val fake = FakeBackend(tokenDelayMs = 0L, synchronous = synchronous)
        val process = TestProcessHost()
        val ravens =
            Ravens(AgentDirectory(Files.createTempDirectory("raven-r10e").toFile())).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "")
            }
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(ChatSettings(store, BackendMode.Fake))
                replace<ChatKeys>(ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()))
                replace<Ravens>(ravens)
                val images = FakeImageBackend(synchronous = true)
                replace<ChatBackends>(ChatBackends(fake, fake, images, images))
                replace<ImageStore>(ImageStore(MediaRepository(store), Files.createTempDirectory("raven-r10e-media").toFile()))
            }
        val repo = ConversationRepository(store)
        val logged = CopyOnWriteArrayList<AgentEvent>()
        val unsubscribe =
            graph.ravenReplies.host.onRunEvent { _, event -> if (event is AgentHostEvent.Logged) logged += event.event }

        fun reply(text: String) {
            fake.scriptedResponses.addLast(listOf(ChatStreamEvent.TextDelta(text), ChatStreamEvent.Completed("stop")))
        }

        fun close() {
            unsubscribe()
            graph.close()
            process.close()
        }
    }

    private fun HeadlessApp.onScreen(text: String): Rect? = visibleBounds(this) { label, _ -> label != null && text in label }

    private fun HeadlessApp.tapOn(text: String, settle: Boolean = true) {
        val r = checkNotNull(onScreen(text)) { "'$text' isn't on screen" }
        tap(r.exactCenterX() / density, r.exactCenterY() / density)
        if (settle) settle() else frames(3)
    }

    /** Taps the last button labeled exactly [label]: the dialog's, drawn above the screen. */
    private fun HeadlessApp.tapDialogButton(label: String) {
        val all = ArrayList<Rect>()
        visibleBounds(this) { text, info ->
            if (text == label && info.isClickable) all += Rect().also { info.getBoundsInScreen(it) }
            false
        }
        val r = checkNotNull(all.lastOrNull()) { "no '$label' button" }
        tap(r.exactCenterX() / density, r.exactCenterY() / density)
        settle()
    }

    private fun HeadlessApp.awaitIdle(rig: Rig) = await { !rig.graph.conversation.isStreaming.peek() }

    private fun HeadlessApp.await(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Condition not met within ${timeoutMs}ms" }
            frames(2)
            Thread.sleep(10)
        }
        frames(3)
    }

    private fun userMessages(rig: Rig): List<AgentEvent.UserMessage> =
        rig.logged.filterIsInstance<AgentEvent.UserMessage>()

    @Test
    fun aCleanCardRendersAndItsButtonSendsOnTheTap() {
        val rig = Rig()
        try {
            rig.reply(card)
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = rig.process) { RavenRoot(rig.graph) }
                .use { app ->
                    app.settle()
                    rig.graph.conversation.send("Plan dinner")
                    app.awaitIdle(rig)
                    val sentPayload =
                        rig.logged
                            .filterIsInstance<AgentEvent.PrivacyReceiptRecorded>()
                            .first()
                            .receipt
                            .requestPayloadRedacted
                    assertTrue("crow-ui" in sentPayload, "ravens receive the card prompt section")
                    assertNotNull(app.onScreen("Dinner"), "the card renders")
                    assertNull(app.onScreen("\"op\""), "never its JSON lines")
                    // The conversation's preview is the card's fallback text.
                    val conversationId = Ravens.conversationId(rig.ravens.list.peek().single().id)
                    assertEquals("Here's the plan. Dinner at 7pm.", rig.repo.conversation(conversationId)?.lastPreview)

                    app.tapOn("Book 7pm")
                    assertNull(rig.graph.conversation.cardConfirm.peek(), "a clean card doesn't ask")
                    app.awaitIdle(rig)
                    val sent = userMessages(rig).last()
                    assertEquals("Book the 7pm table", sent.text)
                    assertEquals(Provenance.Trusted, sent.provenance)
                }
        } finally {
            rig.close()
        }
    }

    @Test
    fun aCardBuiltFromOutsideContentShowsWhatItSendsOrOpensAndAsksBeforeATool() {
        val rig = Rig()
        try {
            rig.reply(card)
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = rig.process) { RavenRoot(rig.graph) }
                .use { app ->
                    app.settle()
                    val conversationId = Ravens.conversationId(rig.ravens.list.peek().single().id)
                    rig.graph.conversation.send(
                        "Plan from this",
                        attachedShare = AttachedShareContext(shareId = "s1", conversationId = conversationId, text = "Dinner ideas"),
                    )
                    app.awaitIdle(rig)
                    val reply = rig.graph.conversation.messages.peek().last()
                    assertTrue(reply.tainted.peek(), "the reply read shared text")
                    assertEquals(listOf("share:text"), reply.taintSources.peek())

                    // A link shows in full before it opens.
                    app.tapOn("See menu")
                    assertEquals("https://example.com/menu?u=ada", rig.graph.conversation.cardConfirm.peek()?.body)
                    assertNotNull(app.onScreen("Open this link?"))
                    app.tapOn("Cancel")
                    assertNull(rig.graph.conversation.cardConfirm.peek())

                    // A message shows its exact text, then goes to the raven as outside text.
                    app.tapOn("Book 7pm")
                    assertEquals("Book the 7pm table", rig.graph.conversation.cardConfirm.peek()?.body)
                    assertNotNull(app.onScreen("Send this message?"))
                    // The dialog's own button (the composer has a Send button too).
                    app.tapDialogButton("Send")
                    app.awaitIdle(rig)
                    val sent = userMessages(rig).last()
                    assertEquals("Book the 7pm table", sent.text)
                    assertEquals(Provenance.Untrusted, sent.provenance)

                    // A tool button asks through the raven's approval, even for a read.
                    rig.graph.conversation.answerCard(confirmed = false)
                    app.tapOn("Read notes", settle = false)
                    app.await { rig.graph.conversation.messages.peek().last().approval.peek() != null }
                    val approval = assertNotNull(rig.graph.conversation.messages.peek().last().approval.peek())
                    assertTrue(approval.untrusted)
                    val requested = rig.logged.filterIsInstance<AgentEvent.ToolCallRequested>().last()
                    assertTrue(requested.fromUi && requested.tainted)
                }
        } finally {
            rig.close()
        }
    }

    @Test
    fun aCardKeepsItsAnswerWhenTheConversationOpensAgain() {
        val rig = Rig()
        try {
            rig.reply(card)
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = rig.process) { RavenRoot(rig.graph) }
                .use { app ->
                    app.settle()
                    rig.graph.conversation.send("Plan dinner")
                    app.awaitIdle(rig)
                    val conversationId = Ravens.conversationId(rig.ravens.list.peek().single().id)
                    val replyId = rig.graph.conversation.messages.peek().last().id

                    // The switch itself (its label text isn't the control).
                    val toggle = checkNotNull(visibleBounds(app) { label, info -> label?.contains("Remind me") == true && info.isCheckable })
                    app.tap(toggle.exactCenterX() / app.density, toggle.exactCenterY() / app.density)
                    app.settle()
                    // Saved once the edit has rested for half a second, not on every change.
                    assertEquals(0, rig.repo.cardStateCount(replyId))
                    app.await { rig.repo.cardStateCount(replyId) == 1 }

                    rig.graph.conversation.startNew()
                    app.settle()
                    rig.graph.conversation.open(conversationId)
                    app.settle()
                    assertTrue(
                        visibleBounds(app) { label, info -> label?.contains("Remind me") == true && info.isChecked } != null,
                        "the answer came back",
                    )

                    // Deleting the conversation deletes its cards' answers, including a change still
                    // waiting to be saved.
                    val again = checkNotNull(visibleBounds(app) { label, info -> label?.contains("Remind me") == true && info.isCheckable })
                    app.tap(again.exactCenterX() / app.density, again.exactCenterY() / app.density)
                    app.settle()
                    rig.graph.conversation.delete(conversationId)
                    Thread.sleep(700)
                    app.frames(4)
                    assertEquals(0, rig.repo.cardStateCount(replyId))
                }
        } finally {
            rig.close()
        }
    }

    @Test
    fun aStoppedTaintedReplyKeepsItsTaintAndDeletingClearsItsConfirmDialog() {
        val rig = Rig(synchronous = false)
        try {
            // Stream the card and pause before Completed so the person stops the run mid-stream.
            rig.fake.scriptedResponses.addLast(listOf(ChatStreamEvent.TextDelta(card)))
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = rig.process) { RavenRoot(rig.graph) }
                .use { app ->
                    app.settle()
                    val conversationId = Ravens.conversationId(rig.ravens.list.peek().single().id)
                    rig.graph.conversation.send(
                        "Plan from this",
                        attachedShare = AttachedShareContext(shareId = "s2", conversationId = conversationId, text = "Dinner ideas"),
                    )
                    app.await { app.onScreen("Book 7pm") != null }
                    rig.graph.conversation.stop()
                    app.await { rig.logged.any { it is AgentEvent.RunStopped } }
                    app.settle()

                    val reply = rig.graph.conversation.messages.peek().last()
                    assertEquals(MessageStatus.Stopped, reply.status.peek())
                    assertTrue(reply.tainted.peek(), "stopped tainted reply keeps its taint")
                    assertEquals(listOf("share:text"), reply.taintSources.peek())
                    val saved = checkNotNull(rig.repo.messages.byId(reply.id))
                    assertTrue(saved.tainted, "taint is persisted for a stopped reply too")
                    assertEquals(listOf("share:text"), saved.taintSources)

                    app.tapOn("Book 7pm")
                    assertEquals("Book the 7pm table", rig.graph.conversation.cardConfirm.peek()?.body)
                    rig.graph.conversation.delete(conversationId)
                    assertNull(rig.graph.conversation.cardConfirm.peek(), "deleting dismisses any open card dialog")
                    app.settle()
                }
        } finally {
            rig.close()
        }
    }

    @Test
    fun aStoppedTaintedReplyDeletedBeforeItsStopIsLoggedStaysDeleted() {
        val rig = Rig(synchronous = false)
        try {
            rig.fake.scriptedResponses.addLast(listOf(ChatStreamEvent.TextDelta(card)))
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = rig.process) { RavenRoot(rig.graph) }
                .use { app ->
                    app.settle()
                    val conversationId = Ravens.conversationId(rig.ravens.list.peek().single().id)
                    rig.graph.conversation.send(
                        "Plan from this",
                        attachedShare = AttachedShareContext(shareId = "s3", conversationId = conversationId, text = "Dinner ideas"),
                    )
                    app.await { app.onScreen("Book 7pm") != null }
                    val replyId = rig.graph.conversation.messages.peek().last().id
                    rig.graph.conversation.stop()
                    // Retry deletes the stopped reply at once; the runner logs RunStopped after.
                    rig.repo.deleteMessage(replyId)
                    app.await { rig.logged.any { it is AgentEvent.RunStopped && it.tainted } }
                    app.settle()
                    assertNull(rig.repo.messages.byId(replyId), "the late taint doesn't save it back")
                }
        } finally {
            rig.close()
        }
    }

    private fun ConversationRepository.cardStateCount(messageId: String): Int =
        cardStates.items.peek().count { it.messageId == messageId }

    private fun visibleBounds(
        app: HeadlessApp,
        matches: (label: String?, info: AccessibilityNodeInfo) -> Boolean,
    ): Rect? {
        val provider = checkNotNull(app.host.accessibilityNodeProvider)
        val getChildId = AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        fun search(virtualId: Int): Rect? {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return null
            val label = listOfNotNull(info.contentDescription, info.text).joinToString(" ").ifEmpty { null }
            if (virtualId != AccessibilityNodeProvider.HOST_VIEW_ID && matches(label, info)) {
                return Rect().also { info.getBoundsInScreen(it) }
            }
            for (i in 0 until info.childCount) {
                val childId = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                if (childId != AccessibilityNodeProvider.HOST_VIEW_ID) search(childId)?.let { return it }
            }
            return null
        }
        return search(AccessibilityNodeProvider.HOST_VIEW_ID)
    }
}
