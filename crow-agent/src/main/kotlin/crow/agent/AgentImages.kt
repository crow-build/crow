package crow.agent

import java.io.File
import java.util.Base64

/**
 * A picture that came with a message, as the logs keep it: where the file is and what it is, never
 * the bytes. An [AgentRunner] reads it with its `readImage` when it builds a request.
 */
public data class AgentImage(
    /** The file's path inside the agent's workspace (`"shared/photo.jpg"`). */
    val path: String,
    /** The file's media type, for example `"image/jpeg"`. */
    val mimeType: String,
) {
    init {
        require(path.isNotBlank()) { "An image needs a path" }
        require(mimeType.startsWith("image/")) { "Not an image type: $mimeType" }
    }
}

/** A picture on a [ModelMessage], ready to send: a [ModelProvider] puts [base64] on the wire. */
public data class ModelImage(
    /** The picture's media type, for example `"image/jpeg"`. */
    val mimeType: String,
    /** The file's bytes in standard Base64, on one line. */
    val base64: String,
) {
    /** How many bytes the picture is, before Base64. */
    public val sizeBytes: Int
        get() = base64.length / 4 * 3 - base64.takeLast(2).count { it == '=' }

    /** Says what it is, not its bytes: a logged request shouldn't print megabytes of Base64. */
    override fun toString(): String = "ModelImage($mimeType, $sizeBytes bytes)"

    public companion object {
        /** [bytes] as a picture of type [mimeType]. */
        public fun of(mimeType: String, bytes: ByteArray): ModelImage =
            ModelImage(mimeType, Base64.getEncoder().encodeToString(bytes))
    }
}

/** Puts pictures into model requests and keeps their bytes out of receipts. */
internal object AgentImages {
    /** Pictures one request carries at most, newest first: each is sent again on every turn. */
    const val MAX_PER_REQUEST: Int = 8

    /** A bigger file isn't sent: providers refuse it, and it would be read on every turn. */
    const val MAX_BYTES: Long = 5L * 1024 * 1024

    /**
     * [messages] with the pictures in [images] (aligned with them) read and attached. A picture that
     * can't go along, because [read] is `null` (the model can't see) or returns `null` (the file is
     * gone) or [MAX_PER_REQUEST] newer ones do, is named in the text instead, so the model says it
     * can't see it rather than guess.
     */
    fun attach(
        messages: List<ModelMessage>,
        images: List<List<AgentImage>>,
        read: ((AgentImage) -> ByteArray?)?,
    ): List<ModelMessage> {
        if (images.all { it.isEmpty() }) return messages
        val out = messages.toMutableList()
        var left = MAX_PER_REQUEST
        for (i in messages.indices.reversed()) {
            if (images[i].isEmpty()) continue
            val attached = ArrayList<ModelImage>(images[i].size)
            var missing = 0
            for (image in images[i]) {
                val bytes = if (left > 0) read?.invoke(image) else null
                if (bytes == null || bytes.isEmpty()) {
                    missing++
                } else {
                    attached += ModelImage.of(image.mimeType, bytes)
                    left--
                }
            }
            val note =
                when {
                    missing == 0 -> null
                    read == null -> "[You can't see the ${pictures(missing)} here: this model doesn't take pictures.]"
                    else -> "[${pictures(missing).replaceFirstChar(Char::uppercase)} from this message can't be shown any more.]"
                }
            val message = messages[i]
            out[i] =
                message.copy(
                    images = attached,
                    content = listOfNotNull(message.content.ifEmpty { null }, note).joinToString("\n\n"),
                )
        }
        return out
    }

    /**
     * [wirePayload] with each picture's bytes replaced by its size. A receipt is kept for every turn
     * and every turn sends the pictures again, so keeping the bytes would fill the phone.
     */
    fun withoutBytes(wirePayload: String, messages: List<ModelMessage>): String {
        var text = wirePayload
        for (image in messages.flatMap { it.images }.distinct()) {
            text = text.replace(image.base64, "[${image.sizeBytes} bytes, not repeated here]")
        }
        return text
    }

    private fun pictures(count: Int): String = if (count == 1) "picture" else "$count pictures"
}

/**
 * The bytes of [image] in this agent's workspace, or `null` when it's gone, too big to send (over
 * 5 MB) or its path leads outside the workspace. Pass it as an [AgentRunner]'s `readImage`.
 */
public fun AgentHome.readImage(image: AgentImage): ByteArray? {
    val root = workspace.canonicalFile
    val file = File(root, image.path).canonicalFile
    if (!file.path.startsWith(root.path + File.separator)) return null
    if (!file.isFile || file.length() !in 1..AgentImages.MAX_BYTES) return null
    return runCatching { file.readBytes() }.getOrNull()
}
