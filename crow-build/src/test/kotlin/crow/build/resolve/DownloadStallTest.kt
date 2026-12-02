package crow.build.resolve

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A response body that stops arriving must fail the download instead of blocking forever
 * (`HttpRequest.timeout` only covers the headers), while a slow body that keeps arriving must not.
 * Transient failures (a stall, HTTP 5xx) are retried; a 404 is not.
 */
class DownloadStallTest {
    private val payload = ByteArray(64 * 1024) { (it % 251).toByte() }
    private val sha256 =
        MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }

    /**
     * Serves each request with [respond], given the 1-based request number. Requests run on their
     * own threads, so a stalled one doesn't hold up the retry behind it.
     */
    private fun withServer(
        respond: (HttpExchange, Int, CountDownLatch) -> Unit,
        block: (String, AtomicInteger) -> Unit,
    ) {
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { ex -> respond(ex, requests.incrementAndGet(), release) }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}/tool.jar", requests)
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    /**
     * Sends [payload] in 8 KiB chunks, [chunkDelayMs] apart; if [stall], stops after two chunks
     * until released.
     */
    private fun sendPayload(
        ex: HttpExchange,
        chunkDelayMs: Long,
        stall: Boolean,
        release: CountDownLatch,
    ) {
        ex.sendResponseHeaders(200, payload.size.toLong())
        ex.responseBody.use { out ->
            payload.asList().chunked(8 * 1024).forEachIndexed { i, chunk ->
                if (stall && i == 2) release.await(30, TimeUnit.SECONDS)
                out.write(chunk.toByteArray())
                out.flush()
                Thread.sleep(chunkDelayMs)
            }
        }
    }

    private fun resolver(stall: Duration) =
        MavenResolver(
                cacheDir =
                    Files.createTempDirectory("crow-stall-").toFile().apply { deleteOnExit() }
            )
            .apply {
                bodyStallTimeout = stall
                retryDelays = listOf(Duration.ofMillis(10), Duration.ofMillis(10))
                rateLimitDelays = List(4) { Duration.ofMillis(10) }
            }

    @Test
    fun stalledBodyFailsAfterEveryAttemptStalls() {
        withServer({ ex, _, release ->
            sendPayload(ex, chunkDelayMs = 0, stall = true, release)
        }) { url, requests ->
            val start = System.nanoTime()
            val e =
                assertFailsWith<DependencyResolutionException> {
                    resolver(Duration.ofMillis(400)).fetchVerified(url, "tool.jar", sha256)
                }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertTrue("Download stalled" in e.message.orEmpty(), e.message)
            assertTrue("Tried 3 times" in e.message.orEmpty(), e.message)
            assertEquals(3, requests.get())
            assertTrue(elapsedMs < 10_000, "stalls must be detected promptly, took $elapsedMs ms")
        }
    }

    @Test
    fun aStallThatRecoversOnRetrySucceeds() {
        withServer({ ex, n, release ->
            sendPayload(ex, chunkDelayMs = 0, stall = n == 1, release)
        }) { url, requests ->
            val file = resolver(Duration.ofMillis(400)).fetchVerified(url, "tool.jar", sha256)
            assertContentEquals(payload, file.readBytes())
            assertEquals(2, requests.get())
        }
    }

    @Test
    fun aServerErrorIsRetried() {
        withServer({ ex, n, release ->
            if (n == 1) {
                ex.sendResponseHeaders(503, -1)
                ex.close()
            } else {
                sendPayload(ex, chunkDelayMs = 0, stall = false, release)
            }
        }) { url, requests ->
            val file = resolver(Duration.ofMillis(400)).fetchVerified(url, "tool.jar", sha256)
            assertContentEquals(payload, file.readBytes())
            assertEquals(2, requests.get())
        }
    }

    @Test
    fun aRepositoryThatCantAnswerIsReportedAsUnreachableNotAsAMissingArtifact() {
        // An outage used to read as "Could not find kotlin-stdlib:2.4.21", sending people after a
        // version that exists.
        fun resolveFrom(status: Int): String {
            var message = ""
            withServer({ ex, _, _ ->
                ex.sendResponseHeaders(status, -1)
                ex.close()
            }) { url, _ ->
                val manifest =
                    crow.codegen.manifest.ManifestLoader.parseString(
                        """{"name": "outage", "package": "com.example.outage",
                          "repositories": ["${url.substringBeforeLast('/')}"],
                          "dependencies": {"com.example:lib": "1.0.0"}}""",
                        crow.codegen.manifest.ManifestFormat.Jsonc,
                    )
                val project = Files.createTempDirectory("crow-outage-").toFile()
                try {
                    message =
                        assertFailsWith<DependencyResolutionException> {
                                resolver(Duration.ofMillis(400))
                                    .resolve(project, manifest, ResolutionQuery.AndroidRuntime)
                            }
                            .message
                            .orEmpty()
                } finally {
                    project.deleteRecursively()
                }
            }
            return message
        }
        val outage = resolveFrom(503)
        assertTrue("Couldn't reach a repository" in outage && "HTTP 503" in outage, outage)
        val missing = resolveFrom(404)
        assertTrue("Could not find com.example:lib:1.0.0" in missing, missing)
    }

    @Test
    fun aRateLimitedDownloadWaitsLongerThanABlip() {
        // Maven Central throttles shared CI runners with HTTP 429 for longer than the three tries
        // a dropped connection gets: five refusals in a row still end in the file.
        withServer({ ex, n, release ->
            if (n <= 5) {
                ex.responseHeaders.add("Retry-After", "0")
                ex.sendResponseHeaders(429, -1)
                ex.close()
            } else {
                sendPayload(ex, chunkDelayMs = 0, stall = false, release)
            }
        }) { url, requests ->
            val file = resolver(Duration.ofMillis(400)).fetchVerified(url, "tool.jar", sha256)
            assertContentEquals(payload, file.readBytes())
            assertEquals(6, requests.get())
        }
    }

    @Test
    fun aMissingFileIsNotRetried() {
        withServer({ ex, _, _ ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }) { url, requests ->
            val e =
                assertFailsWith<DependencyResolutionException> {
                    resolver(Duration.ofMillis(400)).fetchVerified(url, "tool.jar", sha256)
                }
            assertTrue("HTTP 404" in e.message.orEmpty(), e.message)
            assertEquals(1, requests.get())
        }
    }

    @Test
    fun slowBodyThatKeepsArrivingSucceedsPastTheStallTimeout() {
        // 8 chunks x 150 ms = ~1.2 s total, three times the 400 ms idle limit, never idle for 400
        // ms.
        withServer({ ex, _, release ->
            sendPayload(ex, chunkDelayMs = 150, stall = false, release)
        }) { url, requests ->
            val file = resolver(Duration.ofMillis(400)).fetchVerified(url, "tool.jar", sha256)
            assertContentEquals(payload, file.readBytes())
            assertEquals(1, requests.get())
        }
    }
}
