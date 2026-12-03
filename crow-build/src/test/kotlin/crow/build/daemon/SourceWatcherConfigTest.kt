package crow.build.daemon

import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests for `SourceWatcher` config file watching (`DX-TESTING-0.1.1.md §3.5`):
 * - detects edits to `crow.jsonc`, `crow.toml`, and `crow.lock` in the project root,
 * - ignores unrelated root files (such as `README.md`),
 * - collapses a `crow.jsonc` + `crow.lock` write 100 ms apart into one settled event via the 250 ms
 *   config settle window.
 */
class SourceWatcherConfigTest {
    @Test
    fun watchesConfigFilesIgnoresUnrelatedRootFilesAndCoalescesWritesWithinSettleWindow() {
        val dir = Files.createTempDirectory("crow-watcher-cfg-").toFile()
        try {
            val srcDir = File(dir, "src/main/kotlin").apply { mkdirs() }
            File(srcDir, "Main.kt").writeText("fun main() = Unit\n")
            val manifestFile = File(dir, "crow.jsonc").apply { writeText("""{"name":"demo"}""") }
            val lockFile = File(dir, "crow.lock").apply { writeText("""{"lockVersion":1}""") }
            val readmeFile = File(dir, "README.md").apply { writeText("# demo\n") }

            val configBatches = Collections.synchronizedList(ArrayList<List<File>>())
            val sourceBatches = Collections.synchronizedList(ArrayList<List<File>>())
            val ready = CountDownLatch(1)
            val firstConfigBatch = CountDownLatch(1)
            val stop = AtomicBoolean(false)

            val watcher =
                SourceWatcher(
                    roots = listOf(srcDir),
                    scanIntervalMs = 25,
                    settleMs = 30,
                    configDir = dir,
                    configSettleMs = 250,
                )
            val thread = Thread {
                watcher.run(
                    stopped = { stop.get() },
                    onReady = { ready.countDown() },
                    onChange = { files -> sourceBatches += files },
                    onConfigChange = { files ->
                        configBatches += files
                        firstConfigBatch.countDown()
                    },
                )
            }
            thread.start()
            try {
                assertTrue(ready.await(5, TimeUnit.SECONDS), "Watcher must become ready")

                // Unrelated root file must be ignored completely.
                readmeFile.writeText("# edited readme\n")
                Thread.sleep(400)
                assertTrue(
                    configBatches.isEmpty(),
                    "Unrelated root file README.md must not trigger config change: $configBatches",
                )
                assertTrue(
                    sourceBatches.isEmpty(),
                    "Unrelated root file README.md must not trigger source change: $sourceBatches",
                )

                // Two config edits 100 ms apart (< 250 ms settle) must collapse into ONE batch.
                manifestFile.writeText("""{"name":"demo","version":"1.0.1"}""")
                Thread.sleep(100)
                lockFile.writeText("""{"lockVersion":1,"artifacts":{}}""")

                assertTrue(
                    firstConfigBatch.await(5, TimeUnit.SECONDS),
                    "Expected settled config batch after editing crow.jsonc + crow.lock",
                )
                // Wait past another settle window to prove no second batch fires.
                Thread.sleep(400)

                assertEquals(
                    1,
                    configBatches.size,
                    "crow.jsonc + crow.lock 100 ms apart must coalesce into 1 batch: $configBatches",
                )
                val names = configBatches[0].map { it.name }.toSet()
                assertTrue("crow.jsonc" in names, "Batch must include crow.jsonc: $names")
                assertTrue("crow.lock" in names, "Batch must include crow.lock: $names")
                assertFalse("README.md" in names, "Batch must not include README.md: $names")
            } finally {
                stop.set(true)
                thread.interrupt()
                thread.join(3_000)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sourceEditsWaitForAPendingConfigBatchSoTheRebuildComesFirst() {
        for (polling in listOf(true, false)) {
            val dir = Files.createTempDirectory("crow-watcher-order-").toFile()
            try {
                val srcDir = File(dir, "src/main/kotlin").apply { mkdirs() }
                val mainKt = File(srcDir, "Main.kt").apply { writeText("fun main() = Unit\n") }
                val manifestFile =
                    File(dir, "crow.jsonc").apply { writeText("""{"name":"demo"}""") }
                val order = Collections.synchronizedList(ArrayList<String>())
                val ready = CountDownLatch(1)
                val bothSeen = CountDownLatch(2)
                val stop = AtomicBoolean(false)
                val watcher =
                    SourceWatcher(
                        roots = listOf(srcDir),
                        scanIntervalMs = 25,
                        settleMs = 30,
                        usePolling = polling,
                        configDir = dir,
                        configSettleMs = 300,
                    )
                val thread = Thread {
                    watcher.run(
                        stopped = { stop.get() },
                        onReady = { ready.countDown() },
                        onChange = {
                            order += "source"
                            bothSeen.countDown()
                        },
                        onConfigChange = {
                            order += "config"
                            bothSeen.countDown()
                        },
                    )
                }
                thread.start()
                try {
                    assertTrue(ready.await(5, TimeUnit.SECONDS), "Watcher must become ready")
                    // A `crow add` style edit: the manifest and a source file change together. The
                    // source batch settles first on its own (30 ms vs 300 ms), but must wait, so
                    // the restart's fresh install is what the hot reload then patches.
                    manifestFile.writeText("""{"name":"demo","version":"2"}""")
                    mainKt.writeText("fun main() = println()\n")
                    assertTrue(bothSeen.await(10, TimeUnit.SECONDS), "polling=$polling: $order")
                    assertEquals(listOf("config", "source"), order.toList(), "polling=$polling")
                } finally {
                    stop.set(true)
                    thread.interrupt()
                    thread.join(3_000)
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }
}
