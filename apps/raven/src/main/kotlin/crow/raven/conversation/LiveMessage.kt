package crow.raven.conversation

import crow.raven.data.ChatErrorKind
import crow.raven.data.ChatMessage
import crow.raven.data.MediaItem
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.signals.Signal
import crow.signals.signal

/**
 * One message of the open conversation, one signal per field: streaming deltas change only [text]
 * or [thinking], so other messages and the list structure never update while tokens arrive.
 */
public class LiveMessage(
    public val id: String,
    public val conversationId: String,
    public val role: MessageRole,
    public val createdAtMs: Long,
    initialText: String = "",
    initialThinking: String = "",
    initialStatus: MessageStatus = MessageStatus.Complete,
    initialErrorMessage: String? = null,
    initialErrorKind: ChatErrorKind? = null,
    initialImagePrompt: String? = null,
) {
    public val text: Signal<String> = signal(initialText)
    public val thinking: Signal<String> = signal(initialThinking)
    /** Measured thinking duration in whole seconds once answering starts, or `null` if unmeasured. */
    public val thinkingDurationSeconds: Signal<Int?> = signal(null)
    public val status: Signal<MessageStatus> = signal(initialStatus)
    public val errorMessage: Signal<String?> = signal(initialErrorMessage)
    public val errorKind: Signal<ChatErrorKind?> = signal(initialErrorKind)

    /** When the model answered with an image (its `generate_image` tool): the prompt it wrote. */
    public val imagePrompt: Signal<String?> = signal(initialImagePrompt)

    /** The image, once made. */
    public val image: Signal<MediaItem?> = signal(null)

    /**
     * While an image waits in fal's queue: its place (0 = next), or `null` once it's generating.
     */
    public val imageQueuePosition: Signal<Int?> = signal(null)

    /** Marks this reply failed with [kind] and a [message] the user can act on. */
    internal fun fail(
        kind: ChatErrorKind,
        message: String,
        status: MessageStatus = MessageStatus.Error,
    ) {
        this.status.value = status
        errorKind.value = kind
        errorMessage.value = message
    }

    public fun toSnapshot(): ChatMessage =
        ChatMessage(
            id = id,
            conversationId = conversationId,
            role = role,
            text = text.peek(),
            thinking = thinking.peek(),
            status = status.peek(),
            errorMessage = errorMessage.peek(),
            errorKind = errorKind.peek(),
            createdAtMs = createdAtMs,
            imagePrompt = imagePrompt.peek(),
        )

    public companion object {
        public fun fromSnapshot(msg: ChatMessage): LiveMessage =
            LiveMessage(
                id = msg.id,
                conversationId = msg.conversationId,
                role = msg.role,
                createdAtMs = msg.createdAtMs,
                initialText = msg.text,
                initialThinking = msg.thinking,
                initialStatus = msg.status,
                initialErrorMessage = msg.errorMessage,
                initialErrorKind = msg.errorKind,
                initialImagePrompt = msg.imagePrompt,
            )
    }
}
