package crow.build.lsp

import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.toCanonicalJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Verifies live `ManifestValidator` and syntax diagnostics on `crow.jsonc` / `crow.toml` in [CrowLspServer]. */
class LspManifestDiagnosticsTest {

    private fun frame(json: String): ByteArray {
        val body = json.toByteArray(StandardCharsets.UTF_8)
        val header = "Content-Length: ${body.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
        return header + body
    }

    private fun parseFrames(raw: ByteArray): List<ConfigNode.ObjectNode> {
        val text = String(raw, StandardCharsets.UTF_8)
        val out = ArrayList<ConfigNode.ObjectNode>()
        var idx = 0
        while (idx < text.length) {
            val headerEnd = text.indexOf("\r\n\r\n", idx)
            if (headerEnd < 0) break
            val header = text.substring(idx, headerEnd)
            val lenMatch = Regex("""Content-Length:\s*(\d+)""", RegexOption.IGNORE_CASE).find(header)
                ?: break
            val len = lenMatch.groupValues[1].toInt()
            val bodyStart = headerEnd + 4
            // Length is in UTF-8 bytes; slice via byte array for exactness.
            val byteOffset = text.substring(0, bodyStart).toByteArray(StandardCharsets.UTF_8).size
            val bodyStr = String(raw, byteOffset, len, StandardCharsets.UTF_8)
            out += JsoncParser.parseObject(bodyStr, "lsp-out")
            idx = bodyStart + bodyStr.length
        }
        return out
    }

