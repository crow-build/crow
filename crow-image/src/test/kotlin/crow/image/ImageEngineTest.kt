package crow.image

import crow.signals.LoadingBoundary
import crow.signals.Resource
import crow.signals.catchErrors
import crow.signals.flush
import crow.signals.loadingBoundary
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.signal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** A fake image: a decoded size, its byte count = w * h. */
private data class Img(val w: Int, val h: Int, val tag: String = "")

/** An engine whose loads complete when the test says so. */
private class Rig(
    maxBytes: Long = 1_000_000,
    maxWorkers: Int = Int.MAX_VALUE,
    maxConcurrentPrefetches: Int = 2,
    workers: CoroutineDispatcher = Dispatchers.Unconfined,
    usePlatformWeakRef: Boolean = false,
    val sourceSize: (Any) -> Pair<Int, Int> = { 1000 to 1000 },
) {
    val loads = ArrayList<ImageKey>()
    val cancelled = ArrayList<ImageKey>()
    val pending = HashMap<ImageKey, CompletableDeferred<Img>>()

    /**
     * Images considered reachable outside the strong cache in deterministic weak-cache tests
     * (avoids relying on non-deterministic GC timing when checking eviction).
     */
    val retained = HashSet<Img>()

    val engine =
        ImageEngine<Img>(
            maxBytes = maxBytes,
            sizeOf = { (it.w * it.h).toLong() },
            widthOf = { it.w },
            heightOf = { it.h },
            workers = workers,
            main = Dispatchers.Unconfined,
            maxWorkers = maxWorkers,
            maxConcurrentPrefetches = maxConcurrentPrefetches,
            weakRef =
                if (usePlatformWeakRef) ::platformWeakRef
                else { img -> WeakRef { img.takeIf { it in retained } } },
        ) { key ->
            loads += key
            try {
                CompletableDeferred<Img>().also { pending[key] = it }.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelled += key
                throw e
            }
        }

    /** Completes the load of [key] as a decode fitting the source into the box (never upscaled). */
    fun finish(key: ImageKey): Img {
        val (sw, sh) = sourceSize(key.source)
        val scale = minOf(1.0, key.width.toDouble() / sw, key.height.toDouble() / sh)
        val img = Img((sw * scale).toInt(), (sh * scale).toInt(), key.source.toString())
        val deferred = pending.remove(key) ?: error("No pending load for $key")
        deferred.complete(img)
        return img
    }
}

class ImageEngineTest {
    @Test
    fun identicalRequestsShareOneLoad() {
        val rig = Rig()
        val key = ImageKey("a", 100, 100)
        val results = ArrayList<Img?>()
        rig.engine.request(key) { results += it.getOrNull() }
        rig.engine.request(key) { results += it.getOrNull() }
        assertEquals(1, rig.loads.size)
        rig.finish(key)
        assertEquals(2, results.size)
        assertSame(results[0], results[1])
        assertEquals(0, rig.engine.loadsInFlight)
    }

    @Test
    fun aCachedImageIsServedSynchronously() {
        val rig = Rig()
        val key = ImageKey("a", 100, 100)
        rig.engine.request(key) {}
        rig.finish(key)
        var served: Img? = null
        rig.engine.request(key) { served = it.getOrNull() }
        assertEquals(Img(100, 100, "a"), served)
        assertEquals(1, rig.loads.size)
    }

    @Test
    fun aLargerVariantServesASmallerRequestAndASmallerOneIsAPlaceholder() {
        val rig = Rig()
        val big = ImageKey("a", 400, 400)
        rig.engine.request(big) {}
        rig.finish(big)
        assertEquals(Img(400, 400, "a"), rig.engine.cached(ImageKey("a", 100, 100)))
        val huge = ImageKey("a", 800, 800)
        assertNull(rig.engine.cached(huge))
        assertEquals(Img(400, 400, "a"), rig.engine.placeholder(huge))
    }

