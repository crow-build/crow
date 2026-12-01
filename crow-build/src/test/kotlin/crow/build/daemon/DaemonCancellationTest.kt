package crow.build.daemon

import crow.build.android.Aapt2Driver
import crow.build.android.ActiveBuildJob
import crow.build.android.AdbRunner
import crow.build.android.BuildCancellation
import crow.build.android.BuildCancelledException
import crow.codegen.manifest.ConfigNode
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Verifies Slice 3 end-to-end daemon cancellation (`docs/proposal/CLI.md`):
 * - `build/cancel {jobId}` on a separate connection cancels an active build blocked in HTTP
 *   dependency resolution, releasing the project lock so an immediate second build starts at once.
 * - A second build waiting on `ReentrantLock.lockInterruptibly()` is cancelled immediately without
 *   disturbing the lock holder.
 * - Tracked child processes (`adb`, `aapt2`) are forcibly killed on cancel (no orphan PIDs).
 * - `build/cancel` stops a foreground `live/dev` session immediately.
 */
class DaemonCancellationTest {
    private fun tempDir(tag: String): File =
        File("/tmp/crh-cancel-$tag-${System.nanoTime() % 1_000_000L}").apply {
            deleteRecursively()
            mkdirs()
        }

    private fun writeSlowProject(projectDir: File, repoUrl: String) {
        projectDir.mkdirs()
        File(projectDir, "src/main/kotlin/com/example/slow").mkdirs()
        File(projectDir, "src/main/AndroidManifest.xml").writeText(
            """<manifest package="com.example.slow"><application/></manifest>"""
        )
        File(projectDir, "src/main/kotlin/com/example/slow/App.kt").writeText(
            """
            package com.example.slow
            fun main() {}
            """
                .trimIndent()
        )
        File(projectDir, "crow.jsonc").writeText(
            """
            {
              "name": "slow-app",
              "package": "com.example.slow",
              "repositories": [
                { "url": "$repoUrl" }
              ],
              "dependencies": {
                "com.example:stall-dep": "1.0.0"
              }
            }
            """
                .trimIndent()
        )
    }

