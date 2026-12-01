package crow.build.daemon

import crow.codegen.manifest.ConfigNode
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Verifies daemon-side `build/run` device preflight (`docs/proposal/CLI.md`):
 * fails fast BEFORE building when no device is connected, only unauthorized/offline devices exist,
 * multiple devices exist without `--device`, or an unknown `-s` serial is passed.
 */
class DaemonDevicePreflightTest {
    private fun tempDir(tag: String): File =
        File("/tmp/crh-devpref-$tag-${System.nanoTime() % 1_000_000L}").apply {
            deleteRecursively()
            mkdirs()
        }

    private fun setupFakeSdkProject(base: File, adbDevicesOutput: String): File {
        val sdk = File(base, "sdk")
        val bt = File(sdk, "build-tools/36.0.0").apply { mkdirs() }
        File(bt, "aapt2").writeText("")
        File(bt, "lib").mkdirs()
        File(bt, "lib/d8.jar").writeText("")
        File(bt, "apksigner").writeText("")
        val pt = File(sdk, "platform-tools").apply { mkdirs() }
        File(pt, "adb").apply {
            writeText("#!/bin/sh\ncat <<'EOF'\n$adbDevicesOutput\nEOF\n")
            setExecutable(true)
        }
        val proj = File(base, "proj").apply { mkdirs() }
        File(proj, "local.properties").writeText("sdk.dir=${sdk.absolutePath}\n")
        // Intentionally NO crow.jsonc: preflight must fail on device check BEFORE touching the build!
        return proj
    }

    @Test
    fun runOnDevicePreflightsZeroUnauthorizedMultipleAndUnknownDevicesBeforeBuild() {
        val base = tempDir("preflight")
        try {
            CrowDaemonServer(CrowDaemonConfig(crowHome = File(base, "home"), forceTcp = true)).use {
                srv ->
                val info = srv.startAsync()
                CrowDaemonClient.connect(info).use { client ->
                    // 1. Zero devices -> no_device (exit 1)
                    val p0 = setupFakeSdkProject(File(base, "c0"), "List of devices attached")
                    val r0 =
                        client.callRpc(
                            "build/run",
                            mapOf("projectDir" to ConfigNode.StringNode(p0.absolutePath)),
                        ) as ConfigNode.ObjectNode
                    assertEquals(1L, (r0.entries["exitCode"] as ConfigNode.IntNode).value)
                    val e0 = r0.entries["error"] as ConfigNode.ObjectNode
                    assertEquals("no_device", (e0.entries["kind"] as ConfigNode.StringNode).value)

                    // 2. Only unauthorized + offline -> no_ready_device (exit 1)
                    val p1 =
                        setupFakeSdkProject(
                            File(base, "c1"),
                            """
                            List of devices attached
                            R5CT111	unauthorized
                            192.168.1.9:5555	offline
                            """
                                .trimIndent(),
                        )
                    val r1 =
                        client.callRpc(
                            "build/run",
                            mapOf("projectDir" to ConfigNode.StringNode(p1.absolutePath)),
                        ) as ConfigNode.ObjectNode
                    assertEquals(1L, (r1.entries["exitCode"] as ConfigNode.IntNode).value)
                    val e1 = r1.entries["error"] as ConfigNode.ObjectNode
                    assertEquals(
                        "no_ready_device",
                        (e1.entries["kind"] as ConfigNode.StringNode).value,
                    )
                    val m1 = (e1.entries["message"] as ConfigNode.StringNode).value
                    assertTrue("R5CT111 (unauthorized)" in m1, m1)
                    assertTrue("192.168.1.9:5555 (offline)" in m1, m1)

                    // 3. Multiple online devices without --device -> usage (exit 2)
                    val p2 =
                        setupFakeSdkProject(
                            File(base, "c2"),
                            """
                            List of devices attached
                            emulator-5554	device model:Pixel_8
                            emulator-5556	device model:Pixel_7
                            R5CT999	unauthorized
                            """
                                .trimIndent(),
                        )
                    val r2 =
                        client.callRpc(
                            "build/run",
                            mapOf("projectDir" to ConfigNode.StringNode(p2.absolutePath)),
                        ) as ConfigNode.ObjectNode
                    assertEquals(2L, (r2.entries["exitCode"] as ConfigNode.IntNode).value)
                    val e2 = r2.entries["error"] as ConfigNode.ObjectNode
                    assertEquals("usage", (e2.entries["kind"] as ConfigNode.StringNode).value)
                    assertTrue(
                        "--device <serial>" in
                            (e2.entries["message"] as ConfigNode.StringNode).value
                    )

                    // 4. Unknown --device lists connected serials
                    val r3 =
                        client.callRpc(
                            "build/run",
                            mapOf(
                                "projectDir" to ConfigNode.StringNode(p2.absolutePath),
                                "device" to ConfigNode.StringNode("nope-123"),
                            ),
                        ) as ConfigNode.ObjectNode
                    assertEquals(1L, (r3.entries["exitCode"] as ConfigNode.IntNode).value)
                    val e3 = r3.entries["error"] as ConfigNode.ObjectNode
                    assertEquals(
                        "device_not_found",
                        (e3.entries["kind"] as ConfigNode.StringNode).value,
                    )
                    val h3 = (e3.entries["help"] as ConfigNode.StringNode).value
                    assertTrue("emulator-5554" in h3 && "emulator-5556" in h3, h3)
                    assertTrue("R5CT999 (unauthorized)" in h3, h3)
                }
            }
        } finally {
            base.deleteRecursively()
        }
    }
}
