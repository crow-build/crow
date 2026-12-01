package crow.build.daemon

import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import java.io.File
import java.net.ConnectException
import java.net.InetSocketAddress
import java.nio.channels.SocketChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Verifies the unified `{ok, error: {kind, message, help}}` JSON contract emitted by
 * `CrowDaemonServer` across both `ok = false` RPC results and JSON-RPC error `data` payloads
 * (`docs/proposal/CLI.md`).
 */
class DaemonErrorEnvelopeTest {
    private fun shortTempDir(tag: String): File {
        val dir = File("/tmp/crow-env-$tag-${System.nanoTime() % 1_000_000L}")
        dir.deleteRecursively()
        dir.mkdirs()
        return dir
    }

    @Test
    fun successfulControlRpcsIncludeOkTrue() {
        val base = shortTempDir("ok")
        val projDir = File(base, "proj").apply { mkdirs() }
        File(projDir, "crow.jsonc")
            .writeText("""{"name":"demo","package":"com.example.demo","targets":["android"]}""")

        val server = CrowDaemonServer(CrowDaemonConfig(crowHome = base, forceTcp = true))
        try {
            val info = server.startAsync()
            CrowDaemonClient.connect(info).use { client ->
                val ping = client.callRpc("daemon/ping") as ConfigNode.ObjectNode
                assertEquals(true, (ping.entries["ok"] as? ConfigNode.BoolNode)?.value)

                val status = client.callRpc("daemon/status") as ConfigNode.ObjectNode
                assertEquals(true, (status.entries["ok"] as? ConfigNode.BoolNode)?.value)

                val model =
                    client.callRpc(
                        "project/model",
                        mapOf("projectDir" to ConfigNode.StringNode(projDir.absolutePath)),
                    ) as ConfigNode.ObjectNode
                assertEquals(true, (model.entries["ok"] as? ConfigNode.BoolNode)?.value)

                val schema = client.callRpc("build/schema") as ConfigNode.ObjectNode
                assertEquals(true, (schema.entries["ok"] as? ConfigNode.BoolNode)?.value)
            }
        } finally {
            server.stop()
            base.deleteRecursively()
        }
    }

    @Test
    fun failingRpcResultsEmitStructuredErrorObject() {
        val base = shortTempDir("res-err")
        val emptyProj = File(base, "empty").apply { mkdirs() }
        val fmtProj = File(base, "fmt").apply { mkdirs() }
        File(fmtProj, "crow.jsonc")
            .writeText("""{"name":"fmt","package":"com.example.fmt","targets":["android"]}""")
        val badKt = File(fmtProj, "src/main/kotlin/App.kt")
        badKt.parentFile.mkdirs()
        badKt.writeText("fun   ugly(  x:Int  )=x+1\n")

        val server = CrowDaemonServer(CrowDaemonConfig(crowHome = base, forceTcp = true))
        try {
            val info = server.startAsync()
            CrowDaemonClient.connect(info).use { client ->
                // 1. build/android without manifest -> ok=false + structured error{kind, message, help}
                val buildRes =
                    client.callRpc(
                        "build/android",
                        mapOf("projectDir" to ConfigNode.StringNode(emptyProj.absolutePath)),
                    ) as ConfigNode.ObjectNode
                assertEquals(false, (buildRes.entries["ok"] as? ConfigNode.BoolNode)?.value)
                val buildErr = buildRes.entries["error"] as? ConfigNode.ObjectNode
                assertNotNull(buildErr, "Expected structured error object on failed build: $buildRes")
                assertEquals(
                    "no_manifest",
                    (buildErr.entries["kind"] as? ConfigNode.StringNode)?.value,
                )
                assertTrue(
                    ((buildErr.entries["message"] as? ConfigNode.StringNode)?.value).orEmpty().isNotBlank()
                )
                assertNotNull(
                    (buildErr.entries["help"] as? ConfigNode.StringNode)?.value,
                    "Expected actionable help on no_manifest error: $buildErr",
                )

                // 2. live/dev on nonexistent projectDir -> ok=false + invalid_project
                val missing = File(base, "does-not-exist")
                val devRes =
                    client.callRpc(
                        "live/dev",
                        mapOf("projectDir" to ConfigNode.StringNode(missing.absolutePath)),
                    ) as ConfigNode.ObjectNode
                assertEquals(false, (devRes.entries["ok"] as? ConfigNode.BoolNode)?.value)
                val devErr = devRes.entries["error"] as? ConfigNode.ObjectNode
                assertNotNull(devErr, "Expected structured error object on live/dev: $devRes")
                assertEquals(
                    "invalid_project",
                    (devErr.entries["kind"] as? ConfigNode.StringNode)?.value,
                )

                // 3. build/format --check on unformatted file -> ok=false + format_check_failed + help
                val fmtRes =
                    client.callRpc(
                        "build/format",
                        mapOf(
                            "projectDir" to ConfigNode.StringNode(fmtProj.absolutePath),
                            "check" to ConfigNode.BoolNode(true),
                        ),
                    ) as ConfigNode.ObjectNode
                assertEquals(false, (fmtRes.entries["ok"] as? ConfigNode.BoolNode)?.value)
                val fmtErr = fmtRes.entries["error"] as? ConfigNode.ObjectNode
                assertNotNull(fmtErr, "Expected structured error object on format --check: $fmtRes")
                assertEquals(
                    "format_check_failed",
                    (fmtErr.entries["kind"] as? ConfigNode.StringNode)?.value,
                )
                assertTrue(
                    "crow format" in
                        ((fmtErr.entries["help"] as? ConfigNode.StringNode)?.value).orEmpty()
                )
            }
        } finally {
            server.stop()
            base.deleteRecursively()
        }
    }

