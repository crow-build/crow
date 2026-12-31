package crow.raven.conversation

import crow.agent.GrantDuration
import crow.agent.PrivacyReceipt
import crow.agent.Provenance
import crow.lens.agent.LensGenUiCards
import crow.raven.data.ChatErrorKind
import crow.raven.data.ChatMessage
import crow.raven.data.Conversation
import crow.raven.data.ConversationRepository
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.raven.ravens.RavenReplies
import crow.signals.Read
import crow.signals.Signal
import crow.signals.derived
import crow.signals.signal
import crow.system.BiometricAvailability
import java.util.UUID
import kotlinx.coroutines.CoroutineScope

/**
 * The open conversation: its messages as one log, sending (including mid-run steering for ravens),
 * retrying a failed reply, stopping, and answering an approval.
 *
 * Raven conversations run on [ravenReplies] (`AgentHost`): switching ravens, rotating, or closing
 * the Activity only detaches and never stops active raven runs (`RAVEN-R6.md` §1). Legacy chats
 * from before ravens keep their single-turn [TurnRunner] behavior.
 */
public class ConversationState(
    private val repository: ConversationRepository,
    private val runner: TurnRunner,
    private val ravenReplies: RavenReplies? = null,
    private val isRavenConversation: (conversationId: String) -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
    private val ids: () -> String = { UUID.randomUUID().toString() },
    /** Opens an `https://` link outside the app. */
    private val openUrl: (String) -> Unit = {},
    /** Where card answers wait [ReplyCards.SAVE_DELAY_MS] before saving; `null` saves at once. */
    cardScope: CoroutineScope? = null,
) : CardActions {
    private val cards =
        ReplyCards(repository, this, cardScope) { source ->
            ravenReplies?.sourceName(source) ?: RavenReplies.shortTaintLabel(source)
        }

    /** A card's action waiting for the person to confirm it, or `null` (`RAVEN-R10.md` §5). */
    public val cardConfirm: Signal<CardConfirm?> = signal(null)

    /** The live cards for [message]'s reply text ([ReplyCards]). */
    internal fun cardsFor(message: LiveMessage, tainted: Boolean): LensGenUiCards = cards.cardsFor(message, tainted)

    /** Opens a link tapped in [message]'s text, asking first when the reply read outside content. */
    internal fun openLink(message: LiveMessage, url: String): Unit = cards.openLink(message, url)

    /** Does the confirmed card action, or drops it when [confirmed] is `false`. */
    public fun answerCard(confirmed: Boolean) {
        val request = cardConfirm.peek() ?: return
        cardConfirm.value = null
        if (confirmed) request.run()
    }

    override fun confirm(request: CardConfirm) {
        cardConfirm.value = request
    }

    override fun sendFromCard(text: String, untrusted: Boolean) {
        send(text, provenance = if (untrusted) Provenance.Untrusted else Provenance.Trusted)
    }

    override fun callToolFromCard(toolName: String, argumentsJson: String, tainted: Boolean, taintSources: List<String>) {
        val id = activeConversationId.peek() ?: return
        ravenReplies?.callTool(id, toolName, argumentsJson, tainted, taintSources)
    }

    override fun openUrlFromCard(url: String) {
        openUrl(url)
    }

    /** Saved conversations, newest first. */
    public val conversations: Read<List<Conversation>>
        get() = repository.conversations.items

    /** Every saved message of every conversation, for searching. */
    internal val allMessages: Read<List<ChatMessage>>
        get() = repository.messages.items

    /** What [conversationId] is called. */
    internal fun titleOf(conversationId: String): String =
        repository.conversation(conversationId)?.title ?: Turns.DEFAULT_TITLE

    /** The open conversation's id, or `null` for an unsent new chat. */
    public val activeConversationId: Signal<String?> = signal(null)

    /** The open conversation's messages, oldest first; stable while the last reply streams. */
    public val messages: Signal<List<LiveMessage>> = signal(emptyList())

    /**
     * `true` while the currently open conversation has an active reply (streaming, making an image,
     * or waiting for an approval).
     */
    public val isStreaming: Read<Boolean> = derived {
        val id = activeConversationId.value
        if (id != null && ravenReplies != null && isRavenConversation(id)) {
            ravenReplies.isRunning(id).value
        } else {
            runner.isRunning.value
        }
    }

    /**
     * `true` when the currently open conversation supports mid-run steering (Send stays enabled
     * alongside Stop while a raven run is active; `RAVEN-R6.md` §2).
     */
    public val canSteer: Read<Boolean> = derived {
        val id = activeConversationId.value
        id != null && ravenReplies != null && isRavenConversation(id)
    }

    private fun isRaven(conversationId: String?): Boolean =
        conversationId != null && ravenReplies != null && isRavenConversation(conversationId)

    /** The open conversation's metadata, or `null` for a new chat. Tracked. */
    public fun currentConversation(): Conversation? {
        val id = activeConversationId.value ?: return null
        return repository.conversations.observe(id).value
    }

    /** Starts an empty new legacy chat; detaches from any raven without stopping its run. */
    public fun startNew() {
        cards.clear()
        cardConfirm.value = null
        runner.stop()
        ravenReplies?.detach()
        activeConversationId.value = null
        messages.value = emptyList()
    }

    /**
     * Opens [conversationId]. Stops any running legacy [TurnRunner] turn, but only detaches from
     * any active raven run so background ravens keep running (`RAVEN-R6.md` §1).
     */
    public fun open(conversationId: String) {
        cards.clear()
        cardConfirm.value = null
        runner.stop()
        activeConversationId.value = conversationId
        val raven = isRaven(conversationId)
        val activeLive = if (raven) ravenReplies?.activeMessage(conversationId) else null
        val images = runner.images?.media?.items?.peek().orEmpty().associateBy { it.messageId }
        val loaded =
            repository.loadMessages(conversationId).map { snap ->
                // Match strictly by message id: a single run can span multiple bubbles (after
                // steering or a generated image), so earlier settled bubbles must stay distinct
                // from the active one.
                val matchesActive = activeLive != null && snap.id == activeLive.id
                if (matchesActive) {
                    activeLive
                } else {
                    // A reply left Streaming with no live in-memory run is shown as Stopped until
                    // (for ravens) AgentHost recovery either resumes it or settles it Stopped.
                    val restored =
                        if (snap.status == MessageStatus.Streaming)
                            snap.copy(status = MessageStatus.Stopped)
                        else snap
                    LiveMessage.fromSnapshot(restored).also { live ->
                        val image = images[live.id] ?: return@also
                        live.image.value = image
                        // Early builds saved image replies without their prompt; the media record
                        // keeps it.
                        if (live.imagePrompt.peek() == null) live.imagePrompt.value = image.prompt
                    }
                }
            }
        messages.value =
            if (activeLive != null && loaded.none { it.id == activeLive.id }) {
                loaded + activeLive
            } else {
                loaded
            }
        if (raven) {
            ravenReplies?.attach(conversationId, ::syncLiveMessage, ::dropLiveMessage)
        } else {
            ravenReplies?.detach()
        }
    }

    /**
     * Deletes [conversationId] with its messages and images, then calls [then], on any thread, once
     * its replier has let go of it (a raven's `AgentHost` slot drains and closes first).
     */
    public fun delete(conversationId: String, then: () -> Unit = {}) {
        val wasOpen = activeConversationId.peek() == conversationId
        val raven = isRaven(conversationId)
        if (wasOpen) {
            if (!raven) runner.stop() else ravenReplies?.detach()
            cardConfirm.value = null
            activeConversationId.value = null
            messages.value = emptyList()
        }
        runner.images?.media?.deleteThread(conversationId)
        repository.deleteConversation(conversationId)
        if (wasOpen) cards.clear()
        if (raven) {
            checkNotNull(ravenReplies).forget(conversationId, then)
        } else {
            then()
        }
    }

    /**
     * Sends [rawText] as the next user message, optionally pairing [attachedScreen] and/or
     * [attachedShare] as untrusted `InboxEvent.ExternalEvent`s in the same raven run (`RAVEN-R8.md`
     * §4.3, `SHARE-TARGETS.md` §7).
     *
     * When [attachedShare] has content, [rawText] may be empty for raven conversations: the UI log
     * shows the concise chip summary while `AgentHost` receives only the untrusted
     * `InboxEvent.ExternalEvent` (never a `Provenance.Trusted` `UserMessage` containing outside
     * text).
     *
     * For raven conversations, sending while a run is active steers that run by saving the user
     * message and enqueueing it into `AgentHost` (`RAVEN-R6.md` §2). Legacy chats refuse sending
     * while streaming or with empty text.
     */
    public fun send(
        rawText: String,
        attachedScreen: AttachedScreenContext? = null,
        attachedShare: AttachedShareContext? = null,
        /** [Provenance.Untrusted] for text a card built from outside content wrote (`RAVEN-R10.md` §5). */
        provenance: Provenance = Provenance.Trusted,
    ): Boolean {
        val text = rawText.trim()
        val share = attachedShare?.takeIf { it.hasContent }
        if (text.isEmpty() && share == null) return false
        val openId = activeConversationId.peek()
        val raven = isRaven(openId)
        if (!raven && (isStreaming.peek() || text.isEmpty())) return false

        val now = nextTime()
        val displayText = if (text.isNotEmpty()) text else checkNotNull(share).bubbleSummary()
        val conversation = touch(preview = displayText, now = now)
        val user =
            LiveMessage(
                ids(),
                conversation.id,
                MessageRole.User,
                now,
                // Pictures speak for themselves: no "2 photos" bubble under two photos.
                initialText = if (text.isEmpty() && share?.hasTextContent == false) "" else displayText,
                photos = share?.images.orEmpty().map { it.workspaceRelativePath },
            )
        repository.saveMessage(user.toSnapshot(), conversation)
        val updated = messages.peek() + user
        messages.value = updated

        if (isRaven(conversation.id)) {
            checkNotNull(ravenReplies).sendUserMessage(
                conversationId = conversation.id,
                user = user,
                history = updated,
                attachedScreen = attachedScreen,
                attachedShare = share,
                includeUserMessage = text.isNotEmpty(),
                provenance = provenance,
            )
        } else {
            replyLegacy(after = updated, at = now + 1L)
        }
        return true
    }

    /**
     * Records a user message originating outside the composer (such as an inline notification
     * reply) into [conversationId], reusing [ConversationState]'s timestamp, preview, and live
     * list update rules without requiring [conversationId] to be open.
     */
    internal fun recordExternalUserMessage(conversationId: String, rawText: String): LiveMessage? {
        val text = rawText.trim()
        if (text.isEmpty()) return null
        val isOpen = activeConversationId.peek() == conversationId
        val lastMs =
            if (isOpen) messages.peek().lastOrNull()?.createdAtMs
            else repository.loadMessages(conversationId).lastOrNull()?.createdAtMs
        val now = maxOf(clock(), if (lastMs == null) clock() else lastMs + 1L)
        val existing = repository.conversation(conversationId)
        val conversation =
            if (existing != null) {
                existing.copy(
                    title =
                        if (existing.title == Turns.DEFAULT_TITLE) Turns.title(text)
                        else existing.title,
                    updatedAtMs = now,
                    lastPreview = Turns.preview(text),
                )
            } else {
                Conversation(conversationId, Turns.title(text), now, now, Turns.preview(text))
            }
        val user = LiveMessage(ids(), conversationId, MessageRole.User, now, initialText = text)
        repository.saveMessage(user.toSnapshot(), conversation)
        if (isOpen) {
            messages.value = messages.peek() + user
        }
        return user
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
        val convId = activeConversationId.peek() ?: return false
        val deletedRunId = last.runId.peek()
        repository.deleteMessage(last.id)
        val remaining = current.dropLast(1)
        messages.value = remaining
        if (isRaven(convId)) {
            checkNotNull(ravenReplies).retry(convId, deletedRunId, history = remaining)
        } else {
            replyLegacy(after = remaining, at = nextTime(after = remaining))
        }
        return true
    }

    /** Stops the currently open conversation's active reply, keeping what arrived. */
    public fun stop() {
        val id = activeConversationId.peek()
        if (isRaven(id)) {
            checkNotNull(ravenReplies).stop(checkNotNull(id))
        } else {
            runner.stop()
        }
    }

    /** Loads every durable [PrivacyReceipt] for [runId] in the open raven conversation (`RAVEN-R7.md` §7). */
    public suspend fun readReceipts(runId: String): List<PrivacyReceipt> {
        val id = activeConversationId.peek() ?: return emptyList()
        if (!isRaven(id)) return emptyList()
        return checkNotNull(ravenReplies).readReceipts(id, runId)
    }

    /** Live biometric / screen-lock capability for biometric approval cards (`RAVEN-R7.md` §5). */
    public val biometricAvailability: Read<BiometricAvailability>?
        get() = ravenReplies?.biometricAvailability

    /** Opens Android's security settings so the person can set a screen lock (`RAVEN-R7.md` §5). */
    public fun openSecuritySettings(): Boolean = ravenReplies?.openSecuritySettings() == true

    /** Answers the approval the running reply waits for: the raven goes on, or is told no. */
    public fun answer(
        approved: Boolean,
        grantDuration: GrantDuration = GrantDuration.Once,
    ) {
        val id = activeConversationId.peek() ?: return
        if (isRaven(id)) {
            checkNotNull(ravenReplies).answer(id, approved, grantDuration)
        }
    }

    /**
     * Starts the open conversation fresh for its raven: what came before stays here, out of the
     * raven's sight (`RAVEN-R5C.md` §3.2), below a divider on the last message.
     */
    public fun startFresh() {
        val id = activeConversationId.peek() ?: return
        if (!isRaven(id)) return
        checkNotNull(ravenReplies).startFresh(id)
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
        return isUserMessageSeenAt(messages.value.indexOfFirst { it.id == userMessageId })
    }

    // The list already knows the row's live index. Only its immediate successor can mark it seen.
    internal fun isUserMessageSeenAt(index: Int): Boolean {
        if (index < 0) return false
        val next = messages.value.getOrNull(index + 1) ?: return false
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

    private fun syncLiveMessage(live: LiveMessage) {
        if (activeConversationId.peek() != live.conversationId) return
        val current = messages.peek()
        // Match strictly by message id: a run can span several bubbles (after steering or a
        // generated image), so a newly opened bubble for the same runId appends after earlier
        // settled bubbles rather than replacing them.
        val idx = current.indexOfFirst { it.id == live.id }
        if (idx >= 0) {
            if (current[idx] !== live) {
                messages.value = current.toMutableList().also { it[idx] = live }
            }
        } else {
            messages.value = current + live
        }
    }

    private fun dropLiveMessage(messageId: String) {
        val current = messages.peek()
        if (current.any { it.id == messageId }) messages.value = current.filterNot { it.id == messageId }
    }

    /**
     * A timestamp after the last message: the log is ordered by time, so two turns within the same
     * millisecond must not swap places when the conversation is reopened.
     */
    private fun nextTime(after: List<LiveMessage> = messages.peek()): Long =
        maxOf(clock(), (after.lastOrNull()?.createdAtMs ?: Long.MIN_VALUE) + 1L)

    private fun replyLegacy(after: List<LiveMessage>, at: Long) {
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
        runner.start(reply, history = after) { settled -> saveLegacy(settled) }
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

    private fun saveLegacy(reply: LiveMessage) {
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
