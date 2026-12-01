package crow.raven.backend

import crow.raven.data.ChatErrorKind
import java.io.File

/** One image generation: [prompt] for [model], written to [outputFile] when it arrives. */
public data class ImageRequest(
    public val apiKey: String,
    public val model: String,
    public val prompt: String,
    public val outputFile: File,
)

/** Events of an [ImageBackend] run, in order, from a background thread. */
public sealed interface ImageEvent {
    /** Waiting in the provider's queue; [position] when it says (0 = next). */
    public data class Queued(public val position: Int?) : ImageEvent

    /** The model is generating. */
    public data object Running : ImageEvent

    /** Done: the image is in the request's file. */
    public data class Completed(
        public val file: File,
        public val width: Int,
        public val height: Int,
    ) : ImageEvent

    /** The provider's safety checks declined the prompt. */
    public data class Refused(public val message: String) : ImageEvent

    /** Failed with a classified error. */
    public data class Failed(public val error: ChatError) : ImageEvent
}

/**
 * Generates images: [FalImageBackend] for fal.ai, [FakeImageBackend] offline. Like [ChatBackend],
 * [generate] returns at once and reports through [onEvent]; nothing is reported after
 * [StreamHandle.cancel].
 */
public interface ImageBackend {
    public fun generate(request: ImageRequest, onEvent: (ImageEvent) -> Unit): StreamHandle
}

internal fun imageError(
    kind: ChatErrorKind,
    message: String,
    retryAfterSeconds: Long? = null,
): ImageEvent.Failed = ImageEvent.Failed(ChatError(kind, message, retryAfterSeconds))
