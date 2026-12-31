package crow.agent

import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import java.io.BufferedReader
import java.io.IOException
import java.net.SocketTimeoutException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async

/**
 * Error thrown by [OpenRouterProvider] (or another [ModelProvider]) when a call fails. Its message
 * is written for the person and never includes the caller's API key.
 */
public class ModelProviderException(
    message: String,
    /** HTTP status code if an HTTP response was received, else `null`. */
    public val httpStatus: Int? = null,
    cause: Throwable? = null,
    /** What went wrong, so a client can offer the right fix. */
    public val kind: ModelErrorKind = ModelErrorKind.Server,
    /** How long the provider asked to wait before retrying (`Retry-After`), if it said. */
    public val retryAfterSeconds: Long? = null,
) : RuntimeException(message, cause)

/**
 * Pure-JVM and Android-compatible OpenRouter [ModelProvider] (`POST /api/v1/chat/completions`)
 * built on [HttpURLConnection] and `crow-schema`'s [JsonParser] — zero external HTTP/JSON SDKs.
 *
 * Supports SSE streaming for text deltas, reasoning deltas, and streamed function `tool_calls`
 * assembly, as well as non-streaming JSON responses when a proxy returns `application/json`.
 *
 * - Reasoning: `delta.reasoning` (else the readable text of `delta.reasoning_details`) streams as
 *   [ModelStreamEvent.ReasoningDelta]. The `reasoning_details` blocks are kept whole in
 *   [ModelResponse.reasoningDetailsJson] and sent back on that assistant message, which OpenRouter
 *   asks for inside tool-calling loops.
 * - Failures throw [ModelProviderException] with a [ModelErrorKind]: an HTTP status before the
 *   stream, an `error` chunk inside it, `finish_reason` `error` or `content_filter`, a 403 flagged
 *   by moderation ([ModelErrorKind.Refused]), a budget spent entirely on reasoning, or a stream that
 *   ends before any `finish_reason` (cut off, not finished).
 */
