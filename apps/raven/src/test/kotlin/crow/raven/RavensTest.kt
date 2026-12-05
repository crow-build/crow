package crow.raven

import crow.agent.AgentDirectory
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.raven.backend.FakeBackend
import crow.raven.conversation.LiveMessage
import crow.raven.conversation.ReplyContext
import crow.raven.conversation.Turns
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.raven.ravens.Ravens
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Ravens in the app (RAVEN.md §3, R5b): onboarding, one conversation each, the prompt per reply.
 */
class RavensTest {
    private fun ravens(): Ravens =
        Ravens(AgentDirectory(Files.createTempDirectory("raven-ravens").toFile()))

    private val huginn = AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt())

    @Test
    fun onboardingMakesThePrimaryAndStartsUserMd() {
        val ravens = ravens()
        assertNull(ravens.primary())
        assertNull(ravens.selectedId.peek())
        val primary = ravens.createPrimary(huginn, "  Ada   Lovelace ")
        assertEquals("huginn", primary.id)
        assertTrue(primary.primary)
        assertEquals("huginn", ravens.selectedId.peek())
        assertEquals("- Name: Ada Lovelace", ravens.userNotes())
        // Another raven is never a second primary; the list keeps the primary first.
        val shop =
            ravens.create(AgentProfile("", AgentIdentity("Aardvark", "🛒", 0), primary = true))
        assertFalse(shop.primary)
        assertEquals(listOf("huginn", "aardvark"), ravens.list.peek().map { it.id })
        assertFailsWith<IllegalStateException> {
            ravens.createPrimary(huginn.copy(name = "Muninn"), "")
        }
        // A blank name leaves USER.md alone; a person's edit is kept as written.
        ravens.saveUserNotes("- Name: Ada\n- Vegetarian")
        assertEquals("- Name: Ada\n- Vegetarian", ravens.userNotes())
        // What the primary writes with its tools shows the next time About you opens.
        ravens.directory.writeUser("- Name: Ada\n- Vegan now")
        assertEquals("- Name: Ada\n- Vegan now", ravens.userNotes())
    }

    @Test
    fun deletingTheOpenRavenSelectsThePrimary() {
        val ravens = ravens()
        ravens.createPrimary(huginn, "")
        val shop = ravens.create(AgentProfile("", AgentIdentity("Shopping", "🛒", 0)))
        ravens.selectedId.value = shop.id
        ravens.delete(shop.id)
        assertEquals("huginn", ravens.selectedId.peek())
        assertNull(ravens.byId(shop.id))
        assertFailsWith<IllegalStateException> { ravens.delete("huginn") }
    }

    @Test
    fun aRavensRepliesCarryItsPromptAndRecentTurnsOnly() {
        val ravens = ravens()
        val primary = ravens.createPrimary(huginn, "Ada")
        ravens.update(primary.copy(soul = "Speak like a sea captain."))
        File(ravens.directory.home("huginn").memoryIndex.path)
            .writeText("- boats.md: likes boats\n")

        val context = ravens.replyContext(Ravens.conversationId("huginn"))
        val system = checkNotNull(context.system)
        for (part in
            listOf(
                "Safety rules",
                "Huginn",
                "sea captain",
                "- Name: Ada",
                "likes boats",
            )) assertTrue(part in system, "missing '$part' in:\n$system")
        // The app's replies don't run the file tools yet, so the prompt doesn't offer them.
        assertFalse("# Your workspace" in system, system)
        assertEquals(Turns.RAVEN_MAX_TURNS, context.maxTurns)

        // Chats from before ravens, and ids that aren't ravens, get no prompt.
        assertEquals(ReplyContext(), ravens.replyContext("3f2a-old-chat"))
        assertEquals(ReplyContext(), ravens.replyContext(Ravens.conversationId("gone")))
        assertEquals(ReplyContext(), ravens.replyContext(Ravens.conversationId("../etc")))

        // Through the conversation: the request carries the prompt, read fresh for each reply.
        val chat = FakeBackend(synchronous = true)
        val test = TestChat(chat = chat, replyContext = ravens::replyContext)
        try {
            test.state.open(Ravens.conversationId("huginn"))
            test.send("Ahoy")
            assertTrue("sea captain" in checkNotNull(chat.recordedRequests.last().system))
            ravens.update(ravens.byId("huginn")!!.copy(soul = "Speak plainly."))
            test.send("Again")
            assertTrue("Speak plainly." in checkNotNull(chat.recordedRequests.last().system))
            assertEquals("raven:huginn", test.state.activeConversationId.peek())
            // An earlier chat sends no system message.
            test.state.open("old-chat")
            test.send("Hello")
            assertNull(chat.recordedRequests.last().system)
        } finally {
            test.close()
        }
    }

    // The cap keeps the latest turns, still starting and ending with the person.
    @Test
    fun cappedTurnsAreTheLatestAndStartWithThePersonProperty() {
        val random = Random(42)
        repeat(300) { seed ->
            val messages =
                List(random.nextInt(0, 60)) { i ->
                    LiveMessage(
                        id = "m$i",
                        conversationId = "c",
                        role =
                            if (random.nextInt(3) == 0) MessageRole.Assistant else MessageRole.User,
                        createdAtMs = i.toLong(),
                        initialText = if (random.nextInt(8) == 0) "" else "t$i",
                        initialStatus =
                            if (random.nextInt(10) == 0) MessageStatus.Error
                            else MessageStatus.Complete,
                    )
                }
            val max = random.nextInt(1, 12)
            val all = Turns.requestTurns(messages)
            val capped = Turns.requestTurns(messages, max)
            assertTrue(capped.size <= max, "seed $seed")
            if (capped.isNotEmpty()) {
                assertEquals(MessageRole.User, capped.first().role, "seed $seed")
                assertEquals(MessageRole.User, capped.last().role, "seed $seed")
            }
            assertEquals(all.takeLast(capped.size), capped, "seed $seed: not the latest turns")
            // Nothing dropped beyond what the cap needs: at most one more, to start with the
            // person.
            assertTrue(capped.size >= minOf(all.size, max) - 1, "seed $seed")
        }
        assertFailsWith<IllegalArgumentException> { Turns.requestTurns(emptyList(), 0) }
        assertFailsWith<IllegalArgumentException> { ReplyContext(maxTurns = 0) }
    }
}
