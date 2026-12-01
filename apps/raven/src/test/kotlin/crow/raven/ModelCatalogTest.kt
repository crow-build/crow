package crow.raven

import crow.raven.data.ChatSettings
import crow.raven.models.CatalogStatus
import crow.raven.models.ModelCatalog
import crow.raven.models.ModelPicker
import crow.raven.models.ModelSource
import crow.raven.models.OpenRouterModel
import crow.raven.models.OpenRouterModels
import crow.signals.currentOwner
import crow.signals.detachedRoot
import crow.signals.flush
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.store.StoreKeys
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Chat slice D: any OpenRouter model, from its model list (CHAT-V1.md "Slices"). Robolectric for
 * `org.json`.
 */
@RunWith(RobolectricTestRunner::class)
class ModelCatalogTest {
    private val owner = detachedRoot { checkNotNull(currentOwner()) }

    @AfterTest
    fun cleanUp() {
        owner.dispose()
        flush()
    }

    private fun catalog(store: ReactiveStore, source: ModelSource, now: () -> Long = { 0L }) =
        ModelCatalog(store, source, owner.coroutineScope, now)

    @Test
    fun theResponseIsReadIntoTextModelsWithPricesPerMillion() {
        val models = OpenRouterModels.parseResponse(RESPONSE)
        assertEquals(
            listOf(
                "anthropic/claude-opus-5.5",
                "openai/gpt-6-luna",
                "acme/no-tools",
                "openrouter/auto",
            ),
            models.map { it.id },
        )
        val opus = models[0]
        assertEquals("Claude Opus 5.5", opus.name)
        assertEquals(1_000_000, opus.contextLength)
        assertEquals(5.0, opus.promptPerMillion!!, 1e-9)
        assertEquals(25.0, opus.completionPerMillion!!, 1e-9)
        assertEquals(true, opus.tools)
        assertEquals(true, opus.reasoning)
        assertNull(models[3].promptPerMillion, "a negative price means it varies")
        assertEquals(
            models,
            OpenRouterModels.decode(OpenRouterModels.encode(models)),
            "the store's copy round-trips",
        )
    }

    @Test
    fun onlyModelsThatTakeToolsAreOfferedAndTheListSurvivesARestart() {
        val backend = InMemoryStoreBackend()
        val store = ReactiveStore(backend)
        val first = catalog(store, FakeSource())
        first.refreshIfStale()
        flush()
        assertEquals(
            listOf("anthropic/claude-opus-5.5", "openai/gpt-6-luna", "openrouter/auto"),
            first.models.peek().map { it.id },
        )
        assertEquals(CatalogStatus.Idle, first.status.peek())

        store.flushDisk()
        val offline = FakeSource(failure = IOException("offline"))
        val reopened = catalog(ReactiveStore(backend), offline)
        assertEquals(3, reopened.models.peek().size, "the picker opens with the stored list")
        reopened.refreshIfStale()
        assertEquals(0, offline.calls, "a fresh list isn't fetched again")
    }

    @Test
    fun aStaleListIsRefreshedAndAFailureKeepsTheOldOne() {
        var now = 0L
        val store = ReactiveStore(InMemoryStoreBackend())
        val source = FakeSource()
        val catalog = catalog(store, source) { now }
        catalog.refreshIfStale()
        flush()

        now += 23L * 60 * 60 * 1000
        catalog.refreshIfStale()
        flush()
        assertEquals(1, source.calls, "under a day old: kept")

        now += 2L * 60 * 60 * 1000
        source.failure = IOException("offline")
        catalog.refreshIfStale()
        flush()
        assertEquals(2, source.calls, "over a day old: fetched again")
        assertIs<CatalogStatus.Failed>(catalog.status.peek())
        assertEquals(3, catalog.models.peek().size, "a failed refresh keeps the list there was")

        source.failure = null
        source.body = """{"data":[]}"""
        catalog.refresh()
        flush()
        assertEquals(CatalogStatus.Idle, catalog.status.peek())
        assertEquals(emptyList(), catalog.models.peek())
    }

    @Test
    fun anUnreadableListIsAFailureNotACrash() {
        val catalog = catalog(ReactiveStore(InMemoryStoreBackend()), FakeSource(body = "<html>"))
        catalog.refresh()
        flush()
        assertIs<CatalogStatus.Failed>(catalog.status.peek())
    }

