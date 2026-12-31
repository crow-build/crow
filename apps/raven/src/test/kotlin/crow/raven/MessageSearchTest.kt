package crow.raven

import crow.raven.data.ChatMessage
import crow.raven.data.MessageRole
import crow.raven.data.MessageSearch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What counts as a match, and how it reads in the list. */
class MessageSearchTest {
    private fun said(id: String, at: Long, text: String, role: MessageRole = MessageRole.Assistant) =
        ChatMessage(id, "raven:huginn", role, text, createdAtMs = at)

    private fun ids(query: String, vararg messages: ChatMessage) =
        MessageSearch.search(query, messages.toList()).map { it.messageId }

    @Test
    fun everyWordMustBeThereInAnyOrderAndCaseNewestFirst() {
        val old = said("old", 1, "The train to Lisbon leaves at nine.")
        val new = said("new", 2, "Lisbon by TRAIN takes three hours.")
        val other = said("other", 3, "The bus to Lisbon is full.")
        assertEquals(listOf("new", "old"), ids("train lisbon", old, new, other))
        assertEquals(emptyList(), ids("   ", old))
        assertEquals(1, MessageSearch.search("lisbon", listOf(old, new, other), limit = 1).size)
    }

    @Test
    fun onlyWhatThePersonSeesCounts() {
        val link = said("link", 1, "See [the timetable](https://trains.example/lisbon) for **all** times.")
        assertEquals(emptyList(), ids("lisbon", link))
        val hit = MessageSearch.search("all times", listOf(link)).single()
        assertEquals("See the timetable for all times.", hit.snippet)
        // What the person typed is shown as typed, stars and all.
        assertEquals(listOf("mine"), ids("**all**", said("mine", 1, "**all**", MessageRole.User)))
    }

    @Test
    fun theSnippetStartsNearTheMatchAndMarksEveryOne() {
        val long = "Word ".repeat(80) + "then Lisbon and lisbon again. " + "Tail ".repeat(80)
        val hit = MessageSearch.search("lisbon", listOf(said("m", 1, long))).single()
        assertTrue(hit.snippet.startsWith("…") && hit.snippet.endsWith("…"), hit.snippet)
        assertEquals(listOf("Lisbon", "lisbon"), hit.matches.map { hit.snippet.substring(it) })
        assertTrue(hit.matches.first().first < 40, "on the first line: ${hit.snippet}")
    }

    @Test
    fun aWholePhraseIsShownAndFoundAsOne() {
        val message = said("m", 1, "Leaves at nine. The night train leaves at nine sharp.")
        val hit = MessageSearch.search("train  leaves", listOf(message)).single()
        assertEquals(listOf("train leaves"), hit.matches.map { hit.snippet.substring(it) })
        assertEquals("train leaves", hit.find.first())
        // Apart, the first one in the text is looked for first.
        val apart = MessageSearch.search("sharp night", listOf(message)).single()
        assertEquals(listOf("night", "sharp"), apart.find)
    }
}
