package crow.raven.backend

import crow.agent.ModelErrorKind
import crow.agent.ModelProviderException
import crow.agent.WebSearchBackend
import crow.agent.WebSearchQuery
import crow.agent.WebSearchResult
import crow.agent.WebSource
import crow.schema.JsonValue
import java.math.BigDecimal
import kotlinx.coroutines.delay

/**
 * Offline [WebSearchBackend] for tests, demos and the emulator: the same three pages and price for
 * every query. A query containing `trigger:credits` fails the way an empty account does.
 */
public class FakeWebSearch(override val model: String, private val delayMs: Long = 600L) : WebSearchBackend {
    override val providerId: String = "fake"
    override val endpoint: String = "fake://web-search"

    override suspend fun search(
        query: WebSearchQuery,
        onSend: suspend (payload: String) -> Unit,
    ): WebSearchResult {
        onSend(JsonValue.Obj(mapOf("query" to JsonValue.Str(query.text))).toJsonString())
        if (delayMs > 0L) delay(delayMs)
        if ("trigger:credits" in query.text.lowercase()) {
            throw ModelProviderException("Out of credits.", kind = ModelErrorKind.Credits)
        }
        return WebSearchResult(
            answer = "Three pages about \"${query.text}\" agree with each other.",
            sources =
                listOf(
                    WebSource("Example Domain", "https://example.com/", "This domain is for use in examples."),
                    WebSource("Reserved top-level domains and what they are for", "https://www.example.org/reserved"),
                    WebSource("Example news", "https://news.example.net/today"),
                ),
            costUsd = BigDecimal("0.0123"),
        )
    }
}