    @Test
    fun buildCancelAbortsSlowDependencyResolutionAndFreesProjectLockImmediately() {
        val base = tempDir("http-resolve")
        val home = File(base, "home")
        val project = File(base, "proj")
        val requestArrived = CountDownLatch(1)
        val serverSock = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverThread =
            Thread(
                    {
                        while (!serverSock.isClosed) {
                            val s = runCatching { serverSock.accept() }.getOrNull() ?: break
                            Thread {
                                runCatching {
                                    s.use { sock ->
                                        // Read HTTP request line, then stall forever without replying.
                                        sock.getInputStream().read()
                                        requestArrived.countDown()
                                        Thread.sleep(30_000)
                                    }
                                }
                            }
                                .apply {
                                    isDaemon = true
                                    start()
                                }
                        }
                    },
                    "slow-maven-repo",
                )
                .apply {
                    isDaemon = true
                    start()
                }

        try {
            val repoUrl = "http://127.0.0.1:${serverSock.localPort}/repo"
            writeSlowProject(project, repoUrl)

            CrowDaemonServer(CrowDaemonConfig(crowHome = home, forceTcp = true)).use { srv ->
                val info = srv.startAsync()
                val jobId = "test-job-cancel-1"

                val buildFuture =
                    CompletableFuture.supplyAsync {
                        CrowDaemonClient.connect(info).use { client ->
                            client.callRpc(
                                "build/android",
                                mapOf(
                                    "jobId" to ConfigNode.StringNode(jobId),
                                    "projectDir" to ConfigNode.StringNode(project.absolutePath),
                                ),
                                streamId = 1,
                            ) as ConfigNode.ObjectNode
                        }
                    }

                assertTrue(
                    requestArrived.await(15, TimeUnit.SECONDS),
                    "build should reach MavenResolver HTTP fetch",
                )

                // Send build/cancel on a separate short connection.
                val cancelStartMs = System.currentTimeMillis()
                val cancelRes =
                    CrowDaemonClient.connect(info).use { cancelClient ->
                        cancelClient.callRpc(
                            "build/cancel",
                            mapOf("jobId" to ConfigNode.StringNode(jobId)),
                        ) as ConfigNode.ObjectNode
                    }
                val cancelElapsedMs = System.currentTimeMillis() - cancelStartMs
                assertEquals(true, (cancelRes.entries["ok"] as ConfigNode.BoolNode).value)
                assertEquals(true, (cancelRes.entries["cancelled"] as ConfigNode.BoolNode).value)
                assertEquals(true, (cancelRes.entries["released"] as ConfigNode.BoolNode).value)
                assertTrue(
                    cancelElapsedMs < 3_000L,
                    "cancel should complete promptly, took ${cancelElapsedMs}ms",
                )

                val cancelledBuild = buildFuture.get(5, TimeUnit.SECONDS)
                assertEquals(false, (cancelledBuild.entries["ok"] as ConfigNode.BoolNode).value)
                assertEquals(130L, (cancelledBuild.entries["exitCode"] as ConfigNode.IntNode).value)
                assertEquals(
                    true,
                    (cancelledBuild.entries["cancelled"] as ConfigNode.BoolNode).value,
                )

                // Prove the project lock is completely free right away: a second RPC needing
                // withProjectLock on the same project starts and finishes immediately.
                val secondStartMs = System.currentTimeMillis()
                val secondRes =
                    CrowDaemonClient.connect(info).use { client2 ->
                        client2.callRpc(
                            "build/android",
                            mapOf(
                                "jobId" to ConfigNode.StringNode("second-immediate"),
                                "projectDir" to ConfigNode.StringNode(project.absolutePath),
                                "locked" to ConfigNode.BoolNode(true), // fails fast on missing lockfile once lock is acquired
                            ),
                        ) as ConfigNode.ObjectNode
                    }
                val secondElapsedMs = System.currentTimeMillis() - secondStartMs
                assertEquals(false, (secondRes.entries["ok"] as ConfigNode.BoolNode).value)
                assertTrue(
                    secondElapsedMs < 2_000L,
                    "second build should acquire project lock immediately after cancel, took ${secondElapsedMs}ms",
                )
            }
        } finally {
            runCatching { serverSock.close() }
            serverThread.interrupt()
            base.deleteRecursively()
        }
    }

