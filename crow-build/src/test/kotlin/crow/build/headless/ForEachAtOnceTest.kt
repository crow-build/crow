package crow.build.headless

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

/** The daemon stops its headless workers together, so its exit isn't the sum of their stops. */
class ForEachAtOnceTest {
    @Test
    fun everyItemRunsAtTheSameTimeAndAFailureDoesNotStopTheOthers() {
        val started = CountDownLatch(3)
        val metTheOthers = AtomicInteger()
        forEachAtOnce(listOf(1, 2, 3)) { item ->
            started.countDown()
            // Only passes when all three are running together.
            if (started.await(5, TimeUnit.SECONDS)) metTheOthers.incrementAndGet()
            if (item == 1) error("a worker that won't stop")
        }
        assertEquals(3, metTheOthers.get())
    }

    @Test
    fun itReturnsOnlyWhenEveryItemIsDone() {
        val done = AtomicInteger()
        forEachAtOnce(listOf(50L, 200L)) { delay ->
            Thread.sleep(delay)
            done.incrementAndGet()
        }
        assertEquals(2, done.get())
    }
}
