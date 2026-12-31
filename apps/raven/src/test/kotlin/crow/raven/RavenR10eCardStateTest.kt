package crow.raven

import crow.genui.GenUiStandard
import crow.genui.GenUiStreamParser
import crow.genui.GenUiValue
import crow.raven.backend.FakeBackend
import crow.raven.conversation.CardActions
import crow.raven.conversation.CardConfirm
import crow.raven.conversation.LiveMessage
import crow.raven.conversation.ReplyCards
import crow.raven.data.CardState
import crow.raven.data.ChatMessage
import crow.raven.data.Conversation
import crow.raven.data.ConversationRepository
import crow.raven.data.MessageCodec
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.store.StoreCodecs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How Raven stores a reply's taint and its cards' answers (`RAVEN-R10.md` §6). */
class RavenR10eCardStateTest {
    private val cardText = "Pick one:\n\n```crow-ui\n{\"op\":\"node\",\"id\":\"root\",\"type\":\"Card\"}\n```"

    private fun reply(id: String = "m1", text: String = cardText) =
        ChatMessage(id = id, conversationId = "c1", role = MessageRole.Assistant, text = text, createdAtMs = 1L)

    @Test
    fun aReplysTaintAndItsSourcesRoundTrip() {
        val tainted = reply().copy(tainted = true, taintSources = listOf("web:example.com", "share:text"))
        assertEquals(tainted, MessageCodec.decode(MessageCodec.encode(tainted)))
        val clean = reply()
        assertEquals(clean, MessageCodec.decode(MessageCodec.encode(clean)))
    }

    @Test
    fun aRecordFromBeforeTaintWasSavedIsTaintedOnlyWhenItHoldsACard() {
        // Fields 0..17, as Raven wrote them before R10e.
        fun legacy(text: String): String =
            StoreCodecs.packFields(
                MessageCodec.encode(reply(text = text)).let(StoreCodecs::unpackFields).take(18)
            )
        assertTrue(MessageCodec.decode(legacy(cardText)).tainted, "nothing recorded where its card came from")
        assertTrue(MessageCodec.decode(legacy("Hi\n\n~~~~ crow-ui\n{}\n~~~~")).tainted)
        assertFalse(MessageCodec.decode(legacy("Plain answer with `crow-ui` in a sentence.")).tainted)
        assertFalse(MessageCodec.decode(legacy("```kotlin\nval x = 1\n```")).tainted)
    }

    @Test
    fun cardAnswersAreSavedPerCardAndAUnreadableOneIsDropped() {
        val repo = ConversationRepository(ReactiveStore(InMemoryStoreBackend()))
        repo.saveMessage(reply(), Conversation("c1", "Chat", 1L, 1L))
        val answers = mapOf("/remind" to GenUiValue.Bool(true), "/size" to GenUiValue.StrList(listOf("S", "M")))
        repo.saveCardEdits("c1", "m1", 3L, answers)
        assertEquals(answers, repo.cardEdits("m1", 3L))
        assertEquals(emptyMap(), repo.cardEdits("m1", 4L))

        // No answers left: no record.
        repo.saveCardEdits("c1", "m1", 3L, emptyMap())
        assertNull(repo.cardStates.byId(CardState.id("m1", 3L)))

        for (bad in listOf("not json", "[1]", """{"/x":{"nested":1}}""")) {
            repo.cardStates.upsert(CardState(CardState.id("m1", 5L), "c1", "m1", bad))
            assertEquals(emptyMap(), repo.cardEdits("m1", 5L), bad)
            assertNull(repo.cardStates.byId(CardState.id("m1", 5L)), "$bad is dropped")
        }
    }

    @Test
    fun cardAnswersGoWithTheirReplyAndTheirConversation() {
        val repo = ConversationRepository(ReactiveStore(InMemoryStoreBackend()))
        val conversation = Conversation("c1", "Chat", 1L, 1L)
        repo.saveMessage(reply("m1"), conversation)
        repo.saveMessage(reply("m2"), conversation)
        val on = mapOf("/remind" to GenUiValue.Bool(true))
        repo.saveCardEdits("c1", "m1", 1L, on)
        repo.saveCardEdits("c1", "m2", 1L, on)
        repo.saveCardEdits("c2", "m9", 1L, on)

        repo.deleteMessage("m1")
        assertEquals(emptyMap(), repo.cardEdits("m1", 1L))
        assertEquals(on, repo.cardEdits("m2", 1L))

        repo.deleteConversation("c1")
        assertEquals(emptyMap(), repo.cardEdits("m2", 1L))
        assertEquals(on, repo.cardEdits("m9", 1L), "another conversation keeps its answers")
    }

    private class RecordingActions : CardActions {
        val done = ArrayList<String>()
        var asked: CardConfirm? = null

        override fun sendFromCard(text: String, untrusted: Boolean) {
            done += "send:$text:$untrusted"
        }

        override fun callToolFromCard(toolName: String, argumentsJson: String, tainted: Boolean, taintSources: List<String>) {
            done += "tool:$toolName:$tainted:$taintSources"
        }

        override fun openUrlFromCard(url: String) {
            done += "open:$url"
        }

