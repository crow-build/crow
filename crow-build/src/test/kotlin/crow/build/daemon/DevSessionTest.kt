package crow.build.daemon

import crow.codegen.manifest.ConfigNode
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `crow dev` stays in the foreground: it reports to its terminal until the client leaves (Ctrl-C)
 * or another `crow dev` takes its port, and leaves no session behind in the daemon.
 */
class DevSessionTest {
    private fun tempDir(tag: String): File =
        File("/tmp/crh-dev-$tag-${System.nanoTime() % 1_000_000L}").apply {
            deleteRecursively()
            mkdirs()
        }

    /** A project without a manifest: nothing to build or install, so the session starts at once. */
    private fun bareProject(base: File): File =
        File(base, "proj").apply {
            File(this, "src/main/kotlin").mkdirs()
            File(this, "src/main/kotlin/A.kt").writeText("fun a() = 1\n")
        }

    private fun activeSessions(client: CrowDaemonClient): Long =
        ((client.callRpc("daemon/status") as ConfigNode.ObjectNode).entries["activeSessions"]
                as ConfigNode.IntNode)
            .value

    private fun awaitSessions(client: CrowDaemonClient, expected: Long) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (activeSessions(client) != expected) {
            check(System.nanoTime() < deadline) {
                "still ${activeSessions(client)} dev session(s), expected $expected"
            }
            Thread.sleep(50)
        }
    }

    @Test
    fun aDevSessionReportsToItsTerminalAndEndsWhenTheClientLeaves() {
        val base = tempDir("leave")
        val project = bareProject(base)
        CrowDaemonServer(CrowDaemonConfig(crowHome = File(base, "home"), forceTcp = true)).use { srv
            ->
            val info = srv.startAsync()
            val watching = CountDownLatch(1)
            val lines = java.util.Collections.synchronizedList(ArrayList<String>())
            val dev = CrowDaemonClient.connect(info)
            val call = CompletableFuture.runAsync {
                runCatching {
                    dev.callRpc(
                        "live/dev",
                        mapOf(
                            "projectDir" to ConfigNode.StringNode(project.absolutePath),
                            "port" to ConfigNode.IntNode(19911),
                        ),
                        streamId = 1,
                    ) { method, params ->
                        if (method == "live/log") {
                            lines += (params.entries["line"] as ConfigNode.StringNode).value
                            if (lines.last().startsWith("Watching")) watching.countDown()
                        }
                    }
                }
            }
            assertTrue(
                watching.await(30, TimeUnit.SECONDS),
                "the terminal hears it's watching: $lines",
            )
            CrowDaemonClient.connect(info).use { status ->
                assertEquals(
                    1L,
                    activeSessions(status),
                    "the session runs while its client is there",
                )
                Thread.sleep(1_500)
                assertEquals(1L, activeSessions(status), "and stays: heartbeats find the client")

                dev.close() // Ctrl-C
                awaitSessions(status, 0)
            }
            call.get(10, TimeUnit.SECONDS)
        }
        base.deleteRecursively()
    }

    @Test
    fun aSecondDevOnThePortEndsTheFirst() {
        val base = tempDir("replace")
        val project = bareProject(base)
        CrowDaemonServer(CrowDaemonConfig(crowHome = File(base, "home"), forceTcp = true)).use { srv
            ->
            val info = srv.startAsync()
            fun startDev(
                client: CrowDaemonClient,
                watching: CountDownLatch,
            ): CompletableFuture<ConfigNode> = CompletableFuture.supplyAsync {
                client.callRpc(
                    "live/dev",
                    mapOf(
                        "projectDir" to ConfigNode.StringNode(project.absolutePath),
                        "port" to ConfigNode.IntNode(19912),
                    ),
                    streamId = 1,
                ) { method, params ->
                    val line = (params.entries["line"] as? ConfigNode.StringNode)?.value.orEmpty()
                    if (method == "live/log" && line.startsWith("Watching")) watching.countDown()
                }
            }
            CrowDaemonClient.connect(info).use { first ->
                CrowDaemonClient.connect(info).use { second ->
                    val firstWatching = CountDownLatch(1)
                    val firstCall = startDev(first, firstWatching)
                    assertTrue(firstWatching.await(30, TimeUnit.SECONDS))

                    val secondWatching = CountDownLatch(1)
                    startDev(second, secondWatching)
                    assertTrue(secondWatching.await(30, TimeUnit.SECONDS))
                    val ended = firstCall.get(10, TimeUnit.SECONDS) as ConfigNode.ObjectNode
                    assertEquals(
                        "crow dev stopped",
                        (ended.entries["output"] as ConfigNode.StringNode).value,
                    )
                    CrowDaemonClient.connect(info).use { status ->
                        assertEquals(1L, activeSessions(status))
                    }
                }
            }
        }
        base.deleteRecursively()
    }
}