    @Test
    fun buildCancelInterruptsWaitingJobOnProjectLockWithoutDisturbingHolder() {
        val base = tempDir("lock-wait")
        val home = File(base, "home")
        val project = File(base, "proj")
        val holderInHttp = CountDownLatch(1)
        val serverSock = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverThread =
            Thread(
                    {
                        while (!serverSock.isClosed) {
                            val s = runCatching { serverSock.accept() }.getOrNull() ?: break
                            Thread {
                                runCatching {
                                    s.use { sock ->
                                        sock.getInputStream().read()
                                        holderInHttp.countDown()
                                        Thread.sleep(30_000)
                                    }
                                }
                            }
                                .apply {
                                    isDaemon = true
                                    start()
                                }
                        }
                    },
                    "slow-maven-repo-lock",
                )
                .apply {
                    isDaemon = true
                    start()
                }

        try {
            writeSlowProject(project, "http://127.0.0.1:${serverSock.localPort}/repo")
            CrowDaemonServer(CrowDaemonConfig(crowHome = home, forceTcp = true)).use { srv ->
                val info = srv.startAsync()

                // Job 1 holds the project lock while stalled in HTTP resolution.
                val holderFuture =
                    CompletableFuture.supplyAsync {
                        CrowDaemonClient.connect(info).use { c ->
                            c.callRpc(
                                "build/android",
                                mapOf(
                                    "jobId" to ConfigNode.StringNode("holder-job"),
                                    "projectDir" to ConfigNode.StringNode(project.absolutePath),
                                ),
                                streamId = 1,
                            ) as ConfigNode.ObjectNode
                        }
                    }
                assertTrue(holderInHttp.await(15, TimeUnit.SECONDS))

                // Job 2 blocks on lockInterruptibly() for the exact same project.
                val waiterFuture =
                    CompletableFuture.supplyAsync {
                        CrowDaemonClient.connect(info).use { c ->
                            c.callRpc(
                                "build/android",
                                mapOf(
                                    "jobId" to ConfigNode.StringNode("waiter-job"),
                                    "projectDir" to ConfigNode.StringNode(project.absolutePath),
                                ),
                                streamId = 1,
                            ) as ConfigNode.ObjectNode
                        }
                    }

                // Wait briefly until waiter-job is registered and queued on the lock.
                val regDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                CrowDaemonClient.connect(info).use { statusClient ->
                    while (System.nanoTime() < regDeadline) {
                        val st = statusClient.callRpc("daemon/status") as ConfigNode.ObjectNode
                        val jobs = (st.entries["activeJobs"] as ConfigNode.IntNode).value
                        if (jobs >= 2L) break
                        Thread.sleep(20)
                    }
                }
                Thread.sleep(60)

                // Cancel ONLY waiter-job -> must wake from lockInterruptibly() immediately.
                val cancelWaiter =
                    CrowDaemonClient.connect(info).use { c ->
                        c.callRpc(
                            "build/cancel",
                            mapOf("jobId" to ConfigNode.StringNode("waiter-job")),
                        ) as ConfigNode.ObjectNode
                    }
                assertEquals(true, (cancelWaiter.entries["cancelled"] as ConfigNode.BoolNode).value)
                assertEquals(true, (cancelWaiter.entries["released"] as ConfigNode.BoolNode).value)

                val waiterRes = waiterFuture.get(5, TimeUnit.SECONDS)
                assertEquals(130L, (waiterRes.entries["exitCode"] as ConfigNode.IntNode).value)
                assertFalse(holderFuture.isDone, "holder-job must still be running after cancelling waiter-job")

                // Now cancel holder-job to clean up cleanly.
                CrowDaemonClient.connect(info).use { c ->
                    c.callRpc("build/cancel", mapOf("jobId" to ConfigNode.StringNode("holder-job")))
                }
                val holderRes = holderFuture.get(5, TimeUnit.SECONDS)
                assertEquals(130L, (holderRes.entries["exitCode"] as ConfigNode.IntNode).value)
            }
        } finally {
            runCatching { serverSock.close() }
            serverThread.interrupt()
            base.deleteRecursively()
        }
    }