    @Test
    fun jsonRpcErrorsAttachUnifiedErrorEnvelopeInData() {
        val base = shortTempDir("rpc-err")
        val emptyProj = File(base, "empty").apply { mkdirs() }
        val server = CrowDaemonServer(CrowDaemonConfig(crowHome = base, forceTcp = true))
        try {
            val info = server.startAsync()
            val port = info.endpoint.substringAfter(':').toInt()

            SocketChannel.open(InetSocketAddress("127.0.0.1", port)).use { ch ->
                DaemonFraming.writeFrame(
                    ch,
                    DaemonFrame(
                        DaemonFraming.CHANNEL_HELLO,
                        0,
                        DaemonFraming.encodeHelloPayload(info.token),
                    ),
                )
                assertNotNull(DaemonFraming.readFrame(ch))

                fun sendAndParse(json: String): ConfigNode.ObjectNode {
                    DaemonFraming.writeFrame(
                        ch,
                        DaemonFrame(DaemonFraming.CHANNEL_RPC, 1, json.encodeToByteArray()),
                    )
                    val reply = DaemonFraming.readFrame(ch)!!
                    return JsoncParser.parseObject(reply.payload.decodeToString(), "reply")
                }

                // 1. Unknown method -> -32601 with data.kind == "method_not_found"
                val r1 = sendAndParse("""{"jsonrpc":"2.0","id":1,"method":"no/such","params":{}}""")
                val e1 = r1.entries["error"] as ConfigNode.ObjectNode
                val d1 = e1.entries["data"] as? ConfigNode.ObjectNode
                assertNotNull(d1, "Expected error.data envelope: $r1")
                assertEquals("method_not_found", (d1.entries["kind"] as? ConfigNode.StringNode)?.value)
                assertTrue(((d1.entries["message"] as? ConfigNode.StringNode)?.value).orEmpty().contains("no/such"))

                // 2. Invalid params -> -32602 with data.kind == "invalid_params"
                val r2 =
                    sendAndParse(
                        """{"jsonrpc":"2.0","id":2,"method":"build/add","params":{"projectDir":"${emptyProj.absolutePath}"}}"""
                    )
                val e2 = r2.entries["error"] as ConfigNode.ObjectNode
                val d2 = e2.entries["data"] as? ConfigNode.ObjectNode
                assertNotNull(d2, "Expected error.data envelope: $r2")
                assertEquals("invalid_params", (d2.entries["kind"] as? ConfigNode.StringNode)?.value)

                // 3. Missing manifest in build/add -> -32000 with data.kind == "no_manifest" + help
                val r3 =
                    sendAndParse(
                        """{"jsonrpc":"2.0","id":3,"method":"build/add","params":{"projectDir":"${emptyProj.absolutePath}","coordinate":"crow-query"}}"""
                    )
                val e3 = r3.entries["error"] as ConfigNode.ObjectNode
                val d3 = e3.entries["data"] as? ConfigNode.ObjectNode
                assertNotNull(d3, "Expected error.data envelope: $r3")
                assertEquals("no_manifest", (d3.entries["kind"] as? ConfigNode.StringNode)?.value)
                assertTrue(
                    "crow new" in ((d3.entries["help"] as? ConfigNode.StringNode)?.value).orEmpty()
                )
            }
        } finally {
            server.stop()
            base.deleteRecursively()
        }
    }

