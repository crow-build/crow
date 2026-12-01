package crow.daemon

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * `crow mcp` runs a project's `@Test` code inside its own JVM, so a test that starts a non-daemon
 * thread used to keep the process alive forever after the client disconnected (lsp-mcp review #12).
 * Closing stdin must end the process.
 */
class StdioSessionExitTest {
    @Test
    fun crowMcpExitsAfterStdinClosesEvenWithALeftoverNonDaemonThread() {
        val project = Files.createTempDirectory("crow-mcp-exit-").toFile()
        try {
            File(project, "crow.jsonc")
                .writeText(
                    """{ "name": "leaky", "version": "0.1.0", "package": "com.example.leaky", "crow": "0.1.0", "targets": ["android"] }"""
                )
            File(project, "src/main/kotlin/com/example/leaky/Lib.kt")
                .apply { parentFile.mkdirs() }
                .writeText("package com.example.leaky\n\nobject Lib { fun one(): Int = 1 }\n")
            File(project, "src/test/kotlin/com/example/leaky/LeakTest.kt")
                .apply { parentFile.mkdirs() }
                .writeText(
                    """
                    package com.example.leaky

                    import kotlin.test.Test
                    import kotlin.test.assertEquals

                    class LeakTest {
                        @Test
                        fun leavesAThreadRunning() {
                            Thread { Thread.sleep(600_000) }.apply { isDaemon = false }.start()
                            assertEquals(1, Lib.one())
                        }
                    }
                    """
                        .trimIndent()
                )

            val java = File(System.getProperty("java.home"), "bin/java").path
            val process =
                ProcessBuilder(
                        java,
                        "-cp",
                        System.getProperty("java.class.path"),
                        "crow.daemon.CrowDaemonMain",
                        "--mcp",
                        "--project=${project.absolutePath}",
                    )
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            try {
                val call =
                    """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"crow_test","arguments":{}}}"""
                process.outputStream.write((call + "\n").toByteArray())
                process.outputStream.flush()
                val response = process.inputStream.bufferedReader().readLine().orEmpty()
                assertTrue(
                    "\"passed\":1" in response.replace("\\\"", "\""),
                    "the leaky test must have run and passed first: $response",
                )

                process.outputStream.close()
                val exited = process.waitFor(10, TimeUnit.SECONDS)
                assertTrue(
                    exited,
                    "crow mcp must exit within 10 s of stdin closing, despite the test's non-daemon thread",
                )
            } finally {
                process.destroyForcibly()
            }
        } finally {
            project.deleteRecursively()
        }
    }
}