    @Test
    fun aVariantThatWasNotDownsampledServesAnySize() {
        val rig = Rig(sourceSize = { 96 to 96 }) // a small sprite
        val thumb = ImageKey("sprite", 200, 200)
        rig.engine.request(thumb) {}
        rig.finish(thumb) // decoded at its own 96 x 96: the whole image
        assertEquals(Img(96, 96, "sprite"), rig.engine.cached(ImageKey("sprite", 1000, 1000)))
    }

    @Test
    fun theLoadIsCancelledWhenTheLastWaiterCancels() {
        val rig = Rig()
        val key = ImageKey("a", 100, 100)
        val first = rig.engine.request(key) { error("cancelled request delivered") }
        val second = rig.engine.request(key) { error("cancelled request delivered") }
        first.cancel()
        assertEquals(1, rig.engine.loadsInFlight)
        second.cancel()
        assertEquals(0, rig.engine.loadsInFlight)
        assertEquals(listOf(key), rig.cancelled) // the load itself stopped
        // A new request starts a new load.
        rig.engine.request(key) {}
        assertEquals(2, rig.loads.size)
    }

    @Test
    fun failuresAreDeliveredAndNotCached() {
        val rig = Rig()
        val key = ImageKey("broken", 100, 100)
        var error: Throwable? = null
        rig.engine.request(key) { error = it.exceptionOrNull() }
        rig.pending.getValue(key).completeExceptionally(IllegalStateException("404"))
        assertEquals("404", error?.message)
        assertNull(rig.engine.cached(key))
        rig.engine.request(key) {}
        assertEquals(2, rig.loads.size) // retried
    }

    @Test
    fun theCacheEvictsLeastRecentlyUsedByBytes() {
        val rig = Rig(maxBytes = 25_000)
        for (s in listOf("a", "b", "c")) {
            val k = ImageKey(s, 100, 100) // 10,000 bytes each
            rig.engine.request(k) {}
            rig.finish(k)
        }
        assertNull(rig.engine.cached(ImageKey("a", 100, 100))) // evicted first
        assertEquals(20_000, rig.engine.cachedBytes)
        rig.engine.cached(ImageKey("b", 100, 100)) // b used: c is now the oldest
        val d = ImageKey("d", 100, 100)
        rig.engine.request(d) {}
        rig.finish(d)
        assertNull(rig.engine.cached(ImageKey("c", 100, 100)))
        rig.engine.trimTo(0)
        assertEquals(0, rig.engine.cachedBytes)
    }

    @Test
    fun anEvictedImageStillReferencedIsServedWithoutALoad() {
        // Test with the real platform WeakReference (platformWeakRef) first.
        val platformRig = Rig(maxBytes = 15_000, usePlatformWeakRef = true)
        val a = ImageKey("a", 100, 100) // 10,000 bytes
        val b = ImageKey("b", 100, 100) // 10,000 bytes
        var heldA: Img? = null
        platformRig.engine.request(a) { heldA = it.getOrNull() }
        platformRig.finish(a)
        assertNotNull(heldA)

        // Loading b evicts a from the 15 KB strong LRU into the weak cache.
        platformRig.engine.request(b) {}
        platformRig.finish(b)
        assertEquals(10_000, platformRig.engine.cachedBytes)

        // Because heldA still references a, cached() and request() serve it synchronously with no
        // reload.
        assertSame(heldA, platformRig.engine.cached(a))
        var servedA: Img? = null
        platformRig.engine.request(a) { servedA = it.getOrNull() }
        assertSame(heldA, servedA)
        assertEquals(2, platformRig.loads.size)

        // Even after trimTo(0) empties the strong LRU, a still-referenced image is served from weak
        // cache.
        platformRig.engine.trimTo(0)
        assertEquals(0, platformRig.engine.cachedBytes)
        assertSame(heldA, platformRig.engine.cached(a))
        assertEquals(2, platformRig.loads.size)

        // Variant reuse and placeholder also consult the weak cache, and once unreferenced it
        // reloads.
        val rig = Rig(maxBytes = 200_000)
        val bigA = ImageKey("photo", 400, 400) // 160,000 bytes
        val bigB = ImageKey("other", 400, 400) // 160,000 bytes
        rig.engine.request(bigA) { rig.retained += it.getOrThrow() }
        val imgBigA = rig.finish(bigA)
        rig.engine.request(bigB) {}
        rig.finish(bigB) // evicts bigA into the weak cache

        // Smaller request is satisfied by the weak-cached larger variant; larger request uses it as
        // placeholder.
        assertSame(imgBigA, rig.engine.placeholder(ImageKey("photo", 800, 800)))
        assertSame(imgBigA, rig.engine.cached(ImageKey("photo", 100, 100)))
        assertEquals(2, rig.loads.size)

        // Evict bigA again, then drop the external reference: weak cache misses and request()
        // reloads.
        rig.engine.trimTo(0)
        rig.retained.clear()
        assertNull(rig.engine.cached(bigA))
        rig.engine.request(bigA) {}
        assertEquals(3, rig.loads.size)
    }

