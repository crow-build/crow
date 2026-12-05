package crow.raven

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import crow.raven.backend.ChatRequest
import crow.raven.backend.ChatStreamEvent
import crow.raven.backend.ChatTurn
import crow.raven.backend.OpenRouterBackend
import crow.raven.backend.StreamHandle
import crow.raven.data.ChatEffort
import crow.raven.data.ChatErrorKind
import crow.raven.data.ChatModelOption
import crow.raven.data.MessageRole
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.json.JSONObject
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Drives [OpenRouterBackend] end to end against a local HTTP server that speaks OpenRouter's
 * streaming format, so the request, SSE parsing and error mapping are all real. Robolectric
 * supplies the platform's real `org.json`.
 */
@RunWith(RobolectricTestRunner::class)
class OpenRouterBackendTest {

    private val server: HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { start() }
    private val backend =
        OpenRouterBackend(
            endpoint = "http://127.0.0.1:${server.address.port}/api/v1/chat/completions"
        )

    @After
    fun tearDown() {
        backend.close()
        server.stop(0)
    }

    private fun request(key: String = "test-key") =
        ChatRequest(
            apiKey = key,
            modelId = ChatModelOption.Default.id,
            effort = ChatEffort.Default,
            messages =
                listOf(
                    ChatTurn(MessageRole.User, "Hi"),
                    ChatTurn(MessageRole.Assistant, "Hello!"),
                    ChatTurn(MessageRole.User, "Explain signals"),
                ),
        )

    private fun respond(handler: (HttpExchange) -> Unit) {
        server.createContext("/api/v1/chat/completions") { exchange ->
            try {
                handler(exchange)
            } finally {
                exchange.close()
            }
        }
    }

    private fun sse(exchange: HttpExchange, vararg events: String) {
        exchange.responseHeaders.add("Content-Type", "text/event-stream")
        exchange.sendResponseHeaders(200, 0)
        exchange.responseBody.use { out ->
            for (event in events) {
                out.write(event.toByteArray())
                out.flush()
            }
        }
    }

