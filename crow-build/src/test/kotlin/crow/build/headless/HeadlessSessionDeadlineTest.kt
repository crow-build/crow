package crow.build.headless

import crow.live.LiveProtocol
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Verifies client-side and worker-side UNIX-domain socket deadlines for headless sessions:
 * - `sendControl` fails promptly with an actionable `SocketTimeoutException` (an `IOException`)
 *   when a worker accepts and authenticates but never replies, while still returning normal replies.
 * - `exchangeLive` fails promptly with an actionable timeout error when a worker never writes the
 *   `LiveProtocol` reply, while still succeeding on normal replies.
 * - Worker-side `HeadlessSessionWorker.readLineUtf8` fails promptly when a peer connects and sends
 *   nothing or sends a partial line with no newline, so a stalled client cannot wedge the worker.
 * - Deadline budgets scale with command cost (checkpoint, clock advance, trace duration, and
 *   `waitFor`/`waitUntil` / explicit `timeoutMs` on `semanticAct`).
 */
class HeadlessSessionDeadlineTest {

    @Test
    fun sendControlTimesOutOnSilentWorkerAndSucceedsOnNormalReply() {
        val dir = Files.createTempDirectory("crow-ctrl-deadline-")
        val sockPath: Path = dir.resolve("session.sock")
        val token = "test-secret-token"
        val holdOpen = CountDownLatch(1)
        val serverErr = AtomicReference<Throwable?>()

        try {
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
                server.bind(UnixDomainSocketAddress.of(sockPath))
                val serverThread =
                    Thread(
                            {
                                try {
                                    // Connection 1: authenticates and reads command, then stalls silently.
                                    server.accept().use { silent ->
                                        assertEquals(token, HeadlessSessionWorker.readLineUtf8(silent, 256, 2_000L))
                                        assertEquals(
                                            HeadlessSessionSocket.CHANNEL_CTRL,
                                            HeadlessSessionWorker.readLineUtf8(silent, 32, 2_000L),
                                        )
                                        val cmd = HeadlessSessionWorker.readLineUtf8(silent, 4096, 2_000L)
                                        assertTrue(cmd.orEmpty().contains("status"), "Expected status command, got $cmd")
                                        holdOpen.await(5, TimeUnit.SECONDS)
                                    }
                                    // Connection 2: authenticates and replies normally.
                                    server.accept().use { normal ->
                                        assertEquals(token, HeadlessSessionWorker.readLineUtf8(normal, 256, 2_000L))
                                        assertEquals(
                                            HeadlessSessionSocket.CHANNEL_CTRL,
                                            HeadlessSessionWorker.readLineUtf8(normal, 32, 2_000L),
                                        )
                                        HeadlessSessionWorker.readLineUtf8(normal, 4096, 2_000L)
                                        val reply = """{"ok":true,"status":"running"}""" + "\n"
                                        HeadlessSessionWorker.writeFullyWithTimeout(
                                            normal,
                                            reply.encodeToByteArray(),
                                            2_000L,
                                        )
                                    }
                                } catch (t: Throwable) {
                                    serverErr.set(t)
                                }
                            },
                            "test-ctrl-server",
                        )
                        .apply {
                            isDaemon = true
                            start()
                        }

                val startNs = System.nanoTime()
                val ex =
                    assertFailsWith<IOException> {
                        HeadlessSessionSocket.sendControl(
                            socketPath = sockPath,
                            token = token,
                            command = mapOf("cmd" to "status"),
                            timeoutMs = 200L,
                        )
                    }
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                assertTrue(
                    ex is SocketTimeoutException,
                    "Expected SocketTimeoutException (IOException), got ${ex::class.java.name}: ${ex.message}",
                )
                assertTrue(
                    elapsedMs < 3_000L,
                    "Expected sendControl to fail near 200ms deadline, took ${elapsedMs}ms",
                )
                val msg = ex.message.orEmpty()
                assertTrue("control 'status'" in msg, "Missing command name in message: $msg")
                assertTrue("200ms" in msg, "Missing deadline in message: $msg")
                assertTrue("crow_session restart" in msg, "Missing recovery hint in message: $msg")

                holdOpen.countDown()

                // Normal reply still succeeds cleanly.
                val reply =
                    HeadlessSessionSocket.sendControl(
                        socketPath = sockPath,
                        token = token,
                        command = mapOf("cmd" to "status"),
                        timeoutMs = 2_000L,
                    )
                assertEquals(true, reply["ok"])
                assertEquals("running", reply["status"])

                serverThread.join(3_000L)
                serverErr.get()?.let { throw it }
            }
        } finally {
            holdOpen.countDown()
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun exchangeLiveTimesOutOnSilentWorkerAndSucceedsOnNormalReply() {
        val dir = Files.createTempDirectory("crow-live-deadline-")
        val sockPath: Path = dir.resolve("session.sock")
        val token = "live-secret-token"
        val holdOpen = CountDownLatch(1)
        val serverErr = AtomicReference<Throwable?>()

        try {
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
                server.bind(UnixDomainSocketAddress.of(sockPath))
                val serverThread =
                    Thread(
                            {
                                try {
                                    // Connection 1: authenticates on LIVE channel, reads request, never replies.
                                    server.accept().use { silent ->
                                        assertEquals(token, HeadlessSessionWorker.readLineUtf8(silent, 256, 2_000L))
                                        assertEquals(
                                            HeadlessSessionSocket.CHANNEL_LIVE,
                                            HeadlessSessionWorker.readLineUtf8(silent, 32, 2_000L),
                                        )
                                        val cmdBuf = ByteBuffer.allocate(8)
                                        while (cmdBuf.hasRemaining()) {
                                            if (silent.read(cmdBuf) < 0) break
                                        }
                                        holdOpen.await(5, TimeUnit.SECONDS)
                                    }
                                    // Connection 2: authenticates on LIVE channel and replies with EVT_SEMANTIC_SNAPSHOT.
                                    server.accept().use { normal ->
                                        assertEquals(token, HeadlessSessionWorker.readLineUtf8(normal, 256, 2_000L))
                                        assertEquals(
                                            HeadlessSessionSocket.CHANNEL_LIVE,
                                            HeadlessSessionWorker.readLineUtf8(normal, 32, 2_000L),
                                        )
                                        val header = ByteBuffer.allocate(8)
                                        while (header.hasRemaining()) {
                                            if (normal.read(header) < 0) break
                                        }
                                        header.flip()
                                        assertEquals(LiveProtocol.CMD_SEMANTIC_SNAPSHOT, header.getInt())
                                        val argLen = header.getInt()
                                        if (argLen > 0) {
                                            val argBuf = ByteBuffer.allocate(argLen)
                                            while (argBuf.hasRemaining()) {
                                                if (normal.read(argBuf) < 0) break
                                            }
                                        }
                                        val payload = """{"ok":true}""".encodeToByteArray()
                                        val out = ByteBuffer.allocate(8 + payload.size)
                                        out.putInt(LiveProtocol.EVT_SEMANTIC_SNAPSHOT)
                                        out.putInt(payload.size)
                                        out.put(payload)
                                        out.flip()
                                        while (out.hasRemaining()) normal.write(out)
                                    }
                                } catch (t: Throwable) {
                                    serverErr.set(t)
                                }
                            },
                            "test-live-server",
                        )
                        .apply {
                            isDaemon = true
                            start()
                        }

                val startNs = System.nanoTime()
                val ex =
                    assertFailsWith<IOException> {
                        HeadlessSessionSocket.exchangeLive(
                            socketPath = sockPath,
                            token = token,
                            commandName = "semanticSnapshot",
                            timeoutMs = 200L,
                        ) { out, inp ->
                            out.writeInt(LiveProtocol.CMD_SEMANTIC_SNAPSHOT)
                            out.writeInt(0)
                            out.flush()
                            inp.readInt()
                        }
                    }
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                assertTrue(
                    ex is SocketTimeoutException,
                    "Expected SocketTimeoutException, got ${ex::class.java.name}: ${ex.message}",
                )
                assertTrue(
                    elapsedMs < 3_000L,
                    "Expected exchangeLive to fail near 200ms deadline, took ${elapsedMs}ms",
                )
                val msg = ex.message.orEmpty()
                assertTrue("semanticSnapshot" in msg, "Missing command name in message: $msg")
                assertTrue("200ms" in msg, "Missing deadline in message: $msg")
                assertTrue("crow_session restart" in msg, "Missing recovery hint in message: $msg")

                holdOpen.countDown()

                // Normal LIVE reply still succeeds cleanly.
                val okReply =
                    HeadlessSessionSocket.exchangeLive(
                        socketPath = sockPath,
                        token = token,
                        commandName = "semanticSnapshot",
                        timeoutMs = 2_000L,
                    ) { out, inp ->
                        out.writeInt(LiveProtocol.CMD_SEMANTIC_SNAPSHOT)
                        out.writeInt(0)
                        out.flush()
                        assertEquals(LiveProtocol.EVT_SEMANTIC_SNAPSHOT, inp.readInt())
                        val len = inp.readInt()
                        ByteArray(len).also { inp.readFully(it) }.decodeToString()
                    }
                assertEquals("""{"ok":true}""", okReply)

                serverThread.join(3_000L)
                serverErr.get()?.let { throw it }
            }
        } finally {
            holdOpen.countDown()
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun workerReadLineTimesOutOnSilentAndHalfLineClientWithoutOverConsumingNextLine() {
        val dir = Files.createTempDirectory("crow-worker-readline-")
        val sockPath: Path = dir.resolve("worker.sock")
        try {
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
                server.bind(UnixDomainSocketAddress.of(sockPath))

                // 1. Client connects and sends nothing -> worker readLineUtf8 times out promptly.
                SocketChannel.open(StandardProtocolFamily.UNIX).use { silentClient ->
                    silentClient.connect(UnixDomainSocketAddress.of(sockPath))
                    server.accept().use { accepted ->
                        val startNs = System.nanoTime()
                        assertFailsWith<SocketTimeoutException> {
                            HeadlessSessionWorker.readLineUtf8(accepted, 256, timeoutMs = 150L)
                        }
                        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                        assertTrue(
                            elapsedMs < 2_000L,
                            "Expected silent client read to time out promptly, took ${elapsedMs}ms",
                        )
                    }
                }

                // 2. Client sends half a line with no '\n' -> worker readLineUtf8 times out promptly.
                SocketChannel.open(StandardProtocolFamily.UNIX).use { partialClient ->
                    partialClient.connect(UnixDomainSocketAddress.of(sockPath))
                    val partial = ByteBuffer.wrap("partial-token-no-newline".encodeToByteArray())
                    while (partial.hasRemaining()) partialClient.write(partial)
                    server.accept().use { accepted ->
                        val startNs = System.nanoTime()
                        assertFailsWith<SocketTimeoutException> {
                            HeadlessSessionWorker.readLineUtf8(accepted, 256, timeoutMs = 150L)
                        }
                        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                        assertTrue(
                            elapsedMs < 2_000L,
                            "Expected half-line client read to time out promptly, took ${elapsedMs}ms",
                        )
                    }
                }

                // 3. Normal multi-line + binary payload leaves subsequent bytes intact and blocking mode restored.
                SocketChannel.open(StandardProtocolFamily.UNIX).use { goodClient ->
                    goodClient.connect(UnixDomainSocketAddress.of(sockPath))
                    val payload =
                        ByteArrayOutputStream().apply {
                            write("tok123\nLIVE\n".encodeToByteArray())
                            write(byteArrayOf(0x01, 0x02, 0x03, 0x04))
                        }.toByteArray()
                    val buf = ByteBuffer.wrap(payload)
                    while (buf.hasRemaining()) goodClient.write(buf)
                    server.accept().use { accepted ->
                        assertEquals("tok123", HeadlessSessionWorker.readLineUtf8(accepted, 256, 2_000L))
                        assertEquals("LIVE", HeadlessSessionWorker.readLineUtf8(accepted, 32, 2_000L))
                        assertTrue(accepted.isBlocking, "Channel must be restored to blocking mode")
                        val tail = ByteBuffer.allocate(4)
                        while (tail.hasRemaining()) {
                            assertTrue(accepted.read(tail) > 0)
                        }
                        assertEquals(listOf<Byte>(1, 2, 3, 4), tail.array().toList())
                    }
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun commandDeadlinesRespectLegitimateCommandBudgetsPlusGrace() {
        assertEquals(
            HeadlessSessionSocket.CONTROL_FAST_TIMEOUT_MS,
            HeadlessSessionSocket.controlDeadlineMs(mapOf("cmd" to "status")),
        )
        assertEquals(
            HeadlessSessionSocket.CONTROL_STOP_TIMEOUT_MS,
            HeadlessSessionSocket.controlDeadlineMs(mapOf("cmd" to "stop")),
        )
        assertEquals(
            HeadlessSessionSocket.CONTROL_CHECKPOINT_TIMEOUT_MS,
            HeadlessSessionSocket.controlDeadlineMs(mapOf("cmd" to "checkpoint")),
        )
        assertEquals(
            60_000L + HeadlessSessionSocket.GRACE_TIMEOUT_MS,
            HeadlessSessionSocket.controlDeadlineMs(mapOf("cmd" to "clock", "action" to "advance", "ms" to 60_000L)),
        )
        assertEquals(
            HeadlessSessionSocket.LIVE_ACT_DEFAULT_TIMEOUT_MS,
            HeadlessSessionSocket.semanticActDeadlineMs("""{"steps":[{"action":"press","target":"Save"}]}"""),
        )
        assertEquals(
            HeadlessSessionSocket.LIVE_ACT_WAIT_DEFAULT_TIMEOUT_MS,
            HeadlessSessionSocket.semanticActDeadlineMs("""{"steps":[{"action":"waitFor","text":"Done"}]}"""),
        )
        assertEquals(
            45_000L + HeadlessSessionSocket.GRACE_TIMEOUT_MS,
            HeadlessSessionSocket.semanticActDeadlineMs(
                """{"steps":[{"action":"waitUntil","target":"Save","key":"enabled","op":"==","value":true,"timeoutMs":45000}]}"""
            ),
        )
        assertEquals(
            5_000L + HeadlessSessionSocket.LIVE_DEFAULT_TIMEOUT_MS,
            HeadlessSessionSocket.traceDeadlineMs(5_000),
        )
    }
}