    @Test
    fun cancellingTrackedJobForciblyKillsAdbAndAapt2ChildProcesses() {
        val base = tempDir("kill-child")
        try {
            val pidFile = File(base, "child.pid")
            val fakeTool =
                File(base, "slow-tool.sh").apply {
                    writeText(
                        """
                        #!/bin/sh
                        echo "$$" > "${pidFile.absolutePath}"
                        exec sleep 60
                        """
                            .trimIndent()
                    )
                    setExecutable(true)
                }

            // Test both AdbRunner and Aapt2Driver child process termination on cancel.
            for (kind in listOf("adb", "aapt2")) {
                pidFile.delete()
                val started = CountDownLatch(1)
                var caughtCancelled = false
                lateinit var job: ActiveBuildJob

                val worker =
                    Thread {
                        job = ActiveBuildJob("kill-$kind", Thread.currentThread())
                        started.countDown()
                        BuildCancellation.withJob(job) {
                            try {
                                if (kind == "adb") {
                                    AdbRunner(fakeTool).listDevices()
                                } else {
                                    val resDir = File(base, "res").apply { mkdirs() }
                                    File(resDir, "a.xml").writeText("<resources/>")
                                    Aapt2Driver(fakeTool, File(base, "cache"))
                                        .compileResDir(resDir, File(base, "out.zip"))
                                }
                            } catch (_: BuildCancelledException) {
                                caughtCancelled = true
                            }
                        }
                    }
                worker.start()
                assertTrue(started.await(5, TimeUnit.SECONDS))

                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while ((!pidFile.isFile || pidFile.readText().trim().isEmpty()) &&
                    System.nanoTime() < deadline
                ) {
                    Thread.sleep(20)
                }
                val childPid = pidFile.readText().trim().toLong()
                assertTrue(
                    ProcessHandle.of(childPid).map { it.isAlive }.orElse(false),
                    "$kind child pid $childPid should be running before cancel",
                )

                job.cancel()
                worker.join(5_000)
                assertFalse(worker.isAlive, "$kind worker thread should finish promptly on cancel")
                assertTrue(caughtCancelled, "$kind cancellation should throw BuildCancelledException")

                // Give OS a brief moment to reap the killed child process.
                val reapDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (
                    ProcessHandle.of(childPid).map { it.isAlive }.orElse(false) &&
                        System.nanoTime() < reapDeadline
                ) {
                    Thread.sleep(20)
                }
                assertFalse(
                    ProcessHandle.of(childPid).map { it.isAlive }.orElse(false),
                    "$kind child pid $childPid must be dead after cancel",
                )
            }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun buildCancelStopsLiveDevSessionImmediatelyAndRejectsMissingJobId() {
        val base = tempDir("dev-cancel")
        val home = File(base, "home")
        val project =
            File(base, "proj").apply {
                File(this, "src/main/kotlin").mkdirs()
                File(this, "src/main/kotlin/A.kt").writeText("fun a() = 1\n")
            }
        try {
            CrowDaemonServer(CrowDaemonConfig(crowHome = home, forceTcp = true)).use { srv ->
                val info = srv.startAsync()
                val watching = CountDownLatch(1)
                val jobId = "dev-cancel-job"

                val devFuture =
                    CompletableFuture.supplyAsync {
                        CrowDaemonClient.connect(info).use { c ->
                            c.callRpc(
                                "live/dev",
                                mapOf(
                                    "jobId" to ConfigNode.StringNode(jobId),
                                    "projectDir" to ConfigNode.StringNode(project.absolutePath),
                                    "port" to ConfigNode.IntNode(19921),
                                ),
                                streamId = 1,
                            ) { method, params ->
                                val line =
                                    (params.entries["line"] as? ConfigNode.StringNode)
                                        ?.value
                                        .orEmpty()
                                if (method == "live/log" && line.startsWith("Watching")) {
                                    watching.countDown()
                                }
                            } as ConfigNode.ObjectNode
                        }
                    }

                assertTrue(watching.await(15, TimeUnit.SECONDS))

                val cancelRes =
                    CrowDaemonClient.connect(info).use { c ->
                        c.callRpc(
                            "build/cancel",
                            mapOf("jobId" to ConfigNode.StringNode(jobId)),
                        ) as ConfigNode.ObjectNode
                    }
                assertEquals(true, (cancelRes.entries["cancelled"] as ConfigNode.BoolNode).value)
                assertEquals(true, (cancelRes.entries["released"] as ConfigNode.BoolNode).value)

                val devRes = devFuture.get(5, TimeUnit.SECONDS)
                assertEquals(130L, (devRes.entries["exitCode"] as ConfigNode.IntNode).value)

                CrowDaemonClient.connect(info).use { c ->
                    val st = c.callRpc("daemon/status") as ConfigNode.ObjectNode
                    assertEquals(0L, (st.entries["activeSessions"] as ConfigNode.IntNode).value)

                    // Unknown jobId returns ok=true, cancelled=false.
                    val unknown =
                        c.callRpc(
                            "build/cancel",
                            mapOf("jobId" to ConfigNode.StringNode("does-not-exist")),
                        ) as ConfigNode.ObjectNode
                    assertEquals(true, (unknown.entries["ok"] as ConfigNode.BoolNode).value)
                    assertEquals(
                        false,
                        (unknown.entries["cancelled"] as ConfigNode.BoolNode).value,
                    )

                    // Missing jobId returns -32602.
                    val err =
                        try {
                            c.callRpc("build/cancel", emptyMap())
                            null
                        } catch (e: DaemonRpcException) {
                            e
                        }
                    assertEquals(-32602, err?.code)
                }
            }
        } finally {
            base.deleteRecursively()
        }
    }
}
