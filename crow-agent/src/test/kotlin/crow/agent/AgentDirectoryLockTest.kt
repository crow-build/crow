package crow.agent

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Concurrency and per-root lock invariants for [AgentDirectory] and [WorkspaceTools] (`RAVEN-R6.md` §7). */
class AgentDirectoryLockTest {
    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    private fun profile(name: String, primary: Boolean = false) =
        AgentProfile(
            id = "",
            identity = AgentIdentity(name, AgentHome.DEFAULT_AVATAR, AgentHome.DEFAULT_COLOR),
            primary = primary,
        )

    @Test
    fun writeUserTrustedFlagRecordsOrClearsTrustAtomically() {
        val dir = AgentDirectory(tempDir("crow-dir-trust"))
        dir.writeUser("- Name: Ada", trusted = true)
        assertEquals(Provenance.Trusted, dir.userText().provenance)
        assertEquals("- Name: Ada", dir.readUser())

        dir.writeUser("- Name: Untrusted", trusted = false)
        assertEquals(Provenance.Untrusted, dir.userText().provenance)
        assertEquals("- Name: Untrusted", dir.readUser())

        dir.writeUser("- Name: Reviewed")
        assertEquals(Provenance.Trusted, dir.userText().provenance)
    }

    @Test
    fun concurrentWriteUserAndUserTextNeverPairBytesWithStaleTrustRecord() {
        val root = tempDir("crow-dir-race")
        // Two distinct instances over the same canonical root must share one per-root lock.
        val writerDir = AgentDirectory(root)
        val readerDir = AgentDirectory(File(root.absolutePath, ".").absoluteFile)
        writerDir.writeUser("initial-0", trusted = true)

        val done = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)
        val start = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val writer =
                pool.submit {
                    start.countDown()
                    start.await()
                    try {
                        for (i in 1..250) {
                            writerDir.writeUser("version-$i-payload-${"x".repeat(i % 17)}", trusted = true)
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.set(true)
                    }
                }
            val reader =
                pool.submit {
                    start.countDown()
                    start.await()
                    try {
                        var reads = 0
                        while (!done.get() || reads < 50) {
                            val text = readerDir.userText()
                            if (text.untrusted) {
                                error("Read paired USER.md bytes '${text.text}' with stale trust record")
                            }
                            reads++
                            // The directory lock is an unfair monitor: a reader spinning on it can
                            // starve the writer on a 2-core CI runner, so pause between reads.
                            LockSupport.parkNanos(20_000)
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    }
                }
            writer.get(30, TimeUnit.SECONDS)
            reader.get(30, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        assertNull(failure.get(), failure.get()?.stackTraceToString())
    }

    @Test
    fun concurrentWorkspaceToolsUserEditsShareThePerRootLockWithDirectoryReads() {
        val root = tempDir("crow-ws-user-race")
        val dir = AgentDirectory(root)
        val primary = dir.create(profile("Huginn", primary = true))
        val home = dir.home(primary.id)
        val tools =
            WorkspaceTools(
                root = home.workspace,
                userFile = dir.userFile,
                canWriteUser = true,
                trust = home.trust,
                userTrust = dir.userTrust,
            )
        val registry = AgentToolRegistry(tools.all())
        @Suppress("UNCHECKED_CAST")
        val writeTool = registry.find("write") as AgentTool<Any?>
        @Suppress("UNCHECKED_CAST")
        val editTool = registry.find("edit") as AgentTool<Any?>
        @Suppress("UNCHECKED_CAST")
        val readTool = registry.find("read") as AgentTool<Any?>
        val cleanContext =
            ToolCallContext(
                runId = "r1",
                callId = "c1",
                tainted = false,
                vault = EmptySecretVault,
                clock = SystemAgentClock,
                idempotencyKey = "r1:0:c1",
            )

        dir.writeUser("counter=0", trusted = true)

        val done = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)
        val start = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val writer =
                pool.submit {
                    start.countDown()
                    start.await()
                    try {
                        runBlocking {
                            for (i in 1..150) {
                                if (i % 2 == 1) {
                                    val r =
                                        registry.validateAndExecute(
                                            editTool,
                                            """{"path":"USER.md","old":"counter=${i - 1}","new":"counter=$i"}""",
                                            cleanContext,
                                        )
                                    check(!r.isError) { "edit $i failed: ${r.output}" }
                                } else {
                                    val r =
                                        registry.validateAndExecute(
                                            writeTool,
                                            """{"path":"USER.md","content":"counter=$i\n"}""",
                                            cleanContext,
                                        )
                                    check(!r.isError) { "write $i failed: ${r.output}" }
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.set(true)
                    }
                }
            val reader =
                pool.submit {
                    start.countDown()
                    start.await()
                    try {
                        runBlocking {
                            var reads = 0
                            while (!done.get() || reads < 30) {
                                val prompt = dir.prompt(primary.id)
                                if (prompt.untrusted) {
                                    error("prompt() saw untrusted USER.md during clean WorkspaceTools write/edit")
                                }
                                val readResult =
                                    registry.validateAndExecute(
                                        readTool,
                                        """{"path":"USER.md"}""",
                                        cleanContext,
                                    )
                                check(!readResult.isError) { "read failed: ${readResult.output}" }
                                if (readResult.provenance != Provenance.Trusted) {
                                    error("WorkspaceTools.read saw untrusted USER.md: ${readResult.output}")
                                }
                                reads++
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    }
                }
            writer.get(30, TimeUnit.SECONDS)
            reader.get(30, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        assertNull(failure.get(), failure.get()?.stackTraceToString())
        assertEquals("counter=150", dir.readUser())
        assertEquals(Provenance.Trusted, dir.userText().provenance)
    }

    @Test
    fun concurrentCreateWithSameNameProducesDistinctIds() {
        val root = tempDir("crow-dir-create-race")
        val dirA = AgentDirectory(root)
        val dirB = AgentDirectory(root)
        val threads = 4
        val perThread = 8
        val start = CountDownLatch(threads)
        val pool = Executors.newFixedThreadPool(threads)
        val ids = java.util.Collections.synchronizedList(ArrayList<String>())
        try {
            val futures =
                (0 until threads).map { idx ->
                    val dir = if (idx % 2 == 0) dirA else dirB
                    pool.submit {
                        start.countDown()
                        start.await()
                        repeat(perThread) {
                            ids += dir.create(profile("Shop")).id
                        }
                    }
                }
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(threads * perThread, ids.size)
        assertEquals(ids.size, ids.toSet().size, "duplicate ids created: $ids")
        assertTrue(dirA.list().size == threads * perThread)
    }
}
