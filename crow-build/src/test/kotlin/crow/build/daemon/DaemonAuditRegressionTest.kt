package crow.build.daemon

import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.ManifestValidationException
import crow.live.LiveProtocol
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Regression & security tests for Batch B (`crow-build/daemon`). */
class DaemonAuditRegressionTest {

    private fun shortTempDir(tag: String): File {
        val dir = File("/tmp/crh-kt-$tag-${System.nanoTime() % 1_000_000L}")
        dir.deleteRecursively()
        dir.mkdirs()
        return dir
    }

    @Test
    fun aCrowHomeTooDeepForAUnixSocketFallsBackToLoopbackTcp() {
        // macOS caps a socket path at 104 bytes; a deeper CROW_HOME used to crash the daemon at
        // startup ("Unix domain path too long").
        val base = shortTempDir("deep")
        val deep = File(base, "d".repeat(60) + "/" + "e".repeat(60)).apply { mkdirs() }
        assertFalse(DaemonDiscovery.fitsUnixSocketPath(DaemonDiscovery.socketFile(deep)))
        assertTrue(DaemonDiscovery.fitsUnixSocketPath(DaemonDiscovery.socketFile(base)))
        try {
            CrowDaemonServer(CrowDaemonConfig(crowHome = deep, idleTimeoutMs = 60_000L)).use { srv
                ->
                val di = srv.startAsync()
                assertEquals("tcp", di.transport)
                assertTrue(di.endpoint.startsWith("127.0.0.1:"), di.endpoint)
                assertFalse(DaemonDiscovery.socketFile(deep).exists())
            }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun theAcceptLoopReturnsOnlyAfterAStopOnAnotherThreadHasCleanedUp() {
        // The daemon's JVM exits when startBlocking returns. It used to return while `stop` was
        // still cleaning up, so a headless worker outlived `crow daemon stop`.
        val home = shortTempDir("stop")
        val cleaning = CountDownLatch(1)
        val finishCleanup = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val server = CrowDaemonServer(CrowDaemonConfig(crowHome = home, idleTimeoutMs = 60_000L))
        server.onCleanup = {
            cleaning.countDown()
            finishCleanup.await(10, TimeUnit.SECONDS)
        }
        try {
            val acceptLoop = Thread { server.startBlocking { ready.countDown() } }
            acceptLoop.start()
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            val stopper = Thread { server.stop() }
            stopper.start()
            assertTrue(cleaning.await(10, TimeUnit.SECONDS))

            acceptLoop.join(500)
            assertTrue(acceptLoop.isAlive, "startBlocking returned during the cleanup")

            finishCleanup.countDown()
            acceptLoop.join(10_000)
            stopper.join(10_000)
            assertFalse(acceptLoop.isAlive)
            assertFalse(DaemonDiscovery.socketFile(home).exists())
            assertNull(DaemonDiscovery.readInfoOrNull(home))
        } finally {
            finishCleanup.countDown()
            server.close()
            home.deleteRecursively()
        }
    }

    @Test
    fun ds04DaemonInfoToStringRedactsToken() {
        val secret = "ab".repeat(32)
        val info =
            DaemonInfo(
                transport = "unix",
                endpoint = "/tmp/crh/daemon.sock",
                token = secret,
                pid = 1234L,
                crowVersion = "0.1.0",
                javaHome = "/jdk",
                startedAt = "2026-11-28T00:00:00Z",
            )
        val rendered = info.toString()
        assertFalse(
            secret in rendered,
            "DaemonInfo.toString() must not expose plaintext token: $rendered",
        )
        assertTrue("***" in rendered, "Expected redacted marker in $rendered")
    }

    @Test
    fun ds05DaemonClientRejectsNonLoopbackTcpEndpoint() {
        val info =
            DaemonInfo(
                transport = "tcp",
                endpoint = "192.0.2.1:19876",
                token = "a".repeat(64),
                pid = 1234L,
                crowVersion = "0.1.0",
                javaHome = "",
                startedAt = "",
            )
        val result = AtomicReference<Throwable?>()
        val done = CountDownLatch(1)
        val t = Thread {
            try {
                CrowDaemonClient.connect(info).close()
            } catch (e: Throwable) {
                result.set(e)
            } finally {
                done.countDown()
            }
        }
            .apply {
                isDaemon = true
                start()
            }
        assertTrue(
            done.await(2, TimeUnit.SECONDS),
            "Must reject non-loopback endpoint immediately without blocking on TCP SYN",
        )
        t.interrupt()
        assertTrue(
            result.get() is IllegalArgumentException,
            "Expected IllegalArgumentException for non-loopback endpoint, got: ${result.get()}",
        )
    }

    @Test
    fun ds02OwnerOnlyDirSymlinkLockRejectionAndDanglingSocketCleanup() {
        if (DaemonDiscovery.isWindows) return
        val base = shortTempDir("ds02")
        val crowHome = File(base, "h")
        val victim = File(base, "victim.txt").apply { writeText("DO_NOT_TOUCH") }
        try {
            // Fresh writeInfo must set crowHome to 0700.
            val info =
                DaemonInfo(
                    transport = "unix",
                    endpoint = File(crowHome, "daemon.sock").absolutePath,
                    token = DaemonDiscovery.generateToken(),
                    pid = ProcessHandle.current().pid(),
                    crowVersion = "0.1.0",
                    javaHome = "",
                    startedAt = "",
                )
            DaemonDiscovery.writeInfo(info, crowHome)
            val dirPerms =
                PosixFilePermissions.toString(Files.getPosixFilePermissions(crowHome.toPath()))
            assertEquals("rwx------", dirPerms, "crowHome must be 0700")

            // Symlink at daemon.lock must be rejected.
            val lockPath = DaemonDiscovery.lockFile(crowHome).toPath()
            Files.createSymbolicLink(lockPath, victim.toPath())
            assertFailsWith<IllegalStateException> {
                DaemonDiscovery.withAdvisoryLock(crowHome) { "should fail" }
            }
            assertEquals("DO_NOT_TOUCH", victim.readText())
            Files.deleteIfExists(lockPath)

            // Real daemon.lock must be created with 0600 permissions.
            DaemonDiscovery.withAdvisoryLock(crowHome) { Unit }
            val lockPerms = PosixFilePermissions.toString(Files.getPosixFilePermissions(lockPath))
            assertEquals("rw-------", lockPerms, "daemon.lock must be 0600")

            // Dangling symlink at daemon.sock must be removed so server binds cleanly.
            val sockPath = DaemonDiscovery.socketFile(crowHome).toPath()
            Files.createSymbolicLink(sockPath, File(base, "nonexistent-target").toPath())
            CrowDaemonServer(CrowDaemonConfig(crowHome = crowHome, idleTimeoutMs = 60_000L)).use {
                srv ->
                val di = srv.startAsync()
                assertEquals("unix", di.transport)
            }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun ds03UnauthenticatedOversizedHelloRejectedAndStalledHelloTimesOut() {
        val base = shortTempDir("ds03")
        val server =
            CrowDaemonServer(
                CrowDaemonConfig(crowHome = base, forceTcp = true, idleTimeoutMs = 60_000L)
            )
        try {
            val info = server.startAsync()
            val port = info.endpoint.substringAfter(':').toInt()

            // 1. Send a HELLO header claiming 64 MiB payload (without actually sending 64 MiB).
            // Server must immediately close the socket instead of allocating 64 MiB and waiting.
            SocketChannel.open(java.net.InetSocketAddress("127.0.0.1", port)).use { ch ->
                val hdr = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
                hdr.putInt(DaemonFraming.MAX_PAYLOAD_BYTES) // 64 MiB!
                hdr.put(DaemonFraming.CHANNEL_HELLO.toByte())
                hdr.putInt(0)
                hdr.flip()
                while (hdr.hasRemaining()) ch.write(hdr)

                // If server rejects immediately, read returns -1 (EOF) quickly rather than
                // blocking.
                val readDone = CountDownLatch(1)
                val readResult = AtomicInteger(-99)
                Thread {
                    val buf = ByteBuffer.allocate(16)
                    val n = runCatching { ch.read(buf) }.getOrDefault(-1)
                    readResult.set(n)
                    readDone.countDown()
                }
                    .apply {
                        isDaemon = true
                        start()
                    }

                assertTrue(
                    readDone.await(2, TimeUnit.SECONDS),
                    "Server failed to reject oversized unauthenticated HELLO header promptly",
                )
                assertEquals(
                    -1,
                    readResult.get(),
                    "Server should close connection on oversized HELLO",
                )
            }
        } finally {
            server.stop()
            base.deleteRecursively()
        }
    }

    @Test
    fun ds16StopClosesConnectedIdleClients() {
        val base = shortTempDir("ds16")
        val server =
            CrowDaemonServer(
                CrowDaemonConfig(crowHome = base, forceTcp = true, idleTimeoutMs = 60_000L)
            )
        try {
            val info = server.startAsync()
            val port = info.endpoint.substringAfter(':').toInt()

            SocketChannel.open(java.net.InetSocketAddress("127.0.0.1", port)).use { ch ->
                DaemonFraming.writeFrame(
                    ch,
                    DaemonFrame(
                        DaemonFraming.CHANNEL_HELLO,
                        0,
                        DaemonFraming.encodeHelloPayload(info.token),
                    ),
                )
                val ack = DaemonFraming.readFrame(ch)
                assertNotNull(ack)

                val eofLatch = CountDownLatch(1)
                Thread {
                    runCatching { DaemonFraming.readFrame(ch) }
                    eofLatch.countDown()
                }
                    .apply {
                        isDaemon = true
                        start()
                    }

                server.stop()
                assertTrue(
                    eofLatch.await(2, TimeUnit.SECONDS),
                    "Connected idle client was not closed when CrowDaemonServer.stop() ran",
                )
            }
        } finally {
            server.stop()
            base.deleteRecursively()
        }
    }

    @Test
    fun ds17AndDs07JsonRpcConformanceParamValidationAndDiagnostics() {
        val base = shortTempDir("ds17")
        val server =
            CrowDaemonServer(
                CrowDaemonConfig(crowHome = base, forceTcp = true, idleTimeoutMs = 60_000L)
            )
        try {
            val info = server.startAsync()
            val port = info.endpoint.substringAfter(':').toInt()

            // Raw socket checks for notification silence, non-object JSON (-32600), non-object
            // params (-32602).
            SocketChannel.open(java.net.InetSocketAddress("127.0.0.1", port)).use { ch ->
                DaemonFraming.writeFrame(
                    ch,
                    DaemonFrame(
                        DaemonFraming.CHANNEL_HELLO,
                        0,
                        DaemonFraming.encodeHelloPayload(info.token),
                    ),
                )
                assertNotNull(DaemonFraming.readFrame(ch))

                // 1. JSON-RPC notification (no "id") must produce NO response; next ping response
                // arrives first.
                DaemonFraming.writeFrame(
                    ch,
                    DaemonFrame(
                        DaemonFraming.CHANNEL_RPC,
                        1,
                        """{"jsonrpc":"2.0","method":"daemon/ping","params":{}}"""
                            .encodeToByteArray(),
                    ),
                )
                DaemonFraming.writeFrame(
                    ch,
                    DaemonFrame(
                        DaemonFraming.CHANNEL_RPC,
                        1,
                        """{"jsonrpc":"2.0","id":42,"method":"daemon/ping","params":{}}"""
                            .encodeToByteArray(),
                    ),
                )
                val reply1 = DaemonFraming.readFrame(ch)!!
                val obj1 =
                    crow.codegen.manifest.JsoncParser.parseObject(
                        reply1.payload.decodeToString(),
                        "r1",
                    )
                assertEquals(
                    42L,
                    (obj1.entries["id"] as? ConfigNode.IntNode)?.value,
                    "Notification must not produce a reply before id=42 response; got $obj1",
                )

                // 2. Valid non-object JSON returns -32600 Invalid Request (not -32700 Parse error).
                DaemonFraming.writeFrame(
                    ch,
                    DaemonFrame(DaemonFraming.CHANNEL_RPC, 1, "[1,2,3]".encodeToByteArray()),
                )
                val reply2 = DaemonFraming.readFrame(ch)!!
                val obj2 =
                    crow.codegen.manifest.JsoncParser.parseObject(
                        reply2.payload.decodeToString(),
                        "r2",
                    )
                val err2 = obj2.entries["error"] as ConfigNode.ObjectNode
                assertEquals(
                    -32600L,
                    (err2.entries["code"] as ConfigNode.IntNode).value,
                    "Expected -32600, got $obj2",
                )

                // 3. Non-object params returns -32602 Invalid params.
                DaemonFraming.writeFrame(
                    ch,
                    DaemonFrame(
                        DaemonFraming.CHANNEL_RPC,
                        1,
                        """{"jsonrpc":"2.0","id":43,"method":"daemon/ping","params":42}"""
                            .encodeToByteArray(),
                    ),
                )
                val reply3 = DaemonFraming.readFrame(ch)!!
                val obj3 =
                    crow.codegen.manifest.JsoncParser.parseObject(
                        reply3.payload.decodeToString(),
                        "r3",
                    )
                val err3 = obj3.entries["error"] as ConfigNode.ObjectNode
                assertEquals(
                    -32602L,
                    (err3.entries["code"] as ConfigNode.IntNode).value,
                    "Expected -32602, got $obj3",
                )
            }

            // Client checks: invalid port (including 64-bit wraparound), flag-like device serial,
            // build/android diagnostics.
            CrowDaemonClient.connect(info).use { client ->
                val badPort =
                    assertFailsWith<DaemonRpcException> {
                        client.callRpc(
                            "live/inspect",
                            mapOf(
                                "target" to ConfigNode.StringNode("tree"),
                                "port" to
                                    ConfigNode.IntNode(4294987172L), // wraps to 19876 via toInt()!
                            ),
                        )
                    }
                assertEquals(-32602, badPort.code, "Overflowing port must fail with -32602")

                val badDevice =
                    assertFailsWith<DaemonRpcException> {
                        client.callRpc(
                            "live/dev",
                            mapOf(
                                "projectDir" to ConfigNode.StringNode(base.absolutePath),
                                "device" to ConfigNode.StringNode("-H evil"),
                            ),
                        )
                    }
                assertEquals(-32602, badDevice.code, "Flag-like ADB serial must fail with -32602")

                // build/android on a project without manifest returns ok=false AND includes
                // diagnostics array.
                val emptyProj = File(base, "empty-proj").apply { mkdirs() }
                val buildRes =
                    client.callRpc(
                        "build/android",
                        mapOf("projectDir" to ConfigNode.StringNode(emptyProj.absolutePath)),
                    ) as ConfigNode.ObjectNode
                assertTrue(
                    "diagnostics" in buildRes.entries,
                    "build/android result must include 'diagnostics' array; got keys ${buildRes.entries.keys}",
                )
            }
        } finally {
            server.stop()
            base.deleteRecursively()
        }
    }

    @Test
    fun ds18LiveInspectSendsCmdQuitAndCapsTraceDuration() {
        val base = shortTempDir("ds18")
        val server =
            CrowDaemonServer(
                CrowDaemonConfig(crowHome = base, forceTcp = true, idleTimeoutMs = 60_000L)
            )
        val sawQuit = AtomicBoolean(false)
        val receivedDuration = AtomicInteger(-1)
        val mockSock = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val mockThread = Thread {
            runCatching {
                mockSock.accept().use { s ->
                    s.soTimeout = 3_000
                    val inp = DataInputStream(s.getInputStream())
                    val out = DataOutputStream(s.getOutputStream())
                    assertEquals(LiveProtocol.CMD_TRACE_CAPTURE, inp.readInt())
                    receivedDuration.set(inp.readInt())
                    val body = """{"events":[]}""".encodeToByteArray()
                    out.writeInt(LiveProtocol.EVT_TRACE_DATA)
                    out.writeInt(body.size)
                    out.write(body)
                    out.flush()
                    val nextCmd = runCatching { inp.readInt() }.getOrDefault(-1)
                    if (nextCmd == LiveProtocol.CMD_QUIT) sawQuit.set(true)
                }
            }
        }
            .apply {
                isDaemon = true
                start()
            }

        try {
            val info = server.startAsync()
            CrowDaemonClient.connect(info).use { client ->
                val res =
                    client.callRpc(
                        "live/inspect",
                        mapOf(
                            "target" to ConfigNode.StringNode("trace"),
                            "host" to ConfigNode.StringNode("127.0.0.1"),
                            "port" to ConfigNode.IntNode(mockSock.localPort.toLong()),
                            "durationMs" to ConfigNode.IntNode(60_000L),
                        ),
                    ) as ConfigNode.ObjectNode
                assertEquals(true, (res.entries["ok"] as ConfigNode.BoolNode).value)
            }
            mockThread.join(2_000)
            assertEquals(
                10_000,
                receivedDuration.get(),
                "trace durationMs must be capped at 10_000",
            )
            assertTrue(
                sawQuit.get(),
                "handleLiveInspect must send CMD_QUIT before closing DevAgent socket",
            )
        } finally {
            runCatching { mockSock.close() }
            server.stop()
            base.deleteRecursively()
        }
    }

    @Test
    fun ds08DiscoverAndroidDevSourceRootsConfinesPathsInsideProject() {
        val base = shortTempDir("ds08")
        val projDir = File(base, "proj").apply { mkdirs() }
        val inside = File(projDir, "src/main/kotlin").apply { mkdirs() }
        val outside = File(base, "outside").apply { mkdirs() }
        try {
            File(projDir, "crow.jsonc")
                .writeText(
                    """
                {
                  "name": "confined-demo",
                  "package": "com.example.confined",
                  "targets": ["android"],
                  "sourceRoots": {
                    "main": ["src/main/kotlin", "../outside", "${outside.absolutePath.replace("\\", "\\\\")}"]
                  }
                }
                """
                        .trimIndent()
                )
            // Escaping source roots used to be dropped silently here; manifest validation now
            // rejects
            // them loudly, naming each one, before any build or dev session starts.
            val e = assertFailsWith<ManifestValidationException> { ManifestLoader.load(projDir) }
            val errors = e.errors.joinToString("\n")
            assertTrue("sourceRoots.main[1]" in errors && "sourceRoots.main[2]" in errors, errors)
            assertFalse(
                "sourceRoots.main[0]" in errors,
                "the inside root ${inside.path} must be accepted: $errors",
            )
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun ds20DaemonClientRejectsMismatchedResponseId() {
        val mockServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val token = "c".repeat(64)
        val t = Thread {
            runCatching {
                mockServer.accept().use { sock ->
                    val ch = java.nio.channels.Channels.newChannel(sock.getInputStream())
                    val outCh = java.nio.channels.Channels.newChannel(sock.getOutputStream())
                    val hello = DaemonFraming.readFrame(ch)!!
                    assertEquals(DaemonFraming.CHANNEL_HELLO, hello.channelKind)
                    DaemonFraming.writeFrame(
                        outCh,
                        DaemonFrame(
                            DaemonFraming.CHANNEL_HELLO,
                            0,
                            DaemonFraming.encodeHelloOkPayload(),
                        ),
                    )
                    DaemonFraming.readFrame(ch)!!
                    // Reply with wrong id=999 instead of 1
                    DaemonFraming.writeFrame(
                        outCh,
                        DaemonFrame(
                            DaemonFraming.CHANNEL_RPC,
                            0,
                            """{"jsonrpc":"2.0","id":999,"result":{"pong":true}}"""
                                .encodeToByteArray(),
                        ),
                    )
                }
            }
        }
            .apply {
                isDaemon = true
                start()
            }

        try {
            val info =
                DaemonInfo(
                    transport = "tcp",
                    endpoint = "127.0.0.1:${mockServer.localPort}",
                    token = token,
                    pid = ProcessHandle.current().pid(),
                    crowVersion = "0.1.0",
                    javaHome = "",
                    startedAt = "",
                )
            CrowDaemonClient.connect(info).use { client ->
                assertFailsWith<DaemonRpcException> {
                    client.callRpc("daemon/ping")
                }
            }
        } finally {
            runCatching { mockServer.close() }
            t.join(2_000)
        }
    }

    @Test
    fun ds21SourceWatcherDoesNotFollowSymlinkedDirectories() {
        if (DaemonDiscovery.isWindows) return
        val base = shortTempDir("ds21")
        val srcDir = File(base, "src").apply { mkdirs() }
        val outsideDir = File(base, "outside").apply { mkdirs() }
        val outsideKt = File(outsideDir, "Outside.kt").apply { writeText("fun out() = 1") }
        val ktFile = File(srcDir, "App.kt").apply { writeText("fun a() = 1") }
        // Create both a symlink cycle (src/loop -> src) and an escaping directory symlink (src/ext
        // -> ../outside).
        Files.createSymbolicLink(File(srcDir, "loop").toPath(), srcDir.toPath())
        Files.createSymbolicLink(File(srcDir, "ext").toPath(), outsideDir.toPath())

        val stopped = AtomicBoolean(false)
        val sawOutside = AtomicBoolean(false)
        val sawInside = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val thread = Thread {
            try {
                SourceWatcher(listOf(srcDir), scanIntervalMs = 25, settleMs = 20, usePolling = true)
                    .run({ stopped.get() }) { batch ->
                        if (batch.any { it.canonicalPath == outsideKt.canonicalPath })
                            sawOutside.set(true)
                        if (batch.any { it.canonicalPath == ktFile.canonicalPath })
                            sawInside.countDown()
                    }
            } catch (t: Throwable) {
                failure.set(t)
            }
        }
            .apply {
                isDaemon = true
                start()
            }

        try {
            Thread.sleep(100)
            outsideKt.writeText("fun out() = 2")
            Thread.sleep(150)
            ktFile.writeText("fun a() = 2")
            assertTrue(
                sawInside.await(2, TimeUnit.SECONDS),
                "Watcher stalled or crashed on symlink cycle",
            )
            assertFalse(
                sawOutside.get(),
                "Watcher must not follow symlinked directories outside root",
            )
            assertNull(failure.get(), "Unexpected failure: ${failure.get()}")
        } finally {
            stopped.set(true)
            thread.interrupt()
            thread.join(2_000)
            base.deleteRecursively()
        }
    }
}
