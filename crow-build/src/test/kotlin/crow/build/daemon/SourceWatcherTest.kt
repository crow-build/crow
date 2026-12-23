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

        /** Its default settle time for a single file. */
        const val SINGLE_SETTLE_MS = 10L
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
            var lastWriteNs = System.nanoTime()
            var longestGapMs = 0L
            val other = File(root, "app/Other.kt").apply { writeText("fun b() = 1") }
            app.writeText("fun a() = 9")
            val firstGapMs = (System.nanoTime() - lastWriteNs) / 1_000_000
            repeat(30) { i ->
                Thread.sleep(5)
                app.writeText("fun a() = ${10 + i}")
                val now = System.nanoTime()
                longestGapMs = maxOf(longestGapMs, (now - lastWriteNs) / 1_000_000)
                lastWriteNs = now
            }
            val burst = assertNotNull(w.batches.poll(2, TimeUnit.SECONDS)).toMutableSet()
            if (firstGapMs < SINGLE_SETTLE_MS && longestGapMs < SETTLE_MS) {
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

    private class Report(val files: Set<String>, val afterMs: Long)

    /**
     * What a polling watcher reports after [save] changes a project of 40 sources, `F0.kt` edited
     * longest ago. One file settles after 10 ms and several after a second, far enough apart to tell
     * which it was on a busy machine. With [scans] off, only quick looks and the last look before a
     * report can find anything.
     */
    private fun reportsAfter(scans: Boolean = false, save: (File) -> Unit): List<Report> {
        val root = Files.createTempDirectory("crow-watch-settle").toFile().canonicalFile
        for (i in 0 until 40) {
            val file = File(root, "src/F$i.kt").apply { parentFile.mkdirs() }
            file.writeText("fun f$i() = 1")
            file.setLastModified(1_700_000_000_000L + i * 1_000L)
        }
        val reports = LinkedBlockingQueue<Report>()
        val stopped = AtomicBoolean(false)
        val ready = java.util.concurrent.CountDownLatch(1)
        val savedNs = java.util.concurrent.atomic.AtomicLong(System.nanoTime())
        val report = { files: List<File> ->
            val ms = (System.nanoTime() - savedNs.get()) / 1_000_000
            reports += Report(files.map { it.name }.toSet(), ms)
        }
        val watcher =
            SourceWatcher(
                roots = listOf(File(root, "src")),
                scanIntervalMs = if (scans) 50 else 3_600_000,
                settleMs = 1_000,
                singleSettleMs = 10,
                usePolling = true,
                configDir = root,
            )
        val thread = Thread { watcher.run({ stopped.get() }, null, { ready.countDown() }, report, report) }
        thread.isDaemon = true
        thread.start()
        try {
            assertTrue(ready.await(10, TimeUnit.SECONDS), "watcher never became ready")
            savedNs.set(System.nanoTime())
            save(root)
            val seen = ArrayList<Report>()
            while (true) {
                seen += reports.poll(if (seen.isEmpty()) 5_000 else 1_500, TimeUnit.MILLISECONDS)
                    ?: return seen
            }
        } finally {
            stopped.set(true)
            thread.interrupt()
            thread.join(2_000)
            root.deleteRecursively()
        }
    }

    @Test
    fun aSavedFileIsReportedWithoutWaitingForAScanOrForOtherFiles() {
        val report = reportsAfter { File(it, "src/F39.kt").writeText("fun f39() = 22") }.single()
        assertEquals(setOf("F39.kt"), report.files)
        assertTrue(report.afterMs < 1_000, "after ${report.afterMs} ms")
    }

    @Test
    fun aFileNotEditedLatelyIsFoundByAScan() {
        val reports = reportsAfter(scans = true) { File(it, "src/F0.kt").writeText("fun f0() = 22") }
        assertEquals(listOf(setOf("F0.kt")), reports.map { it.files })
    }

    // F0 is only found by the last look, which has to restart the wait: there may be more to come.
    @Test
    fun filesSavedTogetherAreReportedTogether() {
        val report =
            reportsAfter {
                    File(it, "src/F0.kt").writeText("fun f0() = 22")
                    File(it, "src/F39.kt").writeText("fun f39() = 22")
                }
                .single()
        assertEquals(setOf("F0.kt", "F39.kt"), report.files)
        assertTrue(report.afterMs >= 1_000, "after ${report.afterMs} ms")
    }

    // Many editors empty a file, then write it.
    @Test
    fun aFileIsNotReportedWhileItsEmpty() {
        val report =
            reportsAfter {
                    File(it, "src/F39.kt").writeText("")
                    Thread.sleep(200)
                    File(it, "src/F39.kt").writeText("fun f39() = 22")
                }
                .single()
        assertTrue(report.afterMs >= 200, "after ${report.afterMs} ms")
    }

    @Test
    fun aManifestSavedWithASourceGoesFirst() {
        val reports = reportsAfter {
            File(it, "crow.jsonc").writeText("{}")
            File(it, "src/F39.kt").writeText("fun f39() = 22")
        }
        assertEquals(listOf(setOf("crow.jsonc"), setOf("F39.kt")), reports.map { it.files })
    }

    @Test
    fun filesChangedSinceASnapshotAreReportedFirst() {
        // Needs no event, so the event path works here even where the JDK only polls.
        for (polling in listOf(true, false)) {
            val root = Files.createTempDirectory("crow-watch-since").toFile().canonicalFile
            val edited = File(root, "src/Edited.kt").apply { parentFile.mkdirs() }
            edited.writeText("val a = 1")
            File(root, "src/Same.kt").writeText("val b = 1")
            val manifest = File(root, "crow.jsonc").apply { writeText("{}") }
            val watcher =
                SourceWatcher(listOf(File(root, "src")), usePolling = polling, configDir = root)
            val since = watcher.snapshot()
            edited.writeText("val a = 22")
            val added = File(root, "src/Added.kt").apply { writeText("val c = 1") }
            manifest.writeText("{ }")

            val reports = LinkedBlockingQueue<Set<File>>()
            val stopped = AtomicBoolean(false)
            val report = { files: List<File> -> reports += files.toSet() }
            val thread = Thread { watcher.run({ stopped.get() }, since, {}, report, report) }
            thread.isDaemon = true
            thread.start()
            try {
                assertEquals(setOf(manifest), reports.poll(5, TimeUnit.SECONDS), "$polling")
                assertEquals(setOf(edited, added), reports.poll(5, TimeUnit.SECONDS), "$polling")
                assertNull(reports.poll(300, TimeUnit.MILLISECONDS), "$polling")
            } finally {
                stopped.set(true)
                thread.interrupt()
                thread.join(2_000)
                root.deleteRecursively()
            }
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
