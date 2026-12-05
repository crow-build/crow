package crow.build.lsp

import crow.build.mcp.CrowMcpServer
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.toCanonicalJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.StringReader
import java.io.StringWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Regression & security tests for Batch C (`crow-build/lsp` and `crow-build/mcp`). */
class LspAndMcpAuditRegressionTest {

    private fun obj(vararg pairs: Pair<String, ConfigNode>): ConfigNode.ObjectNode =
        ConfigNode.ObjectNode(linkedMapOf(*pairs))

    private fun lspFrame(node: ConfigNode.ObjectNode): ByteArray {
        val body = node.toCanonicalJson().toByteArray(StandardCharsets.UTF_8)
        val header = "Content-Length: ${body.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
        return header + body
    }

    private fun lspRawFrame(rawBody: String): ByteArray {
        val body = rawBody.toByteArray(StandardCharsets.UTF_8)
        val header = "Content-Length: ${body.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
        return header + body
    }

    private fun parseLspFrames(bytes: ByteArray): List<ConfigNode.ObjectNode> {
        val out = ArrayList<ConfigNode.ObjectNode>()
        var pos = 0
        while (pos < bytes.size) {
            var headerEnd = -1
            for (i in pos..bytes.size - 4) {
                if (
                    bytes[i] == '\r'.code.toByte() &&
                        bytes[i + 1] == '\n'.code.toByte() &&
                        bytes[i + 2] == '\r'.code.toByte() &&
                        bytes[i + 3] == '\n'.code.toByte()
                ) {
                    headerEnd = i
                    break
                }
            }
            if (headerEnd < 0) break
            val headerStr = String(bytes, pos, headerEnd - pos, StandardCharsets.US_ASCII)
            val lenLine = headerStr.lines().first { it.lowercase().startsWith("content-length:") }
            val len = lenLine.substringAfter(":").trim().toInt()
            val start = headerEnd + 4
            val body = String(bytes, start, len, StandardCharsets.UTF_8)
            out.add(JsoncParser.parseObject(body, "lsp-resp"))
            pos = start + len
        }
        return out
    }

