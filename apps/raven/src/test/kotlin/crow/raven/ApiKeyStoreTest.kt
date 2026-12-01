package crow.raven

import crow.raven.data.SecretApiKeyStore
import crow.signals.Read
import crow.signals.effect
import crow.signals.flush
import crow.signals.root
import crow.signals.signal
import crow.store.InMemorySecretStore
import crow.store.SecretStore
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** The OpenRouter key survives closing the app, and a failed save is reported, not faked. */
class ApiKeyStoreTest {

    @Test
    fun aSavedKeyIsThereAfterTheAppReopens() {
        val secrets = InMemorySecretStore()
        val first = SecretApiKeyStore(secrets, "openrouter.apiKey")
        val events = mutableListOf<Boolean>()
        val dispose = root { d ->
            effect({ first.hasKey.value }) { v, _ -> events += v }
            d
        }
        flush()
        assertEquals(listOf(false), events)

        first.setKey("  sk-or-v1-abc  ")
        flush()
        assertEquals(listOf(false, true), events)

        // Blank key removes the secret and flips hasKey back to false.
        first.setKey("   ")
        flush()
        assertEquals(listOf(false, true, false), events)
        assertEquals("", first.getKey())

        // Direct writes through the shared SecretStore also stay in sync with hasKey.
        secrets.put("openrouter.apiKey", "sk-or-v1-abc")
        flush()
        assertEquals(listOf(false, true, false, true), events)
        dispose()

        val reopened =
            SecretApiKeyStore(secrets, "openrouter.apiKey") // a new process reads it back
        assertTrue(reopened.hasKey.peek())
        assertEquals("sk-or-v1-abc", reopened.getKey())

        reopened.clearKey()
        flush() // presence reaches its signal on the graph thread, at the next flush
        assertFalse(SecretApiKeyStore(secrets, "openrouter.apiKey").hasKey.peek())
    }

    @Test
    fun aKeyThatCouldNotBeSavedIsNotShownAsSaved() {
        val failing =
            object : SecretStore {
                override fun get(name: String): String? = null

                override fun has(name: String): Read<Boolean> = signal(false)

                override fun put(name: String, value: String) =
                    throw IllegalStateException("Couldn't save the secret")

                override fun remove(name: String) =
                    throw IllegalStateException("Couldn't remove the secret")
            }
        val store = SecretApiKeyStore(failing, "openrouter.apiKey")
        assertFailsWith<IllegalStateException> { store.setKey("sk-or-v1-abc") }
        assertFalse(store.hasKey.peek(), "the key must not look saved")
        assertEquals("", store.getKey())
    }
}
