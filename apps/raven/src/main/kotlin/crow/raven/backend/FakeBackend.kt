package crow.raven.backend

import crow.agent.MessageTime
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
 * - Prompt containing `trigger:think` → long reasoning in many small deltas, then a short answer
 * - Prompt containing `trigger:image [prompt]` → thinking, lead-in text, `generate_image` tool
 *   call, and (in [BackendModelProvider]) follow-up thinking and text below the image
 * - Prompt containing `trigger:card` → inline `crow-ui` card demo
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
        val lastPrompt = MessageTime.unstamped(request.messages.lastOrNull()?.text.orEmpty())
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
            // The model's side of a mid-reply image turn: thinking, lead-in text, then the tool
            // call; BackendModelProvider follows the image result with more thinking and text.
            val prompt =
                cueLine.replace("trigger:image", "", ignoreCase = true).trim().ifEmpty {
                    "a crow on a wire at dusk"
                }
            return listOf(
                ChatStreamEvent.ThinkingDelta("The user wants a picture; drawing it."),
                ChatStreamEvent.TextDelta("Let me draw $prompt for you."),
                ChatStreamEvent.ImageRequested(prompt),
                ChatStreamEvent.Completed("tool_calls"),
            )
        }
        if ("trigger:card" in lower) {
            // A `crow-ui` card for device checks: its buttons send, open a link and set an alarm.
            return DEMO_CARD.chunked(18).map { ChatStreamEvent.TextDelta(it) } + ChatStreamEvent.Completed("end_turn")
        }
        if ("trigger:think" in lower) {
            // Long streamed reasoning, the way thinking models send it, for checking the reasoning
            // block on a device: many small deltas, then a short answer.
            val reasoning =
                (1..40).joinToString(" ") { i ->
                    "Step $i: weighing what the person asked against what I know so far, and checking it once more."
                }
            return reasoning.chunked(12).map { ChatStreamEvent.ThinkingDelta(it) } +
                "Here's the answer after a long think.".chunked(12).map { ChatStreamEvent.TextDelta(it) } +
                ChatStreamEvent.Completed("end_turn")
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

    internal companion object {
        /** The `trigger:card` reply. */
        val DEMO_CARD: String =
            """
            Here's tomorrow morning.

            ```crow-ui
            {"v":1,"op":"meta","title":"Morning","fallback":"Wake at 7:30, run at 8."}
            {"op":"state","path":"/remind","value":true}
            {"op":"state","path":"/day","value":"run"}
            {"op":"node","id":"root","type":"Card","props":{"title":"Tomorrow","subtitle":"Wake 7:30 · Run 8:00"},"children":["tabs","remind","alarm","plan","route"]}
            {"op":"node","id":"tabs","type":"Tabs","props":{"bind":"/day","tabs":[{"id":"run","label":"Run"},{"id":"rest","label":"Rest"}]},"children":["run","rest"]}
            {"op":"node","id":"run","type":"Text","props":{"text":"5 km easy along the river."}}
            {"op":"node","id":"rest","type":"Text","props":{"text":"Stretch for 15 minutes."}}
            {"op":"node","id":"remind","type":"Toggle","props":{"bind":"/remind","label":"Remind me tonight"}}
            {"op":"node","id":"alarm","type":"Button","props":{"label":"Set 7:30 alarm"},"on":{"click":{"action":"call_tool","tool":"set_alarm","args":{"hour":7,"minute":30,"label":"Run"}}}}
            {"op":"node","id":"plan","type":"Button","props":{"label":"Plan the week","variant":"secondary"},"on":{"click":{"action":"send_message","text":"Plan the rest of the week"}}}
            {"op":"node","id":"route","type":"Button","props":{"label":"See route","variant":"ghost"},"on":{"click":{"action":"open_url","url":"https://example.com/route?from=home"}}}
            ```
            """
                .trimIndent()
    }

    override fun close() {
        ownExecutor?.shutdownNow()
    }
}
