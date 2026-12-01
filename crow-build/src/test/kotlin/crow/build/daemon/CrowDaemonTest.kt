package crow.build.daemon

import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.ManifestLoader
import crow.live.LiveProtocol
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ReadableByteChannel
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrowDaemonTest {
    @Test
    fun unixSocketDaemonAuthAndJsonRpcWorks() {
        val shortBase = File("/tmp/crow-d-${System.nanoTime() % 1_000_000L}").apply { mkdirs() }
        val projDir = File(shortBase, "proj").apply { mkdirs() }
        File(projDir, "crow.jsonc")
            .writeText(
                """
                {
                  "name": "daemon-demo",
                  "package": "com.example.daemondemo",
                  "targets": ["android"]
                }
                """
                    .trimIndent()
            )

        val server =
            CrowDaemonServer(
                CrowDaemonConfig(
                    crowHome = shortBase,
                    idleTimeoutMs = 60_000L,
                )
            )
        try {
            val info = server.startAsync()
            assertEquals(1, info.protocolVersion)
            assertEquals(64, info.token.length)
            if (!DaemonDiscovery.isWindows) {
                assertEquals("unix", info.transport)
                val perms =
                    PosixFilePermissions.toString(
                        Files.getPosixFilePermissions(DaemonDiscovery.infoFile(shortBase).toPath())
                    )
                assertEquals("rw-------", perms)
            }

            // 1. Bad HELLO token is rejected immediately!
            assertFailsWith<DaemonRpcException> {
                CrowDaemonClient.connect(info, tokenOverride = "0".repeat(64))
            }

            // 2. Valid HELLO token succeeds and serves JSON-RPC!
            CrowDaemonClient.connect(info).use { client ->
                val ping = client.callRpc("daemon/ping") as ConfigNode.ObjectNode
                assertEquals(true, (ping.entries["pong"] as ConfigNode.BoolNode).value)

                val status = client.callRpc("daemon/status") as ConfigNode.ObjectNode
                assertEquals(1L, (status.entries["protocolVersion"] as ConfigNode.IntNode).value)

                val model =
                    client.callRpc(
                        "project/model",
                        mapOf("projectDir" to ConfigNode.StringNode(projDir.absolutePath)),
                    ) as ConfigNode.ObjectNode
                assertEquals("daemon-demo", (model.entries["name"] as ConfigNode.StringNode).value)
                assertEquals(
                    "com.example.daemondemo",
                    (model.entries["package"] as ConfigNode.StringNode).value,
                )

                // People get it pretty-printed; --json gets the schema once, as an object.
                val schemaRes = client.callRpc("build/schema") as ConfigNode.ObjectNode
                val schemaStr = (schemaRes.entries["output"] as ConfigNode.StringNode).value
                assertTrue("draft/2020-12/schema" in schemaStr)
                assertTrue(schemaStr.lines().size > 100, "crow schema must be pretty-printed")
                val schemaJson =
                    client.callRpc(
                        "build/schema",
                        mapOf("json" to ConfigNode.BoolNode(true)),
                    ) as ConfigNode.ObjectNode
                val schemaObj = schemaJson.entries["schema"] as ConfigNode.ObjectNode
                assertTrue("\$schema" in schemaObj.entries)
                assertTrue("output" !in schemaJson.entries, "no second, escaped copy in --json")
            }
        } finally {
            server.stop()
            shortBase.deleteRecursively()
        }
    }

    @Test
    fun daemonAutoShutsDownAfterIdleTimeout() {
        val shortBase = File("/tmp/crow-idle-${System.nanoTime() % 1_000_000L}").apply { mkdirs() }
        val server =
            CrowDaemonServer(
                CrowDaemonConfig(
                    crowHome = shortBase,
                    idleTimeoutMs = 200L,
                )
            )
        try {
            val info = server.startAsync()
            assertNotNull(info)
            assertTrue(server.isRunning)
            val deadline = System.currentTimeMillis() + 5_000L
            while (server.isRunning && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
            assertFalse(server.isRunning, "Daemon should have auto-shutdown after idle timeout")
        } finally {
            server.stop()
            shortBase.deleteRecursively()
        }
    }

    @Test
    fun framingDistinguishesZeroByteReadsFromEof() {
        val baos = ByteArrayOutputStream()
        val expected = DaemonFrame(DaemonFraming.CHANNEL_RPC, 9, "ok".encodeToByteArray())
        DaemonFraming.writeFrame(Channels.newChannel(baos), expected)
        val raw = baos.toByteArray()

        var pos = 0
        var calls = 0
        val flakyChannel =
            object : ReadableByteChannel {
                private var open = true

                override fun read(dst: ByteBuffer): Int {
                    calls++
                    if (calls == 1) return 0
                    if (pos >= raw.size) return -1
                    val toCopy = minOf(dst.remaining(), raw.size - pos)
                    dst.put(raw, pos, toCopy)
                    pos += toCopy
                    return toCopy
                }

                override fun isOpen(): Boolean = open

                override fun close() {
                    open = false
                }
            }
        assertEquals(expected, DaemonFraming.readFrame(flakyChannel))
        assertNull(DaemonFraming.readFrame(flakyChannel))
    }

    @Test
    fun schemaResolvesRelativeOutAgainstCwdAndLiveInspectWorks() {
        val shortBase = File("/tmp/crow-d2-${System.nanoTime() % 1_000_000L}").apply { mkdirs() }
        val projDir = File(shortBase, "proj").apply { mkdirs() }
        val mainDir = File(projDir, "src/main/kotlin").apply { mkdirs() }
        File(projDir, "crow.jsonc")
            .writeText(
                """
                {
                  "name": "live-demo",
                  "package": "com.example.livedemo",
                  "targets": ["android"]
                }
                """
                    .trimIndent()
            )

        val server =
            CrowDaemonServer(
                CrowDaemonConfig(
                    crowHome = shortBase,
                    idleTimeoutMs = 60_000L,
                )
            )
        val mockInspectServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val mockThread =
            Thread(
                    {
                        runCatching {
                            mockInspectServer.accept().use { sock ->
                                val inp = DataInputStream(sock.getInputStream())
                                val out = DataOutputStream(sock.getOutputStream())
                                assertEquals(LiveProtocol.CMD_INSPECT_TREE, inp.readInt())
                                val fLen = inp.readInt()
                                if (fLen > 0) inp.readFully(ByteArray(fLen))
                                val body =
                                    """{"root":{"nodeId":"0","kind":"Box"},"nodeCount":1}"""
                                        .encodeToByteArray()
                                out.writeInt(LiveProtocol.EVT_INSPECT_TREE)
                                out.writeInt(body.size)
                                out.write(body)
                                out.flush()
                            }
                        }
                    },
                    "test-mock-inspect",
                )
                .apply {
                    isDaemon = true
                    start()
                }

        try {
            val loadedManifest = ManifestLoader.load(projDir).manifest
            val discovered =
                server.discoverAndroidDevSourceRoots(projDir, loadedManifest).map {
                    it.canonicalFile
                }
            assertEquals(listOf(mainDir.canonicalFile), discovered)

            val info = server.startAsync()
            CrowDaemonClient.connect(info).use { client ->
                val schemaRes =
                    client.callRpc(
                        "build/schema",
                        mapOf(
                            "cwd" to ConfigNode.StringNode(projDir.absolutePath),
                            "out" to ConfigNode.StringNode("out/crow.schema.json"),
                        ),
                    ) as ConfigNode.ObjectNode
                val expectedOut = File(projDir, "out/crow.schema.json")
                assertEquals(
                    expectedOut.absolutePath,
                    (schemaRes.entries["out"] as ConfigNode.StringNode).value,
                )
                assertTrue(expectedOut.isFile)

                val inspectRes =
                    client.callRpc(
                        "live/inspect",
                        mapOf(
                            "target" to ConfigNode.StringNode("tree"),
                            "host" to ConfigNode.StringNode("127.0.0.1"),
                            "port" to ConfigNode.IntNode(mockInspectServer.localPort.toLong()),
                        ),
                    ) as ConfigNode.ObjectNode
                assertEquals(true, (inspectRes.entries["ok"] as ConfigNode.BoolNode).value)
                assertTrue(
                    "nodeCount" in (inspectRes.entries["output"] as ConfigNode.StringNode).value
                )
            }
        } finally {
            runCatching { mockInspectServer.close() }
            mockThread.join(2_000)
            server.stop()
            shortBase.deleteRecursively()
        }
    }
}