    @Test
    fun prefetchesNeverDelayAVisibleRequest() {
        // Single worker makes the execution order between queued prefetches and visible requests
        // observable.
        val rig = Rig(maxWorkers = 1)
        val first = ImageKey("first", 100, 100)
        val p1 = ImageKey("p1", 100, 100)
        val p2 = ImageKey("p2", 100, 100)
        val p3 = ImageKey("p3", 100, 100)
        val v1 = ImageKey("v1", 100, 100)
        val v2 = ImageKey("v2", 100, 100)

        // Start a prefetch occupying the single worker, then queue more prefetches and two visible
        // requests.
        rig.engine.prefetch(first)
        assertEquals(listOf(first), rig.loads)

        rig.engine.prefetch(p1)
        rig.engine.prefetch(p2)
        rig.engine.request(v1) {}
        rig.engine.prefetch(p3)
        rig.engine.request(v2) {}

        // While the single worker is busy with `first`, nothing else has started.
        assertEquals(listOf(first), rig.loads)

        // When `first` finishes, visible requests v1 and v2 run before any queued prefetch (p1, p2,
        // p3).
        rig.finish(first)
        assertEquals(listOf(first, v1), rig.loads)

        rig.finish(v1)
        assertEquals(listOf(first, v1, v2), rig.loads)

        // Only after all visible requests complete do the queued prefetches drain in order.
        rig.finish(v2)
        assertEquals(listOf(first, v1, v2, p1), rig.loads)

        rig.finish(p1)
        assertEquals(listOf(first, v1, v2, p1, p2), rig.loads)

        rig.finish(p2)
        assertEquals(listOf(first, v1, v2, p1, p2, p3), rig.loads)
        rig.finish(p3)
        assertEquals(0, rig.engine.loadsInFlight)
    }

    @Test
    fun concurrentPrefetchesAreBoundedAndWaitForActiveVisibleLoads() {
        val rig = Rig(maxConcurrentPrefetches = 2)
        val v = ImageKey("v", 100, 100)
        val p1 = ImageKey("p1", 100, 100)
        val p2 = ImageKey("p2", 100, 100)
        val p3 = ImageKey("p3", 100, 100)

        // While a visible load is active, prefetches wait in the queue.
        rig.engine.request(v) {}
        rig.engine.prefetch(p1)
        rig.engine.prefetch(p2)
        rig.engine.prefetch(p3)
        assertEquals(listOf(v), rig.loads)

        // Once the visible load finishes, at most maxConcurrentPrefetches (2) start at once.
        rig.finish(v)
        assertEquals(listOf(v, p1, p2), rig.loads)

        rig.finish(p1)
        assertEquals(listOf(v, p1, p2, p3), rig.loads)
        rig.finish(p2)
        rig.finish(p3)
        assertEquals(0, rig.engine.loadsInFlight)
    }

