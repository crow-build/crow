package crow.agent

import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Error thrown by [OpenRouterProvider] (or another [ModelProvider]) on HTTP or transport failure.
 * Never includes the caller's API key.
 */
public class ModelProviderException(
    message: String,
    /** HTTP status code if an HTTP response was received, else `null`. */
    public val httpStatus: Int? = null,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Pure-JVM and Android-compatible OpenRouter [ModelProvider] (`POST /api/v1/chat/completions`)
 * built on [HttpURLConnection] and `crow-schema`'s [JsonParser] — zero external HTTP/JSON SDKs.
 *
 * Supports SSE streaming for text deltas, reasoning deltas, and streamed function `tool_calls`
 * assembly, as well as non-streaming JSON responses when a proxy returns `application/json`.
 */
public class OpenRouterProvider(
    /** Supplies the OpenRouter API key at call time (typically from a vault or key store). */
    private val apiKeyProvider: () -> String,
    override val endpoint: String = DEFAULT_ENDPOINT,
    private val appTitle: String = "Raven",
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 60_000,
) : ModelProvider {
    override val providerId: String = "openrouter"

    override suspend fun complete(
        request: ModelRequest,
        onStream: ((ModelStreamEvent) -> Unit)?,
    ): ModelResponse =
        withContext(Dispatchers.IO) {
            val apiKey = apiKeyProvider().trim()
            if (apiKey.isEmpty()) {
                throw ModelProviderException("OpenRouter API key is missing")
            }
            val requestBody = buildRequestJson(request, stream = true)
            var connection: HttpURLConnection? = null
            val cancelHook =
                currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                    if (cause != null) {
                        try {
                            connection?.disconnect()
                        } catch (_: Throwable) {
                            // Best-effort socket interrupt on cancellation.
                        }
                    }
                }
            try {
                connection =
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
                currentCoroutineContext().ensureActive()
                connection.outputStream.use { out ->
                    out.write(requestBody.toByteArray(Charsets.UTF_8))
                }
                val status = connection.responseCode
                if (status !in 200..299) {
                    val errBody = connection.errorStream?.use(::readAllText).orEmpty()
                    val safeMsg = extractErrorMessage(errBody, status, apiKey)
                    throw ModelProviderException(safeMsg, httpStatus = status)
                }
                val contentType = connection.contentType.orEmpty().lowercase()
                val ctx = currentCoroutineContext()
                val response =
                    if (contentType.contains("application/json")) {
                        val body = connection.inputStream.use(::readAllText)
                        parseNonStreamingResponse(body, onStream)
                    } else {
                        connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                            readSseStream(reader, onStream) {
                                ctx.ensureActive()
                            }
                        }
                    }
                onStream?.invoke(ModelStreamEvent.Completed(response))
                response
            } catch (ce: CancellationException) {
                connection?.disconnect()
                throw ce
            } catch (mpe: ModelProviderException) {
                val safeMsg = VaultPlaceholders.redactSecrets(mpe.message ?: "Provider error", listOf(apiKey))
                if (safeMsg == mpe.message) throw mpe
                throw ModelProviderException(safeMsg, httpStatus = mpe.httpStatus, cause = mpe.cause)
            } catch (io: IOException) {
                val safe = VaultPlaceholders.redactSecrets(io.message ?: "Network error", listOf(apiKey))
                throw ModelProviderException("OpenRouter network error: $safe", cause = io)
            } finally {
                cancelHook?.dispose()
                connection?.disconnect()
            }
        }

    internal companion object {
        public const val DEFAULT_ENDPOINT: String = "https://openrouter.ai/api/v1/chat/completions"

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
                        m["content"] = JsonValue.Str(msg.content)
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
            checkActive: () -> Unit = {},
        ): ModelResponse {
            val text = StringBuilder()
            val reasoning = StringBuilder()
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
                    val msg = (err.fields["message"] as? JsonValue.Str)?.value ?: "Stream error"
                    throw ModelProviderException("OpenRouter stream error: $msg")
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
                (delta.fields["reasoning"] as? JsonValue.Str)?.value?.let { chunk ->
                    if (chunk.isNotEmpty()) {
                        reasoning.append(chunk)
                        onStream?.invoke(ModelStreamEvent.ReasoningDelta(chunk))
                    }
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
            val reasoning = (message.fields["reasoning"] as? JsonValue.Str)?.value ?: ""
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
            )
        }

        private fun readAllText(stream: InputStream): String =
            stream.bufferedReader(Charsets.UTF_8).readText()

        private fun extractErrorMessage(body: String, status: Int, apiKey: String): String {
            val parsed = JsonParser.parse(body)
            val raw =
                if (parsed is ParseResult.Success && parsed.value is JsonValue.Obj) {
                    val err = (parsed.value as JsonValue.Obj).fields["error"] as? JsonValue.Obj
                    (err?.fields?.get("message") as? JsonValue.Str)?.value ?: "HTTP $status"
                } else {
                    "HTTP $status"
                }
            return "OpenRouter request failed ($status): ${VaultPlaceholders.redactSecrets(raw, listOf(apiKey))}"
        }
    }
}
