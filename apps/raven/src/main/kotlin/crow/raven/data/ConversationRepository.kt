package crow.raven.data

import crow.genui.GenUiSpec
import crow.genui.GenUiValue
import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import crow.store.ReactiveStore
import crow.store.StoreCodec
import crow.store.StoreCodecs
import crow.store.StoreCollection
import crow.store.StoreIndex

/**
 * Conversations and their messages, persisted in `crow-store`: one log per conversation, ordered by
 * time (no versions; RAVEN.md R1). Conversations are kept newest first.
 *
 * Settings live in [ChatSettings]; API keys never touch this plaintext store ([ApiKeyStore]).
 */
public class ConversationRepository(private val store: ReactiveStore) {
    public val conversations: StoreCollection<Conversation> =
        store.collection(CONVERSATIONS, idOf = { it.id }, codec = ConversationCodec)

    public val messages: StoreCollection<ChatMessage> =
        store.collection(MESSAGES, idOf = { it.id }, codec = MessageCodec)

    private val messagesByConversation: StoreIndex<String, ChatMessage> =
        messages.index("byConversation") { it.conversationId }

    /** The person's answers on the cards in replies (`RAVEN-R10.md` §6), one record per card. */
    internal val cardStates: StoreCollection<CardState> =
        store.collection(CARD_STATES, idOf = { it.id }, codec = CardStateCodec)

    private val cardStatesByMessage: StoreIndex<String, CardState> = cardStates.index("byMessage") { it.messageId }

    private val cardStatesByConversation: StoreIndex<String, CardState> =
        cardStates.index("byConversation") { it.conversationId }

    /**
     * The answers saved for the card in [messageId]'s Markdown block [blockId], or none. A record
     * that doesn't parse is dropped, and the card starts over from its spec.
     */
    public fun cardEdits(messageId: String, blockId: Long): Map<String, GenUiValue> {
        val record = cardStates.byId(CardState.id(messageId, blockId)) ?: return emptyMap()
        val edits = CardState.decodeEdits(record.json)
        if (edits == null) cardStates.delete(record.id)
        return edits.orEmpty()
    }

    /** Saves [edits] as the answers on [messageId]'s card in block [blockId]; none deletes them. */
    public fun saveCardEdits(conversationId: String, messageId: String, blockId: Long, edits: Map<String, GenUiValue>) {
        val id = CardState.id(messageId, blockId)
        if (edits.isEmpty()) {
            cardStates.delete(id)
        } else {
            cardStates.upsert(CardState(id, conversationId, messageId, CardState.encodeEdits(edits)))
        }
    }

    /** The conversation with [id], or `null`. Untracked. */
    public fun conversation(id: String): Conversation? = conversations.byId(id)

    /** Creates or updates [conversation] at its place in the newest-first order. */
    public fun saveConversation(conversation: Conversation) {
        val index =
            conversations.items.peek().count {
                it.id != conversation.id && it.updatedAtMs > conversation.updatedAtMs
            }
        conversations.upsertAt(conversation, index)
    }

    /** Saves [message] and its [conversation]'s metadata in one transaction. */
    public fun saveMessage(message: ChatMessage, conversation: Conversation) {
        store.transaction {
            messages.upsert(message)
            saveConversation(conversation)
        }
    }

    /** Removes [messageId] (a failed reply being retried) and its cards' answers. */
    public fun deleteMessage(messageId: String) {
        store.transaction {
            for (card in cardStatesByMessage.get(messageId).peek()) cardStates.delete(card.id)
            messages.delete(messageId)
        }
    }

    /** Deletes [conversationId] with all of its messages and cards' answers in one transaction. */
    public fun deleteConversation(conversationId: String) {
        store.transaction {
            for (card in cardStatesByConversation.get(conversationId).peek()) cardStates.delete(card.id)
            for (msg in messagesByConversation.get(conversationId).peek()) messages.delete(msg.id)
            conversations.delete(conversationId)
        }
    }

    /** [conversationId]'s messages, oldest first. */
    public fun loadMessages(conversationId: String): List<ChatMessage> =
        messagesByConversation.get(conversationId).peek().sortedBy { it.createdAtMs }

