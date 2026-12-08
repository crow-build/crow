package crow.raven.data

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

    /** Removes [messageId] (a failed reply being retried). */
    public fun deleteMessage(messageId: String) {
        messages.delete(messageId)
    }

    /** Deletes [conversationId] and all of its messages in one transaction. */
    public fun deleteConversation(conversationId: String) {
        store.transaction {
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
 * one per line as `<state>|<title>`; 14 is `1` when the person started fresh after the message;
 * 15 holds the durable `runId` for raven runs; 16 holds the timer label when a timer woke the reply;
 * 17 holds the sender raven's name when another raven woke the reply (`RAVEN-R8.md` §7).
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
                value.steps.joinToString("\n") { "${it.state.name}|${it.title.replace('\n', ' ')}" },
                if (value.freshAfter) "1" else "",
                value.runId.orEmpty(),
                value.timerLabel.orEmpty(),
                value.senderLabel.orEmpty(),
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
        )
    }

    private fun decodeSteps(packed: String): List<ReplyStep> =
        packed.lineSequence()
            .filter { it.isNotEmpty() }
            .map { line ->
                val state = StepState.entries.firstOrNull { line.startsWith(it.name + "|") }
                // A step still running when the process died never finished.
                val stored = state ?: StepState.Done
                ReplyStep(
                    title = if (state == null) line else line.substring(state.name.length + 1),
                    state = if (stored == StepState.Running) StepState.Failed else stored,
                )
            }
            .toList()
}