    @Test
    fun searchMatchesEveryWordAndSuggestedModelsComeFirst() {
        val models = OpenRouterModels.parseResponse(RESPONSE).filter { it.tools }
        assertEquals(
            listOf("openai/gpt-6-luna", "anthropic/claude-opus-5.5", "openrouter/auto"),
            ModelPicker.visible(models, "").map { it.id },
            "GPT-6 Luna (the default) and Opus are suggested, in that order; then OpenRouter's order",
        )
        assertEquals(
            listOf("anthropic/claude-opus-5.5"),
            ModelPicker.visible(models, "OPUS anthropic").map { it.id },
        )
        assertEquals(emptyList(), ModelPicker.visible(models, "opus luna"))
    }

    @Test
    fun aRowSaysProviderContextAndPrice() {
        val m =
            OpenRouterModel(
                "anthropic/claude-opus-5.5",
                "Claude Opus 5.5",
                1_000_000,
                5.0,
                25.0,
                tools = true,
                reasoning = true,
            )
        assertEquals("anthropic · 1M context · $5 / $25 per M", ModelPicker.details(m))
        assertEquals(
            "acme · 128K context · $0.15 / $0.60 per M",
            ModelPicker.details(
                m.copy(
                    id = "acme/x",
                    contextLength = 128_000,
                    promptPerMillion = 0.15,
                    completionPerMillion = 0.6,
                )
            ),
        )
        assertEquals(
            "acme · Free",
            ModelPicker.details(
                m.copy(
                    id = "acme/x",
                    contextLength = 0,
                    promptPerMillion = 0.0,
                    completionPerMillion = 0.0,
                )
            ),
        )
        assertEquals(
            "openrouter",
            ModelPicker.details(
                m.copy(id = "openrouter/auto", contextLength = 0, promptPerMillion = null)
            ),
        )
        assertEquals(
            "google",
            m.copy(id = "~google/gemini-latest").provider,
            "an alias's ~ isn't part of the provider",
        )
    }

    @Test
    fun theModelPickedInEarlierBuildsCarriesOver() {
        val backend = InMemoryStoreBackend()
        val old = ReactiveStore(backend)
        old.state(StoreKeys.string("settings.openRouterModel", "")).value = "ClaudeOpus55"
        old.flushDisk()
        assertEquals(
            "anthropic/claude-opus-5.5",
            ChatSettings(ReactiveStore(backend)).modelId.peek(),
        )
        assertEquals(
            "openai/gpt-6-luna",
            ChatSettings(ReactiveStore(InMemoryStoreBackend())).modelId.peek(),
            "a new install starts on the default",
        )
    }
}

/** Answers with [body] (or throws [failure]) and counts the calls. */
internal class FakeSource(var body: String = RESPONSE, var failure: Exception? = null) :
    ModelSource {
    var calls = 0

    override suspend fun fetch(): String {
        calls++
        failure?.let { throw it }
        return body
    }
}

/**
 * A trimmed OpenRouter `GET /api/v1/models` response: two tool models, one without tools, an image
 * model, a broken entry, a router.
 */
internal val RESPONSE: String =
    """
    {"data":[
      {"id":"anthropic/claude-opus-5.5","name":"Claude Opus 5.5","context_length":1000000,
       "pricing":{"prompt":"0.000005","completion":"0.000025"},
       "architecture":{"input_modalities":["text","image"],"output_modalities":["text"]},
       "supported_parameters":["tools","reasoning","temperature"]},
      {"id":"openai/gpt-6-luna","name":"GPT-6 Luna","context_length":400000,
       "pricing":{"prompt":"0.00000125","completion":"0.00001"},
       "supported_parameters":["tools"]},
      {"id":"acme/no-tools","name":"No Tools","context_length":8000,
       "pricing":{"prompt":"0","completion":"0"},"supported_parameters":["temperature"]},
      {"id":"acme/painter","name":"Painter","architecture":{"output_modalities":["image"]},"supported_parameters":["tools"]},
      {"name":"No id"},
      {"id":"openrouter/auto","name":"Auto Router","context_length":2000000,
       "pricing":{"prompt":"-1","completion":"-1"},"supported_parameters":["tools"]}
    ]}
    """
        .trimIndent()