    @Test
    fun ds24HoverAtColumnZeroOnAtAnnotationSucceeds() {
        val dir = Files.createTempDirectory("crow-lsp-ds24-").toFile()
        try {
            val file =
                File(dir, "src/App.kt").apply {
                    parentFile.mkdirs()
                    writeText("@Ui\nfun App() {}\n")
                }
            val uri = file.canonicalFile.toURI().toString()
            val input =
                ByteArrayOutputStream()
                    .apply {
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(1),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("initialize"),
                                    "params" to
                                        obj(
                                            "rootUri" to
                                                ConfigNode.StringNode(dir.toURI().toString())
                                        ),
                                )
                            )
                        )
                        // Hover directly on '@' (line 0, character 0) of `@Ui`
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(2),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/hover"),
                                    "params" to
                                        obj(
                                            "position" to
                                                obj(
                                                    "character" to ConfigNode.IntNode(0),
                                                    "line" to ConfigNode.IntNode(0),
                                                ),
                                            "textDocument" to
                                                obj("uri" to ConfigNode.StringNode(uri)),
                                        ),
                                )
                            )
                        )
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(3),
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
            CrowLspServer(defaultWorkspaceDir = dir).use {
                it.serve(ByteArrayInputStream(input), out)
            }
            val frames = parseLspFrames(out.toByteArray())
            val hoverResp = frames.first { (it.entries["id"] as? ConfigNode.IntNode)?.value == 2L }
            val result = hoverResp.entries["result"] as? ConfigNode.ObjectNode
            assertNotNull(
                result,
                "Hovering on '@' at col 0 of '@Ui' must return hover info, got: $hoverResp",
            )
            val md =
                ((result.entries["contents"] as ConfigNode.ObjectNode).entries["value"]
                        as ConfigNode.StringNode)
                    .value
            assertTrue("@Ui" in md, md)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun ds25CodeActionsPreserveTrailingLineCommentsOutsideBraces() {
        val dir = Files.createTempDirectory("crow-lsp-ds25-").toFile()
        try {
            val file =
                File(dir, "src/App.kt").apply {
                    parentFile.mkdirs()
                    writeText(
                        """
                        fun App() {
                            val doubled = count.value * 2 // twice
                            count.value = 1 // reset
                        }
                        """
                            .trimIndent()
                    )
                }
            val uri = file.canonicalFile.toURI().toString()
            val input =
                ByteArrayOutputStream()
                    .apply {
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(1),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("initialize"),
                                    "params" to
                                        obj(
                                            "rootUri" to
                                                ConfigNode.StringNode(dir.toURI().toString())
                                        ),
                                )
                            )
                        )
                        // CR1001 on line 1
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(2),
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
                                                                                    "line" to
                                                                                        ConfigNode
                                                                                            .IntNode(
                                                                                                1
                                                                                            ),
                                                                                    "character" to
                                                                                        ConfigNode
                                                                                            .IntNode(
                                                                                                4
                                                                                            ),
                                                                                ),
                                                                            "end" to
                                                                                obj(
                                                                                    "line" to
                                                                                        ConfigNode
                                                                                            .IntNode(
                                                                                                1
                                                                                            ),
                                                                                    "character" to
                                                                                        ConfigNode
                                                                                            .IntNode(
                                                                                                30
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
                                                            "line" to ConfigNode.IntNode(1),
                                                            "character" to ConfigNode.IntNode(4),
                                                        ),
                                                    "end" to
                                                        obj(
                                                            "line" to ConfigNode.IntNode(1),
                                                            "character" to ConfigNode.IntNode(30),
                                                        ),
                                                ),
                                            "textDocument" to
                                                obj("uri" to ConfigNode.StringNode(uri)),
                                        ),
                                )
                            )
                        )
                        // CR1002 on line 2
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(3),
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
                                                                            "CR1002"
                                                                        ),
                                                                    "message" to
                                                                        ConfigNode.StringNode(
                                                                            "CR1002"
                                                                        ),
                                                                    "range" to
                                                                        obj(
                                                                            "start" to
                                                                                obj(
                                                                                    "line" to
                                                                                        ConfigNode
                                                                                            .IntNode(
                                                                                                2
                                                                                            ),
                                                                                    "character" to
                                                                                        ConfigNode
                                                                                            .IntNode(
                                                                                                4
                                                                                            ),
                                                                                ),
                                                                            "end" to
                                                                                obj(
                                                                                    "line" to
                                                                                        ConfigNode
                                                                                            .IntNode(
                                                                                                2
                                                                                            ),
                                                                                    "character" to
                                                                                        ConfigNode
                                                                                            .IntNode(
                                                                                                20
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
                                                            "line" to ConfigNode.IntNode(2),
                                                            "character" to ConfigNode.IntNode(4),
                                                        ),
                                                    "end" to
                                                        obj(
                                                            "line" to ConfigNode.IntNode(2),
                                                            "character" to ConfigNode.IntNode(20),
                                                        ),
                                                ),
                                            "textDocument" to
                                                obj("uri" to ConfigNode.StringNode(uri)),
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
            CrowLspServer(defaultWorkspaceDir = dir).use {
                it.serve(ByteArrayInputStream(input), out)
            }
            val frames = parseLspFrames(out.toByteArray())

            val ca1 = frames.first { (it.entries["id"] as? ConfigNode.IntNode)?.value == 2L }
            val actions1 = (ca1.entries["result"] as ConfigNode.ArrayNode).elements
            val edit1 =
                ((((actions1[0] as ConfigNode.ObjectNode).entries["edit"] as ConfigNode.ObjectNode)
                            .entries["changes"]
                            as ConfigNode.ObjectNode)
                        .entries[uri]
                        as ConfigNode.ArrayNode)
                    .elements[0]
                    as ConfigNode.ObjectNode
            assertEquals(
                "    val doubled by { count.value * 2 } // twice",
                (edit1.entries["newText"] as ConfigNode.StringNode).value,
            )

            val ca2 = frames.first { (it.entries["id"] as? ConfigNode.IntNode)?.value == 3L }
            val actions2 = (ca2.entries["result"] as ConfigNode.ArrayNode).elements
            val edit2 =
                ((((actions2[0] as ConfigNode.ObjectNode).entries["edit"] as ConfigNode.ObjectNode)
                            .entries["changes"]
                            as ConfigNode.ObjectNode)
                        .entries[uri]
                        as ConfigNode.ArrayNode)
                    .elements[0]
                    as ConfigNode.ObjectNode
            assertEquals(
                "    effect({ Unit }) { _, _ -> count.value = 1 } // reset",
                (edit2.entries["newText"] as ConfigNode.StringNode).value,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun ds23LspFramingErrorsAndLifecycleEnforcement() {
        val dir = Files.createTempDirectory("crow-lsp-ds23-").toFile()
        try {
            // 1. Pre-initialize request -> -32002; non-object JSON -> -32600; second shutdown ->
            // -32600.
            val input =
                ByteArrayOutputStream()
                    .apply {
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(1),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/hover"),
                                    "params" to obj(),
                                )
                            )
                        )
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(2),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("initialize"),
                                    "params" to
                                        obj(
                                            "rootUri" to
                                                ConfigNode.StringNode(dir.toURI().toString())
                                        ),
                                )
                            )
                        )
                        write(lspRawFrame("[1,2,3]"))
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(3),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("shutdown"),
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
            val rc =
                CrowLspServer(defaultWorkspaceDir = dir).use {
                    it.serve(ByteArrayInputStream(input), out)
                }
            assertEquals(0, rc)
            val frames = parseLspFrames(out.toByteArray())
            val preInitErr = (frames[0].entries["error"] as? ConfigNode.ObjectNode)
            assertNotNull(
                preInitErr,
                "Pre-initialize hover must return error -32002, got ${frames[0]}",
            )
            assertEquals(-32002L, (preInitErr.entries["code"] as ConfigNode.IntNode).value)

            val nonObjErr = (frames[2].entries["error"] as ConfigNode.ObjectNode)
            assertEquals(
                -32600L,
                (nonObjErr.entries["code"] as ConfigNode.IntNode).value,
                "Non-object JSON must be -32600",
            )

            val secondShutdownErr = (frames[4].entries["error"] as? ConfigNode.ObjectNode)
            assertNotNull(secondShutdownErr, "Second shutdown must return -32600, got ${frames[4]}")
            assertEquals(-32600L, (secondShutdownErr.entries["code"] as ConfigNode.IntNode).value)

            // 2. Malformed Content-Length must NOT crash serve() with an uncaught exception.
            val badHeader =
                "Content-Length: notanumber\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
            val outBad = ByteArrayOutputStream()
            val badRc =
                CrowLspServer(defaultWorkspaceDir = dir).use {
                    it.serve(ByteArrayInputStream(badHeader), outBad)
                }
            assertEquals(1, badRc)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mcpRejectsWrongTypedArgumentsInsteadOfFallingBackToDefaults() {
        val dir = Files.createTempDirectory("crow-mcp-types-").toFile()
        try {
            val mcp = CrowMcpServer(defaultProjectDir = dir)
            fun call(tool: String, arguments: String): String =
                mcp.handleMessage(
                    """{"jsonrpc":"2.0","id":1,"method":"tools/call",""" +
                        """"params":{"name":"$tool","arguments":$arguments}}"""
                )!!
            // `port` is read only by the tools that reach the app, so the reported problem on
            // crow_build is `release`.
            for ((tool, arguments, field) in
                listOf(
                    Triple("crow_build", """{"release":"true","port":"x"}""", "release"),
                    Triple("crow_trace", """{"durationMs":"5000"}""", "durationMs"),
                    Triple("crow_screenshot", """{"out":123}""", "out"),
                    Triple("crow_hot_reload", """{"files":"App.kt"}""", "files"),
                    Triple("crow_hot_reload", """{"files":[42]}""", "files"),
                    Triple("crow_act", """{"action":"type","append":"yes"}""", "append"),
                    Triple("crow_act", """{"action":"scroll","dy":"down"}""", "dy"),
                )) {
                val reply = call(tool, arguments)
                assertTrue("-32602" in reply, "$tool $arguments: $reply")
                assertTrue("Invalid '$field' argument" in reply, "$tool $arguments: $reply")
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mcpOffersItsNewestVersionToUnknownClientsAndAnswersBatches() {
        val dir = Files.createTempDirectory("crow-mcp-version-").toFile()
        try {
            val mcp = CrowMcpServer(defaultProjectDir = dir)
            // An unknown (newer) client version gets the newest one Crow implements.
            val init =
                mcp.handleMessage(
                    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":""" +
                        """{"protocolVersion":"2099-01-01","capabilities":{}}}"""
                )!!
            val result =
                (JsoncParser.parse(init, "<init>") as ConfigNode.ObjectNode).entries["result"]
                    as ConfigNode.ObjectNode
            assertEquals(
                CrowMcpServer.SUPPORTED_PROTOCOL_VERSIONS.max(),
                (result.entries["protocolVersion"] as ConfigNode.StringNode).value,
            )

            // 2025-03-26 (still negotiated) allows batches: two answers, none for the notification.
            val batch =
                mcp.handleMessage(
                    """[{"jsonrpc":"2.0","id":2,"method":"ping"},""" +
                        """{"jsonrpc":"2.0","method":"notifications/initialized"},""" +
                        """{"jsonrpc":"2.0","id":3,"method":"ping"}]"""
                )!!
            val replies = (JsoncParser.parse(batch, "<batch>") as ConfigNode.ArrayNode).elements
            assertEquals(
                listOf(2L, 3L),
                replies.map {
                    ((it as ConfigNode.ObjectNode).entries["id"] as ConfigNode.IntNode).value
                },
            )
            assertEquals(
                null,
                mcp.handleMessage("""[{"jsonrpc":"2.0","method":"notifications/initialized"}]"""),
            )
            assertTrue("-32600" in mcp.handleMessage("[]").orEmpty())
            // No method makes it no notification: `{}` and `[{}]` are answered as invalid.
            assertTrue("-32600" in mcp.handleMessage("{}").orEmpty())
            assertTrue("-32600" in mcp.handleMessage("[{}]").orEmpty())
            val tooMany = List(65) { """{"jsonrpc":"2.0","id":$it,"method":"ping"}""" }
            assertTrue(
                "batch over 64" in mcp.handleMessage(tooMany.joinToString(",", "[", "]")).orEmpty()
            )
            val atTheCap = mcp.handleMessage(tooMany.drop(1).joinToString(",", "[", "]"))!!
            assertEquals(
                64,
                (JsoncParser.parse(atTheCap, "<batch>") as ConfigNode.ArrayNode).elements.size,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aNegativeContentLengthOrAHeaderFloodEndsTheSessionInsteadOfDesynchronizing() {
        val dir = Files.createTempDirectory("crow-lsp-framing-").toFile()
        try {
            val initialize =
                lspFrame(
                    obj(
                        "jsonrpc" to ConfigNode.StringNode("2.0"),
                        "id" to ConfigNode.IntNode(1L),
                        "method" to ConfigNode.StringNode("initialize"),
                        "params" to obj(),
                    )
                )
            val ascii = { text: String -> text.toByteArray(StandardCharsets.US_ASCII) }
            // A negative length used to be skipped, so the next frame's header was taken as this
            // frame's and the server answered out of step with the client.
            for (prefix in
                listOf(
                    ascii("Content-Length: -5\r\n\r\n"),
                    ascii("X-Junk: a\r\n".repeat(100)),
                    // A frame whose headers end without a length is broken too, not merged into
                    // whatever comes next.
                    ascii("Content-Type: application/vscode-jsonrpc; charset=utf-8\r\n\r\n"),
                )) {
                val out = ByteArrayOutputStream()
                val rc =
                    CrowLspServer(defaultWorkspaceDir = dir).use {
                        it.serve(ByteArrayInputStream(prefix + initialize), out)
                    }
                assertEquals(1, rc)
                assertEquals(0, out.size(), "no reply after a broken frame: $out")
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun anUntitledBufferIsAnalyzedInsteadOfTreatedAsAFilePath() {
        val dir = Files.createTempDirectory("crow-lsp-untitled-").toFile()
        try {
            val broken = "package demo\nval broken: Int = \"text\"\n"
            // A workspace file is already open: its overlay must not take the untitled buffer's
            // place when the server picks which diagnostics belong to the analyzed document.
            val other =
                File(dir, "src/Other.kt").apply {
                    parentFile.mkdirs()
                    writeText("package demo\nval other: Int = 1\n")
                }
            fun open(uri: String, languageId: String, text: String) =
                lspFrame(
                    obj(
                        "jsonrpc" to ConfigNode.StringNode("2.0"),
                        "method" to ConfigNode.StringNode("textDocument/didOpen"),
                        "params" to
                            obj(
                                "textDocument" to
                                    obj(
                                        "uri" to ConfigNode.StringNode(uri),
                                        "languageId" to ConfigNode.StringNode(languageId),
                                        "version" to ConfigNode.IntNode(1L),
                                        "text" to ConfigNode.StringNode(text),
                                    )
                            ),
                    )
                )
            val input =
                lspRawFrame(
                    """{"jsonrpc":"2.0","id":1,"method":"initialize",""" +
                        """"params":{"rootUri":"${dir.toURI()}"}}"""
                ) +
                    open(other.canonicalFile.toURI().toString(), "kotlin", other.readText()) +
                    open("untitled:Untitled-1", "kotlin", broken) +
                    // A scratch note isn't Kotlin, whatever it contains.
                    open("untitled:Untitled-2", "plaintext", broken) +
                    lspRawFrame("""{"jsonrpc":"2.0","id":2,"method":"shutdown"}""") +
                    lspRawFrame("""{"jsonrpc":"2.0","method":"exit"}""")
            val out = ByteArrayOutputStream()
            val rc =
                CrowLspServer(defaultWorkspaceDir = dir, asyncDiagnostics = false).use {
                    it.serve(ByteArrayInputStream(input), out)
                }
            assertEquals(0, rc)
            val diagnosticsByUri =
                parseLspFrames(out.toByteArray())
                    .filter {
                        (it.entries["method"] as? ConfigNode.StringNode)?.value ==
                            "textDocument/publishDiagnostics"
                    }
                    .associate {
                        val params = it.entries["params"] as ConfigNode.ObjectNode
                        (params.entries["uri"] as ConfigNode.StringNode).value to
                            (params.entries["diagnostics"] as ConfigNode.ArrayNode).elements
                    }
            assertTrue(
                diagnosticsByUri["untitled:Untitled-1"].orEmpty().isNotEmpty(),
                "the type error in the untitled Kotlin buffer is reported: $diagnosticsByUri",
            )
            assertEquals(emptyList(), diagnosticsByUri["untitled:Untitled-2"])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aSlowAnalysisOfAClosedDocumentDoesNotPublishOverItsReopenedText() {
        val dir = Files.createTempDirectory("crow-lsp-race-").toFile()
        try {
            File(dir, "crow.jsonc")
                .writeText(
                    """{"name": "race", "package": "com.example.race", "targets": ["android"]}"""
                )
            val file = File(dir, "src/App.kt").apply { parentFile.mkdirs() }
            val uri = file.canonicalFile.toURI().toString()
            val broken = "package com.example.race\nfun v(): Int = \"oops\"\n"
            val clean = "package com.example.race\nfun v(): Int = 1\n"
            fun open(text: String) =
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
                                        "text" to ConfigNode.StringNode(text),
                                    )
                            ),
                    )
                )
            val close =
                lspRawFrame(
                    """{"jsonrpc":"2.0","method":"textDocument/didClose",""" +
                        """"params":{"textDocument":{"uri":"$uri"}}}"""
                )
            // The first analysis stalls in dependency resolution until the editor has closed the
            // file and reopened it, at the same version, with the error fixed.
            val analyzing = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val server =
                CrowLspServer(defaultWorkspaceDir = dir, asyncDiagnostics = true).apply {
                    dependencyResolver = { _, _, _ ->
                        analyzing.countDown()
                        release.await(30, java.util.concurrent.TimeUnit.SECONDS)
                        emptyList()
                    }
                }
            val pipedIn = PipedInputStream()
            val clientOut = PipedOutputStream(pipedIn)
            val serverOut = ByteArrayOutputStream()
            val serverThread =
                Thread { server.use { it.serve(pipedIn, serverOut) } }
                    .apply {
                        isDaemon = true
                        start()
                    }
            fun published(): List<List<ConfigNode>> =
                parseLspFrames(synchronized(serverOut) { serverOut.toByteArray() })
                    .filter {
                        (it.entries["method"] as? ConfigNode.StringNode)?.value ==
                            "textDocument/publishDiagnostics"
                    }
                    .map {
                        ((it.entries["params"] as ConfigNode.ObjectNode).entries["diagnostics"]
                                as ConfigNode.ArrayNode)
                            .elements
                    }
            fun awaitPublished(count: Int) {
                val deadline = System.currentTimeMillis() + 60_000L
                while (published().size < count && System.currentTimeMillis() < deadline) {
                    Thread.sleep(50)
                }
            }

            clientOut.write(
                lspRawFrame(
                    """{"jsonrpc":"2.0","id":1,"method":"initialize",""" +
                        """"params":{"rootUri":"${dir.toURI()}"}}"""
                )
            )
            clientOut.write(open(broken))
            clientOut.flush()
            assertTrue(analyzing.await(30, java.util.concurrent.TimeUnit.SECONDS))
            clientOut.write(close)
            clientOut.write(open(clean))
            clientOut.flush()
            awaitPublished(1) // the close clears the file's diagnostics
            release.countDown()
            awaitPublished(2) // the reopened text's own analysis
            clientOut.close()
            serverThread.join(10_000L)

            val publishes = published()
            assertEquals(2, publishes.size, "close + reopen analysis: $publishes")
            assertTrue(publishes.all { it.isEmpty() }, "the fixed file shows no error: $publishes")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun ds22AsyncDiagnosticsPublishesForMultipleConcurrentlyOpenedDocuments() {
        val dir = Files.createTempDirectory("crow-lsp-ds22-").toFile()
        try {
            val src = File(dir, "src").apply { mkdirs() }
            val fileA = File(src, "A.kt").apply { writeText("package demo\nfun a() = 1\n") }
            val fileB = File(src, "B.kt").apply { writeText("package demo\nfun b() = 2\n") }
            val uriA = fileA.canonicalFile.toURI().toString()
            val uriB = fileB.canonicalFile.toURI().toString()

            val pipedIn = PipedInputStream()
            val clientOut = PipedOutputStream(pipedIn)
            val serverOut = ByteArrayOutputStream()

            val serverThread = Thread {
                CrowLspServer(defaultWorkspaceDir = dir, asyncDiagnostics = true).use { srv ->
                    srv.serve(pipedIn, serverOut)
                }
            }
                .apply {
                    isDaemon = true
                    start()
                }

            clientOut.write(
                lspFrame(
                    obj(
                        "id" to ConfigNode.IntNode(1),
                        "jsonrpc" to ConfigNode.StringNode("2.0"),
                        "method" to ConfigNode.StringNode("initialize"),
                        "params" to obj("rootUri" to ConfigNode.StringNode(dir.toURI().toString())),
                    )
                )
            )
            clientOut.write(
                lspFrame(
                    obj(
                        "jsonrpc" to ConfigNode.StringNode("2.0"),
                        "method" to ConfigNode.StringNode("textDocument/didOpen"),
                        "params" to
                            obj(
                                "textDocument" to
                                    obj(
                                        "uri" to ConfigNode.StringNode(uriA),
                                        "version" to ConfigNode.IntNode(1),
                                        "text" to
                                            ConfigNode.StringNode("package demo\nfun a() = 1\n"),
                                    )
                            ),
                    )
                )
            )
            clientOut.write(
                lspFrame(
                    obj(
                        "jsonrpc" to ConfigNode.StringNode("2.0"),
                        "method" to ConfigNode.StringNode("textDocument/didOpen"),
                        "params" to
                            obj(
                                "textDocument" to
                                    obj(
                                        "uri" to ConfigNode.StringNode(uriB),
                                        "version" to ConfigNode.IntNode(1),
                                        "text" to
                                            ConfigNode.StringNode("package demo\nfun b() = 2\n"),
                                    )
                            ),
                    )
                )
            )
            clientOut.flush()

            // Wait up to 10s for BOTH publishDiagnostics notifications.
            val deadline = System.currentTimeMillis() + 10_000L
            var urisSeen = emptySet<String>()
            while (System.currentTimeMillis() < deadline) {
                val snap = synchronized(serverOut) { serverOut.toByteArray() }
                val frames = runCatching { parseLspFrames(snap) }.getOrDefault(emptyList())
                urisSeen =
                    frames
                        .filter {
                            (it.entries["method"] as? ConfigNode.StringNode)?.value ==
                                "textDocument/publishDiagnostics"
                        }
                        .mapNotNull {
                            ((it.entries["params"] as? ConfigNode.ObjectNode)?.entries?.get("uri")
                                    as? ConfigNode.StringNode)
                                ?.value
                        }
                        .toSet()
                if (uriA in urisSeen && uriB in urisSeen) break
                Thread.sleep(50)
            }

            clientOut.write(
                lspFrame(
                    obj(
                        "id" to ConfigNode.IntNode(2),
                        "jsonrpc" to ConfigNode.StringNode("2.0"),
                        "method" to ConfigNode.StringNode("shutdown"),
                    )
                )
            )
            clientOut.write(
                lspFrame(
                    obj(
                        "jsonrpc" to ConfigNode.StringNode("2.0"),
                        "method" to ConfigNode.StringNode("exit"),
                    )
                )
            )
            clientOut.flush()
            clientOut.close()
            serverThread.join(5_000)

            assertTrue(
                uriA in urisSeen,
                "Diagnostics for A.kt were dropped when B.kt opened concurrently; saw: $urisSeen",
            )
            assertTrue(uriB in urisSeen, "Diagnostics for B.kt missing; saw: $urisSeen")
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * `crow new --routes` puts pages in `src/main/kotlin/<package>/routes`; the LSP must look
     * there, as the build does.
     */
    @Test
    fun routeCompletionFindsPagesWhereCrowNewPutsThem() {
        val projDir = Files.createTempDirectory("crow-lsp-pkg-routes-").toFile()
        try {
            File(projDir, "crow.jsonc")
                .writeText(
                    """{ "name": "hello", "package": "com.example.hello", "targets": ["android"], "routes": { "enabled": true } }"""
                )
            File(projDir, "src/main/kotlin/com/example/hello/routes")
                .apply { mkdirs() }
                .resolve("settings.kt")
                .writeText("package com.example.hello.routes\n\n@Page @Ui fun SettingsPage() {}\n")
            val homeFile =
                File(projDir, "src/main/kotlin/com/example/hello/Home.kt").apply {
                    writeText("fun Home() { Link(\"\n")
                }
            val uri = homeFile.canonicalFile.toURI().toString()
            val input =
                ByteArrayOutputStream()
                    .apply {
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(1),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("initialize"),
                                    "params" to
                                        obj(
                                            "rootUri" to
                                                ConfigNode.StringNode(projDir.toURI().toString())
                                        ),
                                )
                            )
                        )
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(2),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/completion"),
                                    "params" to
                                        obj(
                                            "position" to
                                                obj(
                                                    "line" to ConfigNode.IntNode(0),
                                                    "character" to ConfigNode.IntNode(19),
                                                ),
                                            "textDocument" to
                                                obj("uri" to ConfigNode.StringNode(uri)),
                                        ),
                                )
                            )
                        )
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(3),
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
            CrowLspServer(defaultWorkspaceDir = projDir).use {
                it.serve(ByteArrayInputStream(input), out)
            }
            val routeResp =
                parseLspFrames(out.toByteArray()).first {
                    (it.entries["id"] as? ConfigNode.IntNode)?.value == 2L
                }
            val labels =
                ((routeResp.entries["result"] as ConfigNode.ObjectNode).entries["items"]
                        as ConfigNode.ArrayNode)
                    .elements
                    .map {
                        ((it as ConfigNode.ObjectNode).entries["label"] as ConfigNode.StringNode)
                            .value
                    }
            assertTrue(
                "/settings" in labels,
                "route completion must list the package's routes; got $labels",
            )
        } finally {
            projDir.deleteRecursively()
        }
    }

    @Test
    fun ds08AndDs21LspConfinesRoutesDirToProjectAndSurvivesSymlinkCycle() {
        val base = Files.createTempDirectory("crow-lsp-ds08-").toFile()
        val projDir = File(base, "proj").apply { mkdirs() }
        val outsideRoutes = File(base, "outside-routes").apply { mkdirs() }
        try {
            File(outsideRoutes, "secret.kt").writeText("fun SecretPage() {}\n")
            File(projDir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "escape-demo",
                      "package": "com.example.escape",
                      "targets": ["android"],
                      "routes": { "enabled": true, "dir": "../outside-routes" }
                    }
                    """
                        .trimIndent()
                )
            val srcDir = File(projDir, "src").apply { mkdirs() }
            if (!System.getProperty("os.name").orEmpty().lowercase().contains("win")) {
                Files.createSymbolicLink(File(srcDir, "cycle").toPath(), srcDir.toPath())
            }
            val homeFile =
                File(srcDir, "Home.kt").apply {
                    writeText("fun Home() { Link(\"\n")
                }
            val uri = homeFile.canonicalFile.toURI().toString()

            val input =
                ByteArrayOutputStream()
                    .apply {
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(1),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("initialize"),
                                    "params" to
                                        obj(
                                            "rootUri" to
                                                ConfigNode.StringNode(projDir.toURI().toString())
                                        ),
                                )
                            )
                        )
                        // Route completion inside Link(" must NOT discover
                        // ../outside-routes/secret.kt
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(2),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/completion"),
                                    "params" to
                                        obj(
                                            "position" to
                                                obj(
                                                    "line" to ConfigNode.IntNode(0),
                                                    "character" to ConfigNode.IntNode(19),
                                                ),
                                            "textDocument" to
                                                obj("uri" to ConfigNode.StringNode(uri)),
                                        ),
                                )
                            )
                        )
                        // Workspace symbol completion must also survive symlink cycle without
                        // hanging/crashing
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(3),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("textDocument/completion"),
                                    "params" to
                                        obj(
                                            "position" to
                                                obj(
                                                    "line" to ConfigNode.IntNode(0),
                                                    "character" to ConfigNode.IntNode(2),
                                                ),
                                            "textDocument" to
                                                obj("uri" to ConfigNode.StringNode(uri)),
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
            CrowLspServer(defaultWorkspaceDir = projDir).use {
                it.serve(ByteArrayInputStream(input), out)
            }
            val frames = parseLspFrames(out.toByteArray())
            val routeResp = frames.first { (it.entries["id"] as? ConfigNode.IntNode)?.value == 2L }
            val labels =
                ((routeResp.entries["result"] as ConfigNode.ObjectNode).entries["items"]
                        as ConfigNode.ArrayNode)
                    .elements
                    .map {
                        ((it as ConfigNode.ObjectNode).entries["label"] as ConfigNode.StringNode)
                            .value
                    }
            assertFalse(
                "/secret" in labels,
                "LSP must not traverse routes.dir outside projectRoot; got $labels",
            )
            // Verify workspace symbol completion (id=3) also succeeded cleanly over the symlink
            // cycle (lsp-mcp #16).
            val symResp = frames.first { (it.entries["id"] as? ConfigNode.IntNode)?.value == 3L }
            assertNull(symResp.entries["error"], "Symlink cycle completion must not error: $symResp")
            val symResult = symResp.entries["result"] as? ConfigNode.ObjectNode
            assertNotNull(symResult, "Expected completion result for id=3: $symResp")
            val symItems = symResult.entries["items"] as? ConfigNode.ArrayNode
            assertNotNull(symItems, "Expected completion items array for id=3: $symResp")
            assertTrue(symItems.elements.isNotEmpty(), "Expected non-empty completions for id=3")
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun ds06Ds07Ds09Ds26McpValidationBoundsAndEventOpcodeCheck() {
        val dir = Files.createTempDirectory("crow-mcp-audit-").toFile()
        val mockSock = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val mockThread = Thread {
            runCatching {
                mockSock.accept().use { s ->
                    val inp = DataInputStream(s.getInputStream())
                    val out = DataOutputStream(s.getOutputStream())
                    inp.readInt() // CMD_INSPECT_TREE
                    val flen = inp.readInt()
                    if (flen > 0) inp.readFully(ByteArray(flen))
                    // Send WRONG event opcode with a huge claimed length (30 MiB) then close
                    // without sending body!
                    out.writeInt(999999)
                    out.writeInt(30 * 1024 * 1024)
                    out.flush()
                }
            }
        }
            .apply {
                isDaemon = true
                start()
            }

        try {
            fun assertRpcErrorCode(expectedCode: Long, raw: String?) {
                val resp = assertNotNull(raw, "Expected JSON-RPC error response")
                val errObj =
                    assertNotNull(
                        JsoncParser.parseObject(resp).entries["error"] as? ConfigNode.ObjectNode,
                        "Expected 'error' object in $resp",
                    )
                assertEquals(
                    expectedCode,
                    (errObj.entries["code"] as? ConfigNode.IntNode)?.value,
                    "Unexpected error code in $resp",
                )
            }

            CrowMcpServer(defaultProjectDir = dir, defaultPort = mockSock.localPort).use { mcp ->
                // DS-26: non-object params -> -32602
                assertRpcErrorCode(
                    -32602L,
                    mcp.handleMessage(
                        """{"jsonrpc":"2.0","id":1,"method":"ping","params":[1,2]}"""
                    ),
                )

                // DS-26: non-object arguments -> -32602
                assertRpcErrorCode(
                    -32602L,
                    mcp.handleMessage(
                        """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"crow_diagnostics","arguments":"bad"}}"""
                    ),
                )

                // DS-26: crow_act missing required 'action' -> -32602
                assertRpcErrorCode(
                    -32602L,
                    mcp.handleMessage(
                        """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"crow_act","arguments":{}}}"""
                    ),
                )

                // DS-07: out-of-range / overflowing port -> -32602
                assertRpcErrorCode(
                    -32602L,
                    mcp.handleMessage(
                        """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"crow_snapshot","arguments":{"port":4294987172}}}"""
                    ),
                )

                // DS-09: wrong LiveProtocol opcode must fail with 'Unexpected LiveProtocol event'
                // BEFORE reading 30 MiB!
                val wrongEvt =
                    assertNotNull(
                        mcp.handleMessage(
                            """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"crow_snapshot","arguments":{}}}"""
                        )
                    )
                assertTrue(
                    "Unexpected LiveProtocol event" in wrongEvt,
                    "Expected opcode check before body read/alloc; got: $wrongEvt",
                )

                // DS-06 + lsp-mcp #16: oversized line (>16 MiB) in serve() must be rejected cleanly
                // with -32600 AND the stream must recover to answer subsequent valid messages.
                val oversizedThenPing =
                    "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"ping\",\"x\":\"" +
                        "a".repeat(16 * 1024 * 1024 + 64) +
                        "\"}\n" +
                        "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ping\",\"params\":{}}\n"
                val outWriter = StringWriter()
                mcp.serve(StringReader(oversizedThenPing), outWriter)
                val outLines = outWriter.toString().lines().filter { it.isNotBlank() }
                assertEquals(2, outLines.size, "Expected error + recovered ping: $outLines")
                assertRpcErrorCode(-32600L, outLines[0])
                assertTrue("too large" in outLines[0].lowercase(), outLines[0])
                val pingReply = JsoncParser.parseObject(outLines[1])
                assertEquals(7L, (pingReply.entries["id"] as? ConfigNode.IntNode)?.value)
                assertNull(pingReply.entries["error"], "Ping after oversized line must succeed")
                assertNotNull(pingReply.entries["result"])
            }
        } finally {
            runCatching { mockSock.close() }
            mockThread.join(2_000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun ds32LspCachesAnalysisClasspathAcrossDidChangeAndInvalidatesOnManifestOrLockChange() {
        val dir = Files.createTempDirectory("crow-lsp-ds32-").toFile()
        try {
            val manifestFile =
                File(dir, "crow.jsonc").apply {
                    writeText(
                        """
                        {
                          "name": "lsp-cache-demo",
                          "package": "com.example.cache",
                          "targets": ["android"]
                        }
                        """
                            .trimIndent()
                    )
                }
            val srcFile =
                File(dir, "src/App.kt").apply {
                    parentFile.mkdirs()
                    writeText("package com.example.cache\nfun v(): Int = 1\n")
                }
            val uri = srcFile.canonicalFile.toURI().toString()
            val resolveCalls = java.util.concurrent.atomic.AtomicInteger(0)

            val server =
                CrowLspServer(defaultWorkspaceDir = dir, asyncDiagnostics = false).apply {
                    dependencyResolver = { _, _, _ ->
                        resolveCalls.incrementAndGet()
                        emptyList()
                    }
                }

            // Session 1: initialize + didOpen + 3 repeated didChange edits -> resolver called ONLY
            // ONCE!
            val session1 =
                ByteArrayOutputStream()
                    .apply {
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(1),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("initialize"),
                                    "params" to
                                        obj(
                                            "rootUri" to
                                                ConfigNode.StringNode(dir.toURI().toString())
                                        ),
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
                                                    "text" to
                                                        ConfigNode.StringNode(
                                                            "package com.example.cache\nfun v(): Int = 1\n"
                                                        ),
                                                )
                                        ),
                                )
                            )
                        )
                        for (ver in 2..4) {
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
                                                        "version" to
                                                            ConfigNode.IntNode(ver.toLong()),
                                                    ),
                                                "contentChanges" to
                                                    ConfigNode.ArrayNode(
                                                        listOf(
                                                            obj(
                                                                "text" to
                                                                    ConfigNode.StringNode(
                                                                        "package com.example.cache\nfun v(): Int = $ver\n"
                                                                    )
                                                            )
                                                        )
                                                    ),
                                            ),
                                    )
                                )
                            )
                        }
                    }
                    .toByteArray()
            server.serve(ByteArrayInputStream(session1), ByteArrayOutputStream())
            assertEquals(
                1,
                resolveCalls.get(),
                "Repeated didChange edits with unchanged manifest/lock must hit classpath cache",
            )

            // Mutate crow.jsonc -> cache MUST invalidate on next didChange, then cache again on
            // following edit.
            manifestFile.writeText(
                """
                {
                  "name": "lsp-cache-demo",
                  "version": "1.0.1",
                  "package": "com.example.cache",
                  "targets": ["android"]
                }
                """
                    .trimIndent()
            )
            val session2 =
                ByteArrayOutputStream()
                    .apply {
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
                                                    "version" to ConfigNode.IntNode(5),
                                                ),
                                            "contentChanges" to
                                                ConfigNode.ArrayNode(
                                                    listOf(
                                                        obj(
                                                            "text" to
                                                                ConfigNode.StringNode(
                                                                    "package com.example.cache\nfun v(): Int = 5\n"
                                                                )
                                                        )
                                                    )
                                                ),
                                        ),
                                )
                            )
                        )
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
                                                    "version" to ConfigNode.IntNode(6),
                                                ),
                                            "contentChanges" to
                                                ConfigNode.ArrayNode(
                                                    listOf(
                                                        obj(
                                                            "text" to
                                                                ConfigNode.StringNode(
                                                                    "package com.example.cache\nfun v(): Int = 6\n"
                                                                )
                                                        )
                                                    )
                                                ),
                                        ),
                                )
                            )
                        )
                    }
                    .toByteArray()
            server.serve(ByteArrayInputStream(session2), ByteArrayOutputStream())
            assertEquals(
                2,
                resolveCalls.get(),
                "Changing crow.jsonc must invalidate classpath cache exactly once",
            )

            // Create/modify crow.lock -> cache MUST invalidate on next didChange.
            File(dir, "crow.lock")
                .writeText(
                    """{"lockVersion":1,"manifestHash":"abc","repositories":[],"artifacts":{}}"""
                )
            val session3 =
                ByteArrayOutputStream()
                    .apply {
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
                                                    "version" to ConfigNode.IntNode(7),
                                                ),
                                            "contentChanges" to
                                                ConfigNode.ArrayNode(
                                                    listOf(
                                                        obj(
                                                            "text" to
                                                                ConfigNode.StringNode(
                                                                    "package com.example.cache\nfun v(): Int = 7\n"
                                                                )
                                                        )
                                                    )
                                                ),
                                        ),
                                )
                            )
                        )
                    }
                    .toByteArray()
            server.serve(ByteArrayInputStream(session3), ByteArrayOutputStream())
            assertEquals(
                3,
                resolveCalls.get(),
                "Changing crow.lock must invalidate classpath cache",
            )

            // Switch to crow.toml and edit it -> cache MUST invalidate on crow.toml changes too.
            manifestFile.delete()
            val tomlFile =
                File(dir, "crow.toml").apply {
                    writeText(
                        "name = \"lsp-cache-demo\"\npackage = \"com.example.cache\"\ntargets = [\"android\"]\n"
                    )
                }
            val session4 =
                ByteArrayOutputStream()
                    .apply {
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
                                                    "version" to ConfigNode.IntNode(8),
                                                ),
                                            "contentChanges" to
                                                ConfigNode.ArrayNode(
                                                    listOf(
                                                        obj(
                                                            "text" to
                                                                ConfigNode.StringNode(
                                                                    "package com.example.cache\nfun v(): Int = 8\n"
                                                                )
                                                        )
                                                    )
                                                ),
                                        ),
                                )
                            )
                        )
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
                                                    "version" to ConfigNode.IntNode(9),
                                                ),
                                            "contentChanges" to
                                                ConfigNode.ArrayNode(
                                                    listOf(
                                                        obj(
                                                            "text" to
                                                                ConfigNode.StringNode(
                                                                    "package com.example.cache\nfun v(): Int = 9\n"
                                                                )
                                                        )
                                                    )
                                                ),
                                        ),
                                )
                            )
                        )
                    }
                    .toByteArray()
            server.serve(ByteArrayInputStream(session4), ByteArrayOutputStream())
            assertEquals(
                4,
                resolveCalls.get(),
                "Adding crow.toml must invalidate classpath cache once and stay cached across edits",
            )

            tomlFile.writeText(
                "name = \"lsp-cache-demo\"\nversion = \"1.0.2\"\npackage = \"com.example.cache\"\ntargets = [\"android\"]\n"
            )
            val session5 =
                ByteArrayOutputStream()
                    .apply {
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
                                                    "version" to ConfigNode.IntNode(10),
                                                ),
                                            "contentChanges" to
                                                ConfigNode.ArrayNode(
                                                    listOf(
                                                        obj(
                                                            "text" to
                                                                ConfigNode.StringNode(
                                                                    "package com.example.cache\nfun v(): Int = 10\n"
                                                                )
                                                        )
                                                    )
                                                ),
                                        ),
                                )
                            )
                        )
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(9),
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
            server.use { it.serve(ByteArrayInputStream(session5), ByteArrayOutputStream()) }
            assertEquals(5, resolveCalls.get(), "Editing crow.toml must invalidate classpath cache")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun ds32LspRetriesAFailedClasspathResolutionOnTheNextEditInsteadOfCachingIt() {
        val dir = Files.createTempDirectory("crow-lsp-ds32-retry-").toFile()
        try {
            File(dir, "crow.jsonc")
                .writeText(
                    """{ "name": "lsp-retry-demo", "package": "com.example.retry", "targets": ["android"] }"""
                )
            val srcFile =
                File(dir, "src/App.kt").apply {
                    parentFile.mkdirs()
                    writeText("package com.example.retry\nfun v(): Int = 1\n")
                }
            val uri = srcFile.canonicalFile.toURI().toString()
            val calls = java.util.concurrent.atomic.AtomicInteger(0)
            val server =
                CrowLspServer(defaultWorkspaceDir = dir, asyncDiagnostics = false).apply {
                    // The first two resolutions fail (offline); later ones succeed.
                    dependencyResolver = { _, _, _ ->
                        if (calls.incrementAndGet() <= 2) throw java.io.IOException("offline")
                        emptyList()
                    }
                }
            fun change(ver: Int) =
                lspFrame(
                    obj(
                        "jsonrpc" to ConfigNode.StringNode("2.0"),
                        "method" to ConfigNode.StringNode("textDocument/didChange"),
                        "params" to
                            obj(
                                "textDocument" to
                                    obj(
                                        "uri" to ConfigNode.StringNode(uri),
                                        "version" to ConfigNode.IntNode(ver.toLong()),
                                    ),
                                "contentChanges" to
                                    ConfigNode.ArrayNode(
                                        listOf(
                                            obj(
                                                "text" to
                                                    ConfigNode.StringNode(
                                                        "package com.example.retry\nfun v(): Int = $ver\n"
                                                    )
                                            )
                                        )
                                    ),
                            ),
                    )
                )
            val session =
                ByteArrayOutputStream()
                    .apply {
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(1),
                                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                                    "method" to ConfigNode.StringNode("initialize"),
                                    "params" to
                                        obj(
                                            "rootUri" to
                                                ConfigNode.StringNode(dir.toURI().toString())
                                        ),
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
                                                    "text" to
                                                        ConfigNode.StringNode(
                                                            "package com.example.retry\nfun v(): Int = 1\n"
                                                        ),
                                                )
                                        ),
                                )
                            )
                        )
                        for (ver in 2..5) write(change(ver))
                        write(
                            lspFrame(
                                obj(
                                    "id" to ConfigNode.IntNode(9),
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
            server.use { it.serve(ByteArrayInputStream(session), ByteArrayOutputStream()) }
            // didOpen fails, edit 2 fails, edit 3 succeeds and is cached, edits 4-5 hit the cache.
            assertEquals(
                3,
                calls.get(),
                "A failed resolution must be retried on the next edit, then cached once it succeeds",
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
