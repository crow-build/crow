package crow.build.daemon

import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.toCanonicalJson
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * End-to-end JVM tests for `DS-35`: routing `crow lsp` (`CHANNEL_LSP = 3`) and `crow mcp`
 * (`CHANNEL_MCP = 4`) through the shared `CrowDaemonServer` with warm K2 state, idle-shutdown
 * protection, per-project isolation, and retired channel `2` rejection.
 */
class DaemonLspMcpRoutingTest {

    private fun obj(vararg pairs: Pair<String, ConfigNode>): ConfigNode.ObjectNode =
        ConfigNode.ObjectNode(linkedMapOf(*pairs))

    private fun createMiniProject(dir: File, pkg: String = "com.example.demo", ktBody: String): File {
        dir.mkdirs()
        File(dir, "crow.jsonc")
            .writeText(
                """
                {
                  "name": "${dir.name}",
                  "version": "0.1.0",
                  "package": "$pkg",
                  "crow": "0.1.2",
                  "targets": ["android"]
                }
                """
                    .trimIndent()
            )
        val pkgPath = pkg.replace('.', '/')
        val srcFile = File(dir, "src/main/kotlin/$pkgPath/Main.kt")
        srcFile.parentFile.mkdirs()
        srcFile.writeText("package $pkg\n\n$ktBody\n")
        return srcFile
    }

    private fun sendChannelMsg(client: CrowDaemonClient, channelKind: Int, node: ConfigNode) {
        DaemonFraming.writeFrame(
            client.rawChannel(),
            DaemonFrame(
                channelKind = channelKind,
                streamId = DaemonFraming.STREAM_SESSION_DATA,
                payload = node.toCanonicalJson().encodeToByteArray(),
            ),
        )
    }

    private fun readChannelFrame(client: CrowDaemonClient): DaemonFrame =
        DaemonFraming.readFrame(client.rawChannel())
            ?: error("Unexpected EOF reading daemon protocol frame")

    private fun parseFrameObject(frame: DaemonFrame): ConfigNode.ObjectNode =
        JsoncParser.parseObject(frame.payload.decodeToString(), "proto-frame")

