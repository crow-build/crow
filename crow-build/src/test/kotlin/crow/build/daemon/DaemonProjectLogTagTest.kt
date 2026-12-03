package crow.build.daemon

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Verifies Item 3: daemon log lines belonging to a project are tagged with `[<projectName>]`. */
class DaemonProjectLogTagTest {

    @Test
    fun formatProjectLogTagsEveryLineIncludingMultilineErrors() {
        val single = CrowDaemonServer.formatProjectLog("my-app", "build/test: ok (1/1, 20 ms)")
        assertEquals("[my-app] build/test: ok (1/1, 20 ms)", single)

        val multi =
            CrowDaemonServer.formatProjectLog(
                "my-app",
                "crow dev: App.kt: error line 1\n  detail line 2",
            )
        assertEquals(
            "[my-app] crow dev: App.kt: error line 1\n[my-app]   detail line 2",
            multi,
        )
    }

    @Test
    fun resolveProjectLogNameReadsManifestNameAndFallsBackToDirectoryName() {
        val root = Files.createTempDirectory("crow-log-tag-").toFile()
        try {
            val withManifest = File(root, "dir-name").apply { mkdirs() }
            File(withManifest, "crow.jsonc")
                .writeText("""{ "name": "manifest-app", "package": "com.example.m" }""")
            assertEquals("manifest-app", CrowDaemonServer.resolveProjectLogName(withManifest))

            val withoutManifest = File(root, "plain-folder").apply { mkdirs() }
            assertEquals("plain-folder", CrowDaemonServer.resolveProjectLogName(withoutManifest))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun daemonBuildTestLogsTaggedProjectLineToStderr() {
        val shortBase =
            File("/tmp/crow-logtag-${System.nanoTime() % 1_000_000L}").apply { mkdirs() }
        val projDir = File(shortBase, "proj").apply { mkdirs() }
        File(projDir, "crow.jsonc")
            .writeText("""{ "name": "tagged-app", "package": "com.example.tagged" }""")
        val origErr = System.err
        val captured = ByteArrayOutputStream()
        val server =
            CrowDaemonServer(CrowDaemonConfig(crowHome = shortBase, idleTimeoutMs = 60_000L))
        try {
            System.setErr(PrintStream(captured, true, Charsets.UTF_8))
            val info = server.startAsync()
            CrowDaemonClient.connect(info).use { client ->
                client.callRpc(
                    "build/test",
                    mapOf(
                        "projectDir" to
                            crow.codegen.manifest.ConfigNode.StringNode(projDir.absolutePath)
                    ),
                )
            }
            val errText = captured.toString(Charsets.UTF_8)
            assertTrue(
                errText.lines().any { it.startsWith("[tagged-app] build/test:") },
                "Expected [tagged-app] build/test: line in daemon stderr, got:\n$errText",
            )
        } finally {
            System.setErr(origErr)
            server.close()
            shortBase.deleteRecursively()
        }
    }
}
