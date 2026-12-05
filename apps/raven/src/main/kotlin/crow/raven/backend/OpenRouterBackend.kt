package crow.raven.backend

import crow.raven.data.ChatErrorKind
import crow.raven.data.MessageRole
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * [ChatBackend] for OpenRouter's OpenAI-compatible `POST /api/v1/chat/completions`, streamed as
 * server-sent events over plain [HttpURLConnection] and parsed with the platform's `org.json`: no
 * SDK and no extra dependency for one endpoint.
 *
 * - Reasoning goes through OpenRouter's unified `reasoning: {"effort": …}`, which it translates to
 *   each upstream model's own control.
 * - Streamed reasoning (`delta.reasoning`, else the text of `delta.reasoning_details`) feeds the
 *   live "Thinking…" view; `delta.content` is the reply.
 * - Earlier turns are replayed as plain text. OpenRouter recommends echoing `reasoning_details`
 *   back only inside tool-calling loops, which this app doesn't run.
 * - Stopping a reply disconnects the socket. For providers that support it, OpenRouter then stops
 *   generating and billing at once.
 * - Errors arrive either as an HTTP status before the stream or as an `error` chunk inside it. Both
 *   map to [ChatErrorKind] through [classify]. The API key never appears in a message.
 */
public class OpenRouterBackend(
    private val endpoint: String = DEFAULT_ENDPOINT,
    private val executor: ExecutorService? = null,
) : ChatBackend, AutoCloseable {

    private val ownExecutor: ExecutorService? =
        if (executor != null) {
            null
        } else {
            Executors.newCachedThreadPool { r ->
                Thread(r, "raven-openrouter").apply { isDaemon = true }
            }
        }

    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit): StreamHandle {
        val cancelled = AtomicBoolean(false)
        val connection = AtomicReference<HttpURLConnection?>(null)
        val pool = executor ?: requireNotNull(ownExecutor)
        val future = pool.submit { run(request, cancelled, connection, onEvent) }
        return StreamHandle {
            if (cancelled.compareAndSet(false, true)) {
                // Closing the socket is how OpenRouter learns the reply was abandoned.
                connection.getAndSet(null)?.disconnect()
                future.cancel(true)
            }
        }
    }

    private fun run(
        request: ChatRequest,
        cancelled: AtomicBoolean,
        connectionRef: AtomicReference<HttpURLConnection?>,
        onEvent: (ChatStreamEvent) -> Unit,
    ) {
        if (cancelled.get()) return
        // Anything the stream emits after a cancel is dropped here, not just by the cancelled turn.
        val emit: (ChatStreamEvent) -> Unit = { if (!cancelled.get()) onEvent(it) }
        var connection: HttpURLConnection? = null
        try {
            connection =
                (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = CONNECT_TIMEOUT_MS
                    // High-effort reasoning can be silent for a while; OpenRouter sends keep-alive
                    // comments.
                    readTimeout = READ_TIMEOUT_MS
                    setRequestProperty("Authorization", "Bearer ${request.apiKey}")
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "text/event-stream")
                    setRequestProperty("X-OpenRouter-Title", APP_TITLE)
                }
            connectionRef.set(connection)
            if (cancelled.get()) return

            connection.outputStream.use {
                it.write(buildRequestBody(request).toByteArray(Charsets.UTF_8))
            }
            val status = connection.responseCode
            if (cancelled.get()) return
            if (status !in 200..299) {
                val body = connection.errorStream?.use { readAll(it) }.orEmpty()
                val retryAfter = connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
                emit(failureFor(status, parseErrorObject(body), retryAfter, request))
                return
            }
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                StreamReader(emit, request).readAll(reader, cancelled)
            }
        } catch (t: Throwable) {
            if (cancelled.get() || Thread.currentThread().isInterrupted) return
            emit(ChatStreamEvent.Failed(networkError(t)))
        } finally {
            connectionRef.compareAndSet(connection, null)
            connection?.disconnect()
        }
    }

    /** Shuts down this backend's own worker pool. Safe to call more than once. */
    override fun close() {
        ownExecutor?.shutdownNow()
    }

    /**
     * Turns one SSE stream into [ChatStreamEvent]s: `data:` lines joined per event, `:` keep-alive
     * comments skipped, and `[DONE]` or the end of the body closing it out.
     */
    private class StreamReader(
        private val emit: (ChatStreamEvent) -> Unit,
        private val request: ChatRequest,
    ) {
        private var finishReason: String? = null
        private var sawText = false
        private var finished = false

        // Tool calls arrive in pieces, keyed by index: the name once, the JSON arguments in parts.
        private val toolNames = HashMap<Int, StringBuilder>()
        private val toolArguments = HashMap<Int, StringBuilder>()

        fun readAll(reader: BufferedReader, cancelled: AtomicBoolean) {
            val data = StringBuilder()
            var hasData = false
            while (!finished && !cancelled.get()) {
                val line = reader.readLine() ?: break
                when {
                    line.isEmpty() ->
                        if (hasData) {
                            onPayload(data.toString())
                            data.setLength(0)
                            hasData = false
                        }
                    line.startsWith(":") -> Unit
                    line.startsWith("data:") -> {
                        if (hasData) data.append('\n')
                        data.append(line.removePrefix("data:").removePrefix(" "))
                        hasData = true
                    }
                    // `event:`, `id:` and `retry:` fields carry nothing this client needs.
                    else -> Unit
                }
            }
            if (cancelled.get()) return
            if (!finished && hasData) onPayload(data.toString())
            if (!finished) finish()
        }

        private fun onPayload(payload: String) {
            if (payload == "[DONE]") {
                finish()
                return
            }
            val chunk =
                try {
                    JSONObject(payload)
                } catch (_: JSONException) {
                    return // The SSE spec says to tolerate a malformed event rather than fail the
                    // reply.
                }
            val error = chunk.optJSONObject("error")
            if (error != null) {
                finished = true
                val status = error.optInt("code", 0)
                emit(failureFor(status, error, retryAfterSeconds = null, request = request))
                return
            }
            val choice = chunk.optJSONArray("choices")?.optJSONObject(0) ?: return
            val delta = choice.optJSONObject("delta")
            if (delta != null) {
                val thinking = reasoningText(delta)
                if (thinking.isNotEmpty()) emit(ChatStreamEvent.ThinkingDelta(thinking))
                val text = delta.stringOrNull("content").orEmpty()
                if (text.isNotEmpty()) {
                    sawText = true
                    emit(ChatStreamEvent.TextDelta(text))
                }
                val calls = delta.optJSONArray("tool_calls")
                if (calls != null) {
                    for (i in 0 until calls.length()) {
                        val call = calls.optJSONObject(i) ?: continue
                        val index = call.optInt("index", 0)
                        val function = call.optJSONObject("function") ?: continue
                        function.stringOrNull("name")?.let {
                            toolNames.getOrPut(index) { StringBuilder() }.append(it)
                        }
                        function.stringOrNull("arguments")?.let {
                            toolArguments.getOrPut(index) { StringBuilder() }.append(it)
                        }
                    }
                }
            }
            // The final usage chunk repeats finish_reason; keeping the latest value is idempotent.
            choice.stringOrNull("finish_reason")?.let { finishReason = it }
        }

        private fun finish() {
            finished = true
            val reason = finishReason
            if (reason != null && reason != "error" && reason != "content_filter") {
                val imageCall =
                    toolNames.entries.firstOrNull { it.value.toString() == IMAGE_TOOL }?.key
                if (imageCall != null) {
                    val prompt = imagePrompt(toolArguments[imageCall]?.toString().orEmpty())
                    if (prompt.isNullOrBlank()) {
                        emit(
                            ChatStreamEvent.Failed(
                                ChatError(
                                    ChatErrorKind.Server,
                                    "The model asked for an image without describing it. Please retry.",
                                )
                            )
                        )
                    } else {
                        emit(ChatStreamEvent.ImageRequested(prompt))
                        emit(ChatStreamEvent.Completed(stopReason = reason))
                    }
                    return
                }
            }
            emit(
                when {
                    reason == null ->
                        ChatStreamEvent.Failed(
                            ChatError(
                                ChatErrorKind.Network,
                                "The connection closed before the reply finished. Please retry.",
                            )
                        )
                    reason == "content_filter" ->
                        ChatStreamEvent.Refused(category = "content_filter")
                    reason == "error" ->
                        ChatStreamEvent.Failed(
                            ChatError(
                                ChatErrorKind.Server,
                                "The model failed while replying. Please retry.",
                            )
                        )
                    reason == "length" && !sawText ->
                        ChatStreamEvent.Failed(
                            ChatError(
                                ChatErrorKind.InvalidRequest,
                                "The model spent its whole token budget thinking. Try a lower effort.",
                            )
                        )
                    else -> ChatStreamEvent.Completed(stopReason = reason)
                }
            )
        }
    }

    public companion object {
        public const val DEFAULT_ENDPOINT: String = "https://openrouter.ai/api/v1/chat/completions"

        /** App attribution OpenRouter shows on its dashboards. */
        internal const val APP_TITLE: String = "Raven"

        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 180_000
        private const val MAX_SERVER_MESSAGE = 240

        /** The image tool's name, as the model calls it. */
        internal const val IMAGE_TOOL: String = "generate_image"

        /** The `generate_image` tool: one detailed prompt, the way image models want it. */
        private fun imageToolJson(): JSONArray =
            JSONArray()
                .put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", IMAGE_TOOL)
                                .put(
                                    "description",
                                    "Creates an image with an image model and shows it to the user. Call it whenever the user " +
                                        "asks for a picture, photo, drawing, illustration, logo, wallpaper or any other visual. " +
                                        "Write one detailed prompt: subject, setting, style, lighting and composition.",
                                )
                                .put(
                                    "parameters",
                                    JSONObject()
                                        .put("type", "object")
                                        .put(
                                            "properties",
                                            JSONObject()
                                                .put(
                                                    "prompt",
                                                    JSONObject()
                                                        .put("type", "string")
                                                        .put(
                                                            "description",
                                                            "What to draw, in detail.",
                                                        ),
                                                ),
                                        )
                                        .put("required", JSONArray().put("prompt")),
                                ),
                        )
                )

        /**
         * The `prompt` argument of a `generate_image` call, or `null` if the arguments aren't JSON.
         */
        internal fun imagePrompt(arguments: String): String? =
            try {
                JSONObject(arguments).stringOrNull("prompt")?.trim()
            } catch (_: JSONException) {
                null
            }

        /** The JSON body for [request]. Exposed for tests; makes no network call. */
        internal fun buildRequestBody(request: ChatRequest): String {
            val messages = JSONArray()
            request.system
                ?.takeIf { it.isNotBlank() }
                ?.let {
                    messages.put(JSONObject().put("role", "system").put("content", it))
                }
            for (turn in request.messages) {
                messages.put(
                    JSONObject()
                        .put("role", if (turn.role == MessageRole.User) "user" else "assistant")
                        .put("content", turn.text)
                )
            }
            val body =
                JSONObject()
                    .put("model", request.modelId)
                    .put("messages", messages)
                    .put("stream", true)
                    .put("max_tokens", request.maxTokens)
                    .put("reasoning", JSONObject().put("effort", request.effort.apiValue))
            if (request.imageTool) {
                body.put("tools", imageToolJson()).put("tool_choice", "auto")
            }
            return body.toString()
        }

        /**
         * Readable reasoning in one delta: the `reasoning` string, else the text of
         * `reasoning_details`.
         */
        private fun reasoningText(delta: JSONObject): String {
            delta
                .stringOrNull("reasoning")
                ?.takeIf { it.isNotEmpty() }
                ?.let {
                    return it
                }
            val details = delta.optJSONArray("reasoning_details") ?: return ""
            return buildString {
                for (i in 0 until details.length()) {
                    val detail = details.optJSONObject(i) ?: continue
                    when (detail.stringOrNull("type")) {
                        "reasoning.text" -> append(detail.stringOrNull("text").orEmpty())
                        "reasoning.summary" -> append(detail.stringOrNull("summary").orEmpty())
                    // reasoning.encrypted carries opaque data, nothing to show.
                    }
                }
            }
        }

        private fun parseErrorObject(body: String): JSONObject? =
            try {
                JSONObject(body).optJSONObject("error")
            } catch (_: JSONException) {
                null
            }

        /**
         * Maps an OpenRouter error (HTTP [status], or `error.code` inside the stream) to an event.
         * A 403 flagged by moderation is a refusal; everything else is a classified failure.
         */
        internal fun failureFor(
            status: Int,
            error: JSONObject?,
            retryAfterSeconds: Long?,
            request: ChatRequest,
        ): ChatStreamEvent {
            val serverMessage = error?.stringOrNull("message")?.let { sanitize(it, request.apiKey) }
            val metadata = error?.optJSONObject("metadata")
            if (
                status == 403 &&
                    metadata != null &&
                    (metadata.has("reasons") || metadata.has("flagged_input"))
            ) {
                val reasons = metadata.optJSONArray("reasons")
                val category =
                    (0 until (reasons?.length() ?: 0))
                        .mapNotNull { reasons?.optString(it) }
                        .filter { it.isNotBlank() }
                        .joinToString(", ")
                        .ifEmpty { "moderation" }
                return ChatStreamEvent.Refused(category = category, explanation = serverMessage)
            }
            return ChatStreamEvent.Failed(
                classify(status, serverMessage, retryAfterSeconds, request.modelId)
            )
        }

        internal fun classify(
            status: Int,
            serverMessage: String?,
            retryAfterSeconds: Long?,
            modelId: String,
        ): ChatError {
            val detail = serverMessage?.let { " ($it)" }.orEmpty()
            return when (status) {
                401 ->
                    ChatError(
                        ChatErrorKind.Auth,
                        "OpenRouter rejected the API key. Check your key in Settings.",
                    )
                402 ->
                    ChatError(
                        ChatErrorKind.Credits,
                        "Your OpenRouter account or key is out of credits. Add credits at openrouter.ai, then retry.",
                        retryAfterSeconds,
                    )
                403 ->
                    ChatError(
                        ChatErrorKind.Auth,
                        "OpenRouter refused this request for your key$detail.",
                    )
                404 ->
                    ChatError(
                        ChatErrorKind.InvalidRequest,
                        "Model '$modelId' isn't available on OpenRouter$detail.",
                    )
                408,
                524 -> ChatError(ChatErrorKind.Network, "The request timed out. Please retry.")
                429 ->
                    ChatError(
                        ChatErrorKind.RateLimit,
                        if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
                            "Rate limit reached. Try again in ${retryAfterSeconds}s."
                        } else {
                            "Rate limit reached. Please wait a moment and retry."
                        },
                        retryAfterSeconds,
                    )
                400,
                413,
                422 ->
                    ChatError(
                        ChatErrorKind.InvalidRequest,
                        "OpenRouter rejected the request$detail.",
                    )
                502 ->
                    ChatError(
                        ChatErrorKind.Server,
                        "The model is down or sent an invalid response. Please retry.",
                    )
                503 ->
                    ChatError(
                        ChatErrorKind.Server,
                        "No provider is available for this model right now. Please retry.",
                        retryAfterSeconds,
                    )
                else ->
                    ChatError(
                        ChatErrorKind.Server,
                        if (status > 0) "OpenRouter error (HTTP $status). Please retry."
                        else "OpenRouter error$detail. Please retry.",
                    )
            }
        }

        internal fun networkError(t: Throwable): ChatError =
            when (t) {
                is SocketTimeoutException ->
                    ChatError(
                        ChatErrorKind.Network,
                        "The connection timed out. Check your network and retry.",
                    )
                is IOException ->
                    ChatError(
                        ChatErrorKind.Network,
                        "Couldn't reach OpenRouter. Check your connection and retry.",
                    )
                else ->
                    ChatError(
                        ChatErrorKind.Server,
                        "Unexpected error while streaming the reply. Please retry.",
                    )
            }

        /** Trims a server message for display and makes sure the key can never be echoed back. */
        private fun sanitize(message: String, apiKey: String): String {
            val oneLine = message.replace(Regex("\\s+"), " ").trim()
            val redacted = if (apiKey.isNotEmpty()) oneLine.replace(apiKey, "<key>") else oneLine
            return if (redacted.length <= MAX_SERVER_MESSAGE) redacted
            else redacted.take(MAX_SERVER_MESSAGE - 1) + "…"
        }

        private fun readAll(stream: InputStream): String =
            stream.bufferedReader(Charsets.UTF_8).readText()

        /**
         * `org.json` turns JSON `null` into the string "null" in `optString`; this keeps it `null`.
         */
        private fun JSONObject.stringOrNull(key: String): String? =
            if (isNull(key)) null else optString(key)
    }
}
