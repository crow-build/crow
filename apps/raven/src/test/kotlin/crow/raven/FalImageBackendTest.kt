package crow.raven

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import crow.raven.backend.FalImageBackend
import crow.raven.backend.ImageEvent
import crow.raven.backend.ImageRequest
import crow.raven.data.ChatErrorKind
import crow.raven.data.ImageModelOption
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContentEquals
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
 * [FalImageBackend] end to end against a local server speaking fal's queue protocol. The server
 * hands out status/result/cancel URLs on paths unlike the model's, so a client that built them
 * itself would fail, as fal's docs warn it does in production.
 */
@RunWith(RobolectricTestRunner::class)
class FalImageBackendTest {

    private val server: HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { start() }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val backend = FalImageBackend(queueBase = base, pollIntervalMs = 10L)
    private val dir: File = Files.createTempDirectory("fal-test").toFile()
    private var png = ByteArray(300) { it.toByte() }
    private var resultBody: String? = null
    private val requests = CopyOnWriteArrayList<String>()

    @After
    fun tearDown() {
        backend.close()
        server.stop(0)
        dir.deleteRecursively()
    }

    private fun request(key: String = "test-key") =
        ImageRequest(
            apiKey = key,
            model = ImageModelOption.Default.id,
            prompt = "a crow in neon",
            outputFile = File(dir, "img.png"),
        )

