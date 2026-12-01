package crow.raven.backend

import crow.raven.data.ChatErrorKind
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Deterministic offline [ChatBackend] for unit tests, headless UI tests, and emulator demos.
 *
 * Streams canned thinking and text chunks at a configurable delay, and responds to special prompt
 * cues so every UI path can be exercised deterministically without network calls or API keys:
 * - Prompt containing `trigger:auth` → [ChatErrorKind.Auth]
 * - Prompt containing `trigger:rate` → [ChatErrorKind.RateLimit] (retry after 30s)
 * - Prompt containing `trigger:network` → [ChatErrorKind.Network]
 * - Prompt containing `trigger:server` → [ChatErrorKind.Server]
 * - Prompt containing `trigger:refusal` → [ChatStreamEvent.Refused]
 * - Prompt containing `trigger:long` → long multi-paragraph reply for scroll-up / stick-to-bottom
 *   testing
 *
 * When [synchronous] is `true` (used in unit tests), events emit inline on the caller thread
 * without sleeping.
 */
public class FakeBackend(
    private val tokenDelayMs: Long = 35L,
    private val synchronous: Boolean = false,
    private val executor: ExecutorService? = null,
) : ChatBackend, AutoCloseable {

    private val ownExecutor: ExecutorService? =
        if (synchronous || executor != null) {
            null
        } else {
            Executors.newCachedThreadPool { r ->
                Thread(r, "raven-fake-backend").apply { isDaemon = true }
            }
        }

    /** Optional override queue for tests that want to script exact event sequences per call. */
    public val scriptedResponses: ArrayDeque<List<ChatStreamEvent>> = ArrayDeque()

    /** Recorded requests received by this fake (redacting [ChatRequest.apiKey]). */
    public val recordedRequests: MutableList<ChatRequest> = mutableListOf()

    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit): StreamHandle {
        recordedRequests +=
            request.copy(apiKey = if (request.apiKey.isNotEmpty()) "<redacted>" else "")
        val cancelled = AtomicBoolean(false)
        val events =
            if (scriptedResponses.isNotEmpty()) {
                scriptedResponses.removeFirst()
            } else {
                buildCannedEvents(request)
            }

        val runner = Runnable {
            for (event in events) {
                if (cancelled.get()) return@Runnable
                if (!synchronous && tokenDelayMs > 0L) {
                    try {
                        Thread.sleep(tokenDelayMs)
                    } catch (_: InterruptedException) {
                        return@Runnable
                    }
                }
                if (cancelled.get()) return@Runnable
                onEvent(event)
            }
        }

        if (synchronous) {
            runner.run()
            return StreamHandle { cancelled.set(true) }
        }

        val pool = executor ?: requireNotNull(ownExecutor)
        val future = pool.submit(runner)
        return StreamHandle {
            cancelled.set(true)
            future.cancel(true)
        }
    }

    private fun buildCannedEvents(request: ChatRequest): List<ChatStreamEvent> {
        val lastPrompt = request.messages.lastOrNull()?.text.orEmpty()
        val cueLine = lastPrompt.lines().lastOrNull { it.isNotBlank() }.orEmpty()
        val lower = cueLine.lowercase()

        if ("trigger:auth" in lower) {
            return listOf(
                ChatStreamEvent.Failed(
                    ChatError(
                        kind = ChatErrorKind.Auth,
                        message = "Authentication failed. Check your API key in Settings.",
                    )
                )
            )
        }
        if ("trigger:rate" in lower) {
            return listOf(
                ChatStreamEvent.Failed(
                    ChatError(
                        kind = ChatErrorKind.RateLimit,
                        message = "Rate limit reached. Try again in 30 seconds.",
                        retryAfterSeconds = 30L,
                    )
                )
            )
        }
        if ("trigger:network" in lower) {
            return listOf(
                ChatStreamEvent.Failed(
                    ChatError(
                        kind = ChatErrorKind.Network,
                        message = "Couldn't reach OpenRouter. Check your connection and retry.",
                    )
                )
            )
        }
        if ("trigger:server" in lower) {
            return listOf(
                ChatStreamEvent.Failed(
                    ChatError(
                        kind = ChatErrorKind.Server,
                        message =
                            "No provider is available for this model right now. Please retry.",
                    )
                )
            )
        }
        if ("trigger:image" in lower && request.imageTool) {
            // The model's side of an image turn: a little thinking, then the tool call.
            val prompt =
                cueLine.replace("trigger:image", "", ignoreCase = true).trim().ifEmpty {
                    "a crow on a wire at dusk"
                }
            return listOf(
                ChatStreamEvent.ThinkingDelta("The user wants a picture; drawing it."),
                ChatStreamEvent.ImageRequested(prompt),
                ChatStreamEvent.Completed("tool_calls"),
            )
        }
        if ("trigger:refusal" in lower) {
            return listOf(
                ChatStreamEvent.ThinkingDelta("Checking request against safety policy…"),
                ChatStreamEvent.Refused(
                    category = "cyber",
                    explanation =
                        "This request cannot be fulfilled under the active safety policy.",
                ),
            )
        }

        val thinking =
            listOf(
                ChatStreamEvent.ThinkingDelta(
                    "Considering your prompt with ${request.modelId} (${request.effort.apiValue} effort)… "
                ),
                ChatStreamEvent.ThinkingDelta("Structuring a clear, concise answer."),
            )

        val bodyText =
            if (
                "trigger:long" in lower || "long" in lower || "scroll" in lower || "stream" in lower
            ) {
                buildString {
                    append(
                        "Here is a detailed streaming reply from Raven (${request.modelId}, ${request.effort.apiValue} effort).\n\n"
                    )
                    for (i in 1..16) {
                        append(
                            "$i. Each streamed delta updates only this message's text signal in place, leaving sibling rows untouched while StickToBottomState keeps the newest lines anchored above the composer.\n\n"
                        )
                    }
                    append("End of streaming reply.")
                }
            } else {
                "Hello from Raven (${request.modelId}, ${request.effort.apiValue} effort). " +
                    "You said: \"$lastPrompt\". " +
                    "Each token streams straight into this message's signal with zero recomposition."
            }

        val chunks = bodyText.chunked(18).map { ChatStreamEvent.TextDelta(it) }
        return thinking + chunks + ChatStreamEvent.Completed("end_turn")
    }

    override fun close() {
        ownExecutor?.shutdownNow()
    }
}
