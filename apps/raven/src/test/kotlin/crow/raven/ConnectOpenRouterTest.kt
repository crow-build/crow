package crow.raven

import crow.agent.ModelProviderException
import crow.raven.connect.CONNECTED_DEEP_LINK
import crow.raven.connect.OpenRouterConnector
import crow.raven.data.InMemoryApiKeyStore
import crow.raven.notify.parseRavenDeepLink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** [OpenRouterConnector]: a sign-in's key is kept, and its failures say what happened. */
@RunWith(RobolectricTestRunner::class)
class ConnectOpenRouterTest {
    private val key = InMemoryApiKeyStore()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @Test
    fun theKeyFromASignInIsKept() {
        val arrives = CompletableDeferred<String>()
        val connector = OpenRouterConnector(key, scope) { arrives.await() }
        connector.connect { true }
        assertTrue(connector.connecting.peek())
        arrives.complete("sk-or-v1-new")
        assertFalse(connector.connecting.peek())
        assertEquals("sk-or-v1-new", key.getKey())
        assertNull(connector.problem.peek())
    }

    @Test
    fun aFailureIsShownAndTheNextTryClearsIt() {
        var fail = true
        val connector =
            OpenRouterConnector(key, scope) {
                if (fail) throw ModelProviderException("The sign-in was cancelled.")
                "sk-or-v1-second"
            }
        connector.connect { true }
        assertFalse(connector.connecting.peek())
        assertEquals("The sign-in was cancelled.", connector.problem.peek())
        assertEquals("", key.getKey())
        fail = false
        connector.connect { true }
        assertNull(connector.problem.peek())
        assertEquals("sk-or-v1-second", key.getKey())
    }

    @Test
    fun cancellingOrStartingAgainDropsTheFirstSignIn() {
        val first = CompletableDeferred<String>()
        val second = CompletableDeferred<String>()
        val answers = ArrayDeque(listOf(first, second))
        val connector = OpenRouterConnector(key, scope) { answers.removeFirst().await() }
        connector.connect { true }
        connector.connect { true }
        first.complete("sk-or-v1-stale")
        assertEquals("", key.getKey(), "a replaced sign-in keeps nothing")
        assertTrue(connector.connecting.peek())
        connector.cancel()
        second.complete("sk-or-v1-late")
        assertFalse(connector.connecting.peek())
        assertEquals("", key.getKey(), "a cancelled sign-in keeps nothing")
    }

    @Test
    fun comingBackFromTheBrowserOpensNothingElse() {
        assertNull(parseRavenDeepLink(CONNECTED_DEEP_LINK))
    }
}
