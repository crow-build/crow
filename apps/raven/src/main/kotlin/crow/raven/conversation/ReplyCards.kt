package crow.raven.conversation

import crow.genui.GenUiActionHandler
import crow.genui.GenUiSecurityPolicy
import crow.genui.GenUiStandard
import crow.genui.GenUiStateRegistry
import crow.lens.agent.LensGenUiCards
import crow.raven.data.ConversationRepository
import crow.raven.data.MessageStatus
import crow.raven.ravens.RavenReplies
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What a card in a reply asks for before Raven does it (`RAVEN-R10.md` §5): [title] and [body]
 * show the exact message or link, [confirm] names the button that does it.
 */
public data class CardConfirm(
    public val title: String,
    public val body: String,
    public val confirm: String,
    internal val run: () -> Unit,
)

/** What a card's buttons do in the open conversation; [ConversationState] implements it. */
internal interface CardActions {
    /** Sends [text] as the person's message; [untrusted] when a card built from outside wrote it. */
    fun sendFromCard(text: String, untrusted: Boolean)

    /** Runs the raven's tool [toolName] through its approvals. */
    fun callToolFromCard(toolName: String, argumentsJson: String, tainted: Boolean, taintSources: List<String>)

    /** Opens [url] outside the app: `https://` from a card, any link a browser may follow from text. */
    fun openUrlFromCard(url: String)

    /** Asks the person first. */
    fun confirm(request: CardConfirm)
}

/**
 * The cards in the open conversation's replies (`RAVEN-R10.md` R10e): one [GenUiStateRegistry] per
 * reply, kept while the conversation is open so a card keeps its answers when its row scrolls away,
 * and saved to [repository] as the person answers ([SAVE_DELAY_MS] after the last change, or at
 * once without a [scope]).
 */
internal class ReplyCards(
    private val repository: ConversationRepository,
    private val actions: CardActions,
    private val scope: CoroutineScope?,
    /** What the person calls a source an answer was built from. */
    private val sourceName: (source: String) -> String = { RavenReplies.shortTaintLabel(it) },
) {
    private class Reply(val conversationId: String, val registry: GenUiStateRegistry)

    private val replies = HashMap<String, Reply>()
    private val pendingSaves = HashMap<Pair<String, Long>, Job>()

    /** Saves what's waiting, then forgets every reply's cards (another conversation opened). */
    fun clear() {
        flush()
        replies.clear()
    }

    /** The cards for [message]'s Markdown, marked [tainted] (with its sources) or not. */
    fun cardsFor(message: LiveMessage, tainted: Boolean): LensGenUiCards {
        val reply =
            replies.getOrPut(message.id) {
                Reply(
                    message.conversationId,
                    GenUiStateRegistry(
                        GenUiStandard.catalog(),
                        onEdit = { blockId -> saveSoon(message.id, blockId) },
                    ) { blockId -> repository.cardEdits(message.id, blockId) },
                )
            }
        val sources = if (tainted) message.taintSources.peek() else emptyList()
        val security =
            GenUiSecurityPolicy(
                tainted = tainted,
                taintSources = sources,
                sourceNames = sources.map(sourceName),
            )
        return LensGenUiCards(reply.registry, Handler(message), security)
    }

    /**
     * Opens a link the person tapped in [message]'s text, on the same terms as a card's: a reply
     * that read outside content shows the real address first, since a link's words can say anything.
     */
    fun openLink(message: LiveMessage, url: String) {
        Handler(message).onOpenUrl(url, GenUiSecurityPolicy())
    }

    /** Saves every card waiting for its delay now. */
    fun flush() {
        for ((key, job) in pendingSaves) {
            job.cancel()
            save(key.first, key.second)
        }
        pendingSaves.clear()
    }

    private fun saveSoon(messageId: String, blockId: Long) {
        val scope = scope ?: return save(messageId, blockId)
        val key = messageId to blockId
        pendingSaves.remove(key)?.cancel()
        pendingSaves[key] =
            scope.launch {
                delay(SAVE_DELAY_MS)
                pendingSaves.remove(key)
                save(messageId, blockId)
            }
    }

    private fun save(messageId: String, blockId: Long) {
        val reply = replies[messageId] ?: return
        // A reply deleted meanwhile (its conversation, or a retried failure) keeps no answers.
        if (repository.messages.byId(messageId) == null) return
        val edits = reply.registry.state(blockId).store.snapshot()
        repository.saveCardEdits(reply.conversationId, messageId, blockId, edits)
    }

    /**
     * A reply's card buttons. A reply still being written hasn't said yet whether it read outside
     * content, so until it's done its cards confirm like a tainted one.
     */
    private inner class Handler(private val message: LiveMessage) : GenUiActionHandler {
        private fun outside(security: GenUiSecurityPolicy): Boolean {
            val status = message.status.peek()
            return security.tainted ||
                message.tainted.peek() ||
                status == MessageStatus.Streaming ||
                status == MessageStatus.Error
        }

        override fun onSendMessage(text: String, security: GenUiSecurityPolicy) {
            // The answers a button acts on are saved as it's tapped, not a moment later.
            flush()
            if (!outside(security)) {
                actions.sendFromCard(text, untrusted = false)
                return
            }
            actions.confirm(
                CardConfirm(
                    title = "Send this message?",
                    body = text,
                    confirm = "Send",
                    run = { actions.sendFromCard(text, untrusted = true) },
                )
            )
        }

        override fun onCallTool(toolName: String, argumentsJson: String, security: GenUiSecurityPolicy) {
            // The raven's approvals decide; a tainted card always asks there, naming its sources.
            flush()
            val tainted = outside(security)
            val sources = if (tainted) (security.taintSources + message.taintSources.peek()).distinct() else emptyList()
            actions.callToolFromCard(toolName, argumentsJson, tainted, sources)
        }

        override fun onOpenUrl(url: String, security: GenUiSecurityPolicy) {
            if (!outside(security)) {
                actions.openUrlFromCard(url)
                return
            }
            actions.confirm(
                CardConfirm(
                    title = "Open this link?",
                    body = url,
                    confirm = "Open",
                    run = { actions.openUrlFromCard(url) },
                )
            )
        }
    }

    companion object {
        /** How long after the last change a card's answers are saved. */
        const val SAVE_DELAY_MS: Long = 500L
    }
}
