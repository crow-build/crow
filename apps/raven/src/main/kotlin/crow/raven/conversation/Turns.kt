package crow.raven.conversation

import crow.raven.backend.ChatTurn
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus

/** Pure rules for what a conversation sends and how it is labelled: no signals, no I/O. */
public object Turns {
    public const val DEFAULT_TITLE: String = "New chat"

    /**
     * The alternating user/assistant turns to send for [messages]:
     * - A reply that was an image is replayed as a note of what was drawn, so the model knows.
     * - A reply still streaming is left out; stopped, failed or refused replies send only their
     *   text, or nothing when it's empty.
     * - Consecutive same-role turns are merged, so a retry after an empty failure never sends two
     *   user turns in a row.
     * - The list starts and ends with a user turn: some models reject a trailing assistant turn as
     *   an unsupported prefill.
     * - Only the latest [maxTurns] are kept (still starting with a user turn): a raven's
     *   conversation is one log that never ends, and what lasts belongs in its memory.
     */
    public fun requestTurns(
        messages: List<LiveMessage>,
        maxTurns: Int = Int.MAX_VALUE,
    ): List<ChatTurn> {
        require(maxTurns > 0) { "A reply needs at least one turn" }
        val out = ArrayList<ChatTurn>(messages.size)
        for (msg in messages) {
            if (msg.role == MessageRole.Assistant && msg.status.peek() == MessageStatus.Streaming)
                continue
            val text = replayText(msg)
            if (text.isEmpty()) continue
            if (out.isEmpty() && msg.role != MessageRole.User) continue
            val prev = out.lastOrNull()
            if (prev != null && prev.role == msg.role) {
                out[out.lastIndex] = prev.copy(text = prev.text + "\n\n" + text)
            } else {
                out += ChatTurn(msg.role, text)
            }
        }
        while (out.isNotEmpty() && out.last().role != MessageRole.User) out.removeAt(out.lastIndex)
        if (out.size <= maxTurns) return out
        val kept = out.subList(out.size - maxTurns, out.size).toMutableList()
        if (kept.first().role != MessageRole.User) kept.removeAt(0)
        return kept
    }

    /** How many turns a raven's reply sends (about twenty exchanges). */
    public const val RAVEN_MAX_TURNS: Int = 40

    /** What [msg] says to the model: its text, and for an image reply what was drawn. */
    private fun replayText(msg: LiveMessage): String {
        val text = msg.text.peek().trim()
        val drawn = msg.imagePrompt.peek()?.takeIf { msg.image.peek() != null } ?: return text
        val note = "[Generated an image: $drawn]"
        return if (text.isEmpty()) note else "$text\n\n$note"
    }

    public fun title(firstPrompt: String): String {
        val oneLine = firstPrompt.replace(WHITESPACE, " ").trim()
        if (oneLine.isEmpty()) return DEFAULT_TITLE
        return if (oneLine.length <= 48) oneLine else oneLine.take(47).trimEnd() + "…"
    }

    public fun preview(text: String): String {
        val oneLine = text.replace(WHITESPACE, " ").trim()
        return if (oneLine.length <= 96) oneLine else oneLine.take(95).trimEnd() + "…"
    }

    public fun refusalMessage(category: String?, explanation: String?): String = buildString {
        append("The model declined this request")
        if (!category.isNullOrBlank()) append(" (").append(category).append(")")
        append(".")
        if (!explanation.isNullOrBlank()) append(" ").append(explanation.trim())
    }

    private val WHITESPACE = Regex("\\s+")
}
