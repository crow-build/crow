package crow.raven.backend

import crow.agent.ModelErrorKind
import crow.agent.ModelProvider
import crow.agent.ModelProviderException
import crow.agent.ModelRequest
import crow.agent.ModelResponse
import crow.agent.ModelRole
import crow.agent.ModelStreamEvent
import crow.agent.ModelToolCall
import crow.agent.OpenRouterProvider
import crow.raven.conversation.Turns
import crow.raven.conversation.events
import crow.raven.data.ChatEffort
import crow.raven.data.ChatErrorKind
import crow.raven.data.MessageRole
import crow.schema.JsonValue
import kotlinx.coroutines.delay

/**
 * A [ChatBackend] as a `crow-agent` [ModelProvider], so FakeBackend mode drives a raven offline:
 * its canned replies, `trigger:` cues and images, plus four cues of its own for the agent's side:
 * - a message ending in `trigger:remember <text>` saves `<text>` to `memory/notes.md` (the `write`
 *   tool, so the reply shows a step);
 * - a message ending in `trigger:timer <minutes> <label>` sets a one-shot timer (`set_timer`), so a
 *   device check can watch it fire and wake the raven offline;
 * - a message ending in `trigger:tool <name> <json args>` calls that tool if the raven has it, so
 *   a device check can drive any tool offline (e.g. `trigger:tool set_alarm {"hour":7,"minute":30}`);
 * - a message containing `trigger:twostep [delayMs]` executes a scripted two-step tool turn
 *   (`step1_call` writes `memory/step1.txt`, Turn 2 streams partial text and waits `delayMs`
 *   milliseconds before `step2_call` writes `memory/step2.txt`, then answers `"Both steps finished."`),
 *   used by device `kill -9` and `am force-stop` verification (`RAVEN-R6.md` §2);
 * - after any other tool runs, it answers "Done." rather than replying to the tool's output.
 */
public class BackendModelProvider(private val backend: ChatBackend) : ModelProvider {
    override val providerId: String = "fake"
    override val endpoint: String = "fake://raven"

    override fun formatWirePayload(request: ModelRequest): String =
        WIRE_FORMATTER.formatWirePayload(request)

