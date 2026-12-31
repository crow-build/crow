package crow.raven.data

import crow.genui.GenUiSpec
import crow.markdown.parser.MarkdownParser

/**
 * A message that has the words searched for. [snippet] is the text around the first of them, with
 * [matches] marking each; [find] is what to look for in the open chat, best first.
 */
internal data class MessageHit(
    val messageId: String,
    val conversationId: String,
    val fromPerson: Boolean,
    val createdAtMs: Long,
    val snippet: String,
    val matches: List<IntRange>,
    val find: List<String>,
)

/** Finds messages by their words. Pure, so it can run off the main thread. */
internal object MessageSearch {
    const val MAX_HITS: Int = 100

    /** Characters shown before the first match, so it's always on the snippet's first line. */
    private const val LEAD = 24
    private const val SNIPPET = 160

    private val spaces = Regex("\\s+")

    fun words(query: String): List<String> = query.trim().split(spaces).filter { it.isNotEmpty() }.distinct()

    /**
     * The newest [limit] of [messages] with every word of [query] in what the person sees: not in a
     * link's address or a card's code.
     */
    fun search(query: String, messages: List<ChatMessage>, limit: Int = MAX_HITS): List<MessageHit> {
        val words = words(query)
        if (words.isEmpty()) return emptyList()
        val phrase = query.trim().replace(spaces, " ")
        return messages
            .asSequence()
            // Cheap first: reading the Markdown is only worth it when the words are there at all.
            .filter { message -> words.all { message.text.contains(it, ignoreCase = true) } }
            .sortedByDescending { it.createdAtMs }
            .mapNotNull { hit(it, words, phrase) }
            .take(limit)
            .toList()
    }

    private fun hit(message: ChatMessage, words: List<String>, phrase: String): MessageHit? {
        val text = visibleText(message).replace(spaces, " ").trim()
        if (words.any { !text.contains(it, ignoreCase = true) }) return null
        val whole = text.indexOf(phrase, ignoreCase = true)
        val byPlace = words.sortedBy { text.indexOf(it, ignoreCase = true) }
        val first = if (whole >= 0) whole else text.indexOf(byPlace.first(), ignoreCase = true)
        val cut = if (first <= LEAD) 0 else text.indexOf(' ', first - LEAD).let { if (it in 0 until first) it + 1 else first }
        val end = minOf(text.length, cut + SNIPPET)
        val lead = if (cut > 0) "…" else ""
        val snippet = lead + text.substring(cut, end) + if (end < text.length) "…" else ""
        return MessageHit(
            messageId = message.id,
            conversationId = message.conversationId,
            fromPerson = message.role == MessageRole.User,
            createdAtMs = message.createdAtMs,
            snippet = snippet,
            matches = matches(snippet, if (whole >= 0) listOf(phrase) else words),
            find = (if (whole >= 0) listOf(phrase) else emptyList()) + byPlace,
        )
    }

    private fun visibleText(message: ChatMessage): String =
        if (message.role == MessageRole.User) message.text
        else MarkdownParser.parse(GenUiSpec.extractFallbackText(message.text)).toPlainText()

    /** Every place [words] are in [text], in order, joined where they overlap. */
    private fun matches(text: String, words: List<String>): List<IntRange> {
        val found = ArrayList<IntRange>()
        for (word in words) {
            var at = text.indexOf(word, ignoreCase = true)
            while (at >= 0) {
                found += at until at + word.length
                at = text.indexOf(word, at + word.length, ignoreCase = true)
            }
        }
        val joined = ArrayList<IntRange>()
        for (range in found.sortedBy { it.first }) {
            val last = joined.lastOrNull()
            if (last != null && range.first <= last.last + 1) {
                joined[joined.lastIndex] = last.first..maxOf(last.last, range.last)
            } else {
                joined += range
            }
        }
        return joined
    }
}