    @Test
    fun aPrefetchUpgradedByAVisibleRequestCompletesOnce() {
        // 1. Upgrading an already-running prefetch joins it and completes once.
        val rig = Rig()
        val running = ImageKey("running", 100, 100)
        val preHandle = rig.engine.prefetch(running)
        assertEquals(1, rig.loads.size)

        var served: Img? = null
        rig.engine.request(running) { served = it.getOrNull() }
        assertEquals(1, rig.loads.size) // joined the in-flight prefetch

        // Cancelling the prefetch handle does not cancel the upgraded visible load.
        preHandle.cancel()
        assertEquals(1, rig.engine.loadsInFlight)

        val expected = rig.finish(running)
        assertSame(expected, served)
        assertEquals(1, rig.loads.size)
        assertEquals(0, rig.engine.loadsInFlight)

        // 2. Upgrading a queued prefetch on a single worker raises it to visible priority ahead of
        // older prefetches.
        val single = Rig(maxWorkers = 1)
        val p0 = ImageKey("p0", 100, 100)
        val p1 = ImageKey("p1", 100, 100)
        val p2 = ImageKey("p2", 100, 100)

        single.engine.prefetch(p0) // occupies the single worker
        single.engine.prefetch(p1) // queued first
        single.engine.prefetch(p2) // queued second

        var upgradedServed: Img? = null
        single.engine.request(p2) {
            upgradedServed = it.getOrNull()
        } // upgrades p2 to visible priority

        single.finish(p0)
        // p2 runs before p1 because it was raised to visible priority.
        assertEquals(listOf(p0, p2), single.loads)

        val expectedP2 = single.finish(p2)
        assertSame(expectedP2, upgradedServed)
        assertEquals(1, single.loads.count { it == p2 })

        // Now p1 runs and completes.
        assertEquals(listOf(p0, p2, p1), single.loads)
        single.finish(p1)
        assertEquals(0, single.engine.loadsInFlight)
    }

    @Test
    fun cancellingAPrefetchStopsItAndFreesItsSlot() {
        val rig = Rig(maxConcurrentPrefetches = 1)
        val p1 = ImageKey("p1", 100, 100)
        val p2 = ImageKey("p2", 100, 100)

        val h1 = rig.engine.prefetch(p1)
        val h2 = rig.engine.prefetch(p2)
        assertEquals(listOf(p1), rig.loads)

        h1.cancel()
        assertEquals(listOf(p1), rig.cancelled)
        assertEquals(listOf(p1, p2), rig.loads) // p2 immediately took the freed prefetch slot

        h2.cancel()
        assertEquals(listOf(p1, p2), rig.cancelled)
        assertEquals(0, rig.engine.loadsInFlight)
    }

    @Test
    fun anOversizedImageStaysReachableInTheWeakCacheWhileReferenced() {
        val rig = Rig(maxBytes = 5_000, usePlatformWeakRef = true)
        val huge = ImageKey("huge", 100, 100) // 10,000 bytes > 5,000 maxBytes
        var held: Img? = null
        rig.engine.request(huge) { held = it.getOrNull() }
        rig.finish(huge)
        assertNotNull(held)
        assertEquals(0, rig.engine.cachedBytes) // did not enter strong LRU
        assertSame(held, rig.engine.cached(huge)) // served from weak cache without reloading
        assertEquals(1, rig.loads.size)
    }