    override suspend fun complete(
        request: ModelRequest,
        onStream: ((ModelStreamEvent) -> Unit)?,
    ): ModelResponse {
        handleTwoStepCue(request, onStream)?.let { return it }
        val last = request.messages.lastOrNull()
        if (last?.role == ModelRole.Tool) {
            if (last.toolCallId == FAKE_IMAGE_CALL_ID) {
                return respond(
                    ModelResponse(
                        text = "Here's the image above — let me know if you want any changes.",
                        reasoning = "Checking the generated image before wrapping up.",
                        finishReason = "stop",
                    ),
                    onStream,
                )
            }
            return respond(ModelResponse("Done.", finishReason = "stop"), onStream)
        }
        val remember = REMEMBER.find(last?.content.orEmpty().lines().lastOrNull { it.isNotBlank() }.orEmpty())
        val timer = TIMER.find(last?.content.orEmpty().lines().lastOrNull { it.isNotBlank() }.orEmpty())
        val biometric =
            if (request.tools.any { it.name == DEBUG_BIOMETRIC_TOOL }) {
                BIOMETRIC.find(last?.content.orEmpty().lines().lastOrNull { it.isNotBlank() }.orEmpty())
            } else {
                null
            }
        if (biometric != null) {
            val detail = biometric.groupValues[1].trim().ifEmpty { "Pay $24.00 to Acme Coffee" }
            val args =
                JsonValue.Obj(
                    mapOf(
                        "action" to JsonValue.Str("payment"),
                        "summary" to JsonValue.Str(detail),
                    )
                )
            return respond(
                ModelResponse(
                    "",
                    toolCalls = listOf(ModelToolCall("fake_biometric", DEBUG_BIOMETRIC_TOOL, args.toJsonString())),
                    finishReason = "tool_calls",
                ),
                onStream,
            )
        }
        val toolCue = TOOL.find(last?.content.orEmpty().lines().lastOrNull { it.isNotBlank() }.orEmpty())
        if (toolCue != null && request.tools.any { it.name == toolCue.groupValues[1] }) {
            return respond(
                ModelResponse(
                    "",
                    toolCalls = listOf(ModelToolCall("fake_tool", toolCue.groupValues[1], toolCue.groupValues[2].trim())),
                    finishReason = "tool_calls",
                ),
                onStream,
            )
        }
        if (timer != null) {
            val args =
                JsonValue.Obj(
                    mapOf(
                        "label" to JsonValue.Str(timer.groupValues[2]),
                        "prompt" to JsonValue.Str("Check in about ${timer.groupValues[2]}"),
                        "in_minutes" to JsonValue.Number(timer.groupValues[1]),
                    )
                )
            return respond(
                ModelResponse("", toolCalls = listOf(ModelToolCall("fake_timer", "set_timer", args.toJsonString())), finishReason = "tool_calls"),
                onStream,
            )
        }
        if (remember != null) {
            val args = JsonValue.Obj(mapOf("path" to JsonValue.Str("memory/notes.md"), "content" to JsonValue.Str(remember.groupValues[1])))
            return respond(
                ModelResponse("", toolCalls = listOf(ModelToolCall("fake_write", "write", args.toJsonString())), finishReason = "tool_calls"),
                onStream,
            )
        }
        val chat =
            ChatRequest(
                apiKey = "",
                modelId = request.model,
                effort = ChatEffort.entries.firstOrNull { it.apiValue == request.reasoningEffort } ?: ChatEffort.Default,
                messages =
                    request.messages.mapNotNull {
                        when (it.role) {
                            ModelRole.User -> ChatTurn(MessageRole.User, it.content)
                            ModelRole.Assistant -> it.content.takeIf(String::isNotEmpty)?.let { text -> ChatTurn(MessageRole.Assistant, text) }
                            else -> null
                        }
                    },
                imageTool = request.tools.any { it.name == IMAGE_TOOL },
            )
        val text = StringBuilder()
        val reasoning = StringBuilder()
        var imagePrompt: String? = null
        backend.events(chat).collect { event ->
            when (event) {
                is ChatStreamEvent.ThinkingDelta -> {
                    reasoning.append(event.delta)
                    onStream?.invoke(ModelStreamEvent.ReasoningDelta(event.delta))
                }
                is ChatStreamEvent.TextDelta -> {
                    text.append(event.delta)
                    onStream?.invoke(ModelStreamEvent.TextDelta(event.delta))
                }
                is ChatStreamEvent.ImageRequested -> imagePrompt = event.prompt
                is ChatStreamEvent.Completed -> Unit
                is ChatStreamEvent.Refused ->
                    throw ModelProviderException(Turns.refusalMessage(event.category, event.explanation), kind = ModelErrorKind.Refused)
                is ChatStreamEvent.Failed ->
                    throw ModelProviderException(
                        event.error.message,
                        kind = modelErrorKind(event.error.kind),
                        retryAfterSeconds = event.error.retryAfterSeconds,
                    )
            }
        }
        val calls =
            imagePrompt?.let { prompt ->
                listOf(ModelToolCall(FAKE_IMAGE_CALL_ID, IMAGE_TOOL, JsonValue.Obj(mapOf("prompt" to JsonValue.Str(prompt))).toJsonString()))
            }.orEmpty()
        val response = ModelResponse(text.toString(), reasoning.toString(), calls, if (calls.isEmpty()) "stop" else "tool_calls")
        onStream?.invoke(ModelStreamEvent.Completed(response))
        return response
    }

