package crow.build.daemon

import crow.build.mcp.CrowMcpServer
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CrowDaemonLintTest {

    @Test
    fun projectLintRpcReportsErrorsWarningsAndRespectsStrictMode() {
        val shortBase = File("/tmp/crow-lint-${System.nanoTime() % 1_000_000L}").apply { mkdirs() }
        val projDir = File(shortBase, "app").apply { mkdirs() }
        File(projDir, "crow.jsonc")
            .writeText(
                """
                {
                  "name": "lint-demo",
                  "package": "com.example.lintdemo"
                }
                """
                    .trimIndent()
            )
        val dataDir = File(projDir, "src/main/kotlin/com/example/lintdemo/data").apply { mkdirs() }
        val repoFile = File(dataDir, "BadRepo.kt")
        repoFile.writeText(
            """
            package com.example.lintdemo.data
            import android.content.Context
            class BadRepo
            """
                .trimIndent()
        )

        val server =
            CrowDaemonServer(CrowDaemonConfig(crowHome = shortBase, idleTimeoutMs = 60_000L))
        try {
            val info = server.startAsync()
            CrowDaemonClient.connect(info).use { client ->
                // 1. CL1003 error fails project/lint.
                val badRes =
                    client.callRpc(
                        "project/lint",
                        mapOf(
                            "projectDir" to ConfigNode.StringNode(projDir.absolutePath),
                            "skipCompiler" to ConfigNode.BoolNode(true),
                        ),
                    ) as ConfigNode.ObjectNode
                assertFalse((badRes.entries["ok"] as ConfigNode.BoolNode).value)
                assertEquals(1L, (badRes.entries["errorCount"] as ConfigNode.IntNode).value)
                val findings = (badRes.entries["findings"] as ConfigNode.ArrayNode).elements
                assertEquals(1, findings.size)
                val first = findings.single() as ConfigNode.ObjectNode
                assertEquals("CL1003", (first.entries["rule"] as ConfigNode.StringNode).value)
                assertEquals("error", (first.entries["severity"] as ConfigNode.StringNode).value)

                // 2. Fix CL1003, introduce CL1004 size warning (> maxLines=5).
                repoFile.writeText(
                    buildString {
                        appendLine("package com.example.lintdemo.data")
                        repeat(10) { appendLine("val line$it = $it") }
                    }
                )
                val warnRes =
                    client.callRpc(
                        "project/lint",
                        mapOf(
                            "projectDir" to ConfigNode.StringNode(projDir.absolutePath),
                            "maxLines" to ConfigNode.IntNode(5L),
                            "strict" to ConfigNode.BoolNode(false),
                            "skipCompiler" to ConfigNode.BoolNode(true),
                        ),
                    ) as ConfigNode.ObjectNode
                assertTrue((warnRes.entries["ok"] as ConfigNode.BoolNode).value)
                assertEquals(0L, (warnRes.entries["errorCount"] as ConfigNode.IntNode).value)
                assertEquals(1L, (warnRes.entries["warningCount"] as ConfigNode.IntNode).value)

                // 3. Same warning fails under --strict.
                val strictRes =
                    client.callRpc(
                        "project/lint",
                        mapOf(
                            "projectDir" to ConfigNode.StringNode(projDir.absolutePath),
                            "maxLines" to ConfigNode.IntNode(5L),
                            "strict" to ConfigNode.BoolNode(true),
                            "skipCompiler" to ConfigNode.BoolNode(true),
                        ),
                    ) as ConfigNode.ObjectNode
                assertFalse((strictRes.entries["ok"] as ConfigNode.BoolNode).value)
                assertEquals(1L, (strictRes.entries["warningCount"] as ConfigNode.IntNode).value)
            }
        } finally {
            server.close()
            shortBase.deleteRecursively()
        }
    }

    @Test
    fun mcpDiagnosticsIncludesCrowLinterFindings() {
        val projDir = File("/tmp/crow-mcp-lint-${System.nanoTime() % 1_000_000L}").apply { mkdirs() }
        try {
            File(projDir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "mcp-lint-demo",
                      "package": "com.example.mcplint"
                    }
                    """
                        .trimIndent()
                )
            val uiDir = File(projDir, "src/main/kotlin/com/example/mcplint/home").apply { mkdirs() }
            File(uiDir, "HomeScreen.kt")
                .writeText(
                    """
                    package com.example.mcplint.home
                    import okhttp3.OkHttpClient
                    @Ui fun HomeScreen() {}
                    """
                        .trimIndent()
                )
            CrowMcpServer(defaultProjectDir = projDir).use { mcp ->
                val rawReply =
                    checkNotNull(
                        mcp.handleMessage(
                            """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"crow_diagnostics","arguments":{"projectDir":"${projDir.absolutePath.replace("\\", "\\\\")}"}}}"""
                        )
                    )
                val reply = JsoncParser.parseObject(rawReply, "mcp-reply")
                val result = reply.entries["result"] as ConfigNode.ObjectNode
                val content = (result.entries["content"] as ConfigNode.ArrayNode).elements
                val text =
                    ((content.first() as ConfigNode.ObjectNode).entries["text"] as ConfigNode.StringNode)
                        .value
                val payload = JsoncParser.parseObject(text, "diag-payload")
                val lint = (payload.entries["lint"] as ConfigNode.ArrayNode).elements
                assertEquals(1, lint.size, text)
                val finding = lint.single() as ConfigNode.ObjectNode
                assertEquals("CL1002", (finding.entries["rule"] as ConfigNode.StringNode).value)
            }
        } finally {
            projDir.deleteRecursively()
        }
    }
}
