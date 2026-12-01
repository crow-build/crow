package crow.store

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileStoreBackendTest {

    @Test
    fun asyncWalPersistsIncrementallyRecoversFromTornTailAndCompactsAtomically() {
        val dir = Files.createTempDirectory("crow-file-store").toFile()
        try {
            val file = File(dir, "nested/app.cstore")
            val wal = File(dir, "nested/app.cstore.wal")
            val nameKey = StoreKeys.string("name")
            val tagsKey = StoreKeys.list("tags", StoreCodecs.StringCodec)
            val tempKey = StoreKeys.int("temp", 93)

            val backend1 = FileStoreBackend(file, asyncWrites = true, compactionThreshold = 5)
            val s1 = ReactiveStore(backend1)
            s1.transaction {
                s1.set(nameKey, "Worka Sakaro\nLine 2: 100% | ☕️")
                s1.set(tagsKey, listOf("Jasmine", "Bergamot: Bright", ""))
                s1.set(tempKey, 94)
            }
            s1.set(tempKey, 95)
            s1.flushDisk()

            assertTrue(file.isFile)
            assertTrue(
                wal.isFile,
                "incremental edits should append to WAL without rewriting full snapshot",
            )
            assertFalse(File(file.parentFile, "${file.name}.tmp").exists())
            s1.close()

            // Simulate a crash mid-write leaving a truncated/corrupt tail in .wal.
            wal.appendText("R|deadbeef|999:truncated_corrupt_tail")

            // Reopening must recover 100% of prior committed batches and discard only the torn
            // tail.
            val s2 = openFileStore(file, asyncWrites = false)
            assertEquals("Worka Sakaro\nLine 2: 100% | ☕️", s2.get(nameKey))
            assertEquals(listOf("Jasmine", "Bergamot: Bright", ""), s2.get(tagsKey))
            assertEquals(95, s2.get(tempKey))

            // Explicit compaction merges WAL into snapshot and removes .wal.
            val backend3 = FileStoreBackend(file, asyncWrites = false, compactionThreshold = 3)
            val s3 = ReactiveStore(backend3)
            s3.remove(tempKey)
            backend3.compactNow()
            assertFalse(wal.exists(), "compactNow should remove WAL after atomic snapshot write")
            s3.close()

            val s4 = openFileStore(file, asyncWrites = false)
            assertEquals(93, s4.get(tempKey))
            assertEquals("Worka Sakaro\nLine 2: 100% | ☕️", s4.get(nameKey))
            s4.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun openFileStoreAtPersistsAcrossCloseAndReopen() {
        val dir = Files.createTempDirectory("crow-platform-store").toFile()
        try {
            val path = File(dir, "nested/platform.cstore").absolutePath
            val key = StoreKeys.string("greeting")
            val s1 = openFileStoreAt(path, schemaVersion = 1)
            s1.set(key, "Hello Crow")
            s1.close()

            val s2 = openFileStoreAt(path, schemaVersion = 1)
            assertEquals("Hello Crow", s2.get(key))
            s2.set(key, "Updated Crow")
            s2.close()

            val s3 = openFileStoreAt(path, schemaVersion = 1)
            assertEquals("Updated Crow", s3.get(key))
            s3.close()
        } finally {
            dir.deleteRecursively()
        }
    }
}