public class OpenRouterProvider(
    /** Supplies the OpenRouter API key at call time (typically from a vault or key store). */
    private val apiKeyProvider: () -> String,
    override val endpoint: String = DEFAULT_ENDPOINT,
    private val appTitle: String = "Raven",
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
) : ModelProvider {
    override val providerId: String = "openrouter"

    override fun formatWirePayload(request: ModelRequest): String =
        buildRequestJson(request, stream = true)

    override suspend fun complete(
        request: ModelRequest,
        onStream: ((ModelStreamEvent) -> Unit)?,
    ): ModelResponse {
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isEmpty()) {
            throw ModelProviderException("OpenRouter API key is missing", kind = ModelErrorKind.Auth)
        }
        val call = Call(request, apiKey, onStream)
        // A blocked socket read doesn't notice cancellation, and a model can think for minutes
        // without sending a byte. So the read runs on its own, and a Stop leaves it behind at once.
        val reading = CoroutineScope(Dispatchers.IO).async { call.run() }
        try {
            return reading.await()
        } catch (e: CancellationException) {
            call.stop()
            reading.cancel()
            throw e
        }
    }

    /** One request, readable by the thread that reads it and stoppable from any other. */
    private inner class Call(
        private val request: ModelRequest,
        private val apiKey: String,
        private val onStream: ((ModelStreamEvent) -> Unit)?,
    ) {
        private val opened = AtomicReference<HttpURLConnection?>(null)
        private val gate = Any()
        private var stopped = false

        /** Nothing reaches [onStream] once [stop] has returned. */
        private val emit: ((ModelStreamEvent) -> Unit)? =
            onStream?.let { sink -> { event -> synchronized(gate) { if (!stopped) sink(event) } } }

        /** Ends the call: no more events, and the socket closes so OpenRouter stops generating. */
        fun stop() {
            synchronized(gate) { stopped = true }
            // On a desktop JVM closing waits for the read it interrupts, so it gets its own thread.
            opened.get()?.let { connection ->
                thread(isDaemon = true, name = "openrouter-stop") { runCatching { connection.disconnect() } }
            }
        }

        private fun ensureRunning() {
            if (synchronized(gate) { stopped }) throw CancellationException("Stopped")
        }

        fun run(): ModelResponse {
            try {
                val connection =
                    (URI(endpoint).toURL().openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = connectTimeoutMs
                        readTimeout = readTimeoutMs
                        setRequestProperty("Authorization", "Bearer $apiKey")
                        setRequestProperty("Content-Type", "application/json")
                        setRequestProperty("Accept", "text/event-stream")
                        setRequestProperty("X-OpenRouter-Title", appTitle)
                    }
                opened.set(connection)
                ensureRunning()
                connection.outputStream.use { out ->
                    out.write(formatWirePayload(request).toByteArray(Charsets.UTF_8))
                }
                val status = connection.responseCode
                if (status !in 200..299) {
                    val errBody = connection.errorStream?.use(::readAllText).orEmpty()
                    val retryAfter = connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
                    val error = (JsonParser.parse(errBody) as? ParseResult.Success)?.value?.let {
                        (it as? JsonValue.Obj)?.fields?.get("error") as? JsonValue.Obj
                    }
                    throw failure(status, error, retryAfter, request.model)
                }
                val contentType = connection.contentType.orEmpty().lowercase()
                val response =
                    if (contentType.contains("application/json")) {
                        val body = connection.inputStream.use(::readAllText)
                        parseNonStreamingResponse(body, emit)
                    } else {
                        connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                            readSseStream(reader, emit, request.model, ::ensureRunning)
                        }
                    }
                checkFinished(response)
                emit?.invoke(ModelStreamEvent.Completed(response))
                return response
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A Stop disconnects the socket mid-read: whatever the read threw, that's the
                // cancel, not a network failure.
                ensureRunning()
                throw when (e) {
                    is ModelProviderException -> {
                        val safeMsg = VaultPlaceholders.redactSecrets(e.message ?: "Provider error", listOf(apiKey))
                        if (safeMsg == e.message) e
                        else ModelProviderException(safeMsg, e.httpStatus, e.cause, e.kind, e.retryAfterSeconds)
                    }
                    is SocketTimeoutException ->
                        ModelProviderException(
                            "The connection timed out. Check your network and retry.",
                            cause = e,
                            kind = ModelErrorKind.Network,
                        )
                    is IOException ->
                        ModelProviderException(
                            "Couldn't reach OpenRouter. Check your connection and retry.",
                            cause = e,
                            kind = ModelErrorKind.Network,
                        )
                    else -> e
                }
            } finally {
                opened.get()?.disconnect()
            }
        }
    }

    internal companion object {
        public const val DEFAULT_ENDPOINT: String = "https://openrouter.ai/api/v1/chat/completions"

        /** High-effort reasoning can be silent for minutes; OpenRouter sends keep-alive comments. */
        const val DEFAULT_READ_TIMEOUT_MS: Int = 180_000

        private const val MAX_SERVER_MESSAGE = 240

        /**
         * Throws when [response] isn't a finished reply: cut off (no `finish_reason`), failed
         * (`error`), refused (`content_filter`), or out of budget before saying anything.
         */
        fun checkFinished(response: ModelResponse) {
            when (response.finishReason) {
                null ->
                    throw ModelProviderException(
                        "The connection closed before the reply finished. Please retry.",
                        kind = ModelErrorKind.Network,
                    )
                "error" ->
                    throw ModelProviderException(
                        "The model failed while replying. Please retry.",
                        kind = ModelErrorKind.Server,
                    )
                "content_filter" ->
                    throw ModelProviderException(
                        "The model declined to answer (content_filter).",
                        kind = ModelErrorKind.Refused,
                    )
                "length" ->
                    if (response.text.isEmpty() && response.toolCalls.isEmpty()) {
                        throw ModelProviderException(
                            "The model spent its whole token budget thinking. Try a lower effort.",
                            kind = ModelErrorKind.InvalidRequest,
                        )
                    }
            }
        }

        /**
         * The exception for an OpenRouter error: an HTTP [status], or `error.code` inside the stream.
         * A 403 flagged by moderation is a refusal; everything else is classified by status.
         */
        fun failure(
            status: Int,
            error: JsonValue.Obj?,
            retryAfterSeconds: Long?,
            model: String,
        ): ModelProviderException {
            val serverMessage = (error?.fields?.get("message") as? JsonValue.Str)?.value?.let(::oneLine)
            val metadata = error?.fields?.get("metadata") as? JsonValue.Obj
            if (status == 403 && metadata != null && ("reasons" in metadata.fields || "flagged_input" in metadata.fields)) {
                val reasons =
                    (metadata.fields["reasons"] as? JsonValue.Arr)?.elements.orEmpty()
                        .mapNotNull { (it as? JsonValue.Str)?.value?.takeIf(String::isNotBlank) }
                        .joinToString(", ")
                        .ifEmpty { "moderation" }
                return ModelProviderException(
                    "The request was declined ($reasons)" + serverMessage?.let { ": $it" }.orEmpty(),
                    httpStatus = status,
                    kind = ModelErrorKind.Refused,
                )
            }
            val detail = serverMessage?.let { " ($it)" }.orEmpty()
            val (kind, message) =
                when (status) {
                    401 -> ModelErrorKind.Auth to "OpenRouter rejected the API key. Check your key in Settings."
                    402 ->
                        ModelErrorKind.Credits to
                            "Your OpenRouter account or key is out of credits. Add credits at openrouter.ai, then retry."
                    403 -> ModelErrorKind.Auth to "OpenRouter refused this request for your key$detail."
                    404 -> ModelErrorKind.InvalidRequest to "Model '$model' isn't available on OpenRouter$detail."
                    408,
                    524 -> ModelErrorKind.Network to "The request timed out. Please retry."
                    429 ->
                        ModelErrorKind.RateLimit to
                            if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
                                "Rate limit reached. Try again in ${retryAfterSeconds}s."
                            } else {
                                "Rate limit reached. Please wait a moment and retry."
                            }
                    400,
                    413,
                    422 -> ModelErrorKind.InvalidRequest to "OpenRouter rejected the request$detail."
                    502 -> ModelErrorKind.Server to "The model is down or sent an invalid response. Please retry."
                    503 -> ModelErrorKind.Server to "No provider is available for this model right now. Please retry."
                    else ->
                        ModelErrorKind.Server to
                            if (status > 0) "OpenRouter error (HTTP $status). Please retry."
                            else "OpenRouter error$detail. Please retry."
                }
            return ModelProviderException(
                message,
                httpStatus = status.takeIf { it > 0 },
                kind = kind,
                retryAfterSeconds = retryAfterSeconds,
            )
        }

        /** A server message on one line, trimmed for display. */
        private fun oneLine(message: String): String {
            val line = message.replace(Regex("\\s+"), " ").trim()
            return if (line.length <= MAX_SERVER_MESSAGE) line else line.take(MAX_SERVER_MESSAGE - 1) + "…"
        }

        /** [msg]'s text, or its text and pictures as parts (text first, as OpenRouter asks). */
        private fun content(msg: ModelMessage): JsonValue {
            if (msg.images.isEmpty()) return JsonValue.Str(msg.content)
            val text =
                msg.content.ifEmpty { null }?.let {
                    JsonValue.Obj(linkedMapOf("type" to JsonValue.Str("text"), "text" to JsonValue.Str(it)))
                }
            val pictures =
                msg.images.map { image ->
                    val url = "data:${image.mimeType};base64,${image.base64}"
                    JsonValue.Obj(
                        linkedMapOf(
                            "type" to JsonValue.Str("image_url"),
                            "image_url" to JsonValue.Obj(linkedMapOf("url" to JsonValue.Str(url))),
                        )
                    )
                }
            return JsonValue.Arr(listOfNotNull(text) + pictures)
        }

        /** Builds the OpenRouter chat-completions JSON body for [request]. */
        fun buildRequestJson(request: ModelRequest, stream: Boolean): String {
            val fields = LinkedHashMap<String, JsonValue>()
            fields["model"] = JsonValue.Str(request.model)
            fields["stream"] = JsonValue.Bool(stream)
            fields["messages"] =
                JsonValue.Arr(
                    request.messages.map { msg ->
                        val m = LinkedHashMap<String, JsonValue>()
                        m["role"] = JsonValue.Str(msg.role.wireName)
                        m["content"] = content(msg)
                        if (msg.toolCallId != null) {
                            m["tool_call_id"] = JsonValue.Str(msg.toolCallId)
                        }
                        if (msg.toolName != null) {
                            m["name"] = JsonValue.Str(msg.toolName)
                        }
                        if (msg.toolCalls.isNotEmpty()) {
                            m["tool_calls"] =
                                JsonValue.Arr(
                                    msg.toolCalls.map { tc ->
                                        JsonValue.Obj(
                                            linkedMapOf(
                                                "id" to JsonValue.Str(tc.id),
                                                "type" to JsonValue.Str("function"),
                                                "function" to
                                                    JsonValue.Obj(
                                                        linkedMapOf(
                                                            "name" to JsonValue.Str(tc.name),
                                                            "arguments" to JsonValue.Str(tc.argumentsJson),
                                                        )
                                                    ),
                                            )
                                        )
                                    }
                                )
                        }
                        msg.reasoningDetailsJson?.let { raw ->
                            // Stored as the provider sent it; skip it rather than send broken JSON.
                            (JsonParser.parse(raw) as? ParseResult.Success)?.value?.let {
                                if (it is JsonValue.Arr) m["reasoning_details"] = it
                            }
                        }
                        JsonValue.Obj(m)
                    }
                )
            if (request.tools.isNotEmpty()) {
                fields["tools"] =
                    JsonValue.Arr(
                        request.tools.map { tool ->
                            val paramsJson =
                                when (val parsed = JsonParser.parse(tool.parametersJsonSchema)) {
                                    is ParseResult.Success -> parsed.value
                                    is ParseResult.Failure ->
                                        JsonValue.Obj(linkedMapOf("type" to JsonValue.Str("object")))
                                }
                            JsonValue.Obj(
                                linkedMapOf(
                                    "type" to JsonValue.Str("function"),
                                    "function" to
                                        JsonValue.Obj(
                                            linkedMapOf(
                                                "name" to JsonValue.Str(tool.name),
                                                "description" to JsonValue.Str(tool.description),
                                                "parameters" to paramsJson,
                                            )
                                        ),
                                )
                            )
                        }
                    )
            }
            request.maxTokens?.let { fields["max_tokens"] = JsonValue.Number(it.toString()) }
            if (!request.reasoningEffort.isNullOrBlank()) {
                fields["reasoning"] =
                    JsonValue.Obj(linkedMapOf("effort" to JsonValue.Str(request.reasoningEffort)))
            }
            return JsonValue.Obj(fields).toJsonString()
        }

        private class ToolCallAccumulator(
            var id: String = "",
            var name: String = "",
            val args: StringBuilder = StringBuilder(),
        )

        /** Parses an OpenRouter SSE stream into an assembled [ModelResponse]. */
        fun readSseStream(
            reader: BufferedReader,
            onStream: ((ModelStreamEvent) -> Unit)? = null,
            model: String = "",
            checkActive: () -> Unit = {},
        ): ModelResponse {
            val text = StringBuilder()
            val reasoning = StringBuilder()
            val details = ReasoningDetails()
            val toolCalls = LinkedHashMap<Int, ToolCallAccumulator>()
            var finishReason: String? = null
            val dataLines = ArrayList<String>()

            fun flushEvent(): Boolean {
                if (dataLines.isEmpty()) return false
                val payload = dataLines.joinToString("\n").trim()
                dataLines.clear()
                if (payload == "[DONE]") return true
                val parsed = JsonParser.parse(payload)
                if (parsed !is ParseResult.Success) return false
                val root = parsed.value as? JsonValue.Obj ?: return false

                // Check for inline error chunk.
                (root.fields["error"] as? JsonValue.Obj)?.let { err ->
                    val code = (err.fields["code"] as? JsonValue.Number)?.asIntOrNull() ?: 0
                    throw failure(code, err, retryAfterSeconds = null, model = model)
                }

                val choices = (root.fields["choices"] as? JsonValue.Arr)?.elements ?: return false
                val first = choices.firstOrNull() as? JsonValue.Obj ?: return false
                (first.fields["finish_reason"] as? JsonValue.Str)?.value?.let { finishReason = it }
                val delta = first.fields["delta"] as? JsonValue.Obj ?: return false

                (delta.fields["content"] as? JsonValue.Str)?.value?.let { chunk ->
                    if (chunk.isNotEmpty()) {
                        text.append(chunk)
                        onStream?.invoke(ModelStreamEvent.TextDelta(chunk))
                    }
                }
                val detailChunks = (delta.fields["reasoning_details"] as? JsonValue.Arr)?.elements.orEmpty()
                detailChunks.forEach(details::add)
                // Some models send only reasoning_details; show their readable text instead.
                val thinking =
                    (delta.fields["reasoning"] as? JsonValue.Str)?.value?.takeIf { it.isNotEmpty() }
                        ?: ReasoningDetails.readableText(detailChunks)
                if (thinking.isNotEmpty()) {
                    reasoning.append(thinking)
                    onStream?.invoke(ModelStreamEvent.ReasoningDelta(thinking))
                }
                (delta.fields["tool_calls"] as? JsonValue.Arr)?.elements?.forEach { elem ->
                    val tcObj = elem as? JsonValue.Obj ?: return@forEach
                    val idx = (tcObj.fields["index"] as? JsonValue.Number)?.asIntOrNull() ?: toolCalls.size
                    val acc = toolCalls.getOrPut(idx) { ToolCallAccumulator() }
                    (tcObj.fields["id"] as? JsonValue.Str)?.value?.takeIf { it.isNotEmpty() }?.let {
                        acc.id = it
                    }
                    val fn = tcObj.fields["function"] as? JsonValue.Obj
                    (fn?.fields?.get("name") as? JsonValue.Str)?.value?.takeIf { it.isNotEmpty() }?.let {
                        acc.name += it
                    }
                    (fn?.fields?.get("arguments") as? JsonValue.Str)?.value?.let {
                        acc.args.append(it)
                    }
                }
                return false
            }

            while (true) {
                checkActive()
                val line = reader.readLine() ?: break
                when {
                    line.isEmpty() -> if (flushEvent()) break
                    line.startsWith(":") -> Unit // keep-alive comment
                    line.startsWith("data:") -> dataLines += line.substring(5).trimStart()
                }
            }
            flushEvent()

            val assembledCalls =
                toolCalls.entries.sortedBy { it.key }.mapIndexed { i, (_, acc) ->
                    ModelToolCall(
                        id = acc.id.ifEmpty { "call_$i" },
                        name = acc.name,
                        argumentsJson = acc.args.toString().ifEmpty { "{}" },
                    )
                }
            return ModelResponse(
                text = text.toString(),
                reasoning = reasoning.toString(),
                toolCalls = assembledCalls,
                finishReason = finishReason,
                reasoningDetailsJson = details.toJsonOrNull(),
            )
        }

        fun parseNonStreamingResponse(
            body: String,
            onStream: ((ModelStreamEvent) -> Unit)? = null,
        ): ModelResponse {
            val parsed = JsonParser.parse(body)
            if (parsed !is ParseResult.Success || parsed.value !is JsonValue.Obj) {
                throw ModelProviderException("Invalid JSON response from OpenRouter")
            }
            val root = parsed.value as JsonValue.Obj
            val choices = (root.fields["choices"] as? JsonValue.Arr)?.elements.orEmpty()
            val first =
                choices.firstOrNull() as? JsonValue.Obj
                    ?: throw ModelProviderException("OpenRouter response had no choices")
            val finishReason = (first.fields["finish_reason"] as? JsonValue.Str)?.value
            val message = first.fields["message"] as? JsonValue.Obj ?: JsonValue.Obj(emptyMap())
            val text = (message.fields["content"] as? JsonValue.Str)?.value ?: ""
            val detailList = (message.fields["reasoning_details"] as? JsonValue.Arr)?.elements.orEmpty()
            val reasoning =
                (message.fields["reasoning"] as? JsonValue.Str)?.value?.takeIf { it.isNotEmpty() }
                    ?: ReasoningDetails.readableText(detailList)
            val toolCalls =
                (message.fields["tool_calls"] as? JsonValue.Arr)?.elements.orEmpty().mapIndexedNotNull { i, elem ->
                    val tc = elem as? JsonValue.Obj ?: return@mapIndexedNotNull null
                    val fn = tc.fields["function"] as? JsonValue.Obj ?: return@mapIndexedNotNull null
                    ModelToolCall(
                        id = (tc.fields["id"] as? JsonValue.Str)?.value ?: "call_$i",
                        name = (fn.fields["name"] as? JsonValue.Str)?.value ?: "",
                        argumentsJson = (fn.fields["arguments"] as? JsonValue.Str)?.value ?: "{}",
                    )
                }
            if (reasoning.isNotEmpty()) onStream?.invoke(ModelStreamEvent.ReasoningDelta(reasoning))
            if (text.isNotEmpty()) onStream?.invoke(ModelStreamEvent.TextDelta(text))
            return ModelResponse(
                text = text,
                reasoning = reasoning,
                toolCalls = toolCalls,
                finishReason = finishReason,
                reasoningDetailsJson = detailList.takeIf { it.isNotEmpty() }?.let { JsonValue.Arr(it).toJsonString() },
            )
        }

        private fun readAllText(stream: InputStream): String =
            stream.bufferedReader(Charsets.UTF_8).readText()
    }
}