    internal companion object {
        const val CONVERSATIONS: String = "conversations"
        const val MESSAGES: String = "messages"
        const val CARD_STATES: String = "genui_state"
    }
}

/** The answers on one card: [json] is its edits as one JSON object of path to value. */
internal data class CardState(val id: String, val conversationId: String, val messageId: String, val json: String) {
    companion object {
        fun id(messageId: String, blockId: Long): String = "$messageId:$blockId"

        fun encodeEdits(edits: Map<String, GenUiValue>): String =
            JsonValue.Obj(edits.mapValues { (_, value) -> value.toJson() }).toJsonString()

        /** The edits in [json], or `null` when it isn't an object of state values. */
        fun decodeEdits(json: String): Map<String, GenUiValue>? {
            val obj = JsonParser.parse(json).getOrNull() as? JsonValue.Obj ?: return null
            return obj.fields.mapValues { (_, value) -> GenUiValue.fromJson(value) ?: return null }
        }
    }
}

internal object CardStateCodec : StoreCodec<CardState> {
    override fun encode(value: CardState): String =
        StoreCodecs.packFields(listOf(value.id, value.conversationId, value.messageId, value.json))

    override fun decode(raw: String): CardState {
        val f = StoreCodecs.unpackFields(raw)
        return CardState(f.getOrElse(0) { "" }, f.getOrElse(1) { "" }, f.getOrElse(2) { "" }, f.getOrElse(3) { "" })
    }
}

/**
 * Conversation records: id, title, created, updated, preview. Schema 1 had a sixth field, the
 * version selections; [ChatStore]'s migration drops it.
 */
internal object ConversationCodec : StoreCodec<Conversation> {
    override fun encode(value: Conversation): String =
        StoreCodecs.packFields(
            listOf(
                value.id,
                value.title,
                value.createdAtMs.toString(),
                value.updatedAtMs.toString(),
                value.lastPreview,
            )
        )

    override fun decode(raw: String): Conversation {
        val f = StoreCodecs.unpackFields(raw)
        return Conversation(
            id = f.getOrElse(0) { "" },
            title = f.getOrElse(1) { DEFAULT_TITLE },
            createdAtMs = f.getOrElse(2) { "0" }.toLongOrNull() ?: 0L,
            updatedAtMs = f.getOrElse(3) { "0" }.toLongOrNull() ?: 0L,
            lastPreview = f.getOrElse(4) { "" },
        )
    }

    const val DEFAULT_TITLE: String = "New chat"
}

/**
 * Message records. Field positions are kept from earlier layouts so old records still decode: 9 and
 * 11 are retired (always empty), 10 held the parent message in schema 1. 13 holds the reply's steps,
 * one per line as `<state>|<title>`, then a tab and `{"detail":…,"sources":[[title,url],…]}` when it
 * has any; 14 is `1` when the person started fresh after the message;
 * 15 holds the durable `runId` for raven runs; 16 holds the timer label when a timer woke the reply;
 * 17 holds the sender raven's name when another raven woke the reply (`RAVEN-R8.md` §7); 18 is `1`
 * when the reply was written after reading outside content and 19 lists where it came from, one per
 * line (`RAVEN-R10.md` §6); 20 lists the workspace paths of the pictures sent with it. A record from before 18 existed that holds a `crow-ui` card decodes as
 * tainted: nothing recorded where its card came from, so it confirms like an outside one.
 */
internal object MessageCodec : StoreCodec<ChatMessage> {
    override fun encode(value: ChatMessage): String =
        StoreCodecs.packFields(
            listOf(
                value.id,
                value.conversationId,
                value.role.name,
                value.text,
                value.thinking,
                value.status.name,
                value.errorMessage.orEmpty(),
                value.errorKind?.name.orEmpty(),
                value.createdAtMs.toString(),
                "",
                "",
                "",
                value.imagePrompt.orEmpty(),
                value.steps.joinToString("\n", transform = ::encodeStep),
                if (value.freshAfter) "1" else "",
                value.runId.orEmpty(),
                value.timerLabel.orEmpty(),
                value.senderLabel.orEmpty(),
                if (value.tainted) "1" else "0",
                value.taintSources.joinToString("\n") { it.replace('\n', ' ') },
                value.photos.joinToString("\n"),
            )
        )