    private fun respond(exchange: HttpExchange, status: Int, body: ByteArray) {
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private fun json(exchange: HttpExchange, status: Int, body: String) =
        respond(exchange, status, body.toByteArray())

    /** A full job: submit, three status polls, the result, and the image file. */
    private fun serveJob(
        submitStatus: Int = 200,
        submitBody: String? = null,
        onSubmit: (HttpExchange) -> Unit = {},
    ) {
        val polls = AtomicInteger()
        server.createContext("/") { ex ->
            requests += "${ex.requestMethod} ${ex.requestURI.path}"
            when (ex.requestURI.path) {
                "/${ImageModelOption.Default.id}" -> {
                    onSubmit(ex)
                    json(
                        ex,
                        submitStatus,
                        submitBody
                            ?: """{"request_id":"r1","queue_position":2,
                            "status_url":"$base/jobs/r1/status","response_url":"$base/jobs/r1","cancel_url":"$base/jobs/r1/cancel"}""",
                    )
                }
                "/jobs/r1/status" ->
                    json(
                        ex,
                        200,
                        when (polls.getAndIncrement()) {
                            0 -> """{"status":"IN_QUEUE","queue_position":1}"""
                            1 -> """{"status":"IN_PROGRESS"}"""
                            else -> """{"status":"COMPLETED"}"""
                        },
                    )
                "/jobs/r1" ->
                    json(
                        ex,
                        200,
                        resultBody
                            ?: """{"images":[{"url":"$base/files/img.png","width":64,"height":32,"content_type":"image/png"}]}""",
                    )
                "/files/img.png" -> respond(ex, 200, png)
                else -> json(ex, 404, """{"detail":"not found"}""")
            }
            ex.close()
        }
    }

    private fun collect(request: ImageRequest = request()): List<ImageEvent> {
        val queue = LinkedBlockingQueue<ImageEvent>()
        backend.generate(request) { queue.put(it) }
        val events = mutableListOf<ImageEvent>()
        while (true) {
            val event = assertNotNull(queue.poll(10, TimeUnit.SECONDS), "no terminal event")
            events += event
            if (
                event is ImageEvent.Completed ||
                    event is ImageEvent.Refused ||
                    event is ImageEvent.Failed
            )
                return events
        }
    }

    @Test
    fun theImagesSizeComesFromTheFileWhenFalLeavesItOut() {
        // fal sends no width or height for image_size "auto"; this is a 1024x1536 (portrait) PNG.
        png =
            byteArrayOf(
                0x89.toByte(),
                0x50,
                0x4E,
                0x47,
                0x0D,
                0x0A,
                0x1A,
                0x0A,
                0,
                0,
                0,
                13,
                0x49,
                0x48,
                0x44,
                0x52,
                0,
                0,
                4,
                0,
                0,
                0,
                6,
                0,
                8,
                6,
                0,
                0,
                0,
            )
        serveJob()
        resultBody = """{"images":[{"url":"$base/files/img.png","content_type":"image/png"}]}"""
        val done = assertIs<ImageEvent.Completed>(collect().last())
        assertEquals(1024 to 1536, done.width to done.height)
    }

    @Test
    fun eachModelGetsOnlyTheInputsItTakes() {
        val gpt =
            JSONObject(FalImageBackend.submitBody(ImageModelOption.GptImageSunburst.id, "a crow"))
        assertEquals(
            setOf("prompt", "image_size", "quality", "num_images", "output_format"),
            gpt.keys().asSequence().toSet(),
        )
        assertEquals("auto", gpt.getString("image_size"))
        for (option in ImageModelOption.entries.filterNot { it.id.startsWith("openai/") }) {
            val body = JSONObject(FalImageBackend.submitBody(option.id, "a crow"))
            assertEquals(setOf("prompt"), body.keys().asSequence().toSet(), option.label)
        }
    }

    @Test
    fun aJobQueuesRunsAndLandsAsAFile() {
        var auth: String? = null
        var body: JSONObject? = null
        serveJob(
            onSubmit = { ex ->
                auth = ex.requestHeaders.getFirst("Authorization")
                body = JSONObject(ex.requestBody.readBytes().decodeToString())
            }
        )
        val events = collect()
        assertEquals(
            listOf<ImageEvent>(ImageEvent.Queued(2), ImageEvent.Queued(1), ImageEvent.Running),
            events.dropLast(1),
        )
        val done = assertIs<ImageEvent.Completed>(events.last())
        assertEquals(64, done.width)
        assertEquals(32, done.height)
        assertContentEquals(
            png,
            done.file.readBytes(),
            "the image is downloaded into the app's own file",
        )
        assertFalse(File(dir, "img.png.part").exists())

        assertEquals("Key test-key", auth)
        val sent = assertNotNull(body)
        assertEquals("a crow in neon", sent.getString("prompt"))
        assertEquals(1, sent.getInt("num_images"))
        assertTrue("GET /jobs/r1/status" in requests, "status comes from the URL submit returned")
    }

    @Test
    fun aRejectedKeyIsAnAuthError() {
        serveJob(submitStatus = 401, submitBody = """{"detail":"Invalid key"}""")
        assertEquals(ChatErrorKind.Auth, assertIs<ImageEvent.Failed>(collect().single()).error.kind)
    }

    @Test
    fun aContentPolicy422IsARefusalInEitherDetailForm() {
        // fal documents `detail` as a field but its examples show a bare array: both must work.
        val forms =
            ArrayDeque(
                listOf(
                    """{"detail":[{"loc":["body","prompt"],"msg":"flagged","type":"content_policy_violation"}]}""",
                    """[{"loc":["body","prompt"],"msg":"flagged","type":"content_policy_violation"}]""",
                    """{"detail":[{"loc":["body","image_size"],"msg":"bad size","type":"one_of"}]}""",
                )
            )
        server.createContext("/") { ex ->
            json(ex, 422, forms.removeFirst())
            ex.close()
        }
        assertIs<ImageEvent.Refused>(collect().single())
        assertIs<ImageEvent.Refused>(collect().single())
        val other = assertIs<ImageEvent.Failed>(collect().single())
        assertEquals(ChatErrorKind.InvalidRequest, other.error.kind, "another 422 is not a refusal")
        assertFalse("test-key" in other.error.message)
    }

    @Test
    fun cancellingTellsFalAndReportsNothingMore() {
        val cancelled = CountDownLatch(1)
        server.createContext("/") { ex ->
            when (ex.requestURI.path) {
                "/${ImageModelOption.Default.id}" ->
                    json(
                        ex,
                        200,
                        """{"request_id":"r1","status_url":"$base/jobs/r1/status","response_url":"$base/jobs/r1","cancel_url":"$base/jobs/r1/cancel"}""",
                    )
                "/jobs/r1/status" -> json(ex, 200, """{"status":"IN_PROGRESS"}""")
                "/jobs/r1/cancel" -> {
                    assertEquals("PUT", ex.requestMethod)
                    cancelled.countDown()
                    json(ex, 202, """{"status":"CANCELLATION_REQUESTED"}""")
                }
                else -> json(ex, 404, "{}")
            }
            ex.close()
        }
        val queue = LinkedBlockingQueue<ImageEvent>()
        val handle = backend.generate(request()) { queue.offer(it) }
        assertEquals(ImageEvent.Queued(null), queue.poll(10, TimeUnit.SECONDS))
        assertEquals(ImageEvent.Running, queue.poll(10, TimeUnit.SECONDS))
        handle.cancel()
        assertTrue(cancelled.await(5, TimeUnit.SECONDS), "fal is told to drop the job")
        assertEquals(null, queue.poll(300, TimeUnit.MILLISECONDS), "nothing after cancel")
    }
}
