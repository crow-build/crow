package crow.raven

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import crow.raven.backend.TranscriptionFailure
import crow.raven.backend.TranscriptionResult
import crow.raven.backend.WhisperTranscriber
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.json.JSONObject
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * [WhisperTranscriber] against a local server speaking fal's queue protocol, on paths unlike the
 * model's so a client that built the status and result URLs itself would fail.
 */
@RunWith(RobolectricTestRunner::class)
class WhisperTranscriberTest {

    private val server: HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            start()
        }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val pool = Executors.newCachedThreadPool()
    private var key = "test-key"
    private val transcriber =
        WhisperTranscriber(
            apiKey = { key },
            queueBase = base,
            pollIntervalMs = 10L,
            executor = pool,
        )
    private val dir: File = Files.createTempDirectory("whisper-test").toFile()
    private val audio = byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112)
    private val file = File(dir, "dictation.m4a").apply { writeBytes(audio) }
    private val requests = CopyOnWriteArrayList<String>()
    private var submitted: String? = null
    private var authorization: String? = null

    @After
    fun tearDown() {
        pool.shutdownNow()
        server.stop(0)
        dir.deleteRecursively()
    }

    private fun json(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    /** A job: submit, one IN_PROGRESS poll then COMPLETED, and the result. */
    private fun serveJob(
        submitStatus: Int = 200,
        submitBody: String? = null,
        result: String = """{"text":"  hello from the crow ","chunks":[]}""",
        onPoll: () -> Unit = {},
    ) {
        var polls = 0
        server.createContext("/") { ex ->
            requests += "${ex.requestMethod} ${ex.requestURI.path}"
            when (ex.requestURI.path) {
                "/${WhisperTranscriber.MODEL}" -> {
                    authorization = ex.requestHeaders.getFirst("Authorization")
                    submitted = ex.requestBody.readBytes().decodeToString()
                    json(
                        ex,
                        submitStatus,
                        submitBody
                            ?: """{"request_id":"w1","status_url":"$base/jobs/w1/status",
                            "response_url":"$base/jobs/w1","cancel_url":"$base/jobs/w1/cancel"}""",
                    )
                }
                "/jobs/w1/status" -> {
                    onPoll()
                    json(
                        ex,
                        200,
                        if (polls++ == 0) """{"status":"IN_PROGRESS"}"""
                        else """{"status":"COMPLETED"}""",
                    )
                }
                "/jobs/w1" -> json(ex, 200, result)
                "/jobs/w1/cancel" -> json(ex, 202, """{"status":"CANCELLATION_REQUESTED"}""")
                else -> json(ex, 404, """{"detail":"not found"}""")
            }
            ex.close()
        }
    }

    private fun transcribe(): TranscriptionResult {
        val results = LinkedBlockingQueue<TranscriptionResult>()
        transcriber.transcribe(file) { results.put(it) }
        val result = assertNotNull(results.poll(10, TimeUnit.SECONDS), "no result")
        assertNull(results.poll(100, TimeUnit.MILLISECONDS), "a second result")
        return result
    }

    @Test
    fun aRecordingBecomesTrimmedTextAndIsDeleted() {
        serveJob()
        assertEquals(TranscriptionResult.Text("hello from the crow"), transcribe())
        assertEquals("Key test-key", authorization)
        assertEquals(
            listOf(
                "POST /${WhisperTranscriber.MODEL}",
                "GET /jobs/w1/status",
                "GET /jobs/w1/status",
                "GET /jobs/w1",
            ),
            requests,
        )
        assertFalse(file.exists(), "the recording outlived its transcription")
    }

    @Test
    fun theRecordingGoesInlineAndWhisperDetectsTheLanguage() {
        serveJob()
        transcribe()
        val body = JSONObject(assertNotNull(submitted))
        assertEquals(
            "data:audio/mp4;base64," + Base64.getEncoder().encodeToString(audio),
            body.getString("audio_url"),
        )
        assertEquals("transcribe", body.getString("task"))
        assertTrue(body.has("language") && body.isNull("language"), body.toString())
    }

    @Test
    fun noKeyAsksForOneWithoutCallingFal() {
        key = "  "
        serveJob()
        val failed = assertIs<TranscriptionResult.Failed>(transcribe())
        assertEquals(TranscriptionFailure.MissingKey, failed.failure)
        assertEquals(emptyList(), requests)
        assertFalse(file.exists())
    }

    @Test
    fun aRejectedKeyIsReportedAsTheKey() {
        serveJob(submitStatus = 401, submitBody = """{"detail":"Unauthorized"}""")
        val failed = assertIs<TranscriptionResult.Failed>(transcribe())
        assertEquals(TranscriptionFailure.InvalidKey, failed.failure)
        assertFalse(file.exists())
    }

    @Test
    fun silenceIsNoSpeech() {
        serveJob(result = """{"text":"   ","chunks":[]}""")
        val failed = assertIs<TranscriptionResult.Failed>(transcribe())
        assertEquals(TranscriptionFailure.NoSpeech, failed.failure)
    }

    @Test
    fun aServerErrorNeverShowsTheKey() {
        serveJob(
            submitStatus = 422,
            submitBody = """{"detail":[{"msg":"bad audio for test-key","type":"value_error"}]}""",
        )
        val failed = assertIs<TranscriptionResult.Failed>(transcribe())
        assertEquals(TranscriptionFailure.Server, failed.failure)
        assertTrue("HTTP 422" in failed.message, failed.message)
        assertTrue("<key>" in failed.message, failed.message)
        assertFalse("test-key" in failed.message, failed.message)
    }

    @Test
    fun anUnreachableServerIsNetwork() {
        server.stop(0)
        val failed = assertIs<TranscriptionResult.Failed>(transcribe())
        assertEquals(TranscriptionFailure.Network, failed.failure)
        assertFalse(file.exists())
    }

    @Test
    fun cancelReportsNothingTellsFalAndDeletesTheRecording() {
        val polling = CountDownLatch(1)
        val cancelSent = CountDownLatch(1)
        serveJob(onPoll = { polling.countDown() })
        server.createContext("/jobs/w1/cancel") { ex ->
            requests += "${ex.requestMethod} ${ex.requestURI.path}"
            cancelSent.countDown()
            json(ex, 202, "{}")
            ex.close()
        }
        val results = LinkedBlockingQueue<TranscriptionResult>()
        val cancel = transcriber.transcribe(file) { results.put(it) }
        assertTrue(polling.await(10, TimeUnit.SECONDS))
        cancel()
        assertTrue(cancelSent.await(10, TimeUnit.SECONDS), "fal wasn't told to drop the job")
        assertTrue("PUT /jobs/w1/cancel" in requests)
        assertNull(results.poll(300, TimeUnit.MILLISECONDS), "a result after cancel")
        val deadline = System.currentTimeMillis() + 5_000
        while (file.exists() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertFalse(file.exists(), "a cancelled recording was kept")
    }

    @Test
    fun cancelBeforeTheJobRunsStillDeletesTheRecording() {
        val blocker = Executors.newSingleThreadExecutor()
        val gate = CountDownLatch(1)
        blocker.submit { gate.await() }
        val queued = WhisperTranscriber(apiKey = { key }, queueBase = base, executor = blocker)
        val results = LinkedBlockingQueue<TranscriptionResult>()
        val cancel = queued.transcribe(file) { results.put(it) }
        cancel()
        assertFalse(file.exists(), "a recording cancelled while queued was kept")
        gate.countDown()
        assertNull(results.poll(300, TimeUnit.MILLISECONDS))
        blocker.shutdownNow()
    }
}