    override fun decode(raw: String): ChatMessage {
        val f = StoreCodecs.unpackFields(raw)
        return ChatMessage(
            id = f.getOrElse(0) { "" },
            conversationId = f.getOrElse(1) { "" },
            role =
                MessageRole.entries.firstOrNull { it.name == f.getOrElse(2) { "" } }
                    ?: MessageRole.User,
            text = f.getOrElse(3) { "" },
            thinking = f.getOrElse(4) { "" },
            status =
                MessageStatus.entries.firstOrNull { it.name == f.getOrElse(5) { "" } }
                    ?: MessageStatus.Complete,
            errorMessage = f.getOrElse(6) { "" }.ifEmpty { null },
            errorKind =
                f.getOrElse(7) { "" }
                    .let { name -> ChatErrorKind.entries.firstOrNull { it.name == name } },
            createdAtMs = f.getOrElse(8) { "0" }.toLongOrNull() ?: 0L,
            imagePrompt = f.getOrNull(12)?.ifEmpty { null },
            steps = decodeSteps(f.getOrNull(13).orEmpty()),
            freshAfter = f.getOrNull(14) == "1",
            runId = f.getOrNull(15)?.ifEmpty { null },
            timerLabel = f.getOrNull(16)?.ifEmpty { null },
            senderLabel = f.getOrNull(17)?.ifEmpty { null },
            tainted = f.getOrNull(18)?.let { it == "1" } ?: hasCard(f.getOrElse(3) { "" }),
            taintSources = f.getOrNull(19).orEmpty().lines().filter { it.isNotEmpty() },
            photos = f.getOrNull(20).orEmpty().lines().filter { it.isNotEmpty() },
        )
    }

    private val cardFence = Regex("(?m)^ {0,3}(`{3,}|~{3,})[ \\t]*${GenUiSpec.FENCE_LANGUAGE}\\b")

    private fun hasCard(text: String): Boolean = cardFence.containsMatchIn(text)

    private fun decodeSteps(packed: String): List<ReplyStep> =
        packed.lineSequence()
            .filter { it.isNotEmpty() }
            .map { line ->
                val state = StepState.entries.firstOrNull { line.startsWith(it.name + "|") }
                // A step still running when the process died never finished.
                val stored = state ?: StepState.Done
                val text = if (state == null) line else line.substring(state.name.length + 1)
                val extra =
                    text.substringAfter('\t', "").ifEmpty { null }
                        ?.let { ((JsonParser.parse(it) as? ParseResult.Success)?.value as? JsonValue.Obj)?.fields }
                ReplyStep(
                    title = text.substringBefore('\t'),
                    state = if (stored == StepState.Running) StepState.Failed else stored,
                    detail = (extra?.get("detail") as? JsonValue.Str)?.value.orEmpty(),
                    sources =
                        (extra?.get("sources") as? JsonValue.Arr)?.elements.orEmpty().mapNotNull { source ->
                            val pair = (source as? JsonValue.Arr)?.elements.orEmpty()
                            val title = (pair.getOrNull(0) as? JsonValue.Str)?.value ?: return@mapNotNull null
                            val url = (pair.getOrNull(1) as? JsonValue.Str)?.value ?: return@mapNotNull null
                            ReplySource(title, url)
                        },
                )
            }
            .toList()

    /** One line: titles lose their line breaks and tabs, and JSON escapes its own. */
    private fun encodeStep(step: ReplyStep): String {
        val line = "${step.state.name}|${step.title.replace('\n', ' ').replace('\t', ' ')}"
        if (step.detail.isEmpty() && step.sources.isEmpty()) return line
        val extra =
            JsonValue.Obj(
                linkedMapOf(
                    "detail" to JsonValue.Str(step.detail),
                    "sources" to
                        JsonValue.Arr(
                            step.sources.map { JsonValue.Arr(listOf(JsonValue.Str(it.title), JsonValue.Str(it.url))) }
                        ),
                )
            )
        return "$line\t${extra.toJsonString()}"
    }
}