    @Test
    fun classifiesConnectionRefusedAndCompileErrors() {
        val conn = DaemonErrorEnvelope.classifyThrowable(ConnectException("Connection refused"), -32000)
        assertEquals("connection_refused", conn.kind)
        assertTrue("crow dev" in conn.help.orEmpty())

        val comp =
            DaemonErrorEnvelope.classifyBuildFailure(
                errorMessage = "Kotlin compilation failed",
                hasDiagnostics = true,
            )
        assertEquals("compile_error", comp.kind)
        assertNull(comp.help)

        val node = DaemonErrorEnvelope.errorNode("no_device", "No devices", help = "Start an emulator")
        assertEquals("no_device", (node.entries["kind"] as ConfigNode.StringNode).value)
        assertEquals("No devices", (node.entries["message"] as ConfigNode.StringNode).value)
        assertEquals("Start an emulator", (node.entries["help"] as ConfigNode.StringNode).value)
        assertFalse("docs" in node.entries)
    }

    @Test
    fun onlyToolchainLookupFailuresAreMissingSdk() {
        val missing =
            DaemonErrorEnvelope.classifyBuildFailure(
                "Android SDK not found. Set ANDROID_HOME or ANDROID_SDK_ROOT to a valid Android SDK directory.",
                hasDiagnostics = false,
            )
        assertEquals("missing_sdk", missing.kind)
        // A broken resource reports through aapt2; that's the project's error, not the SDK's.
        val resource =
            DaemonErrorEnvelope.classifyBuildFailure(
                "aapt2 failed (exit=1):\nerror: resource string/title not found.",
                hasDiagnostics = false,
            )
        assertEquals("build_failed", resource.kind)
    }

    @Test
    fun inspectWithNoAppRunningSaysSoInsteadOfConnectionRefused() {
        // A port nothing listens on: bind, read it, close.
        val port = java.net.ServerSocket(0).use { it.localPort }
        val server = CrowDaemonServer(CrowDaemonConfig(crowHome = shortTempDir("insp"), forceTcp = true))
        try {
            val info = server.startAsync()
            CrowDaemonClient.connect(info).use { client ->
                val error =
                    runCatching {
                            client.callRpc(
                                method = "live/inspect",
                                params =
                                    mapOf(
                                        "target" to ConfigNode.StringNode("tree"),
                                        "host" to ConfigNode.StringNode("127.0.0.1"),
                                        "port" to ConfigNode.IntNode(port.toLong()),
                                    ),
                                streamId = 1,
                            ) { _, _ -> }
                        }
                        .exceptionOrNull()
                assertNotNull(error)
                assertTrue(
                    error.message.orEmpty().contains("Can't reach the app at 127.0.0.1:$port"),
                    "${error.message}",
                )
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun formatOutsideAProjectOrWithNoKotlinFilesIsAnError() {
        val base = shortTempDir("fmt")
        val empty = File(base, "empty").apply { mkdirs() }
        val project =
            File(base, "proj").apply {
                mkdirs()
                File(this, "crow.jsonc")
                    .writeText(
                        """{ "name": "x", "package": "com.x", "crow": "0.1.0", "android": """ +
                            """{ "applicationId": "com.x", "minSdk": 26, "compileSdk": 36, "targetSdk": 36 } }"""
                    )
            }
        val server = CrowDaemonServer(CrowDaemonConfig(crowHome = base, forceTcp = true))
        try {
            val info = server.startAsync()
            CrowDaemonClient.connect(info).use { client ->
                fun formatError(dir: File): String? =
                    runCatching {
                            client.callRpc(
                                method = "build/format",
                                params = mapOf("projectDir" to ConfigNode.StringNode(dir.absolutePath)),
                                streamId = 1,
                            ) { _, _ -> }
                        }
                        .exceptionOrNull()
                        ?.message
                val outside = formatError(empty)
                assertTrue(outside.orEmpty().contains("No crow.jsonc or crow.toml"), "$outside")
                val noFiles = formatError(project)
                assertTrue(noFiles.orEmpty().contains("No Kotlin files to format"), "$noFiles")
            }
        } finally {
            server.stop()
        }
    }
}
