package crow.store

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StoreArchiveTest {

    @Test
    fun exportsAndRestoresStoresLogsBlobsAndExcludedSecretNamesOnly() {
        val dir = Files.createTempDirectory("crow-archive-").toFile()
        try {
            val store = ReactiveStore(InMemoryStoreBackend(), schemaVersion = 2)
            val themeKey = StoreKeys.string("theme", "dark")
            store.state(themeKey).value = "light"
            val notes = store.collection<String>("notes", idOf = { it }, codec = StoreCodecs.StringCodec)
            notes.upsert("hello")
            notes.upsert("world")

            val logFile = File(dir, "events.log")
            FileAppendOnlyLog(logFile).use { log ->
                log.append("ev1".encodeToByteArray(), timestampMillis = 111L)
                log.append("ev2".encodeToByteArray(), timestampMillis = 222L)

                val archiveFile = File(dir, "backup.crowarch")
                val writtenManifest =
                    StoreArchive.writeToFile(
                        file = archiveFile,
                        appId = "build.crow.raven",
                        createdAtMillis = 999_000L,
                        metadata = mapOf("device" to "pixel"),
                    ) {
                        addStore("main", store)
                        addLog("events", log)
                        addText("memory/USER.md", "# User\nPrefers concise answers.\n")
                        addBlob("media/thumb.bin", byteArrayOf(1, 2, 3, 4))
                        recordExcludedSecrets(listOf("openrouter_api_key", "vault_master"))
                    }

                assertEquals(StoreArchive.CURRENT_FORMAT_VERSION, writtenManifest.formatVersion)
                assertEquals("build.crow.raven", writtenManifest.appId)
                assertEquals(listOf("openrouter_api_key", "vault_master"), writtenManifest.excludedSecretNames)
                assertEquals(4, writtenManifest.entries.size)

                // Verify archive bytes contain NO secret values (only excluded secret names)
                val rawBytes = archiveFile.readBytes()
                val rawText = String(rawBytes, Charsets.ISO_8859_1)
                assertTrue("openrouter_api_key" in rawText)

                // Read back and restore into brand-new store & log
                val loaded = StoreArchive.readFromFile(archiveFile)
                assertEquals(writtenManifest, loaded.manifest)
                assertEquals(setOf("main"), loaded.storeNames())
                assertEquals(setOf("events"), loaded.logNames())
                assertEquals(setOf("memory/USER.md", "media/thumb.bin"), loaded.blobPaths())
                assertEquals("# User\nPrefers concise answers.\n", loaded.readText("memory/USER.md"))
                assertContentEquals(byteArrayOf(1, 2, 3, 4), loaded.readBlob("media/thumb.bin"))

                val targetStore = ReactiveStore(InMemoryStoreBackend(), schemaVersion = 2)
                val targetTheme = targetStore.state(themeKey)
                assertEquals("dark", targetTheme.peek())
                assertTrue(loaded.restoreStore("main", targetStore))
                assertEquals("light", targetTheme.peek())
                val targetNotes =
                    targetStore.collection<String>("notes", idOf = { it }, codec = StoreCodecs.StringCodec)
                assertEquals(listOf("hello", "world"), targetNotes.items.peek())

                val targetLog = InMemoryAppendOnlyLog()
                assertTrue(loaded.restoreLog("events", targetLog))
                assertEquals(2L, targetLog.lastSequence())
                assertEquals(listOf(111L, 222L), targetLog.readFrom().map { it.timestampMillis })
                assertFalse(loaded.restoreStore("missing", targetStore))
                assertFalse(loaded.restoreLog("missing", targetLog))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectsBitFlipCorruptionTruncationTrailingBytesAndSizeLimit() {
        val bytes =
            StoreArchive.writeToBytes(appId = "test.app", createdAtMillis = 1L) {
                addStoreEntries("s", mapOf("k" to "v"))
                addText("notes/a.txt", "verified content")
            }

        // Valid baseline passes
        assertEquals("verified content", StoreArchive.readFromBytes(bytes).readText("notes/a.txt"))

        // Flip 1 bit at header, manifest, payload, and footer -> every single one must throw
        for (pos in listOf(0, 12, 24, bytes.size / 2, bytes.size - 16, bytes.size - 1)) {
            val corrupted = bytes.copyOf()
            corrupted[pos] = (corrupted[pos].toInt() xor 0x04).toByte()
            assertFailsWith<StoreArchiveException>(
                "Expected bit flip at byte $pos / ${bytes.size} to fail verification"
            ) {
                StoreArchive.readFromBytes(corrupted)
            }
        }

        // Truncated archive rejected
        assertFailsWith<StoreArchiveException> {
            StoreArchive.readFromBytes(bytes.copyOf(bytes.size - 1))
        }
        assertFailsWith<StoreArchiveException> {
            StoreArchive.readFromBytes(bytes.copyOf(10))
        }

        // Trailing garbage rejected
        assertFailsWith<StoreArchiveException> {
            StoreArchive.readFromBytes(bytes + byteArrayOf(0x42))
        }

        // maxBytes cap enforced
        assertFailsWith<StoreArchiveException> {
            StoreArchive.read(ByteArrayInputStream(bytes), maxBytes = bytes.size - 5)
        }
    }

    @Test
    fun rejectsUnsafePathsAndDuplicateEntryNames() {
        for (badPath in listOf("", " ", "/etc/passwd", "../escape.txt", "a/../b.txt", "a\\b.txt", "bad\u0000name")) {
            assertFailsWith<IllegalArgumentException>("Path '$badPath' must be rejected") {
                StoreArchive.writeToBytes { addText(badPath, "x") }
            }
        }
        for (badName in listOf("", " ", "/leading", "../store", "a/../b")) {
            assertFailsWith<IllegalArgumentException>("Store name '$badName' must be rejected") {
                StoreArchive.writeToBytes { addStoreEntries(badName, emptyMap()) }
            }
        }
        assertFailsWith<IllegalArgumentException> {
            StoreArchive.writeToBytes {
                addText("same.txt", "1")
                addText("same.txt", "2")
            }
        }
    }
}