    @Test
    fun singleDaemonServesBothLspAndMcpSessionsEndToEnd() {
        val base = Files.createTempDirectory("crow-ds35-e2e-").toFile()
        val crowHome = File(base, "home").apply { mkdirs() }
        val projectDir = File(base, "app")
        val srcFile =
            createMiniProject(
                projectDir,
                ktBody = "fun greet(name: String): String = \"Hi \$name\"",
            )
        val fileUri = srcFile.canonicalFile.toPath().toUri().toString()
        val expectedPid = ProcessHandle.current().pid()

        try {
            CrowDaemonServer(CrowDaemonConfig(crowHome = crowHome, forceTcp = true)).use { daemon ->
                val info = daemon.startAsync()

                // 1. Attach LSP session and exercise initialize + completion + K2 diagnostics + shutdown/exit.
                CrowDaemonClient.connect(info).use { lspClient ->
                    val attachRes =
                        lspClient.callRpc(
                            "lsp/attach",
                            mapOf("projectDir" to ConfigNode.StringNode(projectDir.absolutePath)),
                        ) as ConfigNode.ObjectNode
                    assertEquals(true, (attachRes.entries["ok"] as ConfigNode.BoolNode).value)
                    assertEquals(
                        DaemonFraming.CHANNEL_LSP.toLong(),
                        (attachRes.entries["channel"] as ConfigNode.IntNode).value,
                    )
                    assertEquals(expectedPid, (attachRes.entries["pid"] as ConfigNode.IntNode).value)

                    // Check daemon/status reports the active LSP session.
                    CrowDaemonClient.connect(info).use { ctl ->
                        val st = ctl.callRpc("daemon/status") as ConfigNode.ObjectNode
                        assertEquals(1L, (st.entries["activeLspSessions"] as ConfigNode.IntNode).value)
                        assertEquals(0L, (st.entries["activeMcpSessions"] as ConfigNode.IntNode).value)
                    }

                    // initialize
                    sendChannelMsg(
                        lspClient,
                        DaemonFraming.CHANNEL_LSP,
                        obj(
                            "id" to ConfigNode.IntNode(1L),
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "method" to ConfigNode.StringNode("initialize"),
                            "params" to
                                obj(
                                    "rootUri" to
                                        ConfigNode.StringNode(
                                            projectDir.canonicalFile.toPath().toUri().toString()
                                        )
                                ),
                        ),
                    )
                    val initFrame = readChannelFrame(lspClient)
                    assertEquals(DaemonFraming.CHANNEL_LSP, initFrame.channelKind)
                    assertEquals(DaemonFraming.STREAM_SESSION_DATA, initFrame.streamId)
                    val initObj = parseFrameObject(initFrame)
                    assertEquals(1L, (initObj.entries["id"] as ConfigNode.IntNode).value)
                    val serverInfo =
                        ((initObj.entries["result"] as ConfigNode.ObjectNode).entries["serverInfo"]
                            as ConfigNode.ObjectNode)
                    assertEquals("crow-lsp", (serverInfo.entries["name"] as ConfigNode.StringNode).value)

                    // initialized + didOpen with an intentional Kotlin type error & Modifier completion line
                    sendChannelMsg(
                        lspClient,
                        DaemonFraming.CHANNEL_LSP,
                        obj(
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "method" to ConfigNode.StringNode("initialized"),
                            "params" to obj(),
                        ),
                    )
                    val brokenSource =
                        "package com.example.demo\n\nval bad: Int = \"not-an-int\"\nval m = Modifier.pad\n"
                    sendChannelMsg(
                        lspClient,
                        DaemonFraming.CHANNEL_LSP,
                        obj(
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "method" to ConfigNode.StringNode("textDocument/didOpen"),
                            "params" to
                                obj(
                                    "textDocument" to
                                        obj(
                                            "languageId" to ConfigNode.StringNode("kotlin"),
                                            "text" to ConfigNode.StringNode(brokenSource),
                                            "uri" to ConfigNode.StringNode(fileUri),
                                            "version" to ConfigNode.IntNode(1L),
                                        )
                                ),
                        ),
                    )

                    // Request completion while async K2 diagnostics are also computing.
                    sendChannelMsg(
                        lspClient,
                        DaemonFraming.CHANNEL_LSP,
                        obj(
                            "id" to ConfigNode.IntNode(2L),
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "method" to ConfigNode.StringNode("textDocument/completion"),
                            "params" to
                                obj(
                                    "position" to
                                        obj(
                                            "character" to ConfigNode.IntNode(20L),
                                            "line" to ConfigNode.IntNode(3L),
                                        ),
                                    "textDocument" to obj("uri" to ConfigNode.StringNode(fileUri)),
                                ),
                        ),
                    )

                    var sawCompletion = false
                    var sawPublishDiagnostics = false
                    while (!sawCompletion || !sawPublishDiagnostics) {
                        val frame = readChannelFrame(lspClient)
                        assertEquals(DaemonFraming.CHANNEL_LSP, frame.channelKind)
                        assertEquals(DaemonFraming.STREAM_SESSION_DATA, frame.streamId)
                        val msg = parseFrameObject(frame)
                        val id = (msg.entries["id"] as? ConfigNode.IntNode)?.value
                        val method = (msg.entries["method"] as? ConfigNode.StringNode)?.value
                        if (id == 2L) {
                            val items =
                                ((msg.entries["result"] as ConfigNode.ObjectNode).entries["items"]
                                        as ConfigNode.ArrayNode)
                                    .elements
                            assertTrue(
                                items.any {
                                    ((it as ConfigNode.ObjectNode).entries["label"]
                                            as? ConfigNode.StringNode)
                                        ?.value == "padding"
                                },
                                "expected 'padding' modifier completion, got $items",
                            )
                            sawCompletion = true
                        } else if (method == "textDocument/publishDiagnostics") {
                            val diags =
                                ((msg.entries["params"] as ConfigNode.ObjectNode)
                                        .entries["diagnostics"] as ConfigNode.ArrayNode)
                                    .elements
                            assertTrue(
                                diags.isNotEmpty(),
                                "expected K2 type error diagnostic on broken overlay buffer",
                            )
                            sawPublishDiagnostics = true
                        }
                    }

                    // shutdown + exit -> clean exit code 0 frame
                    sendChannelMsg(
                        lspClient,
                        DaemonFraming.CHANNEL_LSP,
                        obj(
                            "id" to ConfigNode.IntNode(3L),
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "method" to ConfigNode.StringNode("shutdown"),
                            "params" to ConfigNode.NullNode(),
                        ),
                    )
                    val shutdownReply = parseFrameObject(readChannelFrame(lspClient))
                    assertEquals(3L, (shutdownReply.entries["id"] as ConfigNode.IntNode).value)

                    sendChannelMsg(
                        lspClient,
                        DaemonFraming.CHANNEL_LSP,
                        obj(
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "method" to ConfigNode.StringNode("exit"),
                            "params" to ConfigNode.NullNode(),
                        ),
                    )
                    val exitFrame = readChannelFrame(lspClient)
                    assertEquals(DaemonFraming.CHANNEL_LSP, exitFrame.channelKind)
                    assertEquals(DaemonFraming.STREAM_SESSION_EXIT, exitFrame.streamId)
                    assertEquals(0, DaemonFraming.decodeSessionExitPayload(exitFrame.payload))
                }

                // 2. Attach MCP session to the EXACT SAME daemon JVM and exercise initialize + tools/list + crow_diagnostics.
                CrowDaemonClient.connect(info).use { mcpClient ->
                    val attachRes =
                        mcpClient.callRpc(
                            "mcp/attach",
                            mapOf(
                                "host" to ConfigNode.StringNode("127.0.0.1"),
                                "port" to ConfigNode.IntNode(19876L),
                                "projectDir" to ConfigNode.StringNode(projectDir.absolutePath),
                            ),
                        ) as ConfigNode.ObjectNode
                    assertEquals(true, (attachRes.entries["ok"] as ConfigNode.BoolNode).value)
                    assertEquals(
                        DaemonFraming.CHANNEL_MCP.toLong(),
                        (attachRes.entries["channel"] as ConfigNode.IntNode).value,
                    )
                    assertEquals(
                        expectedPid,
                        (attachRes.entries["pid"] as ConfigNode.IntNode).value,
                        "MCP must be served by the exact same daemon JVM as LSP",
                    )

                    CrowDaemonClient.connect(info).use { ctl ->
                        val st = ctl.callRpc("daemon/status") as ConfigNode.ObjectNode
                        assertEquals(1L, (st.entries["activeMcpSessions"] as ConfigNode.IntNode).value)
                    }

                    // initialize
                    sendChannelMsg(
                        mcpClient,
                        DaemonFraming.CHANNEL_MCP,
                        obj(
                            "id" to ConfigNode.IntNode(1L),
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "method" to ConfigNode.StringNode("initialize"),
                            "params" to
                                obj("protocolVersion" to ConfigNode.StringNode("2025-06-18")),
                        ),
                    )
                    val mcpInit = parseFrameObject(readChannelFrame(mcpClient))
                    assertEquals(1L, (mcpInit.entries["id"] as ConfigNode.IntNode).value)
                    val mcpInfo =
                        ((mcpInit.entries["result"] as ConfigNode.ObjectNode).entries["serverInfo"]
                            as ConfigNode.ObjectNode)
                    assertEquals("crow-mcp", (mcpInfo.entries["name"] as ConfigNode.StringNode).value)

                    // tools/list
                    sendChannelMsg(
                        mcpClient,
                        DaemonFraming.CHANNEL_MCP,
                        obj(
                            "id" to ConfigNode.IntNode(2L),
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "method" to ConfigNode.StringNode("tools/list"),
                            "params" to obj(),
                        ),
                    )
                    val toolsReply = parseFrameObject(readChannelFrame(mcpClient))
                    val tools =
                        ((toolsReply.entries["result"] as ConfigNode.ObjectNode).entries["tools"]
                                as ConfigNode.ArrayNode)
                            .elements
                    assertTrue(
                        tools.any {
                            ((it as ConfigNode.ObjectNode).entries["name"] as ConfigNode.StringNode)
                                .value == "crow_diagnostics"
                        }
                    )

                    // tools/call crow_diagnostics
                    sendChannelMsg(
                        mcpClient,
                        DaemonFraming.CHANNEL_MCP,
                        obj(
                            "id" to ConfigNode.IntNode(3L),
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "method" to ConfigNode.StringNode("tools/call"),
                            "params" to
                                obj(
                                    "arguments" to obj(),
                                    "name" to ConfigNode.StringNode("crow_diagnostics"),
                                ),
                        ),
                    )
                    val diagReply = parseFrameObject(readChannelFrame(mcpClient))
                    assertEquals(3L, (diagReply.entries["id"] as ConfigNode.IntNode).value)
                    val diagResult = diagReply.entries["result"] as ConfigNode.ObjectNode
                    assertEquals(false, (diagResult.entries["isError"] as ConfigNode.BoolNode).value)

                    // Half-close write end -> daemon finishes cleanly with exit code 0.
                    mcpClient.rawChannel().shutdownOutput()
                    val exitFrame = readChannelFrame(mcpClient)
                    assertEquals(DaemonFraming.CHANNEL_MCP, exitFrame.channelKind)
                    assertEquals(DaemonFraming.STREAM_SESSION_EXIT, exitFrame.streamId)
                    assertEquals(0, DaemonFraming.decodeSessionExitPayload(exitFrame.payload))
                }
            }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun lspExitWithoutShutdownReturnsExitCode1() {
        val base = Files.createTempDirectory("crow-ds35-ungraceful-").toFile()
        val crowHome = File(base, "home").apply { mkdirs() }
        try {
            CrowDaemonServer(CrowDaemonConfig(crowHome = crowHome, forceTcp = true)).use { daemon ->
                val info = daemon.startAsync()
                CrowDaemonClient.connect(info).use { lspClient ->
                    lspClient.callRpc(
                        "lsp/attach",
                        mapOf("projectDir" to ConfigNode.StringNode(base.absolutePath)),
                    )
                    sendChannelMsg(
                        lspClient,
                        DaemonFraming.CHANNEL_LSP,
                        obj(
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "method" to ConfigNode.StringNode("exit"),
                            "params" to ConfigNode.NullNode(),
                        ),
                    )
                    val exitFrame = readChannelFrame(lspClient)
                    assertEquals(DaemonFraming.CHANNEL_LSP, exitFrame.channelKind)
                    assertEquals(DaemonFraming.STREAM_SESSION_EXIT, exitFrame.streamId)
                    assertEquals(1, DaemonFraming.decodeSessionExitPayload(exitFrame.payload))
                }
            }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun activeLspAndMcpSessionsBlockIdleShutdownAndReleaseItOnDisconnect() {
        val base = Files.createTempDirectory("crow-ds35-idle-").toFile()
        val crowHome = File(base, "home").apply { mkdirs() }
        try {
            val server =
                CrowDaemonServer(
                    CrowDaemonConfig(
                        crowHome = crowHome,
                        idleTimeoutMs = 300L,
                        forceTcp = true,
                    )
                )
            server.use { daemon ->
                val info = daemon.startAsync()
                val lspClient = CrowDaemonClient.connect(info)
                val mcpClient = CrowDaemonClient.connect(info)
                try {
                    lspClient.callRpc(
                        "lsp/attach",
                        mapOf("projectDir" to ConfigNode.StringNode(base.absolutePath)),
                    )
                    mcpClient.callRpc(
                        "mcp/attach",
                        mapOf("projectDir" to ConfigNode.StringNode(base.absolutePath)),
                    )
                    assertEquals(2, daemon.activeProtocolSessionCount())

                    // Sit completely idle for > 2x idleTimeoutMs: daemon MUST stay alive.
                    Thread.sleep(750L)
                    assertTrue(
                        daemon.isRunning,
                        "Idle watchdog must not shut down daemon while LSP/MCP sessions are attached",
                    )

                    // Close LSP only -> MCP still keeps daemon alive.
                    lspClient.close()
                    Thread.sleep(600L)
                    assertTrue(
                        daemon.isRunning,
                        "Idle watchdog must keep daemon alive while MCP session is still attached",
                    )
                } finally {
                    runCatching { lspClient.close() }
                    runCatching { mcpClient.close() }
                }

                // Once all protocol sessions disconnect, idle shutdown must fire cleanly.
                val deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(4)
                while (daemon.isRunning && System.currentTimeMillis() < deadline) {
                    Thread.sleep(50L)
                }
                assertFalse(
                    daemon.isRunning,
                    "Daemon must shut down after all LSP/MCP sessions disconnect and idleTimeoutMs elapses",
                )
                assertEquals(0, daemon.activeProtocolSessionCount())
            }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun concurrentProjectsRemainIsolatedAcrossLspAndMcpSessions() {
        val base = Files.createTempDirectory("crow-ds35-iso-").toFile()
        val crowHome = File(base, "home").apply { mkdirs() }
        val projA = File(base, "proj-a")
        val projB = File(base, "proj-b")
        val fileA = createMiniProject(projA, "com.example.a", "fun onlyInA(): Int = 1")
        val fileB = createMiniProject(projB, "com.example.b", "fun onlyInB(): Int = 2")
        val uriA = fileA.canonicalFile.toPath().toUri().toString()
        val uriB = fileB.canonicalFile.toPath().toUri().toString()

        try {
            CrowDaemonServer(CrowDaemonConfig(crowHome = crowHome, forceTcp = true)).use { daemon ->
                val info = daemon.startAsync()
                CrowDaemonClient.connect(info).use { lspA ->
                    CrowDaemonClient.connect(info).use { lspB ->
                        CrowDaemonClient.connect(info).use { mcpA ->
                            lspA.callRpc(
                                "lsp/attach",
                                mapOf("projectDir" to ConfigNode.StringNode(projA.absolutePath)),
                            )
                            lspB.callRpc(
                                "lsp/attach",
                                mapOf("projectDir" to ConfigNode.StringNode(projB.absolutePath)),
                            )
                            mcpA.callRpc(
                                "mcp/attach",
                                mapOf("projectDir" to ConfigNode.StringNode(projA.absolutePath)),
                            )

                            for ((client, proj) in listOf(lspA to projA, lspB to projB)) {
                                sendChannelMsg(
                                    client,
                                    DaemonFraming.CHANNEL_LSP,
                                    obj(
                                        "id" to ConfigNode.IntNode(1L),
                                        "jsonrpc" to ConfigNode.StringNode("2.0"),
                                        "method" to ConfigNode.StringNode("initialize"),
                                        "params" to
                                            obj(
                                                "rootUri" to
                                                    ConfigNode.StringNode(
                                                        proj.canonicalFile.toPath().toUri().toString()
                                                    )
                                            ),
                                    ),
                                )
                                assertNotNull(parseFrameObject(readChannelFrame(client)).entries["result"])
                            }

                            // Project A's LSP session must NOT read Project B's files on hover.
                            sendChannelMsg(
                                lspA,
                                DaemonFraming.CHANNEL_LSP,
                                obj(
                                    "id" to ConfigNode.IntNode(2L),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/hover"),
                                    "params" to
                                        obj(
                                            "position" to
                                                obj(
                                                    "character" to ConfigNode.IntNode(5L),
                                                    "line" to ConfigNode.IntNode(2L),
                                                ),
                                            "textDocument" to obj("uri" to ConfigNode.StringNode(uriB)),
                                        ),
                                ),
                            )
                            val crossHover = parseFrameObject(readChannelFrame(lspA))
                            assertTrue(
                                crossHover.entries["result"] is ConfigNode.NullNode,
                                "LSP for projA must not serve hover for projB file: $crossHover",
                            )

                            // Project B's LSP session sees its own unsaved buffer without bleeding into A.
                            sendChannelMsg(
                                lspB,
                                DaemonFraming.CHANNEL_LSP,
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
                                                            "package com.example.b\n\nval x = @Ui"
                                                        ),
                                                    "uri" to ConfigNode.StringNode(uriB),
                                                    "version" to ConfigNode.IntNode(1L),
                                                )
                                        ),
                                ),
                            )
                            // Hover on @Ui in B works; hovering uriA from B returns null.
                            sendChannelMsg(
                                lspB,
                                DaemonFraming.CHANNEL_LSP,
                                obj(
                                    "id" to ConfigNode.IntNode(3L),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/hover"),
                                    "params" to
                                        obj(
                                            "position" to
                                                obj(
                                                    "character" to ConfigNode.IntNode(5L),
                                                    "line" to ConfigNode.IntNode(2L),
                                                ),
                                            "textDocument" to obj("uri" to ConfigNode.StringNode(uriA)),
                                        ),
                                ),
                            )
                            var crossHoverB: ConfigNode.ObjectNode? = null
                            while (crossHoverB == null) {
                                val msg = parseFrameObject(readChannelFrame(lspB))
                                if ((msg.entries["id"] as? ConfigNode.IntNode)?.value == 3L) {
                                    crossHoverB = msg
                                }
                            }
                            assertTrue(
                                crossHoverB.entries["result"] is ConfigNode.NullNode,
                                "LSP for projB must not serve hover for projA file: $crossHoverB",
                            )

                            // MCP confined to projA must reject a tool call targeting projB.
                            sendChannelMsg(
                                mcpA,
                                DaemonFraming.CHANNEL_MCP,
                                obj(
                                    "id" to ConfigNode.IntNode(10L),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("tools/call"),
                                    "params" to
                                        obj(
                                            "arguments" to
                                                obj(
                                                    "projectDir" to
                                                        ConfigNode.StringNode(projB.absolutePath)
                                                ),
                                            "name" to ConfigNode.StringNode("crow_diagnostics"),
                                        ),
                                ),
                            )
                            val mcpCross = parseFrameObject(readChannelFrame(mcpA))
                            val errObj = mcpCross.entries["error"] as? ConfigNode.ObjectNode
                            assertNotNull(errObj, "Expected confinement error, got: $mcpCross")
                            assertEquals(-32602L, (errObj.entries["code"] as ConfigNode.IntNode).value)
                        }
                    }
                }
            }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun mcpAttachRejectsNonLoopbackHostAndRetiredChannel2IsDropped() {
        val base = Files.createTempDirectory("crow-ds35-guard-").toFile()
        val crowHome = File(base, "home").apply { mkdirs() }
        try {
            CrowDaemonServer(CrowDaemonConfig(crowHome = crowHome, forceTcp = true)).use { daemon ->
                val info = daemon.startAsync()
                CrowDaemonClient.connect(info).use { client ->
                    val ex =
                        assertFailsWith<DaemonRpcException> {
                            client.callRpc(
                                "mcp/attach",
                                mapOf(
                                    "host" to ConfigNode.StringNode("192.0.2.10"),
                                    "projectDir" to ConfigNode.StringNode(base.absolutePath),
                                ),
                            )
                        }
                    assertEquals(-32602, ex.code)
                    assertEquals(0, daemon.activeProtocolSessionCount())
                }

                // Channel 2 (retired in DS-34) must be dropped cleanly, never routed to LSP/MCP.
                CrowDaemonClient.connect(info).use { client ->
                    DaemonFraming.writeFrame(
                        client.rawChannel(),
                        DaemonFrame(
                            channelKind = 2,
                            streamId = 0,
                            payload = "stale-binary".encodeToByteArray(),
                        ),
                    )
                    val reply = runCatching { DaemonFraming.readFrame(client.rawChannel()) }.getOrNull()
                    assertNull(reply, "Retired channel 2 must close the socket cleanly")
                }
            }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun closingDaemonHostedMcpSessionDoesNotCloseBorrowedHotReloadService() {
        val base = Files.createTempDirectory("crow-ds35-borrow-").toFile()
        val proj = File(base, "app")
        createMiniProject(proj, ktBody = "fun one(): Int = 1")
        try {
            val sharedReload = crow.build.live.Tier2HotReloadService()
            assertTrue(sharedReload.warmUp(proj), "warmUp must populate a cached hot-reload session")
            assertEquals(1, sharedReload.activeSessionCount())

            val mcp =
                crow.build.mcp.CrowMcpServer(
                    defaultProjectDir = proj,
                    hotReloadService = sharedReload,
                )
            mcp.ownsHotReloadService = false
            mcp.close()
            assertEquals(
                1,
                sharedReload.activeSessionCount(),
                "Closing a daemon-hosted MCP session must not close the shared Tier2HotReloadService",
            )
            sharedReload.close()
            assertEquals(0, sharedReload.activeSessionCount())
        } finally {
            base.deleteRecursively()
        }
    }
}
