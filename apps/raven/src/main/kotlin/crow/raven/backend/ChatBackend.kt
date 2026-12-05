package crow.raven.backend

import crow.raven.data.ChatEffort
import crow.raven.data.ChatErrorKind
import crow.raven.data.MessageRole

/** Wire-level turn sent to a [ChatBackend]. */
public data class ChatTurn(
    public val role: MessageRole,
    public val text: String,
)

/** Parameters for one streaming completion request. */
public data class ChatRequest(
    public val apiKey: String,
    public val modelId: String,
    public val effort: ChatEffort,
    public val messages: List<ChatTurn>,
    public val maxTokens: Long = DEFAULT_MAX_TOKENS,
    /** Offer the model the `generate_image` tool: it decides when a reply should be an image. */
    public val imageTool: Boolean = false,
    /** Sent first as the system message: a raven's identity, soul, rules and memory. */
    public val system: String? = null,
) {
    public companion object {
        public const val DEFAULT_MAX_TOKENS: Long = 64_000L
    }
}

/** Classified failure emitted on a stream when a request cannot complete. */
public data class ChatError(
    public val kind: ChatErrorKind,
    public val message: String,
    public val retryAfterSeconds: Long? = null,
)

/** Events emitted in order by [ChatBackend.stream] (typically from a background worker thread). */
public sealed interface ChatStreamEvent {
    /** Incremental reasoning text, shown live as "Thinking…". */
    public data class ThinkingDelta(public val delta: String) : ChatStreamEvent

    /** Incremental assistant response text delta. */
    public data class TextDelta(public val delta: String) : ChatStreamEvent

    /**
     * The model called its `generate_image` tool with [prompt]: the reply is an image. Comes before
     * [Completed].
     */
    public data class ImageRequested(public val prompt: String) : ChatStreamEvent

    /** Stream completed cleanly with the provider's [stopReason] (`finish_reason`). */
    public data class Completed(public val stopReason: String?) : ChatStreamEvent

    /**
     * The model or a moderation check declined the request (`content_filter`, or a flagged 403).
     */
    public data class Refused(
        public val category: String? = null,
        public val explanation: String? = null,
    ) : ChatStreamEvent

    /** Stream failed with a classified [ChatError]. */
    public data class Failed(public val error: ChatError) : ChatStreamEvent
}

/** Cancellation handle for an active stream. Calling [cancel] is idempotent and thread-safe. */
public fun interface StreamHandle {
    public fun cancel()
}

/** Abstraction over streaming AI completion backends (`OpenRouterBackend` and `FakeBackend`). */
public interface ChatBackend {
    /**
     * Starts streaming a reply for [request], invoking [onEvent] for each event until
     * [ChatStreamEvent.Completed], [ChatStreamEvent.Refused], [ChatStreamEvent.Failed], or
     * [StreamHandle.cancel] is called.
     */
    public fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit): StreamHandle
}

/**
 * The backends a turn can use: real ones, and offline fakes for FakeBackend mode. Closing it closes
 * each backend that holds resources (threads, connections).
 */
public class ChatBackends(
    public val chat: ChatBackend,
    public val fakeChat: ChatBackend,
    public val image: ImageBackend,
    public val fakeImage: ImageBackend,
) : AutoCloseable {
    override fun close() {
        for (backend in listOf(chat, fakeChat, image, fakeImage)) (backend as? AutoCloseable)
            ?.close()
    }
}
