package crow.build.android

import crow.build.live.DevAgentClient
import crow.live.AndroidHotReloadClient
import crow.live.LiveProtocol
import crow.live.WarmK2Compiler
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Verifies Step 5 (`AGENTIC-CLOUD.md §5.3`): direct ADB protocol transport framing
 * (`host:transport:<serial>` -> `localabstract:crow-dev:<appId>`), client env resolution
 * (`ADB_SERVER_SOCKET`, `ANDROID_ADB_SERVER_ADDRESS/PORT`), `host:version` probing, and
 * hot-reload/LiveProtocol streaming without `adb forward`.
 */
class AdbDirectSocketTest {

    @Test
    fun resolvesAdbEndpointsFromClientEnv() {
        assertEquals(
            AdbServerEndpoint.Tcp("127.0.0.1", 5037),
            AdbDirectSocket.resolveEndpoint(emptyMap()),
        )
        assertEquals(
            AdbServerEndpoint.Tcp("100.64.0.9", 5037),
            AdbDirectSocket.resolveEndpoint(mapOf("ADB_SERVER_SOCKET" to "tcp:100.64.0.9:5037")),
        )
        assertEquals(
            AdbServerEndpoint.Tcp("127.0.0.1", 15037),
            AdbDirectSocket.resolveEndpoint(mapOf("ADB_SERVER_SOCKET" to "tcp:15037")),
        )
        assertEquals(
            AdbServerEndpoint.Tcp("::1", 5038),
            AdbDirectSocket.resolveEndpoint(mapOf("ADB_SERVER_SOCKET" to "tcp:[::1]:5038")),
        )
        assertEquals(
            AdbServerEndpoint.LocalFilesystem(Path.of("/tmp/adb.sock")),
            AdbDirectSocket.resolveEndpoint(mapOf("ADB_SERVER_SOCKET" to "localfilesystem:/tmp/adb.sock")),
        )
        assertEquals(
            AdbServerEndpoint.Tcp("10.0.0.5", 6000),
            AdbDirectSocket.resolveEndpoint(
                mapOf(
                    "ANDROID_ADB_SERVER_ADDRESS" to "10.0.0.5",
                    "ANDROID_ADB_SERVER_PORT" to "6000",
                )
            ),
        )
        assertFailsWith<IllegalArgumentException> {
            AdbDirectSocket.resolveEndpoint(mapOf("ADB_SERVER_SOCKET" to "tcp:host:99999"))
        }
    }

    @Test
    fun speaksAdbProtocolToLiveProtocolAndHotReloadWithoutAdbForward() {
        val seenCommands = CopyOnWriteArrayList<String>()
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val port = server.localPort
            val worker =
                Thread {
                    repeat(4) {
                        val sock =
                            try {
                                server.accept()
                            } catch (_: Throwable) {
                                return@Thread
                            }
                        sock.use { s ->
                            val inp = DataInputStream(s.getInputStream())
                            val out = DataOutputStream(s.getOutputStream())
                            val cmd1 = readAdbCommand(inp)
                            seenCommands += cmd1
                            when (cmd1) {
                                "host:version" -> {
                                    out.write("OKAY00040029".encodeToByteArray())
                                    out.flush()
                                }
                                "host:transport:bad-serial" -> {
                                    val msg = "device 'bad-serial' not found"
                                    out.write(("FAIL%04x%s".format(msg.length, msg)).encodeToByteArray())
                                    out.flush()
                                }
                                "host:transport:emulator-5556" -> {
                                    out.write("OKAY".encodeToByteArray())
                                    out.flush()
                                    val cmd2 = readAdbCommand(inp)
                                    seenCommands += cmd2
                                    out.write("OKAY".encodeToByteArray())
                                    out.flush()

                                    // Now speak either LiveProtocol or delta-DEX directly on this socket!
                                    val word = inp.readInt()
                                    if (word == LiveProtocol.CMD_SEMANTIC_SNAPSHOT) {
                                        val argLen = inp.readInt()
                                        if (argLen > 0) inp.readFully(ByteArray(argLen))
                                        val reply = """{"ok":true,"source":"remote-phone","components":[],"total":0}""".encodeToByteArray()
                                        out.writeInt(LiveProtocol.EVT_SEMANTIC_SNAPSHOT)
                                        out.writeInt(reply.size)
                                        out.write(reply)
                                        out.flush()
                                    } else if (word >= 112) {
                                        val dex = ByteArray(word)
                                        inp.readFully(dex)
                                        val reply = """{"ok":true,"reloadedKeys":["demo.Home"],"elapsedMs":3}""".encodeToByteArray()
                                        out.writeInt(reply.size)
                                        out.write(reply)
                                        out.flush()
                                    }
                                }
                            }
                        }
                    }
                }
            worker.isDaemon = true
            worker.start()

            val env = mapOf("ADB_SERVER_SOCKET" to "tcp:127.0.0.1:$port")

            // 1. Probe server version & RTT.
            val probe = AdbDirectSocket.probeServer(env)
            assertEquals(41, probe.protocolVersion)
            assertTrue(probe.isRemote)

            // 2. Semantic snapshot via DevAgentClient.AdbTarget (no adb forward!).
            val snap =
                DevAgentClient.semanticSnapshot(
                    DevAgentClient.AdbTarget(
                        applicationId = "com.example.demo",
                        serial = "emulator-5556",
                        env = env,
                    )
                )
            assertTrue(snap.contains("remote-phone"), snap)

            // 3. Delta DEX push via AndroidHotReloadClient custom socketFactory (no adb forward!).
            val dummyDex = ByteArray(128) { 0x42 }
            val compiler = WarmK2Compiler(File("nonexistent.jar"), emptyList())
            AndroidHotReloadClient(
                compiler = compiler,
                keepAlive = false,
                socketFactory = {
                    AdbDirectSocket.openDevAgentTcpSocket(
                        applicationId = "com.example.demo",
                        serial = "emulator-5556",
                        env = env,
                    )
                },
            ).use { client ->
                val push = client.pushDexBytes(dummyDex)
                assertTrue(push.ok, "Expected direct-adb DEX push ok: ${push.replyJson}")
                assertTrue(push.replyJson.contains("demo.Home"), push.replyJson)
            }

            // 4. ADB FAIL error propagation.
            val err =
                assertFailsWith<IOException> {
                    AdbDirectSocket.openDevAgentConnection(
                        applicationId = "com.example.demo",
                        serial = "bad-serial",
                        env = env,
                    )
                }
            assertTrue(err.message.orEmpty().contains("bad-serial"), err.message)

            worker.join(3_000L)
            assertTrue("host:version" in seenCommands)
            assertTrue("host:transport:emulator-5556" in seenCommands)
            assertTrue("localabstract:crow-dev:com.example.demo" in seenCommands)
            assertFalse(seenCommands.any { it.contains("forward") })
        }
    }

    private fun readAdbCommand(inp: DataInputStream): String {
        val lenBytes = ByteArray(4)
        inp.readFully(lenBytes)
        val len = lenBytes.decodeToString().toInt(16)
        val payload = ByteArray(len)
        inp.readFully(payload)
        return payload.decodeToString()
    }
}
