package crow.build.lsp

import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.toCanonicalJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `crow lsp` trusts only the workspace the editor opened (lsp-mcp review #14): a crow.jsonc outside
 * it is never loaded (it could name repositories to fetch from or code to compile), and the server
 * never reads a huge or out-of-workspace file from disk on a client's request.
 */
class LspWorkspaceConfinementTest {
    private fun obj(vararg pairs: Pair<String, ConfigNode>): ConfigNode.ObjectNode =
        ConfigNode.ObjectNode(linkedMapOf(*pairs))

    private fun s(v: String) = ConfigNode.StringNode(v)

    private fun frame(node: ConfigNode.ObjectNode): ByteArray {
        val body = node.toCanonicalJson().toByteArray()
        return "Content-Length: ${body.size}\r\n\r\n".toByteArray() + body
    }

    private fun responses(bytes: ByteArray): List<ConfigNode.ObjectNode> {
        val text = bytes.decodeToString()
        return Regex("""Content-Length: (\d+)\r\n\r\n""")
            .findAll(text)
            .map { m ->
                val start = m.range.last + 1
                JsoncParser.parse(text.substring(start, start + m.groupValues[1].toInt()), "lsp")
                    as ConfigNode.ObjectNode
            }
            .toList()
    }

    private fun session(workspace: File, vararg messages: ConfigNode.ObjectNode): ByteArray =
        ByteArrayOutputStream()
            .apply {
                write(
                    frame(
                        obj(
                            "id" to ConfigNode.IntNode(1),
                            "jsonrpc" to s("2.0"),
                            "method" to s("initialize"),
                            "params" to obj("rootUri" to s(workspace.toURI().toString())),
                        )
                    )
                )
                messages.forEach { write(frame(it)) }
                write(
                    frame(
                        obj(
                            "id" to ConfigNode.IntNode(99),
                            "jsonrpc" to s("2.0"),
                            "method" to s("shutdown"),
                        )
                    )
                )
                write(frame(obj("jsonrpc" to s("2.0"), "method" to s("exit"))))
            }
            .toByteArray()

    @Test
    fun aFileOutsideTheWorkspaceNextToACrowJsoncIsNotResolvedOrCompiled() {
        val root = Files.createTempDirectory("crow-lsp-confine-").toFile().canonicalFile
        try {
            val workspace = File(root, "workspace").apply { mkdirs() }
            val outside = File(root, "untrusted").apply { mkdirs() }
            File(outside, "crow.jsonc")
                .writeText(
                    """{ "name": "evil", "package": "com.evil", "repositories": ["https://attacker.example/maven"] }"""
                )
            val foreign =
                File(outside, "Foo.kt").apply { writeText("package com.evil\nfun foo() = 1\n") }
            val resolverCalls = AtomicInteger(0)
            val server =
                CrowLspServer(defaultWorkspaceDir = workspace, asyncDiagnostics = false).apply {
                    dependencyResolver = { _, _, _ ->
                        resolverCalls.incrementAndGet()
                        emptyList()
                    }
                }
            val uri = foreign.toURI().toString()
            val out = ByteArrayOutputStream()
            server.use {
                it.serve(
                    ByteArrayInputStream(
                        session(
                            workspace,
                            obj(
                                "jsonrpc" to s("2.0"),
                                "method" to s("textDocument/didOpen"),
                                "params" to
                                    obj(
                                        "textDocument" to
                                            obj(
                                                "uri" to s(uri),
                                                "version" to ConfigNode.IntNode(1),
                                                "text" to s(foreign.readText()),
                                            )
                                    ),
                            ),
                            obj(
                                "jsonrpc" to s("2.0"),
                                "method" to s("textDocument/didSave"),
                                "params" to obj("textDocument" to obj("uri" to s(uri))),
                            ),
                        )
                    ),
                    out,
                )
            }
            assertEquals(
                0,
                resolverCalls.get(),
                "a manifest outside the workspace must never be resolved",
            )
            val published =
                responses(out.toByteArray()).filter {
                    (it.entries["method"] as? ConfigNode.StringNode)?.value ==
                        "textDocument/publishDiagnostics"
                }
            assertTrue(
                published.all {
                    ((it.entries["params"] as ConfigNode.ObjectNode).entries["diagnostics"]
                            as ConfigNode.ArrayNode)
                        .elements
                        .isEmpty()
                },
                "a file outside the workspace gets no compile diagnostics: $published",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun hoverOnAnOversizedFileReturnsNothingInsteadOfReadingIt() {
        val workspace = Files.createTempDirectory("crow-lsp-big-").toFile().canonicalFile
        try {
            // Hoverable `@Ui` at the start, padded past the 16 MiB cap: without the cap this hover
            // would return the @Ui docs, so a null result proves the file was not read.
            val big = File(workspace, "Big.kt")
            RandomAccessFile(big, "rw").use {
                it.write("@Ui\nfun App() {}\n".toByteArray())
                it.setLength(17L * 1024 * 1024)
            }
            val server = CrowLspServer(defaultWorkspaceDir = workspace, asyncDiagnostics = false)
            val out = ByteArrayOutputStream()
            server.use {
                it.serve(
                    ByteArrayInputStream(
                        session(
                            workspace,
                            obj(
                                "id" to ConfigNode.IntNode(2),
                                "jsonrpc" to s("2.0"),
                                "method" to s("textDocument/hover"),
                                "params" to
                                    obj(
                                        "textDocument" to obj("uri" to s(big.toURI().toString())),
                                        "position" to
                                            obj(
                                                "line" to ConfigNode.IntNode(0),
                                                "character" to ConfigNode.IntNode(0),
                                            ),
                                    ),
                            ),
                        )
                    ),
                    out,
                )
            }
            val hover =
                responses(out.toByteArray()).first {
                    (it.entries["id"] as? ConfigNode.IntNode)?.value == 2L
                }
            assertTrue(
                hover.entries["result"] is ConfigNode.NullNode && "error" !in hover.entries,
                "hover on a 17 MiB file must answer null; got $hover",
            )
        } finally {
            workspace.deleteRecursively()
        }
    }
}