    private suspend fun handleTwoStepCue(
        request: ModelRequest,
        onStream: ((ModelStreamEvent) -> Unit)?,
    ): ModelResponse? {
        val userIdx = request.messages.indexOfLast { it.role == ModelRole.User }
        if (userIdx < 0) return null
        val match = TWOSTEP.find(request.messages[userIdx].content) ?: return null
        val delayMs = match.groupValues[1].toLongOrNull()?.coerceIn(0L, 30_000L) ?: DEFAULT_TWOSTEP_DELAY_MS
        val toolCallIds =
            request.messages
                .subList(userIdx + 1, request.messages.size)
                .filter { it.role == ModelRole.Tool }
                .mapNotNull { it.toolCallId }
                .toSet()
        return when {
            STEP1_CALL_ID !in toolCallIds -> {
                val args =
                    JsonValue.Obj(
                        mapOf(
                            "path" to JsonValue.Str("memory/step1.txt"),
                            "content" to JsonValue.Str("step1"),
                        )
                    )
                respond(
                    ModelResponse(
                        text = "Step 1 starting.",
                        toolCalls = listOf(ModelToolCall(STEP1_CALL_ID, "write", args.toJsonString())),
                        finishReason = "tool_calls",
                    ),
                    onStream,
                )
            }
            STEP2_CALL_ID !in toolCallIds -> {
                // Stream unlogged partial text, then pause so a device kill -9 / am force-stop can
                // land cleanly between step 1 (already durable in events.wal) and step 2.
                onStream?.invoke(ModelStreamEvent.TextDelta("Streaming step 2…"))
                if (delayMs > 0L) delay(delayMs)
                val args =
                    JsonValue.Obj(
                        mapOf(
                            "path" to JsonValue.Str("memory/step2.txt"),
                            "content" to JsonValue.Str("step2"),
                        )
                    )
                val response =
                    ModelResponse(
                        text = "Step 2 starting.",
                        toolCalls = listOf(ModelToolCall(STEP2_CALL_ID, "write", args.toJsonString())),
                        finishReason = "tool_calls",
                    )
                onStream?.invoke(ModelStreamEvent.Completed(response))
                response
            }
            else -> respond(ModelResponse(text = "Both steps finished.", finishReason = "stop"), onStream)
        }
    }

    private fun respond(response: ModelResponse, onStream: ((ModelStreamEvent) -> Unit)?): ModelResponse {
        if (response.reasoning.isNotEmpty()) onStream?.invoke(ModelStreamEvent.ReasoningDelta(response.reasoning))
        if (response.text.isNotEmpty()) onStream?.invoke(ModelStreamEvent.TextDelta(response.text))
        onStream?.invoke(ModelStreamEvent.Completed(response))
        return response
    }

    private companion object {
        val WIRE_FORMATTER: OpenRouterProvider = OpenRouterProvider(apiKeyProvider = { "" })
        const val IMAGE_TOOL = "generate_image"
        const val FAKE_IMAGE_CALL_ID = "fake_image"
        const val DEBUG_BIOMETRIC_TOOL = "debug_biometric_check"
        const val STEP1_CALL_ID = "step1_call"
        const val STEP2_CALL_ID = "step2_call"
        const val DEFAULT_TWOSTEP_DELAY_MS = 5_000L
        val REMEMBER = Regex("trigger:remember\\s+(.+)", RegexOption.IGNORE_CASE)
        val TIMER = Regex("trigger:timer\\s+(\\d+)\\s+(.+)", RegexOption.IGNORE_CASE)
        val TOOL = Regex("trigger:tool\\s+([a-z_]+)\\s+(\\{.*\\})", RegexOption.IGNORE_CASE)
        val TWOSTEP = Regex("trigger:twostep(?:\\s+(\\d+))?", RegexOption.IGNORE_CASE)
        val BIOMETRIC = Regex("trigger:biometric(?:\\s+(.*))?", RegexOption.IGNORE_CASE)

        fun modelErrorKind(kind: ChatErrorKind): ModelErrorKind =
            when (kind) {
                ChatErrorKind.Auth,
                ChatErrorKind.MissingKey -> ModelErrorKind.Auth
                ChatErrorKind.RateLimit -> ModelErrorKind.RateLimit
                ChatErrorKind.Network -> ModelErrorKind.Network
                ChatErrorKind.Server -> ModelErrorKind.Server
                ChatErrorKind.InvalidRequest -> ModelErrorKind.InvalidRequest
                ChatErrorKind.Credits -> ModelErrorKind.Credits
                ChatErrorKind.Refusal -> ModelErrorKind.Refused
            }
    }
}
