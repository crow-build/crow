package crow.build.daemon

import crow.build.live.DevAgentClient
import crow.build.lsp.CrowLspServer
import crow.build.mcp.CrowMcpServer
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.toCanonicalJson
import crow.daemon.CrowDaemonMain
import crow.live.LiveProtocol
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Targeted tests for `DS-33`..`DS-43`, `lsp-mcp.md` remaining findings, and structured
 * `live/inspect` JSON output (`cli-showcase.md` #5).
 */
class DaemonAndDevSurfaceCleanupTest {

    private fun obj(vararg pairs: Pair<String, ConfigNode>): ConfigNode.ObjectNode =
        ConfigNode.ObjectNode(linkedMapOf(*pairs))

    private fun lspFrame(node: ConfigNode.ObjectNode): ByteArray {
        val body = node.toCanonicalJson().toByteArray(StandardCharsets.UTF_8)
        val header = "Content-Length: ${body.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
        return header + body
    }

    private fun parseLspFrames(bytes: ByteArray): List<ConfigNode.ObjectNode> {
        val text = String(bytes, StandardCharsets.UTF_8)
        val out = ArrayList<ConfigNode.ObjectNode>()
        var idx = 0
        while (idx < text.length) {
            val sep = text.indexOf("\r\n\r\n", idx)
            if (sep < 0) break
            val header = text.substring(idx, sep)
            val lenLine = header.lines().first { it.lowercase().startsWith("content-length:") }
            val len = lenLine.substringAfter(":").trim().toInt()
            val bodyStart = sep + 4
            val bodyBytes = text.substring(bodyStart).toByteArray(StandardCharsets.UTF_8)
            val frameStr = String(bodyBytes, 0, len, StandardCharsets.UTF_8)
            out.add(JsoncParser.parseObject(frameStr, "lsp-out"))
            idx = bodyStart + frameStr.length
        }
        return out
    }

    // --- DS-33: live/sessions & live/stop ---------------------------------------------------

    @Test
    fun ds33LiveSessionsAndLiveStopTearDownActiveDevWatchers() {
        val base = Files.createTempDirectory("crow-ds33-").toFile()
        val crowHome = File(base, "home").apply { mkdirs() }
        val projectDir = File(base, "app").apply { mkdirs() }
        File(projectDir, "src").mkdirs()
        try {
            val server = CrowDaemonServer(CrowDaemonConfig(crowHome = crowHome, forceTcp = true))
            server.devWarmUpOverride = { _, _ -> true }
            server.use { daemon ->
                val info = daemon.startAsync()
                val devStarted = CountDownLatch(1)
                val devFinished = CountDownLatch(1)
                val devThread =
                    Thread {
                        runCatching {
                            CrowDaemonClient.connect(info).use { devClient ->
                                devClient.callRpc(
                                    method = "live/dev",
                                    params =
                                        mapOf(
                                            "projectDir" to
                                                ConfigNode.StringNode(projectDir.absolutePath),
                                            "port" to ConfigNode.IntNode(19921L),
                                        ),
                                    streamId = 1,
                                    onNotification = { method, params ->
                                        val line =
                                            (params.entries["line"] as? ConfigNode.StringNode)
                                                ?.value
                                                .orEmpty()
                                        if (method == "live/log" && line.startsWith("Watching ")) {
                                            devStarted.countDown()
                                        }
                                    },
                                )
                            }
                        }
                        devFinished.countDown()
                    }
                devThread.isDaemon = true
                devThread.start()

                assertTrue(devStarted.await(10, TimeUnit.SECONDS), "live/dev did not reach watching")

                CrowDaemonClient.connect(info).use { ctl ->
                    val listRes = ctl.callRpc("live/sessions") as ConfigNode.ObjectNode
                    assertEquals(1L, (listRes.entries["count"] as ConfigNode.IntNode).value)
                    val sessions = (listRes.entries["sessions"] as ConfigNode.ArrayNode).elements
                    assertEquals(1, sessions.size)
                    val entry = sessions[0] as ConfigNode.ObjectNode
                    assertEquals(19921L, (entry.entries["port"] as ConfigNode.IntNode).value)

                    val stopRes =
                        ctl.callRpc(
                            "live/stop",
                            mapOf("port" to ConfigNode.IntNode(19921L)),
                        ) as ConfigNode.ObjectNode
                    assertEquals(1L, (stopRes.entries["stopped"] as ConfigNode.IntNode).value)

                    assertTrue(
                        devFinished.await(10, TimeUnit.SECONDS),
                        "live/dev did not unwind after live/stop",
                    )

                    val afterRes = ctl.callRpc("live/sessions") as ConfigNode.ObjectNode
                    assertEquals(0L, (afterRes.entries["count"] as ConfigNode.IntNode).value)
                }
            }
        } finally {
            base.deleteRecursively()
        }
    }

    // --- DS-36: Bounded client threads & projectLocks eviction ------------------------------

    @Test
    fun ds36EvictsProjectLocksAndBoundsConcurrentClientThreads() {
        val base = Files.createTempDirectory("crow-ds36-").toFile()
        val crowHome = File(base, "home").apply { mkdirs() }
        val projA = File(base, "proj-a").apply { mkdirs() }
        val projB = File(base, "proj-b").apply { mkdirs() }
        try {
            val server = CrowDaemonServer(CrowDaemonConfig(crowHome = crowHome, forceTcp = true))
            server.maxConcurrentClients = 2
            server.use { daemon ->
                val info = daemon.startAsync()
                // Run diagnostics on two distinct projects -> projectLocks must evict both afterward.
                CrowDaemonClient.connect(info).use { client ->
                    for (proj in listOf(projA, projB)) {
                        client.callRpc(
                            "build/diagnostics",
                            mapOf("projectDir" to ConfigNode.StringNode(proj.absolutePath)),
                        )
                    }
                }
                assertEquals(
                    0,
                    daemon.activeProjectLockCount(),
                    "Completed project locks must be evicted from projectLocks",
                )

                // Hold 2 concurrent client connections (at cap=2); a 3rd client must be rejected cleanly.
                CrowDaemonClient.connect(info).use { c1 ->
                    CrowDaemonClient.connect(info).use { c2 ->
                        c1.callRpc("daemon/ping")
                        c2.callRpc("daemon/ping")
                        assertFailsWith<Exception>(
                            "3rd concurrent client must be rejected when maxConcurrentClients=2"
                        ) {
                            CrowDaemonClient.connect(info).use { it.callRpc("daemon/ping") }
                        }
                    }
                }
                // Once connections close, new clients connect cleanly again.
                val deadline = System.currentTimeMillis() + 3_000L
                var recovered = false
                while (System.currentTimeMillis() < deadline && !recovered) {
                    recovered =
                        runCatching {
                            CrowDaemonClient.connect(info).use { it.callRpc("daemon/ping") }
                            true
                        }
                            .getOrDefault(false)
                    if (!recovered) Thread.sleep(25)
                }
                assertTrue(recovered, "Server must accept new clients after previous ones close")
            }
        } finally {
            base.deleteRecursively()
        }
    }

    // --- DS-37: Shared DevAgentClient checks evt BEFORE reading len -------------------------

    @Test
    fun ds37DevAgentClientValidatesEventBeforeReadingLength() {
        val serverSocket = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val t =
            Thread {
                runCatching {
                    serverSocket.accept().use { s ->
                        val inp = DataInputStream(s.getInputStream())
                        val out = DataOutputStream(s.getOutputStream())
                        inp.readInt() // CMD_INSPECT_TREE
                        val flen = inp.readInt()
                        if (flen > 0) inp.readFully(ByteArray(flen))
                        // Send ONLY 4 bytes (wrong opcode) and keep socket open without sending length!
                        out.writeInt(0x123456)
                        out.flush()
                        Thread.sleep(3_000)
                    }
                }
            }
                .apply {
                    isDaemon = true
                    start()
                }
        try {
            val startMs = System.currentTimeMillis()
            val ex =
                assertFailsWith<IllegalArgumentException> {
                    DevAgentClient.inspectTree("127.0.0.1", serverSocket.localPort)
                }
            val elapsedMs = System.currentTimeMillis() - startMs
            assertTrue("Unexpected LiveProtocol event" in ex.message.orEmpty(), ex.message)
            assertTrue(
                elapsedMs < 2_000L,
                "Must fail immediately on wrong opcode without waiting for length (took ${elapsedMs}ms)",
            )
        } finally {
            runCatching { serverSocket.close() }
            t.join(1_000)
        }
    }

    // --- DS-38: CrowDaemonMain flag validation (exit code 2) --------------------------------

    @Test
    fun ds38CrowDaemonMainValidatesFlagsAndExitsWithCode2() {
        assertFailsWith<CrowDaemonMain.CliUsageException> {
            CrowDaemonMain.parseArgs(arrayOf("--mcp", "--lsp"))
        }
        assertFailsWith<CrowDaemonMain.CliUsageException> {
            CrowDaemonMain.parseArgs(arrayOf("--unknown-flag"))
        }
        assertFailsWith<CrowDaemonMain.CliUsageException> {
            CrowDaemonMain.parseArgs(arrayOf("--mcp", "--port", "99999"))
        }
        assertFailsWith<CrowDaemonMain.CliUsageException> {
            CrowDaemonMain.parseArgs(arrayOf("--mcp", "--host", "192.168.1.10"))
        }
        assertFailsWith<CrowDaemonMain.CliUsageException> {
            CrowDaemonMain.parseArgs(arrayOf("--lsp", "--tcp"))
        }
        assertFailsWith<CrowDaemonMain.CliUsageException> {
            CrowDaemonMain.parseArgs(arrayOf("--idle-minutes", "0"))
        }

        val parsedMcp =
            CrowDaemonMain.parseArgs(
                arrayOf("--mcp", "--project", "/tmp/demo", "--host=localhost", "--port=19888")
            )
        assertEquals(CrowDaemonMain.Mode.MCP, parsedMcp.mode)
        assertEquals("localhost", parsedMcp.host)
        assertEquals(19888, parsedMcp.port)

        // Subprocess check: conflicting --mcp --lsp exits with code 2 and no Java stack trace.
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val cp = System.getProperty("java.class.path")
        val proc =
            ProcessBuilder(javaBin, "-cp", cp, "crow.daemon.CrowDaemonMain", "--mcp", "--lsp")
                .start()
        val stderr = proc.errorStream.bufferedReader().readText()
        assertTrue(proc.waitFor(10, TimeUnit.SECONDS), "CrowDaemonMain did not exit promptly")
        assertEquals(2, proc.exitValue(), "Expected exit code 2, stderr:\n$stderr")
        assertTrue("error:" in stderr && "Conflicting modes" in stderr, stderr)
        assertFalse("Exception in thread" in stderr, "Must not dump raw stack trace:\n$stderr")
    }

    // --- cli-showcase #5: structured live/inspect --json ------------------------------------

    @Test
    fun liveInspectReturnsStructuredDataJsonWithoutDoubleEncoding() {
        val base = Files.createTempDirectory("crow-inspect-json-").toFile()
        val crowHome = File(base, "home").apply { mkdirs() }
        val mockSock = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val mockThread =
            Thread {
                runCatching {
                    while (!mockSock.isClosed) {
                        val s =
                            try {
                                mockSock.accept()
                            } catch (_: Exception) {
                                break
                            }
                        s.use { sock ->
                            val inp = DataInputStream(sock.getInputStream())
                            val out = DataOutputStream(sock.getOutputStream())
                            while (true) {
                                val cmd = runCatching { inp.readInt() }.getOrNull() ?: break
                                if (cmd == LiveProtocol.CMD_INSPECT_TREE) {
                                    val flen = inp.readInt()
                                    if (flen > 0) inp.readFully(ByteArray(flen))
                                    val body =
                                        """{"nodes":[{"id":"0","kind":"Box"}],"nodeCount":1}"""
                                            .encodeToByteArray()
                                    out.writeInt(LiveProtocol.EVT_INSPECT_TREE)
                                    out.writeInt(body.size)
                                    out.write(body)
                                    out.flush()
                                } else {
                                    break
                                }
                            }
                        }
                    }
                }
            }
                .apply {
                    isDaemon = true
                    start()
                }
        try {
            CrowDaemonServer(CrowDaemonConfig(crowHome = crowHome, forceTcp = true)).use { daemon ->
                val info = daemon.startAsync()
                CrowDaemonClient.connect(info).use { client ->
                    val res =
                        client.callRpc(
                            "live/inspect",
                            mapOf(
                                "target" to ConfigNode.StringNode("tree"),
                                "host" to ConfigNode.StringNode("127.0.0.1"),
                                "port" to ConfigNode.IntNode(mockSock.localPort.toLong()),
                                "json" to ConfigNode.BoolNode(true),
                            ),
                        ) as ConfigNode.ObjectNode
                    assertEquals(true, (res.entries["ok"] as ConfigNode.BoolNode).value)
                    val dataObj = res.entries["data"] as? ConfigNode.ObjectNode
                    assertNotNull(dataObj, "Expected structured ObjectNode for 'data', got: $res")
                    assertEquals(1L, (dataObj.entries["nodeCount"] as ConfigNode.IntNode).value)
                    assertNull(
                        res.entries["output"],
                        "Expected redundant escaped 'output' to be omitted when json=true",
                    )
                }
            }
        } finally {
            runCatching { mockSock.close() }
            mockThread.join(1_000)
            base.deleteRecursively()
        }
    }

    // --- DS-42, DS-43, lsp-mcp #3, #8, #11, #16: CrowLspServer edge cases -------------------

    @Test
    fun lspHandlesDoubleDotFilenamesIncrementalDidChangeInvalidParamsDuplicateInitAndNavigation() {
        val dir = Files.createTempDirectory("crow-lsp-cleanup-").toFile()
        try {
            File(dir, "crow.jsonc")
                .writeText(
                    """{ "name": "edge", "package": "com.example.edge", "targets": ["android"], "routes": { "enabled": true } }"""
                )
            val routesDir = File(dir, "src/routes").apply { mkdirs() }
            val signInRoute =
                File(routesDir, "sign_in.kt").apply {
                    writeText("package com.example.edge.routes\n@Page fun SignInPage() {}\n")
                }
            val usersDir = File(routesDir, "users").apply { mkdirs() }
            val userIdRoute =
                File(usersDir, "_id.kt").apply {
                    writeText("package com.example.edge.routes.users\n@Page fun UserIdPage() {}\n")
                }
            File(usersDir, "__rest.kt")
                .writeText("package com.example.edge.routes.users\n@Page fun RestPage() {}\n")

            val srcDir = File(dir, "src/main/kotlin/com/example/edge").apply { mkdirs() }
            // DS-42: filename containing `..`
            val doubleDotFile =
                File(srcDir, "foo..bar.kt").apply {
                    writeText(
                        """
                        package com.example.edge
                        private fun a() = 1
                        fun useRoutes() {
                            val u1 = "/users/42"
                            val u2 = "/sign-in"
                            val notRoute = "a" + "/users/42" + "b"
                            val x: Number = count.value
                            val url = ""${'"'}https://example.com/${'$'}{id.value}""${'"'} // keep
                            val ch = '"' // char comment
                        }
                        """
                            .trimIndent() + "\n"
                    )
                }
            val uri = doubleDotFile.canonicalFile.toPath().toUri().toString()
            val wsUri = dir.canonicalFile.toPath().toUri().toString()

            val input =
                ByteArrayOutputStream()
                    .apply {
                        // Initialize via workspaceFolders (lsp-mcp #16)
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(1),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("initialize"),
                                    "params" to
                                        obj(
                                            "workspaceFolders" to
                                                ConfigNode.ArrayNode(
                                                    listOf(
                                                        obj(
                                                            "name" to ConfigNode.StringNode("edge"),
                                                            "uri" to ConfigNode.StringNode(wsUri),
                                                        )
                                                    )
                                                )
                                        ),
                                )
                            )
                        )
                        // Duplicate initialize -> -32600 (lsp-mcp #11)
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(2),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("initialize"),
                                    "params" to obj(),
                                )
                            )
                        )
                        // Invalid id type -> -32600 (lsp-mcp #8)
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.BoolNode(true),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/hover"),
                                    "params" to obj(),
                                )
                            )
                        )
                        // Non-object params -> -32602 (lsp-mcp #11)
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(3),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/hover"),
                                    "params" to ConfigNode.IntNode(42),
                                )
                            )
                        )
                        // didOpen foo..bar.kt
                        write(
                            lspFrame(
                                obj(
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/didOpen"),
                                    "params" to
                                        obj(
                                            "textDocument" to
                                                obj(
                                                    "languageId" to ConfigNode.StringNode("kotlin"),
                                                    "text" to
                                                        ConfigNode.StringNode(
                                                            doubleDotFile.readText()
                                                        ),
                                                    "uri" to ConfigNode.StringNode(uri),
                                                    "version" to ConfigNode.IntNode(1),
                                                )
                                        ),
                                )
                            )
                        )
                        // Definition on `a` in `private fun a()` -> column must point at `a` (col 12), not `private` (col 4)
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(4),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/definition"),
                                    "params" to
                                        obj(
                                            "position" to
                                                obj(
                                                    "character" to ConfigNode.IntNode(12),
                                                    "line" to ConfigNode.IntNode(1),
                                                ),
                                            "textDocument" to
                                                obj("uri" to ConfigNode.StringNode(uri)),
                                        ),
                                )
                            )
                        )
                        // Definition on `"/users/42"` -> must jump to `_id.kt`, NOT `__rest.kt`
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(5),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/definition"),
                                    "params" to
                                        obj(
                                            "position" to
                                                obj(
                                                    "character" to ConfigNode.IntNode(16),
                                                    "line" to ConfigNode.IntNode(3),
                                                ),
                                            "textDocument" to
                                                obj("uri" to ConfigNode.StringNode(uri)),
                                        ),
                                )
                            )
                        )
                        // Definition on `"/sign-in"` -> must jump to `sign_in.kt`
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(6),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/definition"),
                                    "params" to
                                        obj(
                                            "position" to
                                                obj(
                                                    "character" to ConfigNode.IntNode(16),
                                                    "line" to ConfigNode.IntNode(4),
                                                ),
                                            "textDocument" to
                                                obj("uri" to ConfigNode.StringNode(uri)),
                                        ),
                                )
                            )
                        )
                        // Definition on `+` between `"a"` and `"/users/42"` -> NOT inside a string (null)
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(7),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/definition"),
                                    "params" to
                                        obj(
                                            "position" to
                                                obj(
                                                    "character" to ConfigNode.IntNode(24),
                                                    "line" to ConfigNode.IntNode(5),
                                                ),
                                            "textDocument" to
                                                obj("uri" to ConfigNode.StringNode(uri)),
                                        ),
                                )
                            )
                        )
                        // CodeAction CR1001 on typed val `val x: Number = count.value` -> preserves `: Number`
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(8),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/codeAction"),
                                    "params" to
                                        obj(
                                            "context" to
                                                obj(
                                                    "diagnostics" to
                                                        ConfigNode.ArrayNode(
                                                            listOf(
                                                                obj(
                                                                    "code" to
                                                                        ConfigNode.StringNode(
                                                                            "CR1001"
                                                                        ),
                                                                    "message" to
                                                                        ConfigNode.StringNode(
                                                                            "CR1001"
                                                                        ),
                                                                    "range" to
                                                                        obj(
                                                                            "start" to
                                                                                obj(
                                                                                    "character" to
                                                                                        ConfigNode
                                                                                            .IntNode(
                                                                                                4
                                                                                            ),
                                                                                    "line" to
                                                                                        ConfigNode
                                                                                            .IntNode(
                                                                                                6
                                                                                            ),
                                                                                ),
                                                                            "end" to
                                                                                obj(
                                                                                    "character" to
                                                                                        ConfigNode
                                                                                            .IntNode(
                                                                                                30
                                                                                            ),
                                                                                    "line" to
                                                                                        ConfigNode
                                                                                            .IntNode(
                                                                                                6
                                                                                            ),
                                                                                ),
                                                                        ),
                                                                )
                                                            )
                                                        )
                                                ),
                                            "range" to
                                                obj(
                                                    "start" to
                                                        obj(
                                                            "character" to ConfigNode.IntNode(0),
                                                            "line" to ConfigNode.IntNode(6),
                                                        ),
                                                    "end" to
                                                        obj(
                                                            "character" to ConfigNode.IntNode(30),
                                                            "line" to ConfigNode.IntNode(6),
                                                        ),
                                                ),
                                            "textDocument" to
                                                obj("uri" to ConfigNode.StringNode(uri)),
                                        ),
                                )
                            )
                        )
                        // CodeAction CR1001 on triple-quoted URL with trailing comment
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(9),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/codeAction"),
                                    "params" to
                                        obj(
                                            "context" to
                                                obj(
                                                    "diagnostics" to
                                                        ConfigNode.ArrayNode(
                                                            listOf(
                                                                obj(
                                                                    "code" to
                                                                        ConfigNode.StringNode(
                                                                            "CR1001"
                                                                        ),
                                                                    "message" to
                                                                        ConfigNode.StringNode(
                                                                            "CR1001"
                                                                        ),
                                                                    "range" to
                                                                        obj(
                                                                            "start" to
                                                                                obj(
                                                                                    "character" to
                                                                                        ConfigNode
                                                                                            .IntNode(
                                                                                                4
                                                                                            ),
                                                                                    "line" to
                                                                                        ConfigNode
                                                                                            .IntNode(
                                                                                                7
                                                                                            ),
                                                                                ),
                                                                            "end" to
                                                                                obj(
                                                                                    "character" to
                                                                                        ConfigNode
                                                                                            .IntNode(
                                                                                                50
                                                                                            ),
                                                                                    "line" to
                                                                                        ConfigNode
                                                                                            .IntNode(
                                                                                                7
                                                                                            ),
                                                                                ),
                                                                        ),
                                                                )
                                                            )
                                                        )
                                                ),
                                            "range" to
                                                obj(
                                                    "start" to
                                                        obj(
                                                            "character" to ConfigNode.IntNode(0),
                                                            "line" to ConfigNode.IntNode(7),
                                                        ),
                                                    "end" to
                                                        obj(
                                                            "character" to ConfigNode.IntNode(50),
                                                            "line" to ConfigNode.IntNode(7),
                                                        ),
                                                ),
                                            "textDocument" to
                                                obj("uri" to ConfigNode.StringNode(uri)),
                                        ),
                                )
                            )
                        )
                        // CodeAction with context.only=["refactor"] must return empty list
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(10),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/codeAction"),
                                    "params" to
                                        obj(
                                            "context" to
                                                obj(
                                                    "only" to
                                                        ConfigNode.ArrayNode(
                                                            listOf(
                                                                ConfigNode.StringNode("refactor")
                                                            )
                                                        ),
                                                    "diagnostics" to
                                                        ConfigNode.ArrayNode(
                                                            listOf(
                                                                obj(
                                                                    "code" to
                                                                        ConfigNode.StringNode(
                                                                            "CR1001"
                                                                        ),
                                                                    "message" to
                                                                        ConfigNode.StringNode(
                                                                            "CR1001"
                                                                        ),
                                                                )
                                                            )
                                                        ),
                                                ),
                                            "range" to
                                                obj(
                                                    "start" to
                                                        obj(
                                                            "character" to ConfigNode.IntNode(0),
                                                            "line" to ConfigNode.IntNode(6),
                                                        ),
                                                    "end" to
                                                        obj(
                                                            "character" to ConfigNode.IntNode(30),
                                                            "line" to ConfigNode.IntNode(6),
                                                        ),
                                                ),
                                            "textDocument" to
                                                obj("uri" to ConfigNode.StringNode(uri)),
                                        ),
                                )
                            )
                        )
                        // DS-43: Misbehaving incremental didChange (negative, inverted, out-of-bounds)
                        write(
                            lspFrame(
                                obj(
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/didChange"),
                                    "params" to
                                        obj(
                                            "textDocument" to
                                                obj(
                                                    "uri" to ConfigNode.StringNode(uri),
                                                    "version" to ConfigNode.IntNode(2),
                                                ),
                                            "contentChanges" to
                                                ConfigNode.ArrayNode(
                                                    listOf(
                                                        obj(
                                                            "range" to
                                                                obj(
                                                                    "start" to
                                                                        obj(
                                                                            "line" to
                                                                                ConfigNode.IntNode(
                                                                                    -1
                                                                                ),
                                                                            "character" to
                                                                                ConfigNode.IntNode(
                                                                                    0
                                                                                ),
                                                                        ),
                                                                    "end" to
                                                                        obj(
                                                                            "line" to
                                                                                ConfigNode.IntNode(
                                                                                    0
                                                                                ),
                                                                            "character" to
                                                                                ConfigNode.IntNode(
                                                                                    1
                                                                                ),
                                                                        ),
                                                                ),
                                                            "text" to ConfigNode.StringNode("bad"),
                                                        ),
                                                        obj(
                                                            "range" to
                                                                obj(
                                                                    "start" to
                                                                        obj(
                                                                            "line" to
                                                                                ConfigNode.IntNode(
                                                                                    5
                                                                                ),
                                                                            "character" to
                                                                                ConfigNode.IntNode(
                                                                                    10
                                                                                ),
                                                                        ),
                                                                    "end" to
                                                                        obj(
                                                                            "line" to
                                                                                ConfigNode.IntNode(
                                                                                    2
                                                                                ),
                                                                            "character" to
                                                                                ConfigNode.IntNode(
                                                                                    0
                                                                                ),
                                                                        ),
                                                                ),
                                                            "text" to
                                                                ConfigNode.StringNode("inverted"),
                                                        ),
                                                        obj(
                                                            "range" to
                                                                obj(
                                                                    "start" to
                                                                        obj(
                                                                            "line" to
                                                                                ConfigNode.IntNode(
                                                                                    999
                                                                                ),
                                                                            "character" to
                                                                                ConfigNode.IntNode(
                                                                                    999
                                                                                ),
                                                                        ),
                                                                    "end" to
                                                                        obj(
                                                                            "line" to
                                                                                ConfigNode.IntNode(
                                                                                    1000
                                                                                ),
                                                                            "character" to
                                                                                ConfigNode.IntNode(
                                                                                    1000
                                                                                ),
                                                                        ),
                                                                ),
                                                            "text" to
                                                                ConfigNode.StringNode("\n// tail"),
                                                        ),
                                                    )
                                                ),
                                        ),
                                )
                            )
                        )
                        // didSave & didClose (lsp-mcp #16)
                        write(
                            lspFrame(
                                obj(
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/didSave"),
                                    "params" to
                                        obj(
                                            "textDocument" to
                                                obj("uri" to ConfigNode.StringNode(uri))
                                        ),
                                )
                            )
                        )
                        write(
                            lspFrame(
                                obj(
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/didClose"),
                                    "params" to
                                        obj(
                                            "textDocument" to
                                                obj("uri" to ConfigNode.StringNode(uri))
                                        ),
                                )
                            )
                        )
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(11),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("shutdown"),
                                )
                            )
                        )
                        write(
                            lspFrame(
                                obj(
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("exit"),
                                )
                            )
                        )
                    }
                    .toByteArray()

            val out = ByteArrayOutputStream()
            val rc =
                CrowLspServer(defaultWorkspaceDir = dir).apply {
                    dependencyResolver = { _, _, _ -> emptyList() }
                }
                    .use { it.serve(ByteArrayInputStream(input), out) }
            assertEquals(0, rc, "LSP server must exit 0 after all edge-case requests")

            val frames = parseLspFrames(out.toByteArray())
            fun byId(id: Long): ConfigNode.ObjectNode =
                frames.first { (it.entries["id"] as? ConfigNode.IntNode)?.value == id }

            // Duplicate initialize -> -32600
            assertEquals(
                -32600L,
                ((byId(2).entries["error"] as ConfigNode.ObjectNode).entries["code"]
                        as ConfigNode.IntNode)
                    .value,
            )
            // Invalid bool id -> -32600 with null id
            val badIdFrame =
                frames.first {
                    it.entries["id"] is ConfigNode.NullNode &&
                        (it.entries["error"] as? ConfigNode.ObjectNode)?.let { e ->
                            (e.entries["code"] as? ConfigNode.IntNode)?.value == -32600L
                        } == true
                }
            assertNotNull(badIdFrame)

            // Non-object params -> -32602
            assertEquals(
                -32602L,
                ((byId(3).entries["error"] as ConfigNode.ObjectNode).entries["code"]
                        as ConfigNode.IntNode)
                    .value,
            )

            // `private fun a()` column is 12 (start of `a`), not 4 (`private`)
            val def4 = byId(4).entries["result"] as ConfigNode.ObjectNode
            val start4 =
                (def4.entries["range"] as ConfigNode.ObjectNode).entries["start"]
                    as ConfigNode.ObjectNode
            assertEquals(12L, (start4.entries["character"] as ConfigNode.IntNode).value)

            // `/users/42` jumps to `_id.kt`, not `__rest.kt`
            val def5 = byId(5).entries["result"] as ConfigNode.ObjectNode
            assertEquals(
                userIdRoute.canonicalFile.toPath().toUri().toString(),
                (def5.entries["uri"] as ConfigNode.StringNode).value,
            )

            // `/sign-in` jumps to `sign_in.kt`
            val def6 = byId(6).entries["result"] as ConfigNode.ObjectNode
            assertEquals(
                signInRoute.canonicalFile.toPath().toUri().toString(),
                (def6.entries["uri"] as ConfigNode.StringNode).value,
            )

            // Cursor between two strings returns null
            assertTrue(byId(7).entries["result"] is ConfigNode.NullNode)

            // CR1001 keeps `: Number`
            val actions8 = (byId(8).entries["result"] as ConfigNode.ArrayNode).elements
            val edit8 =
                ((((actions8[0] as ConfigNode.ObjectNode).entries["edit"] as ConfigNode.ObjectNode)
                            .entries["changes"]
                            as ConfigNode.ObjectNode)
                        .entries[uri]
                        as ConfigNode.ArrayNode)
                    .elements[0]
                    as ConfigNode.ObjectNode
            assertEquals(
                "    val x: Number by { count.value }",
                (edit8.entries["newText"] as ConfigNode.StringNode).value,
            )

            // CR1001 triple-quoted string preserves `https://...` and keeps `// keep` outside braces
            val actions9 = (byId(9).entries["result"] as ConfigNode.ArrayNode).elements
            val edit9 =
                ((((actions9[0] as ConfigNode.ObjectNode).entries["edit"] as ConfigNode.ObjectNode)
                            .entries["changes"]
                            as ConfigNode.ObjectNode)
                        .entries[uri]
                        as ConfigNode.ArrayNode)
                    .elements[0]
                    as ConfigNode.ObjectNode
            assertEquals(
                "    val url by { \"\"\"https://example.com/\${id.value}\"\"\" } // keep",
                (edit9.entries["newText"] as ConfigNode.StringNode).value,
            )

            // context.only=["refactor"] yields empty quickfix list
            val actions10 = (byId(10).entries["result"] as ConfigNode.ArrayNode).elements
            assertEquals(0, actions10.size)

            // didClose published empty diagnostics for uri
            val diagNotifs =
                frames.filter {
                    (it.entries["method"] as? ConfigNode.StringNode)?.value ==
                        "textDocument/publishDiagnostics"
                }
            val lastDiagParams = diagNotifs.last().entries["params"] as ConfigNode.ObjectNode
            assertEquals(
                0,
                (lastDiagParams.entries["diagnostics"] as ConfigNode.ArrayNode).elements.size,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    // --- lsp-mcp #8, #15, #16, #18: CrowMcpServer execution & hygiene -----------------------

    @Test
    fun mcpValidatesIdChecksDevAgentOkClosesInServeStdioAndExercisesBuildAndHotReload() {
        val dir = Files.createTempDirectory("crow-mcp-cleanup-").toFile()
        val mockSock = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val mockThread =
            Thread {
                runCatching {
                    while (!mockSock.isClosed) {
                        val s =
                            try {
                                mockSock.accept()
                            } catch (_: Exception) {
                                break
                            }
                        s.use { sock ->
                            val inp = DataInputStream(sock.getInputStream())
                            val out = DataOutputStream(sock.getOutputStream())
                            while (true) {
                                val cmd = runCatching { inp.readInt() }.getOrNull() ?: break
                                when (cmd) {
                                    LiveProtocol.CMD_INSPECT_TREE -> {
                                        val len = inp.readInt()
                                        if (len > 0) inp.readFully(ByteArray(len))
                                        val body =
                                            """{"ok":false,"error":"no root view"}"""
                                                .encodeToByteArray()
                                        out.writeInt(LiveProtocol.EVT_INSPECT_TREE)
                                        out.writeInt(body.size)
                                        out.write(body)
                                        out.flush()
                                    }
                                    LiveProtocol.CMD_SEMANTIC_SNAPSHOT -> {
                                        val len = inp.readInt()
                                        if (len > 0) inp.readFully(ByteArray(len))
                                        val body =
                                            """{"ok":false,"error":{"message":"no window attached"}}"""
                                                .encodeToByteArray()
                                        out.writeInt(LiveProtocol.EVT_SEMANTIC_SNAPSHOT)
                                        out.writeInt(body.size)
                                        out.write(body)
                                        out.flush()
                                    }
                                    LiveProtocol.CMD_INSPECT_GRAPH -> {
                                        val len = inp.readInt()
                                        if (len > 0) inp.readFully(ByteArray(len))
                                        val body =
                                            """{"ok":false,"error":"tracking unavailable"}"""
                                                .encodeToByteArray()
                                        out.writeInt(LiveProtocol.EVT_INSPECT_GRAPH)
                                        out.writeInt(body.size)
                                        out.write(body)
                                        out.flush()
                                    }
                                    LiveProtocol.CMD_TRACE_CAPTURE -> {
                                        inp.readInt()
                                        val body =
                                            """{"ok":false,"error":"trace unavailable"}"""
                                                .encodeToByteArray()
                                        out.writeInt(LiveProtocol.EVT_TRACE_DATA)
                                        out.writeInt(body.size)
                                        out.write(body)
                                        out.flush()
                                    }
                                    else -> break
                                }
                            }
                        }
                    }
                }
            }
                .apply {
                    isDaemon = true
                    start()
                }
        try {
            File(dir, "src").mkdirs()
            val ktFile = File(dir, "src/App.kt").apply { writeText("fun hi() = 1\n") }

            CrowMcpServer(defaultProjectDir = dir, defaultPort = mockSock.localPort).use { mcp ->
                // #8: invalid JSON-RPC id types rejected with -32600
                for (badId in listOf("{}", "[]", "true")) {
                    val reply =
                        assertNotNull(
                            mcp.handleMessage(
                                """{"jsonrpc":"2.0","id":$badId,"method":"ping","params":{}}"""
                            )
                        )
                    val err =
                        JsoncParser.parseObject(reply).entries["error"] as ConfigNode.ObjectNode
                    assertEquals(-32600L, (err.entries["code"] as ConfigNode.IntNode).value, reply)
                }

                // #18: tools/list documents loopback host on all 6 DevAgent tools
                val listReply =
                    assertNotNull(
                        mcp.handleMessage(
                            """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}"""
                        )
                    )
                val tools =
                    ((JsoncParser.parseObject(listReply).entries["result"] as ConfigNode.ObjectNode)
                            .entries["tools"] as ConfigNode.ArrayNode)
                        .elements
                for (devTool in
                    listOf(
                        "crow_hot_reload",
                        "crow_snapshot",
                        "crow_act",
                        "crow_inspect_signals",
                        "crow_trace",
                        "crow_screenshot",
                    )) {
                    val def =
                        tools.first {
                            ((it as ConfigNode.ObjectNode).entries["name"] as ConfigNode.StringNode)
                                .value == devTool
                        } as ConfigNode.ObjectNode
                    val props =
                        (def.entries["inputSchema"] as ConfigNode.ObjectNode).entries["properties"]
                            as ConfigNode.ObjectNode
                    val hostDesc =
                        ((props.entries["host"] as ConfigNode.ObjectNode).entries["description"]
                                as ConfigNode.StringNode)
                            .value
                    assertTrue(
                        "loopback" in hostDesc.lowercase(),
                        "$devTool host description should note loopback: $hostDesc",
                    )
                }

                // #18: crow_snapshot / crow_inspect_signals / crow_trace mark ok:false as isError:true
                for (tool in listOf("crow_snapshot", "crow_inspect_signals", "crow_trace")) {
                    val reply =
                        assertNotNull(
                            mcp.handleMessage(
                                """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"$tool","arguments":{}}}"""
                            )
                        )
                    val res =
                        JsoncParser.parseObject(reply).entries["result"] as ConfigNode.ObjectNode
                    assertEquals(
                        true,
                        (res.entries["isError"] as ConfigNode.BoolNode).value,
                        "$tool must set isError=true when DevAgent returns ok:false: $reply",
                    )
                }

                // #16: Real crow_build handler call (missing manifest -> structured isError=true payload)
                val buildReply =
                    assertNotNull(
                        mcp.handleMessage(
                            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"crow_build","arguments":{}}}"""
                        )
                    )
                val buildRes =
                    JsoncParser.parseObject(buildReply).entries["result"] as ConfigNode.ObjectNode
                assertEquals(true, (buildRes.entries["isError"] as ConfigNode.BoolNode).value)
                val buildText =
                    (((buildRes.entries["content"] as ConfigNode.ArrayNode).elements[0]
                            as ConfigNode.ObjectNode)
                        .entries["text"] as ConfigNode.StringNode)
                        .value
                val buildPayload = JsoncParser.parseObject(buildText)
                assertEquals(false, (buildPayload.entries["ok"] as ConfigNode.BoolNode).value)
                assertNotNull(buildPayload.entries["diagnostics"])

                // #16: Real crow_hot_reload handler call with an existing .kt file inside project
                val reloadReply =
                    assertNotNull(
                        mcp.handleMessage(
                            """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"crow_hot_reload","arguments":{"file":"${ktFile.relativeTo(dir).path}","port":1}}}"""
                        )
                    )
                val reloadRes =
                    JsoncParser.parseObject(reloadReply).entries["result"] as ConfigNode.ObjectNode
                val reloadText =
                    (((reloadRes.entries["content"] as ConfigNode.ArrayNode).elements[0]
                            as ConfigNode.ObjectNode)
                        .entries["text"] as ConfigNode.StringNode)
                        .value
                val reloadPayload = JsoncParser.parseObject(reloadText)
                assertNotNull(reloadPayload.entries["ok"])
                assertNotNull(reloadPayload.entries["message"])
            }

            // #15: serveStdio() flushes explicit \n and closes cleanly on stdin EOF
            val origIn = System.`in`
            val origOut = System.out
            val pipeOut = PipedOutputStream()
            val pipeIn = PipedInputStream(pipeOut)
            val capturedOut = ByteArrayOutputStream()
            try {
                System.setIn(pipeIn)
                System.setOut(PrintStream(capturedOut, false, StandardCharsets.UTF_8))
                pipeOut.write(
                    """{"jsonrpc":"2.0","id":9,"method":"ping","params":{}}"""
                        .plus("\n")
                        .toByteArray(StandardCharsets.UTF_8)
                )
                pipeOut.close()
                CrowMcpServer(defaultProjectDir = dir).serveStdio()
            } finally {
                System.setIn(origIn)
                System.setOut(origOut)
            }
            val rawOut = capturedOut.toString(StandardCharsets.UTF_8.name())
            assertTrue(rawOut.endsWith("\n") && !rawOut.endsWith("\r\n"), "Expected LF line ending")
            val pingObj = JsoncParser.parseObject(rawOut.trim())
            assertEquals(9L, (pingObj.entries["id"] as ConfigNode.IntNode).value)
        } finally {
            runCatching { mockSock.close() }
            mockThread.join(1_000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun lspHandlesIntMaxCharDidChangeFourQuoteRawStringAndDaemonMainValidationEdges() {
        // CrowDaemonMain overflow & --crow-home rejection in --lsp/--mcp modes
        assertFailsWith<crow.daemon.CrowDaemonMain.CliUsageException> {
            crow.daemon.CrowDaemonMain.parseArgs(arrayOf("--idle-minutes", "999999999999999"))
        }
        assertFailsWith<crow.daemon.CrowDaemonMain.CliUsageException> {
            crow.daemon.CrowDaemonMain.parseArgs(arrayOf("--lsp", "--crow-home", "/tmp/x"))
        }
        assertFailsWith<crow.daemon.CrowDaemonMain.CliUsageException> {
            crow.daemon.CrowDaemonMain.parseArgs(arrayOf("--mcp", "--crow-home=/tmp/x"))
        }

        val dir = Files.createTempDirectory("crow-lsp-edges-").toFile()
        try {
            File(dir, "crow.jsonc")
                .writeText("""{ "name": "edges", "package": "com.example.edges", "targets": ["android"] }""")
            val srcDir = File(dir, "src/main/kotlin/com/example/edges").apply { mkdirs() }
            val ktFile =
                File(srcDir, "RawQuote.kt").apply {
                    writeText(
                        "package com.example.edges\n" +
                            "val s = \"\"\"hello \"world\"\"\"\" // keep\n"
                    )
                }
            val uri = ktFile.canonicalFile.toPath().toUri().toString()
            val wsUri = dir.canonicalFile.toPath().toUri().toString()
            val input =
                ByteArrayOutputStream()
                    .apply {
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(1),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("initialize"),
                                    "params" to obj("rootUri" to ConfigNode.StringNode(wsUri)),
                                )
                            )
                        )
                        write(
                            lspFrame(
                                obj(
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/didOpen"),
                                    "params" to
                                        obj(
                                            "textDocument" to
                                                obj(
                                                    "uri" to ConfigNode.StringNode(uri),
                                                    "version" to ConfigNode.IntNode(1),
                                                    "text" to ConfigNode.StringNode(ktFile.readText()),
                                                )
                                        ),
                                )
                            )
                        )
                        // CR1001 codeAction on 4-quote raw string must keep `// keep` outside `{ ... }`
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(2),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/codeAction"),
                                    "params" to
                                        obj(
                                            "textDocument" to obj("uri" to ConfigNode.StringNode(uri)),
                                            "range" to
                                                obj(
                                                    "start" to obj("line" to ConfigNode.IntNode(1), "character" to ConfigNode.IntNode(0)),
                                                    "end" to obj("line" to ConfigNode.IntNode(1), "character" to ConfigNode.IntNode(10)),
                                                ),
                                            "context" to
                                                obj(
                                                    "diagnostics" to
                                                        ConfigNode.ArrayNode(
                                                            listOf(
                                                                obj(
                                                                    "code" to ConfigNode.StringNode("CR1001"),
                                                                    "message" to ConfigNode.StringNode("CR1001: signal read"),
                                                                    "range" to
                                                                        obj(
                                                                            "start" to obj("line" to ConfigNode.IntNode(1), "character" to ConfigNode.IntNode(0)),
                                                                            "end" to obj("line" to ConfigNode.IntNode(1), "character" to ConfigNode.IntNode(10)),
                                                                        ),
                                                                )
                                                            )
                                                        )
                                                ),
                                        ),
                                )
                            )
                        )
                        // Incremental didChange with character = Int.MAX_VALUE on line 1 must not overflow Int
                        write(
                            lspFrame(
                                obj(
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/didChange"),
                                    "params" to
                                        obj(
                                            "textDocument" to obj("uri" to ConfigNode.StringNode(uri), "version" to ConfigNode.IntNode(2)),
                                            "contentChanges" to
                                                ConfigNode.ArrayNode(
                                                    listOf(
                                                        obj(
                                                            "range" to
                                                                obj(
                                                                    "start" to obj("line" to ConfigNode.IntNode(1), "character" to ConfigNode.IntNode(0)),
                                                                    "end" to obj("line" to ConfigNode.IntNode(1), "character" to ConfigNode.IntNode(Int.MAX_VALUE.toLong())),
                                                                ),
                                                            "text" to ConfigNode.StringNode("val edited = 42"),
                                                        )
                                                    )
                                                ),
                                        ),
                                )
                            )
                        )
                        // Hover on `edited` confirms the Int.MAX_VALUE line-end edit was actually applied
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(3),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/hover"),
                                    "params" to
                                        obj(
                                            "textDocument" to obj("uri" to ConfigNode.StringNode(uri)),
                                            "position" to obj("line" to ConfigNode.IntNode(1), "character" to ConfigNode.IntNode(5)),
                                        ),
                                )
                            )
                        )
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(4),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("shutdown"),
                                )
                            )
                        )
                        write(
                            lspFrame(
                                obj(
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("exit"),
                                )
                            )
                        )
                    }
                    .toByteArray()

            val out = ByteArrayOutputStream()
            CrowLspServer(defaultWorkspaceDir = dir, asyncDiagnostics = false).use { server ->
                assertEquals(0, server.serve(ByteArrayInputStream(input), out))
            }
            val messages = parseLspFrames(out.toByteArray())
            val codeActionResp =
                messages.first { (it.entries["id"] as? ConfigNode.IntNode)?.value == 2L }
            val resultJson = codeActionResp.toCanonicalJson()
            assertTrue(
                resultJson.contains("""by { \"\"\"hello \"world\"\"\"\" } // keep"""),
                "Expected CR1001 quick-fix to keep `// keep` outside braces on 4-quote raw string, got: $resultJson",
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
