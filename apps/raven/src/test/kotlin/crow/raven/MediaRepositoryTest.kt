package crow.raven

import crow.raven.data.MediaItem
import crow.raven.data.MediaRepository
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** Generated images: newest first, and removing one (or its thread) deletes its file. */
class MediaRepositoryTest {
    @Test
    fun newestFirstAndDeletingRemovesTheFile() {
        val dir = Files.createTempDirectory("media").toFile()
        try {
            fun item(id: String, thread: String, at: Long) =
                MediaItem(
                    id,
                    thread,
                    "m-$id",
                    "prompt $id",
                    "model",
                    64,
                    64,
                    dir.resolve("$id.png").apply { writeText(id) }.path,
                    at,
                )
            val backend = InMemoryStoreBackend()
            val repo = MediaRepository(ReactiveStore(backend))
            repo.add(item("a", "t1", 10))
            repo.add(item("b", "t2", 30))
            repo.add(item("c", "t1", 20))
            assertEquals(listOf("b", "c", "a"), repo.items.peek().map { it.id })
            assertEquals(
                listOf("b", "c", "a"),
                MediaRepository(ReactiveStore(backend)).items.peek().map { it.id },
                "persisted",
            )

            repo.delete("b")
            assertFalse(dir.resolve("b.png").exists())
            repo.deleteThread("t1")
            assertTrue(repo.items.peek().isEmpty())
            assertFalse(dir.resolve("a.png").exists() || dir.resolve("c.png").exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
