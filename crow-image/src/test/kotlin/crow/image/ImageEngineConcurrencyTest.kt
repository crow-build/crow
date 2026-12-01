package crow.image

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.asCoroutineDispatcher

private data class JvmImg(val w: Int, val h: Int, val tag: String = "")

class ImageEngineConcurrencyTest {
    @Test
    fun visibleRequestRunsBeforePrefetchesOnARealSingleWorkerThread() {
        val workerExecutor = Executors.newSingleThreadExecutor()
        val mainExecutor = Executors.newSingleThreadExecutor()
        val workerDispatcher = workerExecutor.asCoroutineDispatcher()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        try {
            val firstStarted = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val allDone = CountDownLatch(4)
            val order = CopyOnWriteArrayList<ImageKey>()

            val first = ImageKey("first", 100, 100)
            val p1 = ImageKey("p1", 100, 100)
            val p2 = ImageKey("p2", 100, 100)
            val visible = ImageKey("visible", 100, 100)

            val engine =
                ImageEngine<JvmImg>(
                    maxBytes = 1_000_000,
                    sizeOf = { (it.w * it.h).toLong() },
                    widthOf = { it.w },
                    heightOf = { it.h },
                    workers = workerDispatcher,
                    main = mainDispatcher,
                    maxWorkers = 1,
                ) { key ->
                    order += key
                    if (key == first) {
                        firstStarted.countDown()
                        assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                    }
                    JvmImg(100, 100, key.source.toString()).also { allDone.countDown() }
                }

            // Submit all requests on the UI thread (mainExecutor) while `first` holds the single
            // worker.
            mainExecutor.execute { engine.prefetch(first) }
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

            val queued = CountDownLatch(1)
            mainExecutor.execute {
                engine.prefetch(p1)
                engine.prefetch(p2)
                engine.request(visible) {}
                queued.countDown()
            }
            assertTrue(queued.await(5, TimeUnit.SECONDS))

            releaseFirst.countDown()
            assertTrue(allDone.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(first, visible, p1, p2), order.toList())
        } finally {
            workerDispatcher.close()
            mainDispatcher.close()
            workerExecutor.shutdownNow()
            mainExecutor.shutdownNow()
        }
    }
}