    @Test
    fun publishesLiveManifestDiagnosticsOnOpenChangeAndClearsWhenFixed() {
        val ws = Files.createTempDirectory("crow-lsp-manifest-").toFile()
        try {
            val manifestFile = File(ws, "crow.jsonc")
            val invalidJsonc =
                """
                {
                  "name": "demo-app",
                  "package": "com.example.demo",
                  "defaultFlavor": "missing",
                  "android": {
                    "minSdk": 34,
                    "targetSdk": 30
                  },
                  "flavors": {
                    "BadFlavor": {
                      "applicationIdSuffix": ".bad"
                    }
                  }
                }
                """
                    .trimIndent()
            manifestFile.writeText(invalidJsonc)
            val validJsonc =
                """
                {
                  "name": "demo-app",
                  "package": "com.example.demo",
                  "defaultFlavor": "free",
                  "android": {
                    "minSdk": 26,
                    "targetSdk": 36
                  },
                  "flavors": {
                    "free": {
                      "applicationIdSuffix": ".free"
                    }
                  }
                }
                """
                    .trimIndent()

            val uri = manifestFile.toURI().toString()
            val reqs = ByteArrayOutputStream()
            reqs.write(
                frame(
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "id" to ConfigNode.IntNode(1),
                            "method" to ConfigNode.StringNode("initialize"),
                            "params" to
                                ConfigNode.ObjectNode(
                                    linkedMapOf("rootUri" to ConfigNode.StringNode(ws.toURI().toString()))
                                ),
                        )
                    ).toCanonicalJson()
                )
            )
            reqs.write(
                frame(
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "method" to ConfigNode.StringNode("textDocument/didOpen"),
                            "params" to
                                ConfigNode.ObjectNode(
                                    linkedMapOf(
                                        "textDocument" to
                                            ConfigNode.ObjectNode(
                                                linkedMapOf(
                                                    "uri" to ConfigNode.StringNode(uri),
                                                    "languageId" to ConfigNode.StringNode("jsonc"),
                                                    "version" to ConfigNode.IntNode(1),
                                                    "text" to ConfigNode.StringNode(invalidJsonc),
                                                )
                                            )
                                    )
                                ),
                        )
                    ).toCanonicalJson()
                )
            )
            // Edit to fix all errors.
            reqs.write(
                frame(
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "method" to ConfigNode.StringNode("textDocument/didChange"),
                            "params" to
                                ConfigNode.ObjectNode(
                                    linkedMapOf(
                                        "textDocument" to
                                            ConfigNode.ObjectNode(
                                                linkedMapOf(
                                                    "uri" to ConfigNode.StringNode(uri),
                                                    "version" to ConfigNode.IntNode(2),
                                                )
                                            ),
                                        "contentChanges" to
                                            ConfigNode.ArrayNode(
                                                listOf(
                                                    ConfigNode.ObjectNode(
                                                        linkedMapOf(
                                                            "text" to ConfigNode.StringNode(validJsonc)
                                                        )
                                                    )
                                                )
                                            ),
                                    )
                                ),
                        )
                    ).toCanonicalJson()
                )
            )
            // Edit to introduce a syntax error.
            reqs.write(
                frame(
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "method" to ConfigNode.StringNode("textDocument/didChange"),
                            "params" to
                                ConfigNode.ObjectNode(
                                    linkedMapOf(
                                        "textDocument" to
                                            ConfigNode.ObjectNode(
                                                linkedMapOf(
                                                    "uri" to ConfigNode.StringNode(uri),
                                                    "version" to ConfigNode.IntNode(3),
                                                )
                                            ),
                                        "contentChanges" to
                                            ConfigNode.ArrayNode(
                                                listOf(
                                                    ConfigNode.ObjectNode(
                                                        linkedMapOf(
                                                            "text" to ConfigNode.StringNode("{ bad json")
                                                        )
                                                    )
                                                )
                                            ),
                                    )
                                ),
                        )
                    ).toCanonicalJson()
                )
            )
            reqs.write(
                frame(
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "method" to ConfigNode.StringNode("textDocument/didClose"),
                            "params" to
                                ConfigNode.ObjectNode(
                                    linkedMapOf(
                                        "textDocument" to
                                            ConfigNode.ObjectNode(
                                                linkedMapOf("uri" to ConfigNode.StringNode(uri))
                                            )
                                    )
                                ),
                        )
                    ).toCanonicalJson()
                )
            )
            reqs.write(
                frame("""{"jsonrpc":"2.0","id":2,"method":"shutdown"}""")
            )
            reqs.write(
                frame("""{"jsonrpc":"2.0","method":"exit"}""")
            )

            val out = ByteArrayOutputStream()
            CrowLspServer(defaultWorkspaceDir = ws, asyncDiagnostics = false).use { server ->
                val rc = server.serve(ByteArrayInputStream(reqs.toByteArray()), out)
                assertEquals(0, rc)
            }

            val messages = parseFrames(out.toByteArray())
            val diagNotifs =
                messages.filter {
                    (it.entries["method"] as? ConfigNode.StringNode)?.value ==
                        "textDocument/publishDiagnostics"
                }
            assertEquals(4, diagNotifs.size, messages.toString())

            // 1. didOpen: sdk_order, unknown_flavor, invalid_regex on BadFlavor
            val firstDiags =
                ((diagNotifs[0].entries["params"] as ConfigNode.ObjectNode).entries["diagnostics"]
                        as ConfigNode.ArrayNode)
                    .elements
                    .map { it as ConfigNode.ObjectNode }
            val firstCodes =
                firstDiags.mapNotNull { (it.entries["code"] as? ConfigNode.StringNode)?.value }.toSet()
            assertTrue("sdk_order" in firstCodes, firstDiags.toString())
            assertTrue("unknown_flavor" in firstCodes, firstDiags.toString())
            assertTrue("invalid_regex" in firstCodes, firstDiags.toString())

            // 2. didChange (valid): diagnostics cleared!
            val secondDiags =
                ((diagNotifs[1].entries["params"] as ConfigNode.ObjectNode).entries["diagnostics"]
                        as ConfigNode.ArrayNode)
                    .elements
            assertEquals(emptyList(), secondDiags)

            // 3. didChange (syntax error): manifest_syntax reported!
            val thirdDiags =
                ((diagNotifs[2].entries["params"] as ConfigNode.ObjectNode).entries["diagnostics"]
                        as ConfigNode.ArrayNode)
                    .elements
                    .map { it as ConfigNode.ObjectNode }
            assertEquals(1, thirdDiags.size)
            assertEquals(
                "manifest_syntax",
                (thirdDiags.single().entries["code"] as ConfigNode.StringNode).value,
            )

            // 4. didClose: diagnostics cleared!
            val fourthDiags =
                ((diagNotifs[3].entries["params"] as ConfigNode.ObjectNode).entries["diagnostics"]
                        as ConfigNode.ArrayNode)
                    .elements
            assertEquals(emptyList(), fourthDiags)
        } finally {
            ws.deleteRecursively()
        }
    }

    @Test
    fun publishesManifestWarningsWithLspWarningSeverity() {
        val ws = Files.createTempDirectory("crow-lsp-warn-").toFile()
        try {
            val manifestFile = File(ws, "crow.jsonc")
            val warnJsonc =
                """
                {
                  "name": "warn-app",
                  "package": "com.example.warnapp",
                  "flavors": {
                    "free": { "applicationIdSuffix": ".free" },
                    "pro": {
                      "applicationIdSuffix": ".pro",
                      "config": { "PRO_ONLY_KEY": "x" }
                    }
                  }
                }
                """
                    .trimIndent()
            manifestFile.writeText(warnJsonc)
            val uri = manifestFile.toURI().toString()
            val reqs = ByteArrayOutputStream()
            reqs.write(
                frame(
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "id" to ConfigNode.IntNode(1),
                            "method" to ConfigNode.StringNode("initialize"),
                            "params" to
                                ConfigNode.ObjectNode(
                                    linkedMapOf("rootUri" to ConfigNode.StringNode(ws.toURI().toString()))
                                ),
                        )
                    ).toCanonicalJson()
                )
            )
            reqs.write(
                frame(
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "jsonrpc" to ConfigNode.StringNode("2.0"),
                            "method" to ConfigNode.StringNode("textDocument/didOpen"),
                            "params" to
                                ConfigNode.ObjectNode(
                                    linkedMapOf(
                                        "textDocument" to
                                            ConfigNode.ObjectNode(
                                                linkedMapOf(
                                                    "uri" to ConfigNode.StringNode(uri),
                                                    "languageId" to ConfigNode.StringNode("jsonc"),
                                                    "version" to ConfigNode.IntNode(1),
                                                    "text" to ConfigNode.StringNode(warnJsonc),
                                                )
                                            )
                                    )
                                ),
                        )
                    ).toCanonicalJson()
                )
            )
            reqs.write(frame("""{"jsonrpc":"2.0","id":2,"method":"shutdown"}"""))
            reqs.write(frame("""{"jsonrpc":"2.0","method":"exit"}"""))

            val out = ByteArrayOutputStream()
            CrowLspServer(defaultWorkspaceDir = ws, asyncDiagnostics = false).use { server ->
                assertEquals(0, server.serve(ByteArrayInputStream(reqs.toByteArray()), out))
            }
            val messages = parseFrames(out.toByteArray())
            val diagNotif =
                messages.first {
                    (it.entries["method"] as? ConfigNode.StringNode)?.value ==
                        "textDocument/publishDiagnostics"
                }
            val diags =
                ((diagNotif.entries["params"] as ConfigNode.ObjectNode).entries["diagnostics"]
                        as ConfigNode.ArrayNode)
                    .elements
                    .map { it as ConfigNode.ObjectNode }
            val partialWarn =
                diags.first { (it.entries["code"] as? ConfigNode.StringNode)?.value == "partial_flavor_config" }
            assertEquals(2L, (partialWarn.entries["severity"] as ConfigNode.IntNode).value, partialWarn.toString())
        } finally {
            ws.deleteRecursively()
        }
    }
}
