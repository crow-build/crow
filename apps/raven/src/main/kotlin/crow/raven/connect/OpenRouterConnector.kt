package crow.raven.connect

import crow.agent.ModelProviderException
import crow.agent.OpenRouterSignIn
import crow.raven.data.ApiKeyStore
import crow.signals.Read
import crow.signals.signal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Where the browser lands after a sign-in. It names no raven, so the app just comes forward. */
internal const val CONNECTED_DEEP_LINK: String = "raven://connected"

/**
 * Signs the person in to OpenRouter and keeps the key that comes back. It lives with the process,
 * not a screen: Android may recreate the window while the browser is in front.
 */
public class OpenRouterConnector(
    private val key: ApiKeyStore,
    private val scope: CoroutineScope,
    private val signIn: suspend (openBrowser: (url: String) -> Boolean) -> String =
        OpenRouterSignIn(appName = "Raven", returnUrl = CONNECTED_DEEP_LINK)::connect,
) {
    private val waiting = signal(false)
    private val failure = signal<String?>(null)
    private var job: Job? = null

    /** Whether a sign-in is open in the browser. */
    public val connecting: Read<Boolean>
        get() = waiting

    /** What went wrong with the last sign-in, for the person, or `null`. */
    public val problem: Read<String?>
        get() = failure

    /** Starts a sign-in, replacing one already open. */
    public fun connect(openBrowser: (url: String) -> Boolean) {
        job?.cancel()
        failure.value = null
        waiting.value = true
        job =
            scope.launch {
                val problem =
                    try {
                        key.setKey(signIn(openBrowser))
                        null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: ModelProviderException) {
                        e.message
                    } catch (_: IllegalStateException) {
                        "Couldn't save the key on this phone. Please try again."
                    }
                failure.value = problem
                waiting.value = false
            }
    }

    /** Gives up on the open sign-in. */
    public fun cancel() {
        job?.cancel()
        job = null
        waiting.value = false
        failure.value = null
    }
}