        override fun confirm(request: CardConfirm) {
            asked = request
        }
    }

    @Test
    fun aCardConfirmsWhileItsReplyIsStillBeingWrittenOrWhenItReadOutsideContent() {
        val repo = ConversationRepository(ReactiveStore(InMemoryStoreBackend()))
        fun live(status: MessageStatus, tainted: Boolean = false) =
            LiveMessage("m1", "c1", MessageRole.Assistant, 1L, initialStatus = status, initialTainted = tainted, initialTaintSources = if (tainted) listOf("web:a.b") else emptyList())

        // Done and clean: buttons act on the tap.
        val clean = RecordingActions()
        val cleanCards = ReplyCards(repo, clean, scope = null).cardsFor(live(MessageStatus.Complete), tainted = false)
        cleanCards.handler.onSendMessage("Yes", cleanCards.security)
        cleanCards.handler.onOpenUrl("https://a.b/x", cleanCards.security)
        cleanCards.handler.onCallTool("read", "{}", cleanCards.security)
        assertEquals(listOf("send:Yes:false", "open:https://a.b/x", "tool:read:false:[]"), clean.done)
        assertNull(clean.asked)

        // Taint that lands after the card was mounted clean counts before the card remounts.
        val late = RecordingActions()
        val lateMessage = live(MessageStatus.Complete)
        val lateCards = ReplyCards(repo, late, scope = null).cardsFor(lateMessage, tainted = false)
        lateMessage.tainted.value = true
        lateCards.handler.onSendMessage("Yes", lateCards.security)
        assertEquals("Yes", late.asked?.body)
        assertEquals(emptyList(), late.done)

        // Still streaming, failed mid-stream, or tainted: confirms and sends as outside text.
        for (message in listOf(live(MessageStatus.Streaming), live(MessageStatus.Error), live(MessageStatus.Complete, tainted = true))) {
            val actions = RecordingActions()
            val cards = ReplyCards(repo, actions, scope = null).cardsFor(message, tainted = message.tainted.peek())
            cards.handler.onSendMessage("Yes", cards.security)
            assertEquals("Yes", actions.asked?.body)
            assertEquals(emptyList(), actions.done)
            actions.asked?.run?.invoke()
            assertEquals(listOf("send:Yes:true"), actions.done)
            cards.handler.onOpenUrl("https://a.b/x?u=1", cards.security)
            assertEquals("https://a.b/x?u=1", actions.asked?.body)
            cards.handler.onCallTool("read", "{}", cards.security)
            assertEquals("tool:read:true:${message.taintSources.peek()}", actions.done.last(), "the raven's approval asks")
        }
    }

    @Test
    fun aLinkInTheTextOpensAndOneFromOutsideContentShowsItsAddressFirst() {
        val repo = ConversationRepository(ReactiveStore(InMemoryStoreBackend()))
        fun live(tainted: Boolean) =
            LiveMessage("m1", "c1", MessageRole.Assistant, 1L, initialStatus = MessageStatus.Complete, initialTainted = tainted)

        val clean = RecordingActions()
        ReplyCards(repo, clean, scope = null).openLink(live(tainted = false), "https://a.b/x")
        assertEquals(listOf("open:https://a.b/x"), clean.done)

        val outside = RecordingActions()
        ReplyCards(repo, outside, scope = null).openLink(live(tainted = true), "https://a.b/x?secret=1")
        assertEquals(emptyList(), outside.done)
        assertEquals("https://a.b/x?secret=1", outside.asked?.body)
        outside.asked?.run?.invoke()
        assertEquals(listOf("open:https://a.b/x?secret=1"), outside.done)
    }

    @Test
    fun aButtonSavesTheAnswersItActsOnBeforeActing() {
        val repo = ConversationRepository(ReactiveStore(InMemoryStoreBackend()))
        repo.saveMessage(reply(), Conversation("c1", "Chat", 1L, 1L))
        // A scope that never runs its work: only a flush saves before the delay.
        val parked = ArrayList<Runnable>()
        val scope = CoroutineScope(Job() + object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                parked += block
            }
        })
        val actions = RecordingActions()
        val cards = ReplyCards(repo, actions, scope).cardsFor(
            LiveMessage("m1", "c1", MessageRole.Assistant, 1L, initialStatus = MessageStatus.Complete),
            tainted = false,
        )
        assertTrue(cards.registry.state(2L).store.set("/remind", GenUiValue.Bool(true)))
        assertEquals(emptyMap(), repo.cardEdits("m1", 2L), "waits for the delay")
        cards.handler.onSendMessage("Book", cards.security)
        assertEquals(mapOf("/remind" to GenUiValue.Bool(true)), repo.cardEdits("m1", 2L))
        assertEquals(listOf("send:Book:false"), actions.done)
        scope.cancel()
    }

    @Test
    fun theDeviceCheckCardParsesCleanly() {
        val body = FakeBackend.DEMO_CARD.substringAfter("```crow-ui\n").substringBefore("```")
        val parser = GenUiStreamParser(GenUiStandard.catalog())
        parser.append(body)
        parser.close()
        assertEquals(emptyList(), parser.diagnostics)
        assertEquals(8, parser.spec.nodes.size)
    }
}