    @Test
    fun aColdResourceWaitsUnderALoadingBoundaryAndRevealsWhenLoaded() {
        val rig = Rig()
        val key = ImageKey("hero", 200, 200)
        val shown = ArrayList<Img>()
        lateinit var boundary: LoadingBoundary
        val dispose = root { d ->
            val img = rig.engine.resource(key)
            loadingBoundary { b ->
                boundary = b
                renderEffect({ img.value }) { v, _ -> shown += v }
            }
            d
        }
        try {
            flush()
            assertTrue(boundary.isLoading.value)
            assertFalse(boundary.isRevealed)
            assertEquals(emptyList(), shown)
            assertEquals(listOf(key), rig.loads)

            val expected = rig.finish(key)
            flush()
            assertFalse(boundary.isLoading.value)
            assertTrue(boundary.isRevealed)
            assertEquals(listOf(expected), shown)
        } finally {
            dispose()
        }
    }

    @Test
    fun aCachedResourceSettlesSynchronouslyWithoutLoadingOrHolding() {
        val rig = Rig()
        val big = ImageKey("photo", 400, 400)
        rig.engine.request(big) {}
        val expected = rig.finish(big)

        val thumb = ImageKey("photo", 100, 100) // satisfied by the cached 400x400 variant
        val shown = ArrayList<Img>()
        lateinit var boundary: LoadingBoundary
        lateinit var img: Resource<Img>
        val dispose = root { d ->
            img = rig.engine.resource(thumb)
            loadingBoundary { b ->
                boundary = b
                renderEffect({ img.value }) { v, _ -> shown += v }
            }
            d
        }
        try {
            // Settled at creation without suspending: revealed immediately, no new load started.
            assertTrue(boundary.isRevealed)
            assertFalse(boundary.isLoading.value)
            assertFalse(img.isPending)
            flush()
            assertEquals(listOf(expected), shown)
            assertEquals(1, rig.loads.size)
        } finally {
            dispose()
        }
    }

    @Test
    fun aResourceSharesInFlightLoadsAndUpgradesPrefetches() {
        // 1. Coalesces with an in-flight request().
        val rig = Rig()
        val key = ImageKey("shared", 100, 100)
        var requested: Img? = null
        rig.engine.request(key) { requested = it.getOrNull() }

        lateinit var res: Resource<Img>
        val dispose1 = root { d ->
            res = rig.engine.resource(key)
            d
        }
        try {
            assertEquals(1, rig.loads.size)
            val expected = rig.finish(key)
            flush()
            assertSame(expected, requested)
            assertSame(expected, res.value)
        } finally {
            dispose1()
        }

        // 2. Upgrades a queued prefetch ahead of older prefetches on a single worker.
        val single = Rig(maxWorkers = 1)
        val p0 = ImageKey("p0", 100, 100)
        val p1 = ImageKey("p1", 100, 100)
        val p2 = ImageKey("p2", 100, 100)
        single.engine.prefetch(p0)
        single.engine.prefetch(p1)
        val p2Prefetch = single.engine.prefetch(p2)

        lateinit var upgraded: Resource<Img>
        val dispose2 = root { d ->
            upgraded = single.engine.resource(p2)
            d
        }
        try {
            // Cancelling the prefetch handle keeps the upgraded visible load alive for the
            // resource.
            p2Prefetch.cancel()
            single.finish(p0)
            assertEquals(listOf(p0, p2), single.loads)

            val expectedP2 = single.finish(p2)
            flush()
            assertSame(expectedP2, upgraded.value)
            assertEquals(listOf(p0, p2, p1), single.loads)
            single.finish(p1)
        } finally {
            dispose2()
        }
    }

