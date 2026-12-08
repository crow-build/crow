package crow.build.daemon

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `crow dev`'s watcher reports a saved source file within a fraction of a second (the JDK's macOS
 * watcher took up to ~10 s), once per save even when an editor saves in several steps.
 */
class SourceWatcherTest {
    private companion object {
        /** `SourceWatcher`'s default settle time for source files. */
        const val SETTLE_MS = 30L
    }

    private class Running(val batches: LinkedBlockingQueue<List<File>>, val stop: () -> Unit)

    private fun start(root: File, polling: Boolean): Running {
        val batches = LinkedBlockingQueue<List<File>>()
        val stopped = AtomicBoolean(false)
        val ready = java.util.concurrent.CountDownLatch(1)
        val thread = Thread {
            SourceWatcher(listOf(root), usePolling = polling).run(
                stopped = { stopped.get() },
                onReady = { ready.countDown() },
            ) {
                batches += it
            }
        }
            .apply {
                isDaemon = true
                start()
            }
        // Wait until the watcher is listening (a fixed sleep raced on a busy CI runner, where the
        // first edit landed before the directories were registered and was never reported).
        assertTrue(ready.await(10, TimeUnit.SECONDS), "watcher never became ready")
        return Running(batches) {
            stopped.set(true)
            thread.interrupt()
            thread.join(2_000)
        }
    }

    private fun exercise(polling: Boolean) {
        val root = Files.createTempDirectory("crow-watch").toFile().canonicalFile
        val app =
            File(root, "app/App.kt").apply {
                parentFile.mkdirs()
                writeText("fun a() = 1")
            }
        val w = start(root, polling)
        try {
            // An edit, reported quickly.
            val t0 = System.nanoTime()
            app.writeText("fun a() = 2")
            val first = assertNotNull(w.batches.poll(2, TimeUnit.SECONDS), "edit not reported")
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertEquals(listOf(app), first)
            assertTrue(ms < 1_000, "reported after $ms ms")

            // A save in several steps (write a temporary file, rename it over): one batch, the
            // source only.
            val tmp = File(app.parentFile, "App.kt.tmp")
            tmp.writeText("fun a() = 3")
            Files.move(tmp.toPath(), app.toPath(), StandardCopyOption.REPLACE_EXISTING)
            assertEquals(listOf(app), w.batches.poll(2, TimeUnit.SECONDS))

            // A burst of writes to two files spanning several scans (5 ms apart, well under the
            // settle time): one batch once it settles, not one per scan.
            val other = File(root, "app/Other.kt").apply { writeText("fun b() = 1") }
            var lastWriteNs = System.nanoTime()
            var longestGapMs = 0L
            repeat(30) { i ->
                Thread.sleep(5)
                app.writeText("fun a() = ${10 + i}")
                val now = System.nanoTime()
                longestGapMs = maxOf(longestGapMs, (now - lastWriteNs) / 1_000_000)
                lastWriteNs = now
            }
            val burst = assertNotNull(w.batches.poll(2, TimeUnit.SECONDS)).toMutableSet()
            if (longestGapMs < SETTLE_MS) {
                assertEquals(setOf(app, other), burst)
                assertNull(
                    w.batches.poll(300, TimeUnit.MILLISECONDS),
                    "the burst was reported more than once",
                )
            } else {
                // A starved runner paused the writer longer than the settle time, so the watcher
                // was right to report the burst in two parts: still both files, nothing else.
                while (burst.size < 2) {
                    burst += assertNotNull(w.batches.poll(2, TimeUnit.SECONDS), "rest of burst")
                }
                assertEquals(setOf(app, other), burst)
                while (w.batches.poll(300, TimeUnit.MILLISECONDS) != null) Unit
            }

            // A new file in a new directory, and nothing for other extensions.
            File(root, "notes.txt").writeText("not source")
            val nested =
                File(root, "app/feature/Feature.kt").apply {
                    parentFile.mkdirs()
                    writeText("fun c() = 1")
                }
            assertEquals(listOf(nested), w.batches.poll(2, TimeUnit.SECONDS))
            assertNull(w.batches.poll(300, TimeUnit.MILLISECONDS), "nothing else to report")
        } finally {
            w.stop()
            root.deleteRecursively()
        }
    }

    @Test fun pollingReportsSettledSourceChangesQuickly() = exercise(polling = true)

    @Test
    fun nativeEventsReportSettledSourceChangesQuickly() {
        if (SourceWatcher.jdkWatcherPolls())
            return // macOS: the JDK has no native events; polling covers it
        exercise(polling = false)
    }
}
