package crow.agent

import com.sun.net.httpserver.HttpServer
import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import java.net.InetSocketAddress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** `OpenRouterProvider` against a local server: what Raven's own backend already handled (R5c). */
class OpenRouterProviderTest {
    private class Reply(val status: Int, val body: String, val headers: Map<String, String> = emptyMap())

    /** Serves [reply] once per request and returns what the client sent. */
    private fun <T> serve(reply: Reply, block: suspend (OpenRouterProvider, () -> String) -> T): T {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var sent = ""
        server.createContext("/v1/chat/completions") { exchange ->
            sent = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val bytes = reply.body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", if (reply.status == 200) "text/event-stream" else "application/json")
            reply.headers.forEach { (k, v) -> exchange.responseHeaders.add(k, v) }
            exchange.sendResponseHeaders(reply.status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val provider =
                OpenRouterProvider(
                    apiKeyProvider = { KEY },
                    endpoint = "http://127.0.0.1:${server.address.port}/v1/chat/completions",
                )
            return runBlocking { block(provider) { sent } }
        } finally {
            server.stop(0)
        }
    }

    private fun sse(vararg chunks: String, done: Boolean = true): String =
        (chunks.map { "data: $it" } + if (done) listOf("data: [DONE]") else emptyList()).joinToString("\n\n") + "\n\n"

    private val request = ModelRequest(model = "anthropic/claude-x", messages = listOf(ModelMessage(ModelRole.User, "Hi")))

    private fun failure(reply: Reply): ModelProviderException =
        serve(reply) { provider, _ -> assertFailsWith<ModelProviderException> { provider.complete(request) } }

    // --- reasoning --------------------------------------------------------------------------------

    @Test
    fun reasoningBlocksSharingAnIndexStaySeparateAndAnEmptySignatureKeepsTheReal() {
        val body =
            sse(
                """{"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.text","text":"a","index":0,"id":"r1"}]}}]}""",
                """{"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.text","signature":"sig==","index":0,"id":"r1"}]}}]}""",
                """{"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.text","signature":"","index":0}]}}]}""",
                """{"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.text","text":"b","index":0,"id":"r2"}]}}]}""",
                """{"choices":[{"delta":{"content":"Hi"},"finish_reason":"stop"}]}""",
            )
        val response = serve(Reply(200, body)) { provider, _ -> provider.complete(request) }
        assertEquals(
            """[{"type":"reasoning.text","text":"a","index":0,"id":"r1","signature":"sig=="},""" +
                """{"type":"reasoning.text","text":"b","index":0,"id":"r2"}]""",
            response.reasoningDetailsJson,
        )
    }

    @Test
    fun aMissingKeyIsAnAuthFailure() = runBlocking {
        val provider = OpenRouterProvider(apiKeyProvider = { " " }, endpoint = "http://127.0.0.1:9/v1")
        assertEquals(ModelErrorKind.Auth, assertFailsWith<ModelProviderException> { provider.complete(request) }.kind)
    }

    @Test
    fun aCancelMidStreamIsACancelNotANetworkFailure() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val release = java.util.concurrent.CountDownLatch(1)
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.requestBody.readBytes()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write(sse("""{"choices":[{"delta":{"content":"Hel"}}]}""", done = false).toByteArray())
            exchange.responseBody.flush()
            release.await(10, java.util.concurrent.TimeUnit.SECONDS)
            runCatching { exchange.responseBody.close() }
        }
        server.executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        server.start()
        try {
            val provider =
                OpenRouterProvider(apiKeyProvider = { KEY }, endpoint = "http://127.0.0.1:${server.address.port}/v1/chat/completions")
            runBlocking {
                val streaming = kotlinx.coroutines.CompletableDeferred<Unit>()
                var thrown: Throwable? = null
                val job =
                    launch {
                        try {
                            provider.complete(request) { if (it is ModelStreamEvent.TextDelta) streaming.complete(Unit) }
                        } catch (e: Throwable) {
                            thrown = e
                        }
                    }
                streaming.await()
                // The server stays silent, as a model does while it thinks: Stop can't wait for it.
                kotlinx.coroutines.withTimeout(3_000L) {
                    job.cancel()
                    job.join()
                }
                assertTrue(thrown is kotlinx.coroutines.CancellationException, thrown.toString())
            }
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    @Test
    fun reasoningDetailsAreMergedShownAndSentBackWithTheToolCall() {
        val body =
            sse(
                """{"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.text","text":"Let me ","index":0,"format":"anthropic-claude-v1"}]}}]}""",
                """{"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.text","text":"check.","index":0}]}}]}""",
                """{"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.text","text":"","signature":"sig==","index":0}]}}]}""",
                """{"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.encrypted","data":"opaque","index":1}]}}]}""",
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"read","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""",
            )
        val thinking = ArrayList<String>()
        val response =
            serve(Reply(200, body)) { provider, _ ->
                provider.complete(request) { if (it is ModelStreamEvent.ReasoningDelta) thinking += it.text }
            }
        assertEquals(listOf("Let me ", "check."), thinking)
        assertEquals("Let me check.", response.reasoning)
        assertEquals(
            """[{"type":"reasoning.text","text":"Let me check.","index":0,"format":"anthropic-claude-v1","signature":"sig=="},""" +
                """{"type":"reasoning.encrypted","data":"opaque","index":1}]""",
            response.reasoningDetailsJson,
        )

        // The next request carries the blocks back on that assistant message, unchanged.
        val next =
            OpenRouterProvider.buildRequestJson(
                request.copy(
                    messages =
                        listOf(
                            ModelMessage(ModelRole.User, "Hi"),
                            ModelMessage(
                                ModelRole.Assistant,
                                "",
                                toolCalls = response.toolCalls,
                                reasoningDetailsJson = response.reasoningDetailsJson,
                            ),
                            ModelMessage(ModelRole.Tool, "ok", toolCallId = "call_1", toolName = "read"),
                        ),
                    maxTokens = 64_000,
                ),
                stream = true,
            )
        val root = (JsonParser.parse(next) as ParseResult.Success).value as JsonValue.Obj
        val messages = (root.fields["messages"] as JsonValue.Arr).elements.map { it as JsonValue.Obj }
        assertEquals(response.reasoningDetailsJson, messages[1].fields["reasoning_details"]?.toJsonString())
        assertFalse("reasoning_details" in messages[0].fields)
        assertEquals("64000", (root.fields["max_tokens"] as JsonValue.Number).raw)
    }

    @Test
    fun noMaxTokensOrBrokenDetailsAreLeftOut() {
        val json =
            OpenRouterProvider.buildRequestJson(
                request.copy(
                    messages =
                        listOf(
                            ModelMessage(ModelRole.Assistant, "a", reasoningDetailsJson = "[{broken"),
                            ModelMessage(ModelRole.Assistant, "b", reasoningDetailsJson = """{"not":"an array"}"""),
                        )
                ),
                stream = true,
            )
        assertFalse("max_tokens" in json)
        assertFalse("reasoning_details" in json)
    }

    @Test
    fun aBlockSplitAnywhereMergesBackProperty() {
        val random = Random(3)
        repeat(300) { seed ->
            val text = (0 until random.nextInt(0, 60)).map { "abc \"\\é".random(random) }.joinToString("")
            val details = ReasoningDetails()
            var at = 0
            while (at < text.length || at == 0) {
                val end = minOf(text.length, at + random.nextInt(1, 8))
                details.add(chunk(text.substring(at, end), signature = null))
                at = end
                if (text.isEmpty()) break
            }
            details.add(chunk("", signature = "s$seed"))
            val merged = (JsonParser.parse(details.toJsonOrNull()!!) as ParseResult.Success).value as JsonValue.Arr
            val block = merged.elements.single() as JsonValue.Obj
            assertEquals(text, (block.fields["text"] as JsonValue.Str).value, "seed $seed")
            assertEquals("s$seed", (block.fields["signature"] as JsonValue.Str).value, "seed $seed")
        }
    }

    private fun chunk(text: String, signature: String?) =
        JsonValue.Obj(
            linkedMapOf(
                "type" to JsonValue.Str("reasoning.text"),
                "text" to JsonValue.Str(text),
                "signature" to (signature?.let(JsonValue::Str) ?: JsonValue.Null),
                "index" to JsonValue.Number("0"),
            )
        )

    @Test
    fun blocksWithoutAnIndexStaySeparate() {
        val details = ReasoningDetails()
        details.add(JsonValue.Obj(mapOf("type" to JsonValue.Str("reasoning.summary"), "summary" to JsonValue.Str("a"))))
        details.add(JsonValue.Obj(mapOf("type" to JsonValue.Str("reasoning.summary"), "summary" to JsonValue.Str("b"))))
        assertEquals(
            """[{"type":"reasoning.summary","summary":"a"},{"type":"reasoning.summary","summary":"b"}]""",
            details.toJsonOrNull(),
        )
        assertNull(ReasoningDetails().toJsonOrNull())

        // Same index, different type: two blocks. A null index: no index.
        val mixed = ReasoningDetails()
        val zero = JsonValue.Number("0")
        mixed.add(JsonValue.Obj(linkedMapOf("type" to JsonValue.Str("reasoning.text"), "text" to JsonValue.Str("a"), "index" to zero)))
        mixed.add(JsonValue.Obj(linkedMapOf("type" to JsonValue.Str("reasoning.encrypted"), "data" to JsonValue.Str("b"), "index" to zero)))
        mixed.add(JsonValue.Obj(linkedMapOf("type" to JsonValue.Str("reasoning.text"), "text" to JsonValue.Str("c"), "index" to JsonValue.Null)))
        mixed.add(JsonValue.Obj(linkedMapOf("type" to JsonValue.Str("reasoning.text"), "text" to JsonValue.Str("d"), "index" to JsonValue.Null)))
        assertEquals(4, ((JsonParser.parse(mixed.toJsonOrNull()!!) as ParseResult.Success).value as JsonValue.Arr).elements.size)
    }

    // --- how a reply ends -------------------------------------------------------------------------

    @Test
    fun aStreamCutOffBeforeItFinishedIsANetworkFailure() {
        val error = failure(Reply(200, sse("""{"choices":[{"delta":{"content":"Half"}}]}""", done = false)))
        assertEquals(ModelErrorKind.Network, error.kind)
    }

    @Test
    fun finishReasonsThatArentAnAnswerFail() {
        fun ending(reason: String, content: String = "x") =
            failure(Reply(200, sse("""{"choices":[{"delta":{"content":"$content"},"finish_reason":"$reason"}]}""")))
        assertEquals(ModelErrorKind.Refused, ending("content_filter").kind)
        assertEquals(ModelErrorKind.Server, ending("error").kind)
        assertEquals(ModelErrorKind.InvalidRequest, ending("length", content = "").kind)
    }

    @Test
    fun aReplyCutByLengthAfterSayingSomethingIsKept() {
        val response =
            serve(Reply(200, sse("""{"choices":[{"delta":{"content":"Long"},"finish_reason":"length"}]}"""))) { p, _ ->
                p.complete(request)
            }
        assertEquals("Long" to "length", response.text to response.finishReason)
    }

    // --- errors -----------------------------------------------------------------------------------

    @Test
    fun httpErrorsAreClassified() {
        val limited = failure(Reply(429, """{"error":{"message":"slow down"}}""", mapOf("Retry-After" to "7")))
        assertEquals(ModelErrorKind.RateLimit, limited.kind)
        assertEquals(7L, limited.retryAfterSeconds)
        assertEquals("Rate limit reached. Try again in 7s.", limited.message)
        assertEquals(429, limited.httpStatus)
        assertEquals(ModelErrorKind.Auth, failure(Reply(401, """{"error":{"message":"bad key"}}""")).kind)
        assertEquals(ModelErrorKind.Credits, failure(Reply(402, "{}")).kind)
        assertEquals(ModelErrorKind.InvalidRequest, failure(Reply(404, "not json")).kind)
        assertEquals(ModelErrorKind.Server, failure(Reply(503, "{}")).kind)
    }

    @Test
    fun aModerationFlagIsARefusalWithItsReasons() {
        val refused =
            failure(
                Reply(
                    403,
                    """{"error":{"message":"flagged","metadata":{"reasons":["violence","hate"],"flagged_input":"…"}}}""",
                )
            )
        assertEquals(ModelErrorKind.Refused, refused.kind)
        assertEquals("The request was declined (violence, hate): flagged", refused.message)
        val flagged = failure(Reply(403, """{"error":{"metadata":{"flagged_input":"…"}}}"""))
        assertEquals(ModelErrorKind.Refused to "The request was declined (moderation)", flagged.kind to flagged.message)
        // A 403 without moderation metadata is about the key.
        assertEquals(ModelErrorKind.Auth, failure(Reply(403, """{"error":{"message":"no"}}""")).kind)
    }

    @Test
    fun anErrorInsideTheStreamIsClassifiedByItsCode() {
        val error = failure(Reply(200, sse("""{"error":{"code":402,"message":"Insufficient credits"}}""")))
        assertEquals(ModelErrorKind.Credits, error.kind)
    }

    @Test
    fun theKeyNeverAppearsInAMessage() {
        val error = failure(Reply(400, """{"error":{"message":"bad request for key $KEY"}}"""))
        assertEquals(ModelErrorKind.InvalidRequest, error.kind)
        assertFalse(KEY in error.message.orEmpty(), error.message)
        assertTrue("bad request for key" in error.message.orEmpty(), error.message)
    }

    @Test
    fun anUnreachableServerIsANetworkFailure() = runBlocking {
        val port = java.net.ServerSocket(0).use { it.localPort }
        val provider = OpenRouterProvider({ KEY }, endpoint = "http://127.0.0.1:$port/v1/chat/completions")
        assertEquals(ModelErrorKind.Network, assertFailsWith<ModelProviderException> { provider.complete(request) }.kind)
    }

    // --- through the runner -----------------------------------------------------------------------

    @Test
    fun theRunnerKeepsReasoningAcrossToolTurnsAndRecordsWhyARunFailed() = runBlocking {
        val log = InMemoryAgentEventLog()
        val details = """[{"type":"reasoning.text","text":"hm","signature":"s","index":0}]"""
        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse(
                        text = "",
                        toolCalls = listOf(ModelToolCall("call_1", "missing", "{}")),
                        reasoningDetailsJson = details,
                    ),
                    ModelResponse(text = "Done."),
                )
            )
        val agent =
            AgentRunner("a", "m", "sys", provider, eventLog = log, inbox = InMemoryAgentInbox(), clock = TestAgentClock(), maxTokens = 99)
        agent.sendUserMessage("Go")
        agent.runPending()
        val second = provider.recordedRequests[1]
        assertEquals(99L, second.maxTokens)
        assertEquals(details, second.messages.single { it.toolCalls.isNotEmpty() }.reasoningDetailsJson)