    @Test
    fun disposingTheOwnerOrChangingTheKeyCancelsTheWaiterAndHoldsTransitions() {
        // 1. Disposing the sole resource waiter cancels the underlying engine load.
        val rig = Rig()
        val lone = ImageKey("lone", 100, 100)
        val disposeLone = root { d ->
            rig.engine.resource(lone)
            d
        }
        assertEquals(1, rig.engine.loadsInFlight)
        disposeLone()
        flush()
        assertEquals(0, rig.engine.loadsInFlight)
        assertEquals(listOf(lone), rig.cancelled)

        // 2. Disposing a resource waiter while another request() still waits keeps the flight
        // running.
        val shared = ImageKey("shared", 100, 100)
        var otherServed: Img? = null
        rig.engine.request(shared) { otherServed = it.getOrNull() }
        val disposeShared = root { d ->
            rig.engine.resource(shared)
            d
        }
        disposeShared()
        flush()
        assertEquals(1, rig.engine.loadsInFlight)
        val expectedShared = rig.finish(shared)
        assertSame(expectedShared, otherServed)

        // 3. Reactive key: holds the previous image during a cold switch, cancels superseded runs,
        //    and switches at once to a cached key.
        val k1 = ImageKey("k1", 100, 100)
        val k2 = ImageKey("k2", 100, 100)
        val k3 = ImageKey("k3", 100, 100)
        val activeKey = signal(k1)
        val shown = ArrayList<Img>()
        lateinit var tracked: Resource<Img>
        val disposeTracked = root { d ->
            tracked = rig.engine.resource { activeKey.value }
            renderEffect({ tracked.value }) { v, _ -> shown += v }
            d
        }
        try {
            val img1 = rig.finish(k1)
            flush()
            assertEquals(listOf(img1), shown)
            assertFalse(tracked.isPending)

            // Switch to k2 (cold): holds img1 on screen while pending.
            activeKey.value = k2
            flush()
            assertTrue(tracked.isPending)
            assertEquals(listOf(img1), shown)

            // Switch to k3 before k2 finishes: k2's engine flight is cancelled.
            activeKey.value = k3
            flush()
            assertTrue(k2 in rig.cancelled)
            val img3 = rig.finish(k3)
            flush()
            assertFalse(tracked.isPending)
            assertEquals(listOf(img1, img3), shown)

            // Switch back to k1 (already cached): settles synchronously with no new load or pending
            // state.
            val loadsBefore = rig.loads.size
            activeKey.value = k1
            flush()
            assertFalse(tracked.isPending)
            assertEquals(loadsBefore, rig.loads.size)
            assertEquals(listOf(img1, img3, img1), shown)
        } finally {
            disposeTracked()
        }
    }

    @Test
    fun aFailedResourceRoutesToErrorBoundaryAndReloadRetries() {
        val rig = Rig()
        val key = ImageKey("flaky", 100, 100)
        val errors = ArrayList<String>()
        val shown = ArrayList<Img>()
        lateinit var img: Resource<Img>
        val dispose = root { d ->
            img = rig.engine.resource(key)
            catchErrors({ errors += it.message.orEmpty() }) {
                renderEffect({ img.value }) { v, _ -> shown += v }
            }
            d
        }
        try {
            rig.pending.getValue(key).completeExceptionally(IllegalStateException("503"))
            flush()
            assertEquals(listOf("503"), errors)
            assertEquals("503", img.error?.message)
            assertEquals(emptyList(), shown)

            // Failure was not cached: reload() starts a fresh engine load and settles on success.
            img.reload()
            flush()
            assertEquals(2, rig.loads.size)
            val expected = rig.finish(key)
            flush()
            assertNull(img.error)
            assertEquals(listOf(expected), shown)
        } finally {
            dispose()
        }
    }
}

class CoverSizeTest {
    @Test
    fun coversTheBoxKeepingTheAspectRatioAndNeverUpscales() {
        assertEquals(
            400 to 300,
            coverSize(4000, 3000, 400, 200),
        ) // landscape into a wide box: width covers
        assertEquals(400 to 300, coverSize(4000, 3000, 200, 300)) // height covers
        assertEquals(96 to 96, coverSize(96, 96, 720, 720)) // a sprite is never upscaled
        assertEquals(
            200 to 400,
            coverSize(1000, 2000, 200, 200),
        ) // portrait into a square: cropped later
        assertEquals(
            1 to 1000,
            coverSize(10, 10000, 1, 0),
        ) // a degenerate box: still covered, never 0
        assertEquals(1 to 1, coverSize(1000, 1000, 0, 0))
    }
}