/**
 * Streamed `reasoning_details` put back together: chunks with the same `index` and `type` are one
 * block arriving in parts (their `text`, `summary` and `data` concatenate; other fields such as
 * `signature`, `id` and `format` take the latest non-null value). Chunks without an `index` are
 * whole blocks.
 */
internal class ReasoningDetails {
    private val blocks = ArrayList<LinkedHashMap<String, JsonValue>>()

    fun add(chunk: JsonValue) {
        val fields = (chunk as? JsonValue.Obj)?.fields ?: return
        val index = fields["index"]
        val type = fields["type"]
        val id = fields["id"]?.takeIf { it != JsonValue.Null }
        // A chunk continues the last block with its index and type, unless both carry ids and
        // they differ (two blocks can share an index).
        val block =
            blocks.lastOrNull {
                index != null &&
                    index != JsonValue.Null &&
                    it["index"] == index &&
                    it["type"] == type &&
                    (id == null || it["id"].let { old -> old == null || old == JsonValue.Null || old == id })
            }
        if (block == null) {
            blocks += LinkedHashMap(fields)
            return
        }
        for ((key, value) in fields) {
            val old = block[key]
            block[key] =
                when {
                    key in CONCATENATED && old is JsonValue.Str && value is JsonValue.Str ->
                        JsonValue.Str(old.value + value.value)
                    // A later empty chunk never wipes what came before (a signature, an id).
                    (value == JsonValue.Null || value == JsonValue.Str("")) && old != null -> old
                    else -> value
                }
        }
    }

    fun toJsonOrNull(): String? =
        blocks.takeIf { it.isNotEmpty() }?.let { list -> JsonValue.Arr(list.map { JsonValue.Obj(it) }).toJsonString() }

    companion object {
        private val CONCATENATED = setOf("text", "summary", "data")

        /** The readable part of [details]: `reasoning.text` text and `reasoning.summary` summaries. */
        fun readableText(details: List<JsonValue>): String = buildString {
            for (detail in details) {
                val fields = (detail as? JsonValue.Obj)?.fields ?: continue
                when ((fields["type"] as? JsonValue.Str)?.value) {
                    "reasoning.text" -> append((fields["text"] as? JsonValue.Str)?.value.orEmpty())
                    "reasoning.summary" -> append((fields["summary"] as? JsonValue.Str)?.value.orEmpty())
                // reasoning.encrypted is opaque: nothing to show.
                }
            }
        }
    }
}
