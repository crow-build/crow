package crow.raven.conversation

import crow.signals.Read

/**
 * Produces replies in a conversation, one at a time: [TurnRunner] for chats from before ravens,
 * `RavenReplies` for a raven's conversation on `crow-agent`.
 */
public interface Replier {
    /** `true` while a reply streams, makes an image, or waits for the person's approval. */
    public val isRunning: Read<Boolean>

    /**
     * Answers [history] (ending with the person's message) into [reply] (status `Streaming`),
     * calling [persist] with it once it settles: completed, refused, failed or stopped. A running
     * reply is stopped first.
     */
    public fun start(reply: LiveMessage, history: List<LiveMessage>, persist: (LiveMessage) -> Unit)

    /** Stops the running reply now; what arrived is kept and saved as `Stopped`. */
    public fun stop()

    /** Answers the approval the running reply waits for ([LiveMessage.approval]). */
    public fun answer(approved: Boolean) {}

    /**
     * Starts [conversationId] fresh for the model: what came before stays on screen but is out of
     * its sight from now on (`RAVEN-R5C.md` §3.2). Nothing to do where a reply sees only the history
     * it's given.
     */
    public fun startFresh(conversationId: String) {}

    /**
     * Lets go of what it holds for [conversationId], which is being deleted, then calls [then] on
     * the app's thread: files it held may be deleted from there on, not before.
     */
    public fun forget(conversationId: String, then: () -> Unit) {
        then()
    }
}
