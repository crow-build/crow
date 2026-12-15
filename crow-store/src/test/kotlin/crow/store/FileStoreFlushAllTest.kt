package crow.store

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class FileStoreFlushAllTest {
    @Test
    fun flushAllDurablyPersistsAsyncWritesAcrossAllOpenFileStores() {
        val dir = Files.createTempDirectory("crow-store-flushall-").toFile()
        val f1 = File(dir, "store1.crow")
        val f2 = File(dir, "store2.crow")
        val b1 = FileStoreBackend(f1, asyncWrites = true)
        val b2 = FileStoreBackend(f2, asyncWrites = true)
        try {
            b1.writeBatch(mapOf("greeting" to "hello-checkpoint"), emptySet())
            b2.writeBatch(mapOf("counter" to "42"), emptySet())

            // Without calling close(), flushAll() must durably commit every open FileStoreBackend.
            FileStoreBackend.flushAll()

            val r1 = FileStoreBackend(f1, asyncWrites = false)
            val r2 = FileStoreBackend(f2, asyncWrites = false)
            try {
                assertEquals("hello-checkpoint", r1.readAll()["greeting"])
                assertEquals("42", r2.readAll()["counter"])
            } finally {
                r1.close()
                r2.close()
            }
        } finally {
            b1.close()
            b2.close()
            dir.deleteRecursively()
        }
    }
}
