package crow.agent

/** Conversation role in a [ModelRequest]. */
public enum class ModelRole(
    /** Wire role string for OpenAI/OpenRouter-compatible chat completions APIs. */
    public val wireName: String,
) {
    /** System instructions. */
    System("system"),

    /** User input or external event text. */
    User("user"),

    /** Assistant reply and optional tool calls. */
    Assistant("assistant"),

    /** Tool execution result correlated by `toolCallId`. */
    Tool("tool"),
}

/** One tool call emitted by a model in a [ModelResponse]. */
public data class ModelToolCall(
    /** Provider-assigned call identifier used to correlate tool results. */
    val id: String,
    /** Registered tool name. */
    val name: String,
    /** Raw JSON object string of arguments emitted by the model. */
    val argumentsJson: String,
)

/** Tool declaration exported to a [ModelProvider] from an [AgentTool]. */
public data class ModelToolDefinition(
    /** Unique tool name. */
    val name: String,
    /** Natural-language tool description. */
    val description: String,
    /** JSON Schema object describing the tool's parameters (`Schema.toJsonSchema()`). */
    val parametersJsonSchema: String,
)

/** One message in a [ModelRequest]. */
public data class ModelMessage(
    /** Role of the message author. */
    val role: ModelRole,
    /** Text content of the message. */
    val content: String,
    /** Tool calls issued on an [ModelRole.Assistant] turn. */
    val toolCalls: List<ModelToolCall> = emptyList(),
    /** Correlated tool call ID on a [ModelRole.Tool] message. */
    val toolCallId: String? = null,
    /** Tool name on a [ModelRole.Tool] message. */
    val toolName: String? = null,
    /**
     * The provider's reasoning blocks for an [ModelRole.Assistant] turn, as the raw JSON array it
     * sent ([ModelResponse.reasoningDetailsJson]). Echoed back unchanged so a model that reasons
     * between tool calls (signed or encrypted thinking) continues from its own reasoning.
     */
    val reasoningDetailsJson: String? = null,
    /**
     * When a [ModelRole.User] message was sent, or `null` when unknown. Not on the wire by itself:
     * [AgentRunner] writes it into [content] when it tells the model the time (its `timeZone`).
     */
    val sentAtMillis: Long? = null,
    /** Pictures the model sees with [content], on a [ModelRole.User] message. */
    val images: List<ModelImage> = emptyList(),
)

/** Complete outbound chat-completion request sent to a [ModelProvider]. */
public data class ModelRequest(
    /** Provider model identifier (for example `"anthropic/claude-sonnet-4"`). */
    val model: String,
    /** Ordered message history for this turn. */
    val messages: List<ModelMessage>,
    /** Tool definitions available to the model. */
    val tools: List<ModelToolDefinition> = emptyList(),
    /** Optional reasoning effort hint (`"low"`, `"medium"`, `"high"`). */
    val reasoningEffort: String? = null,
    /** The most tokens the reply (reasoning included) may use, or `null` for the provider's default. */
    val maxTokens: Long? = null,
)

/** Completed assistant turn returned by [ModelProvider.complete]. */
public data class ModelResponse(
    /** Assistant reply text (may be empty when the model only emits tool calls). */
    val text: String,
    /** Optional streamed reasoning / chain-of-thought text. */
    val reasoning: String = "",
    /** Zero or more tool calls requested by the model. */
    val toolCalls: List<ModelToolCall> = emptyList(),
    /** Provider finish reason (`"stop"`, `"tool_calls"`, `"length"`, etc.), or `null`. */
    val finishReason: String? = null,
    /**
     * The provider's structured reasoning blocks as a raw JSON array, or `null` when it sent none.
     * Kept opaque: some are signed or encrypted and must go back exactly as received.
     */
    val reasoningDetailsJson: String? = null,
)

/** Why a [ModelProvider] call failed, so a client can say what to do ([ModelProviderException]). */
public enum class ModelErrorKind {
    /** The key is missing, wrong or not allowed: fix it in settings. */
    Auth,

    /** The account is out of credits. */
    Credits,