        // Through the file log too.
        val dir = kotlin.io.path.createTempDirectory("crow-details").toFile()
        val events = log.readFrom(0).map { it.event }
        FileAgentEventLog(java.io.File(dir, "log")).use { file -> events.forEach(file::append) }
        FileAgentEventLog(java.io.File(dir, "log")).use { file -> assertEquals(events, file.readFrom(0).map { it.event }) }

        val failing =
            object : ModelProvider {
                override val providerId = "f"
                override val endpoint = "fake://f"

                override fun formatWirePayload(request: ModelRequest): String =
                    OpenRouterProvider.buildRequestJson(request, stream = true)

                override suspend fun complete(request: ModelRequest, onStream: ((ModelStreamEvent) -> Unit)?): ModelResponse =
                    throw ModelProviderException("Rate limit reached.", 429, kind = ModelErrorKind.RateLimit, retryAfterSeconds = 3)
            }
        val failed = AgentRunner("a", "m", "sys", failing, eventLog = log, inbox = agent.inbox, clock = TestAgentClock())
        failed.sendUserMessage("Again", id = "msg_again")
        val result = failed.runPending()
        assertEquals(ModelErrorKind.RateLimit to 3L, result.errorKind to result.retryAfterSeconds)
        assertEquals(ModelErrorKind.RateLimit, (log.readFrom(0).last().event as AgentEvent.RunFailed).kind)
        // After a restart, the kind is still known.
        assertEquals(ModelErrorKind.RateLimit, failed.runPending().errorKind)
    }

    @Test
    fun reasoningBlocksHoldingASecretAreDropped() = runBlocking {
        val vault = InMemorySecretVault().apply { put("token", "s3cret-value") }
        val provider =
            FakeModelProvider(
                listOf(ModelResponse(text = "ok", reasoningDetailsJson = """[{"type":"reasoning.text","text":"s3cret-value"}]"""))
            )
        val log = InMemoryAgentEventLog()
        val agent =
            AgentRunner("a", "m", "sys", provider, eventLog = log, inbox = InMemoryAgentInbox(), vault = vault, clock = TestAgentClock())
        agent.sendUserMessage("Go")
        agent.runPending()
        val message = log.readFrom(0).map { it.event }.filterIsInstance<AgentEvent.AssistantMessage>().single()
        assertNull(message.reasoningDetailsJson)
    }

    @Test
    fun aFailureKindThisVersionDoesntKnowReadsAsUnknown() {
        val raw = """{"type":"run_failed","runId":"run_1","message":"x","kind":"Martian","ts":1}"""
        assertEquals(AgentEvent.RunFailed("run_1", "x", 1, null), AgentJsonCodec.decodeEvent(raw))
        val known = AgentEvent.RunFailed("run_1", "x", 1, ModelErrorKind.Auth)
        assertEquals(known, AgentJsonCodec.decodeEvent(AgentJsonCodec.encodeEvent(known)))
    }

    private companion object {
        const val KEY = "sk-or-v1-test-key-123"
    }
}
