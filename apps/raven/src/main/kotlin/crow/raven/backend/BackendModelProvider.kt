package crow.raven.backend

import crow.agent.ModelErrorKind
import crow.agent.ModelProvider
import crow.agent.ModelProviderException
import crow.agent.ModelRequest
import crow.agent.ModelResponse
import crow.agent.ModelRole
import crow.agent.ModelStreamEvent
import crow.agent.ModelToolCall
import crow.raven.conversation.Turns
import crow.raven.conversation.events
import crow.raven.data.ChatEffort
import crow.raven.data.ChatErrorKind
import crow.raven.data.MessageRole
import crow.schema.JsonValue

/**
 * A [ChatBackend] as a `crow-agent` [ModelProvider], so FakeBackend mode drives a raven offline:
 * its canned replies, `trigger:` cues and images, plus two cues of its own for the agent's side:
 * - a message ending in `trigger:remember <text>` saves `<text>` to `memory/notes.md` (the `write`
 *   tool, so the reply shows a step);
 * - after a tool runs, it answers "Done." rather than replying to the tool's output.
 */
public class BackendModelProvider(private val backend: ChatBackend) : ModelProvider {
    override val providerId: String = "fake"
    override val endpoint: String = "fake://raven"

    override suspend fun complete(
        request: ModelRequest,
        onStream: ((ModelStreamEvent) -> Unit)?,
    ): ModelResponse {
        val last = request.messages.lastOrNull()
        if (last?.role == ModelRole.Tool) return respond(ModelResponse("Done.", finishReason = "stop"), onStream)
        val remember = REMEMBER.find(last?.content.orEmpty().lines().lastOrNull { it.isNotBlank() }.orEmpty())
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
                listOf(ModelToolCall("fake_image", IMAGE_TOOL, JsonValue.Obj(mapOf("prompt" to JsonValue.Str(prompt))).toJsonString()))
            }.orEmpty()
        val response = ModelResponse(text.toString(), reasoning.toString(), calls, if (calls.isEmpty()) "stop" else "tool_calls")
        onStream?.invoke(ModelStreamEvent.Completed(response))
        return response
    }

    private fun respond(response: ModelResponse, onStream: ((ModelStreamEvent) -> Unit)?): ModelResponse {
        if (response.text.isNotEmpty()) onStream?.invoke(ModelStreamEvent.TextDelta(response.text))
        onStream?.invoke(ModelStreamEvent.Completed(response))
        return response
    }

    private companion object {
        const val IMAGE_TOOL = "generate_image"
        val REMEMBER = Regex("trigger:remember\\s+(.+)", RegexOption.IGNORE_CASE)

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