    /** Too many requests: retry later ([ModelProviderException.retryAfterSeconds]). */
    RateLimit,

    /** The request itself is wrong (unknown model, too long, a budget used up thinking). */
    InvalidRequest,

    /** The provider or model failed; retrying may work. */
    Server,

    /** The network failed or the connection closed mid-reply; retrying may work. */
    Network,

    /** The model or a moderation check declined the request. */
    Refused,
}

/** Incremental streaming notification emitted during [ModelProvider.complete]. */
public sealed interface ModelStreamEvent {
    /** Incremental reply text chunk. */
    public data class TextDelta(val text: String) : ModelStreamEvent

    /** Incremental reasoning text chunk. */
    public data class ReasoningDelta(val text: String) : ModelStreamEvent

    /** Final assembled [ModelResponse]. */
    public data class Completed(val response: ModelResponse) : ModelStreamEvent
}

/**
 * Cloud model provider abstraction (`RAVEN.md` §9). Implementations run on pure JVM and Android
 * without Android-only imports so agent runs are tested deterministically with [FakeModelProvider].
 */
public interface ModelProvider {
    /** Short provider identifier recorded in [PrivacyReceipt.provider]. */
    public val providerId: String

    /** Outbound endpoint URL recorded in [PrivacyReceipt.destination]. */
    public val endpoint: String

    /**
     * Formats [request] into the exact UTF-8 wire payload transmitted by [complete] (`RAVEN-R7.md`
     * §7, review decision 5).
     *
     * [AgentRunner] records this exact string (and its UTF-8 byte count) in
     * [PrivacyReceipt.requestPayloadRedacted] so receipts match the transmitted body byte-for-byte
     * (excluding only the HTTP `Authorization` header, and the bytes of pictures, which a receipt
     * gives as a size). Every provider implements its own wire format with no default
     * implementation; a picture goes in as its [ModelImage.base64], unchanged.
     */
    public fun formatWirePayload(request: ModelRequest): String

    /** Executes [request], optionally invoking [onStream] with incremental deltas. */
    public suspend fun complete(
        request: ModelRequest,
        onStream: ((ModelStreamEvent) -> Unit)? = null,
    ): ModelResponse
}

/**
 * Deterministic scriptable [ModelProvider] for JVM unit and chaos tests.
 *
 * Pops queued responses in FIFO order, or invokes [handler] when supplied. Records every
 * [ModelRequest] received in [recordedRequests] for assertions.
 */
public class FakeModelProvider(
    responses: List<ModelResponse> = emptyList(),
    private val handler: (suspend (ModelRequest, Int) -> ModelResponse)? = null,
) : ModelProvider {
    private val queue = ArrayDeque(responses)
    private var callIndex = 0

    override val providerId: String = "fake"
    override val endpoint: String = "fake://local"

    override fun formatWirePayload(request: ModelRequest): String =
        OpenRouterProvider.buildRequestJson(request, stream = true)

    /** Every [ModelRequest] sent to this fake in order. */
    public val recordedRequests: MutableList<ModelRequest> = ArrayList()

    /** Enqueues an additional [response] to return on a future [complete] call. */
    public fun enqueue(response: ModelResponse) {
        queue.addLast(response)
    }

    override suspend fun complete(
        request: ModelRequest,
        onStream: ((ModelStreamEvent) -> Unit)?,
    ): ModelResponse {
        recordedRequests += request
        val idx = callIndex++
        val response =
            when {
                queue.isNotEmpty() -> queue.removeFirst()
                handler != null -> handler.invoke(request, idx)
                else ->
                    throw IllegalStateException(
                        "FakeModelProvider has no response queued for call #$idx"
                    )
            }
        if (response.reasoning.isNotEmpty()) {
            onStream?.invoke(ModelStreamEvent.ReasoningDelta(response.reasoning))
        }
        if (response.text.isNotEmpty()) {
            onStream?.invoke(ModelStreamEvent.TextDelta(response.text))
        }
        onStream?.invoke(ModelStreamEvent.Completed(response))
        return response
    }
}