    private fun error(
        exchange: HttpExchange,
        status: Int,
        body: String,
        retryAfter: String? = null,
    ) {
        if (retryAfter != null) exchange.responseHeaders.add("Retry-After", retryAfter)
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    /** Streams [request] and returns every event up to and including the terminal one. */
    private fun collect(request: ChatRequest = request()): List<ChatStreamEvent> {
        val queue = LinkedBlockingQueue<ChatStreamEvent>()
        backend.stream(request) { queue.put(it) }
        val events = mutableListOf<ChatStreamEvent>()
        while (true) {
            val event =
                assertNotNull(queue.poll(10, TimeUnit.SECONDS), "stream produced no terminal event")
            events += event
            if (
                event is ChatStreamEvent.Completed ||
                    event is ChatStreamEvent.Refused ||
                    event is ChatStreamEvent.Failed
            )
                break
        }
        assertEquals(
            null,
            queue.poll(200, TimeUnit.MILLISECONDS),
            "nothing may follow the terminal event",
        )
        return events
    }

    private fun data(json: String) = "data: $json\n\n"

    @Test
    fun streamsReasoningThenTextAndSendsWhatOpenRouterExpects() {
        var auth: String? = null
        var body: JSONObject? = null
        respond { exchange ->
            auth = exchange.requestHeaders.getFirst("Authorization")
            body = JSONObject(exchange.requestBody.readBytes().decodeToString())
            sse(
                exchange,
                ": OPENROUTER PROCESSING\n\n",
                data(
                    """{"choices":[{"delta":{"role":"assistant","content":"","reasoning":"Plan. "},"finish_reason":null}]}"""
                ),
                data(
                    """{"choices":[{"delta":{"content":null,"reasoning_details":[{"type":"reasoning.summary","summary":"Then answer.","index":0},{"type":"reasoning.encrypted","data":"opaque","index":1}]}}]}"""
                ),
                // A comment line inside an event is skipped without breaking the event's data.
                ": keep-alive\n" +
                    data("""{"choices":[{"delta":{"content":"Sig","reasoning":null}}]}"""),
                // One event split over two data lines is joined with a newline, per the SSE spec.
                "data: {\"choices\":[{\"delta\":\ndata: {\"content\":\"nals.\"}}]}\n\n",
                "data: not json\n\n",
                data("""{"choices":[{"delta":{"content":null},"finish_reason":"stop"}]}"""),
                data(
                    """{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":9,"completion_tokens":30}}"""
                ),
                "data: [DONE]\n\n",
            )
        }

        val events = collect()
        assertEquals(
            listOf(
                ChatStreamEvent.ThinkingDelta("Plan. "),
                ChatStreamEvent.ThinkingDelta("Then answer."),
                ChatStreamEvent.TextDelta("Sig"),
                ChatStreamEvent.TextDelta("nals."),
                ChatStreamEvent.Completed("stop"),
            ),
            events,
        )

        assertEquals("Bearer test-key", auth)
        val sent = assertNotNull(body)
        assertEquals("openai/gpt-6-luna", sent.getString("model"))
        assertTrue(sent.getBoolean("stream"))
        assertEquals("high", sent.getJSONObject("reasoning").getString("effort"))
        assertEquals(ChatRequest.DEFAULT_MAX_TOKENS, sent.getLong("max_tokens"))
        val messages = sent.getJSONArray("messages")
        assertEquals(3, messages.length())
        assertEquals("assistant", messages.getJSONObject(1).getString("role"))
        assertEquals("Explain signals", messages.getJSONObject(2).getString("content"))
    }

    @Test
    fun theModelGetsTheImageToolAndItsCallBecomesAnImageRequest() {
        var body: JSONObject? = null
        respond { exchange ->
            body = JSONObject(exchange.requestBody.readBytes().decodeToString())
            sse(
                exchange,
                // The call streams in pieces: the name first, the JSON arguments split anywhere.
                data(
                    """{"choices":[{"delta":{"content":"Here you go.","tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"generate_image","arguments":""}}]}}]}"""
                ),
                data(
                    """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"prompt\":\"a cr"}}]}}]}"""
                ),
                data(
                    """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"ow at dusk\"}"}}]}}]}"""
                ),
                data("""{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}"""),
                "data: [DONE]\n\n",
            )
        }

        val events = collect(request().copy(imageTool = true))
        assertEquals(
            listOf(
                ChatStreamEvent.TextDelta("Here you go."),
                ChatStreamEvent.ImageRequested("a crow at dusk"),
                ChatStreamEvent.Completed("tool_calls"),
            ),
            events,
        )
        val sent = assertNotNull(body)
        assertEquals("auto", sent.getString("tool_choice"))
        val tool = sent.getJSONArray("tools").getJSONObject(0).getJSONObject("function")
        assertEquals("generate_image", tool.getString("name"))
        assertEquals(
            "prompt",
            tool.getJSONObject("parameters").getJSONArray("required").getString(0),
        )
    }

    @Test
    fun aSystemPromptGoesFirstAndOnlyWhenThereIsOne() {
        val plain =
            JSONObject(OpenRouterBackend.buildRequestBody(request())).getJSONArray("messages")
        assertEquals("user", plain.getJSONObject(0).getString("role"))
        val raven =
            JSONObject(
                    OpenRouterBackend.buildRequestBody(request().copy(system = "You are Huginn."))
                )
                .getJSONArray("messages")
        assertEquals("system", raven.getJSONObject(0).getString("role"))
        assertEquals("You are Huginn.", raven.getJSONObject(0).getString("content"))
        assertEquals(plain.length() + 1, raven.length())
        val blank =
            JSONObject(OpenRouterBackend.buildRequestBody(request().copy(system = "  ")))
                .getJSONArray("messages")
        assertEquals(plain.length(), blank.length())
    }

    @Test
    fun withoutImagesTheToolIsNotOfferedAndAPromptlessCallFails() {
        val plain = JSONObject(OpenRouterBackend.buildRequestBody(request()))
        assertTrue(!plain.has("tools") && !plain.has("tool_choice"), "no images, no tool")

        respond { exchange ->
            sse(
                exchange,
                data(
                    """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"generate_image","arguments":"{}"}}]}}]}"""
                ),
                data("""{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}"""),
            )
        }
        val failed =
            assertIs<ChatStreamEvent.Failed>(collect(request().copy(imageTool = true)).single())
        assertTrue("without describing" in failed.error.message)
    }

    @Test
    fun anErrorChunkInsideTheStreamFailsTheReplyOnce() {
        respond { exchange ->
            sse(
                exchange,
                data("""{"choices":[{"delta":{"content":"Partial"}}]}"""),
                data(
                    """{"error":{"code":502,"message":"Provider returned error"},"choices":[{"delta":{"content":""},"finish_reason":"error"}]}"""
                ),
                "data: [DONE]\n\n",
            )
        }
        val events = collect()
        assertEquals(ChatStreamEvent.TextDelta("Partial"), events.first())
        val failed = assertIs<ChatStreamEvent.Failed>(events.last())
        assertEquals(ChatErrorKind.Server, failed.error.kind)
        assertEquals(2, events.size)
    }

    @Test
    fun howAStreamEndsDecidesTheOutcome() {
        val endings =
            ArrayDeque(
                listOf(
                    // Closed without a finish_reason: the reply is incomplete.
                    listOf(data("""{"choices":[{"delta":{"content":"Cut"}}]}""")),
                    listOf(
                        data("""{"choices":[{"delta":{},"finish_reason":"content_filter"}]}"""),
                        "data: [DONE]\n\n",
                    ),
                    // The whole budget went to reasoning and no answer came.
                    listOf(
                        data(
                            """{"choices":[{"delta":{"reasoning":"..."},"finish_reason":"length"}]}"""
                        ),
                        "data: [DONE]\n\n",
                    ),
                )
            )
        respond { exchange -> sse(exchange, *endings.removeFirst().toTypedArray()) }

        assertEquals(
            ChatErrorKind.Network,
            assertIs<ChatStreamEvent.Failed>(collect().last()).error.kind,
        )
        assertIs<ChatStreamEvent.Refused>(collect().last())
        assertEquals(
            ChatErrorKind.InvalidRequest,
            assertIs<ChatStreamEvent.Failed>(collect().last()).error.kind,
        )
    }

    @Test
    fun httpErrorsMapToKindsAndNeverEchoTheKey() {
        val key = "sk-or-v1-secret"
        val replies =
            ArrayDeque(
                listOf<(HttpExchange) -> Unit>(
                    {
                        error(
                            it,
                            401,
                            """{"error":{"code":401,"message":"No auth credentials found"}}""",
                        )
                    },
                    {
                        error(
                            it,
                            402,
                            """{"error":{"code":402,"message":"Insufficient credits"}}""",
                        )
                    },
                    {
                        error(
                            it,
                            429,
                            """{"error":{"code":429,"message":"Rate limited"}}""",
                            retryAfter = "12",
                        )
                    },
                    {
                        error(
                            it,
                            403,
                            """{"error":{"code":403,"message":"Input was flagged","metadata":{"reasons":["violence"],"flagged_input":"..."}}}""",
                        )
                    },
                    {
                        error(
                            it,
                            400,
                            """{"error":{"code":400,"message":"Bad key $key in request"}}""",
                        )
                    },
                    { error(it, 503, "<html>not json</html>") },
                )
            )
        respond { exchange -> replies.removeFirst()(exchange) }

        fun failure() = assertIs<ChatStreamEvent.Failed>(collect(request(key)).single()).error

        assertEquals(ChatErrorKind.Auth, failure().kind)
        assertEquals(ChatErrorKind.Credits, failure().kind)
        val rate = failure()
        assertEquals(ChatErrorKind.RateLimit, rate.kind)
        assertEquals(12L, rate.retryAfterSeconds)
        val refused = assertIs<ChatStreamEvent.Refused>(collect(request(key)).single())
        assertEquals("violence", refused.category)
        val bad = failure()
        assertEquals(ChatErrorKind.InvalidRequest, bad.kind)
        assertFalse(key in bad.message, "the API key must never reach a user-facing message")
        assertEquals(ChatErrorKind.Server, failure().kind)
    }

    @Test
    fun cancellingMidDeltaDropsTheRestOfThatDelta() {
        respond { exchange ->
            sse(
                exchange,
                data(
                    """{"choices":[{"delta":{"reasoning":"Think","content":"Answer"},"finish_reason":"stop"}]}"""
                ),
                "data: [DONE]\n\n",
            )
        }
        val queue = LinkedBlockingQueue<ChatStreamEvent>()
        val handle = AtomicReference<StreamHandle?>(null)
        handle.set(
            backend.stream(request()) { event ->
                // Nothing interruptible in here: cancel() interrupts this thread, and an
                // interrupted
                // wait would hide a late event instead of the backend dropping it.
                while (handle.get() == null) Thread.onSpinWait()
                queue.offer(event)
                handle.get()?.cancel()
            }
        )
        assertEquals(ChatStreamEvent.ThinkingDelta("Think"), queue.poll(10, TimeUnit.SECONDS))
        assertEquals(
            null,
            queue.poll(500, TimeUnit.MILLISECONDS),
            "the text in the same delta must not follow a cancel",
        )
    }

    @Test
    fun nothingIsEmittedAfterCancel() {
        val cancelled = CountDownLatch(1)
        respond { exchange ->
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            val out = exchange.responseBody
            out.write(data("""{"choices":[{"delta":{"content":"First"}}]}""").toByteArray())
            out.flush()
            cancelled.await(5, TimeUnit.SECONDS)
            runCatching {
                out.write(
                    data("""{"choices":[{"delta":{"content":"Late"},"finish_reason":"stop"}]}""")
                        .toByteArray()
                )
                out.write("data: [DONE]\n\n".toByteArray())
                out.close()
            }
        }
        val queue = LinkedBlockingQueue<ChatStreamEvent>()
        val handle = backend.stream(request()) { queue.put(it) }
        assertEquals(ChatStreamEvent.TextDelta("First"), queue.poll(10, TimeUnit.SECONDS))
        handle.cancel()
        cancelled.countDown()
        assertEquals(
            null,
            queue.poll(500, TimeUnit.MILLISECONDS),
            "a cancelled stream stays silent",
        )
    }
}
