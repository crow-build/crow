package crow.raven.models

import crow.signals.Read
import crow.signals.Signal
import crow.signals.derived
import crow.signals.signal
import crow.store.ReactiveStore
import crow.store.StoreKeys
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException

/** Where the model list comes from: OpenRouter, or a fake in tests. */
public fun interface ModelSource {
    /** OpenRouter's `GET /api/v1/models` response body. */
    public suspend fun fetch(): String
}

/** OpenRouter's public model list (no key needed). */
public class OpenRouterModelSource(
    private val endpoint: String = "https://openrouter.ai/api/v1/models"
) : ModelSource {
    override suspend fun fetch(): String =
        withContext(Dispatchers.IO) {
            val connection = URL(endpoint).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                connection.setRequestProperty("Accept", "application/json")
                val code = connection.responseCode
                if (code !in 200..299) throw IOException("OpenRouter answered $code")
                connection.inputStream.bufferedReader().use { it.readText() }
            } finally {
                connection.disconnect()
            }
        }
}

/** How the last refresh of the model list went. */
public sealed interface CatalogStatus {
    public data object Idle : CatalogStatus

    public data object Loading : CatalogStatus

    public data class Failed(public val message: String) : CatalogStatus
}

/**
 * OpenRouter's chat models, kept in the store so the picker opens with the last list at once (and
 * offline), refreshed from [source] when older than a day or when asked. Only models that take
 * tools are listed: Chat offers every reply its image tool.
 */
public class ModelCatalog(
    store: ReactiveStore,
    private val source: ModelSource,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val cached = store.state(StoreKeys.string("models.openRouter", ""))
    private val fetchedAt = store.state(StoreKeys.long("models.openRouter.fetchedAt", 0L))
    private val state: Signal<CatalogStatus> = signal(CatalogStatus.Idle)
    private var job: Job? = null

    /** The models Chat can use, newest first. Tracked. */
    public val models: Read<List<OpenRouterModel>> = derived {
        OpenRouterModels.decode(cached.value).filter { it.tools }
    }

    /**
     * Whether model [id] takes pictures. `true` when the list doesn't say: most models do, and
     * telling someone a model is blind when it isn't is the worse mistake. Tracked.
     */
    public fun seesPictures(id: String): Boolean = models.value.firstOrNull { it.id == id }?.images ?: true

    /** The last refresh's state. Tracked. */
    public val status: Read<CatalogStatus>
        get() = state

    /**
     * Refreshes when the list is missing or older than a day; a refresh already running is kept.
     */
    public fun refreshIfStale() {
        if (cached.peek().isEmpty() || clock() - fetchedAt.peek() > STALE_AFTER_MS) refresh()
    }

    /** Fetches the list now, unless a fetch is running. A failure keeps the list there was. */
    public fun refresh() {
        if (job?.isActive == true) return
        state.value = CatalogStatus.Loading
        job = scope.launch {
            state.value =
                try {
                    val models = OpenRouterModels.parseResponse(source.fetch())
                    cached.value = OpenRouterModels.encode(models)
                    fetchedAt.value = clock()
                    CatalogStatus.Idle
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    CatalogStatus.Failed("Couldn't reach OpenRouter. Check your connection.")
                } catch (e: JSONException) {
                    CatalogStatus.Failed("OpenRouter sent a list Chat couldn't read.")
                }
        }
    }

    private companion object {
        const val STALE_AFTER_MS = 24L * 60 * 60 * 1000
    }
}
