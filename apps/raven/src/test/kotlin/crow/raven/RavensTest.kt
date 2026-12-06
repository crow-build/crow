package crow.raven

import crow.agent.AgentDirectory
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.raven.ravens.Ravens
import java.nio.file.Files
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
}
