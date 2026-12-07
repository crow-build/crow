package crow.raven.conversation

import crow.raven.data.ChatErrorKind
import crow.raven.data.ChatMessage
import crow.raven.data.Conversation
import crow.raven.data.ConversationRepository
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.signals.Read
import crow.signals.Signal
import crow.signals.derived
import crow.signals.signal
import java.util.UUID

/**
 * The open conversation: its messages as one log, sending, retrying a failed reply, stopping,
 * answering an approval. Replies come from [ravenReplies] in a raven's conversation
 * ([isRavenConversation]) and from [runner] in a chat from before ravens; storage is
 * [repository]'s.
 */
public class ConversationState(
    private val repository: ConversationRepository,
    private val runner: TurnRunner,
    private val ravenReplies: Replier? = null,
    private val isRavenConversation: (conversationId: String) -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
    private val ids: () -> String = { UUID.randomUUID().toString() },
) {
    /** Saved conversations, newest first. */
    public val conversations: Read<List<Conversation>>
        get() = repository.conversations.items

    /** The open conversation's id, or `null` for an unsent new chat. */
    public val activeConversationId: Signal<String?> = signal(null)

    /** The open conversation's messages, oldest first; stable while the last reply streams. */
    public val messages: Signal<List<LiveMessage>> = signal(emptyList())

    /** `true` while a reply streams, makes its image, or waits for an approval. */
    public val isStreaming: Read<Boolean> = derived {
        runner.isRunning.value || ravenReplies?.isRunning?.value == true
    }

    /** The replier for [conversationId]. */
    private fun replier(conversationId: String): Replier =
        if (ravenReplies != null && isRavenConversation(conversationId)) ravenReplies else runner

    private fun stopAll() {
        runner.stop()
        ravenReplies?.stop()
    }

    /** The open conversation's metadata, or `null` for a new chat. Tracked. */
    public fun currentConversation(): Conversation? {
        val id = activeConversationId.value ?: return null
        return repository.conversations.observe(id).value
    }

    /** Starts an empty new chat. */
    public fun startNew() {
        stopAll()
        activeConversationId.value = null
        messages.value = emptyList()
    }

    /** Opens [conversationId]. */
    public fun open(conversationId: String) {
        stopAll()
        activeConversationId.value = conversationId
        val images = runner.images?.media?.items?.peek().orEmpty().associateBy { it.messageId }
        messages.value =
            repository.loadMessages(conversationId).map { snap ->
                // A reply left Streaming by a killed process is shown as Stopped.
                val restored =
                    if (snap.status == MessageStatus.Streaming)
                        snap.copy(status = MessageStatus.Stopped)
                    else snap
                LiveMessage.fromSnapshot(restored).also { live ->
                    val image = images[live.id] ?: return@also
                    live.image.value = image
                    // Early builds saved image replies without their prompt; the media record keeps
                    // it.
                    if (live.imagePrompt.peek() == null) live.imagePrompt.value = image.prompt
                }
            }
    }

    /**
     * Deletes [conversationId] with its messages and images, then calls [then], on any thread, once
     * its replier has let go of it (a raven's log closes after the work queued on it).
     */
    public fun delete(conversationId: String, then: () -> Unit = {}) {
        if (activeConversationId.peek() == conversationId) startNew()
        runner.images?.media?.deleteThread(conversationId)
        repository.deleteConversation(conversationId)
        replier(conversationId).forget(conversationId, then)
    }

    /** Sends [rawText] as the next user message and streams the reply. */
    public fun send(rawText: String): Boolean {
        val text = rawText.trim()
        if (text.isEmpty() || isStreaming.peek()) return false
        val now = nextTime()
        val conversation = touch(preview = text, now = now)
        val user = LiveMessage(ids(), conversation.id, MessageRole.User, now, initialText = text)
        repository.saveMessage(user.toSnapshot(), conversation)
        reply(after = messages.peek() + user, at = now + 1L)
        return true
    }

    /**
     * Retries the last reply when it didn't complete (failed, refused or stopped): it is replaced
     * by a new one. The conversation stays one log (RAVEN.md R1).
     */
    public fun retry(messageId: String): Boolean {
        if (isStreaming.peek()) return false
        val current = messages.peek()
        val last = current.lastOrNull() ?: return false
        if (last.id != messageId || last.role != MessageRole.Assistant) return false
        if (last.status.peek() == MessageStatus.Complete) return false
        repository.deleteMessage(last.id)
        reply(after = current.dropLast(1), at = nextTime(after = current.dropLast(1)))
        return true
    }

    /** Stops the streaming reply, keeping what arrived. */
    public fun stop() {
        stopAll()
    }

    /** Answers the approval the running reply waits for: the raven goes on, or is told no. */
    public fun answer(approved: Boolean) {
        val id = activeConversationId.peek() ?: return
        replier(id).answer(approved)
    }

    /**
     * Starts the open conversation fresh for its raven: what came before stays here, out of the
     * raven's sight (`RAVEN-R5C.md` §3.2), below a divider on the last message.
     */
    public fun startFresh() {
        val id = activeConversationId.peek() ?: return
        replier(id).startFresh(id)
        val last = messages.peek().lastOrNull() ?: return
        if (last.freshAfter.peek()) return
        last.freshAfter.value = true
        // A reply still settling saves again later; its snapshot carries the mark too.
        repository.conversation(id)?.let { repository.saveMessage(last.toSnapshot(), it) }
    }

    /** Whether Start fresh would change anything: the last message isn't already behind one. Tracked. */
    public val canStartFresh: Read<Boolean> = derived(lazy = true) {
        // Lazy: it reads every message's mark, so it lets go of them while no screen shows it.
        val last = messages.value.lastOrNull()
        last != null && !last.freshAfter.value
    }

    /**
     * Returns `true` when [userMessageId] has actually been absorbed by the model (i.e. its
     * following assistant reply completed, was refused, or already started streaming tokens /
     * thinking / an image tool call), rather than failing locally before reaching the model
     * (`MissingKey`, `Network`, `InvalidRequest`, `Auth`). Tracked.
     */
    public fun isUserMessageSeen(userMessageId: String): Boolean {
        val current = messages.value
        val idx = current.indexOfFirst { it.id == userMessageId }
        if (idx < 0) return false
        val next = current.getOrNull(idx + 1) ?: return false
        if (next.role != MessageRole.Assistant) return false
        return when (next.status.value) {
            MessageStatus.Complete,
            MessageStatus.Refused -> true
            MessageStatus.Streaming,
            MessageStatus.Stopped ->
                next.text.value.isNotEmpty() ||
                    next.thinking.value.isNotEmpty() ||
                    next.imagePrompt.value != null ||
                    next.steps.value.isNotEmpty()
            MessageStatus.Error -> {
                val kind = next.errorKind.value
                val preflightOrTransportFailure =
                    kind == ChatErrorKind.MissingKey ||
                        kind == ChatErrorKind.Network ||
                        kind == ChatErrorKind.InvalidRequest ||
                        kind == ChatErrorKind.Auth
                !preflightOrTransportFailure &&
                    (next.text.value.isNotEmpty() ||
                        next.thinking.value.isNotEmpty() ||
                        next.steps.value.isNotEmpty())
            }
        }
    }

    /**
     * A timestamp after the last message: the log is ordered by time, so two turns within the same
     * millisecond must not swap places when the conversation is reopened.
     */
    private fun nextTime(after: List<LiveMessage> = messages.peek()): Long =
        maxOf(clock(), (after.lastOrNull()?.createdAtMs ?: Long.MIN_VALUE) + 1L)

    private fun reply(after: List<LiveMessage>, at: Long) {
        val convId = activeConversationId.peek() ?: return
        val reply =
            LiveMessage(
                ids(),
                convId,
                MessageRole.Assistant,
                at,
                initialStatus = MessageStatus.Streaming,
            )
        messages.value = after + reply
        replier(convId).start(reply, history = after) { settled -> save(settled) }
    }

    /** Creates or refreshes the open conversation for a new turn led by [preview]. */
    private fun touch(preview: String, now: Long): Conversation {
        val existing = activeConversationId.peek()?.let(repository::conversation)
        if (existing != null) {
            return existing.copy(
                title =
                    if (existing.title == Turns.DEFAULT_TITLE) Turns.title(preview)
                    else existing.title,
                updatedAtMs = now,
                lastPreview = Turns.preview(preview),
            )
        }
        val id = activeConversationId.peek() ?: ids().also { activeConversationId.value = it }
        return Conversation(id, Turns.title(preview), now, now, Turns.preview(preview))
    }

    private fun save(reply: LiveMessage) {
        val snap: ChatMessage = reply.toSnapshot()
        val now = clock()
        val existing = repository.conversation(reply.conversationId)
        val preview =
            when {
                snap.text.isNotBlank() -> Turns.preview(snap.text)
                snap.errorMessage != null -> Turns.preview(snap.errorMessage)
                else -> existing?.lastPreview.orEmpty()
            }
        val conversation =
            (existing ?: Conversation(reply.conversationId, Turns.DEFAULT_TITLE, now, now)).copy(
                updatedAtMs = now,
                lastPreview = preview,
            )
        repository.saveMessage(snap, conversation)
    }
}
