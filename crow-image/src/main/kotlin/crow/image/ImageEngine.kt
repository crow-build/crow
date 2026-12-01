package crow.image

import crow.signals.Resource
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Identifies an image request by its [source], target decode bounds ([width] × [height] in pixels),
 * and optional [variantKey] isolating incompatible decode or transformation variants (for example
 * software-only vs. hardware bitmaps or ordered post-decode transformations).
 *
 * Equality is structural (`data class`), so [source] must implement value `equals`/`hashCode` for
 * memory-cache hits and in-flight request coalescing to work.
 *
 * @param source Platform-understood image source (for example a URL string, file path, URI, or
 *   resource identifier).
 * @param width Target decode width in pixels.
 * @param height Target decode height in pixels.
 * @param variantKey Deterministic variant key; [ImageEngine] never reuses a cached entry or
 *   placeholder whose [variantKey] differs from the requested one.
 */
public data class ImageKey(
    val source: Any,
    val width: Int,
    val height: Int,
    val variantKey: String = "",
)

/**
 * A cancellation handle for an in-flight [ImageEngine.request] or [ImageEngine.prefetch].
 *
 * Calling [cancel] is idempotent and must happen on the UI thread.
 */
public fun interface ImageHandle {
    /**
     * Stops waiting for this request or prefetch. The underlying decode job is cancelled only when
     * no visible or prefetch waiters remain for the key; if only prefetch waiters remain after a
     * visible waiter cancels, the load is demoted back to prefetch priority.
     */
    public fun cancel()
}

/**
 * A weak reference to a cached image: [get] returns the image while something else still holds a
 * strong reference to it, and `null` once it has been reclaimed.
 *
 * Kept behind an interface so `crow-image` stays platform-free while platforms plug in their native
 * weak reference (JVM and Android back this with `java.lang.ref.WeakReference`) and tests can drive
 * collection deterministically.
 *
 * @param I The platform's image type (for example `android.graphics.Bitmap`).
 */
public fun interface WeakRef<out I : Any> {
    /** Returns the referenced image if it has not been garbage-collected, or `null` otherwise. */
    public fun get(): I?
}

/**
 * The platform-free core of image loading (RFC §11.2): a strong LRU memory cache by bytes backed by
 * a weak cache of still-referenced images, reuse of cached variants, coalescing of identical
 * requests, lower-priority prefetching with priority upgrade, and cancellation. Fetching and
 * decoding are supplied by the platform via `load`; the engine decides what runs and what is
 * reused.
 *
 * - The same source is cached per decode size. A request is served by any cached variant that is at
 *   least as large, or that was not downsampled (the source itself was smaller), so a grid
 *   thumbnail and the detail screen's large image share work when they can.
 * - Images evicted from the strong LRU (or too large for it) remain in a weak cache while
 *   referenced elsewhere (for example, by a mounted or recently scrolled-off node), so re-mounting
 *   reuses the live image without decoding again.
 * - Concurrent requests for the same key share one load; it is cancelled when the last waiter
 *   cancels (an item scrolled away before its image arrived).
 * - [prefetch] warms the cache at lower priority than visible [request]s, with at most
 *   `maxConcurrentPrefetches` prefetches running at once and none starting while a visible load is
 *   active. A visible [request] for a key being prefetched joins that load and raises it to visible
 *   priority.
 * - Failures are not cached: the next request retries.
 *
 * **Threading:** All methods must be called on the UI thread, and callbacks are delivered on
 * `main`. `load` runs on `workers`.
 *
 * @param I The platform's image type (for example `android.graphics.Bitmap`).
 * @param maxBytes Maximum byte budget for the strong LRU memory cache.
 * @param sizeOf Returns the memory footprint in bytes of a decoded image.
 * @param widthOf Returns the pixel width of a decoded image.
 * @param heightOf Returns the pixel height of a decoded image.
 * @param workers Coroutine dispatcher used to execute `load` off the UI thread.
 * @param main Coroutine dispatcher bound to the UI thread where results are delivered.
 * @param maxWorkers Maximum total concurrent `load` jobs (visible plus prefetch).
 * @param maxConcurrentPrefetches Maximum concurrent background prefetch jobs when no visible loads
 *   are running or queued.
 * @param weakRef Factory wrapping evicted images in a [WeakRef], or `null` to disable the weak
 *   cache. Defaults to the platform's weak reference implementation.
 * @param load Platform fetch-and-decode suspending function invoked on `workers`.
 */
public class ImageEngine<I : Any>(
    private val maxBytes: Long,
    private val sizeOf: (I) -> Long,
    private val widthOf: (I) -> Int,
    private val heightOf: (I) -> Int,
    private val workers: CoroutineDispatcher,
    main: CoroutineDispatcher,
    private val maxWorkers: Int = Int.MAX_VALUE,
    private val maxConcurrentPrefetches: Int = 2,
    private val weakRef: ((I) -> WeakRef<I>)? = ::platformWeakRef,
    private val load: suspend (ImageKey) -> I,
) {
    private val scope = CoroutineScope(SupervisorJob() + main)

    // Strong memory cache: insertion-ordered LinkedHashMap maintained in LRU order via
    // touchCache().
    private val cache = LinkedHashMap<ImageKey, I>(16)
    private val variants = HashMap<Any, MutableList<ImageKey>>()
    private var bytes = 0L

    private fun touchCache(key: ImageKey): I? {
        val value = cache.remove(key) ?: return null
        cache[key] = value
        return value
    }

    // Weak cache behind the strong LRU: evicted images stay reachable while referenced elsewhere.
    private val weakCache = HashMap<ImageKey, WeakRef<I>>()
    private val weakVariants = HashMap<Any, MutableList<ImageKey>>()
    private var weakOps = 0

    private class Flight<I>(
        val key: ImageKey,
        @Volatile var isVisible: Boolean,
        var writeToCache: Boolean = true,
        val coalescable: Boolean = true,
    ) {
        val waiters = ArrayList<(Result<I>) -> Unit>(2)
        var prefetchWaiters = 0
        var running = false
        var job: Job? = null
    }

    private sealed interface Outcome<out I> {
        data object Yielded : Outcome<Nothing>

        class Done<out I>(val result: Result<I>) : Outcome<I>
    }

    private val inFlight = HashMap<ImageKey, Flight<I>>()
    private val standaloneFlights = LinkedHashSet<Flight<I>>()
    private val visibleQueue = ArrayDeque<Flight<I>>()
    private val prefetchQueue = ArrayDeque<Flight<I>>()

    @Volatile private var activeVisible = 0
    private var activePrefetches = 0

    /**
     * Bytes currently held by the strong LRU memory cache. Untracked snapshot; call on the UI
     * thread.
     */
    public val cachedBytes: Long
        get() = bytes

    /**
     * Number of image loads currently running or queued (visible and prefetch combined). Untracked
     * snapshot; call on the UI thread.
     */
    public val loadsInFlight: Int
        get() = inFlight.size + standaloneFlights.size

    /**
     * Returns a cached image good enough for [key] (exact match, larger variant, or non-downsampled
     * full-size variant), or `null` if none is cached. Checks the strong LRU first, then the weak
     * cache (promoting a weak hit back into the strong LRU). Untracked; call on the UI thread.
     */
    public fun cached(key: ImageKey): I? {
        touchCache(key)?.let {
            return it
        }
        variants[key.source]?.let { list ->
            for (k in list) {
                val image = cache[k] ?: continue
                if (satisfies(k, image, key)) {
                    touchCache(k)
                    return image
                }
            }
        }
        weakCache[key]?.let { ref ->
            val image = ref.get()
            removeWeak(key)
            if (image != null) {
                put(key, image)
                return image
            }
        }
        weakVariants[key.source]?.let { list ->
            var i = 0
            while (i < list.size) {
                val k = list[i]
                val image = weakCache[k]?.get()
                if (image == null) {
                    weakCache.remove(k)
                    list.removeAt(i)
                    continue
                }
                if (satisfies(k, image, key)) {
                    removeWeak(k)
                    put(k, image)
                    return image
                }
                i++
            }
            if (list.isEmpty()) weakVariants.remove(key.source)
        }
        return null
    }

    private fun satisfies(cachedKey: ImageKey, image: I, requested: ImageKey): Boolean {
        if (cachedKey.variantKey != requested.variantKey) return false
        return (cachedKey.width >= requested.width && cachedKey.height >= requested.height) ||
            // Smaller than the box it was decoded for: that is the whole image, good for any box.
            (widthOf(image) < cachedKey.width && heightOf(image) < cachedKey.height)
    }

    /**
     * The largest cached variant of [key]'s source that shares [key]'s [ImageKey.variantKey] and is
     * too small for it (from the strong or weak cache): something to show meanwhile while the full
     * size loads.
     */
    public fun placeholder(key: ImageKey): I? {
        var best: I? = null
        variants[key.source]?.let { list ->
            for (k in list) {
                if (k.variantKey != key.variantKey) continue
                val image = cache[k] ?: continue
                if (best == null || widthOf(image) > widthOf(best)) best = image
            }
        }
        weakVariants[key.source]?.let { list ->
            var i = 0
            while (i < list.size) {
                val k = list[i]
                val image = weakCache[k]?.get()
                if (image == null) {
                    weakCache.remove(k)
                    list.removeAt(i)
                    continue
                }
                if (
                    k.variantKey == key.variantKey &&
                        (best == null || widthOf(image) > widthOf(best))
                ) {
                    best = image
                }
                i++
            }
            if (list.isEmpty()) weakVariants.remove(key.source)
        }
        return best
    }

    /**
     * Loads [key] unless cached, and calls [onResult] on the UI thread when done. Identical
     * concurrent requests share the load; if [key] is currently being prefetched, this request
     * joins that load and raises it to visible priority. The returned handle stops this request
     * from waiting.
     */
    public fun request(key: ImageKey, onResult: (Result<I>) -> Unit): ImageHandle =
        request(key, CachePolicy.Enabled, onResult)

    /**
     * Loads [key] under [memoryCachePolicy] and calls [onResult] on the UI thread when done.
     *
     * - When [CachePolicy.readEnabled] is `true`, a cached hit is delivered synchronously and
     *   in-flight requests for [key] are coalesced.
     * - When [CachePolicy.readEnabled] is `false` ([CachePolicy.WriteOnly] or
     *   [CachePolicy.Disabled]), the memory cache is bypassed and a dedicated load runs.
     * - When [CachePolicy.writeEnabled] is `false` ([CachePolicy.ReadOnly] or
     *   [CachePolicy.Disabled]), the decoded result is not inserted into the memory cache unless
     *   another coalesced waiter requested caching.
     */
    public fun request(
        key: ImageKey,
        memoryCachePolicy: CachePolicy,
        onResult: (Result<I>) -> Unit,
    ): ImageHandle {
        if (memoryCachePolicy.readEnabled) {
            cached(key)?.let { image ->
                onResult(Result.success(image))
                return ImageHandle {}
            }
        }
        val existing = if (memoryCachePolicy.readEnabled) inFlight[key] else null
        val flight: Flight<I>
        if (existing == null) {
            val coalescable = memoryCachePolicy.readEnabled
            flight =
                Flight(
                    key = key,
                    isVisible = true,
                    writeToCache = memoryCachePolicy.writeEnabled,
                    coalescable = coalescable,
                )
            flight.waiters += onResult
            if (coalescable) inFlight[key] = flight else standaloneFlights += flight
            visibleQueue.addLast(flight)
            drain()
        } else {
            flight = existing
            if (memoryCachePolicy.writeEnabled) flight.writeToCache = true
            flight.waiters += onResult
            if (!flight.isVisible) {
                flight.isVisible = true
                if (flight.running) {
                    activePrefetches--
                    activeVisible++
                } else {
                    prefetchQueue.remove(flight)
                    visibleQueue.addLast(flight)
                    drain()
                }
            }
        }
        var cancelled = false
        return ImageHandle {
            if (cancelled) return@ImageHandle
            cancelled = true
            if (!flight.waiters.remove(onResult)) return@ImageHandle
            val stillActive =
                if (flight.coalescable) inFlight[key] === flight else flight in standaloneFlights
            if (flight.waiters.isEmpty() && stillActive) {
                if (flight.prefetchWaiters == 0) {
                    cancelFlight(flight)
                } else {
                    // Visible waiters cancelled while a prefetch handle still wants the key:
                    // demote back to prefetch priority so it never blocks visible work.
                    flight.isVisible = false
                    if (flight.running) {
                        activeVisible--
                        activePrefetches++
                        drain()
                    } else {
                        visibleQueue.remove(flight)
                        prefetchQueue.addFirst(flight)
                        drain()
                    }
                }
            }
        }
    }

    /**
     * Returns a cached image good enough for [key] without suspending, or suspends on a visible
     * [request] (sharing in-flight loads and upgrading prefetches) until it completes. Cancelling
     * the caller cancels its wait, and stops the load if no other waiter remains.
     */
    public suspend fun await(key: ImageKey): I = await(key, CachePolicy.Enabled)

    /** Policy-aware variant of [await] honoring [memoryCachePolicy] for memory reads and writes. */
    public suspend fun await(key: ImageKey, memoryCachePolicy: CachePolicy): I {
        if (memoryCachePolicy.readEnabled) {
            cached(key)?.let {
                return it
            }
        }
        return suspendCancellableCoroutine { cont ->
            val handle =
                request(key, memoryCachePolicy) { result ->
                    if (cont.isActive) cont.resumeWith(result)
                }
            cont.invokeOnCancellation { handle.cancel() }
        }
    }

    /**
     * Observes [key] as a [Resource] owned by the current [crow.signals.Owner]: a cache hit (exact,
     * larger, non-downsampled, or weak-cached) settles synchronously at creation without holding a
     * transition or showing a `Loading` fallback; a cold load suspends under the nearest `Loading`
     * boundary and shares the engine's cache, in-flight coalescing, and prefetch priority upgrade.
     *
     * Must be called on the UI thread inside an active owner; disposing the owner cancels this
     * waiter.
     */
    public fun resource(key: ImageKey): Resource<I> = crow.signals.resource { await(key) }

    /** Policy-aware variant of [resource] honoring [memoryCachePolicy]. */
    public fun resource(key: ImageKey, memoryCachePolicy: CachePolicy): Resource<I> =
        crow.signals.resource { await(key, memoryCachePolicy) }

    /**
     * Observes a tracked [key] as a [Resource] owned by the current [crow.signals.Owner]: switching
     * to a cached key updates at once without a pending flash or transition hold; switching to an
     * uncached key holds the previous image in the committed view until the new one lands and
     * cancels the superseded wait.
     *
     * Must be called on the UI thread inside an active owner; disposing the owner cancels any
     * in-flight wait.
     */
    public fun resource(key: () -> ImageKey): Resource<I> =
        crow.signals.resource(key = key) { k -> await(k) }

    /**
     * Warms the cache for [key] at lower priority than visible [request]s. At most
     * `maxConcurrentPrefetches` prefetches run concurrently, and none start while a visible load is
     * running or queued. A subsequent visible [request] for [key] joins this load and raises it to
     * visible priority.
     *
     * Must be called on the UI thread. The returned [ImageHandle] cancels this prefetch if no other
     * waiter remains.
     */
    public fun prefetch(key: ImageKey): ImageHandle = prefetch(key, CachePolicy.Enabled)

    /** Policy-aware variant of [prefetch] honoring [memoryCachePolicy]. */
    public fun prefetch(key: ImageKey, memoryCachePolicy: CachePolicy): ImageHandle {
        if (maxConcurrentPrefetches <= 0 || maxWorkers <= 0) return ImageHandle {}
        if (memoryCachePolicy.readEnabled && cached(key) != null) return ImageHandle {}
        val existing = if (memoryCachePolicy.readEnabled) inFlight[key] else null
        val flight: Flight<I>
        if (existing == null) {
            val coalescable = memoryCachePolicy.readEnabled
            flight =
                Flight(
                    key = key,
                    isVisible = false,
                    writeToCache = memoryCachePolicy.writeEnabled,
                    coalescable = coalescable,
                )
            flight.prefetchWaiters = 1
            if (coalescable) inFlight[key] = flight else standaloneFlights += flight
            prefetchQueue.addLast(flight)
            drain()
        } else {
            flight = existing
            if (memoryCachePolicy.writeEnabled) flight.writeToCache = true
            flight.prefetchWaiters++
        }
        var cancelled = false
        return ImageHandle {
            if (cancelled) return@ImageHandle
            cancelled = true
            if (flight.prefetchWaiters <= 0) return@ImageHandle
            flight.prefetchWaiters--
            val stillActive =
                if (flight.coalescable) inFlight[key] === flight else flight in standaloneFlights
            if (flight.waiters.isEmpty() && flight.prefetchWaiters == 0 && stillActive) {
                cancelFlight(flight)
            }
        }
    }

    private fun removeActiveFlight(flight: Flight<I>) {
        if (flight.coalescable) inFlight.remove(flight.key) else standaloneFlights.remove(flight)
    }

    private fun isFlightActive(flight: Flight<I>): Boolean =
        if (flight.coalescable) inFlight[flight.key] === flight else flight in standaloneFlights

    private fun cancelFlight(flight: Flight<I>) {
        removeActiveFlight(flight)
        if (flight.running) {
            flight.running = false
            if (flight.isVisible) activeVisible-- else activePrefetches--
            val job = flight.job
            flight.job = null
            job?.cancel()
            drain()
        } else {
            if (flight.isVisible) visibleQueue.remove(flight) else prefetchQueue.remove(flight)
        }
    }

    private fun drain() {
        while (visibleQueue.isNotEmpty() && activeVisible + activePrefetches < maxWorkers) {
            val flight = visibleQueue.removeFirst()
            if (flight.coalescable) {
                val hit = cached(flight.key)
                if (hit != null) {
                    removeActiveFlight(flight)
                    val result = Result.success(hit)
                    for (waiter in flight.waiters.toList()) waiter(result)
                    continue
                }
            }
            flight.running = true
            activeVisible++
            launchFlight(flight)
        }
        val prefetchLimit = minOf(maxConcurrentPrefetches, maxWorkers)
        while (
            visibleQueue.isEmpty() &&
                activeVisible == 0 &&
                prefetchQueue.isNotEmpty() &&
                activePrefetches < prefetchLimit
        ) {
            val flight = prefetchQueue.removeFirst()
            if (flight.coalescable && cached(flight.key) != null) {
                removeActiveFlight(flight)
                continue
            }
            flight.running = true
            activePrefetches++
            launchFlight(flight)
        }
    }

    private fun launchFlight(flight: Flight<I>) {
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val outcome: Outcome<I> =
                    try {
                        withContext(workers) {
                            if (!flight.isVisible && activeVisible > 0) {
                                Outcome.Yielded
                            } else {
                                Outcome.Done(Result.success(load(flight.key)))
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Outcome.Done(Result.failure(e))
                    }
                if (!isFlightActive(flight)) return@launch // cancelled meanwhile
                when (outcome) {
                    is Outcome.Yielded -> {
                        flight.job = null
                        flight.running = false
                        if (flight.isVisible) {
                            activeVisible--
                            visibleQueue.addFirst(flight)
                        } else {
                            activePrefetches--
                            prefetchQueue.addFirst(flight)
                        }
                        drain()
                    }
                    is Outcome.Done -> {
                        removeActiveFlight(flight)
                        flight.running = false
                        flight.job = null
                        if (flight.isVisible) activeVisible-- else activePrefetches--
                        val result = outcome.result
                        if (flight.writeToCache) {
                            result.getOrNull()?.let { put(flight.key, it) }
                        }
                        for (waiter in flight.waiters.toList()) waiter(result)
                        drain()
                    }
                }
            }
        flight.job = job
        job.start()
    }

    private fun put(key: ImageKey, image: I) {
        removeWeak(key)
        val size = sizeOf(image)
        if (size > maxBytes) {
            // Larger than the whole strong cache: don't evict everything for it, but keep a weak
            // reference.
            putWeak(key, image)
            return
        }
        cache.remove(key)?.let { bytes -= sizeOf(it) }
        cache[key] = image
        bytes += size
        val list = variants.getOrPut(key.source) { ArrayList(2) }
        if (key !in list) list += key
        trimTo(maxBytes)
    }

    /**
     * Evicts least recently used images into the weak cache until the strong LRU cache holds at
     * most [target] bytes (used on memory-pressure trims). When [target] is `<= 0`, also sweeps
     * cleared entries from the weak cache. Call on the UI thread.
     */
    public fun trimTo(target: Long) {
        val iterator = cache.entries.iterator()
        while (bytes > target && iterator.hasNext()) {
            val (k, image) = iterator.next()
            iterator.remove()
            bytes -= sizeOf(image)
            variants[k.source]?.let { list ->
                list.remove(k)
                if (list.isEmpty()) variants.remove(k.source)
            }
            putWeak(k, image)
        }
        if (target <= 0L) cleanWeakCache()
    }

    private fun putWeak(key: ImageKey, image: I) {
        val makeRef = weakRef ?: return
        weakCache[key] = makeRef(image)
        val list = weakVariants.getOrPut(key.source) { ArrayList(2) }
        if (key !in list) list += key
        if (++weakOps >= WEAK_CLEAN_INTERVAL) cleanWeakCache()
    }

    private fun removeWeak(key: ImageKey) {
        if (weakCache.remove(key) != null) {
            weakVariants[key.source]?.let { list ->
                list.remove(key)
                if (list.isEmpty()) weakVariants.remove(key.source)
            }
        }
    }

    private fun cleanWeakCache() {
        weakOps = 0
        val iterator = weakCache.entries.iterator()
        while (iterator.hasNext()) {
            val (k, ref) = iterator.next()
            if (ref.get() == null) {
                iterator.remove()
                weakVariants[k.source]?.let { list ->
                    list.remove(k)
                    if (list.isEmpty()) weakVariants.remove(k.source)
                }
            }
        }
    }
}

private const val WEAK_CLEAN_INTERVAL = 32

/**
 * Computes the decode dimensions (`width to height` in pixels) for a [srcW] × [srcH] image so it
 * covers a [boxW] × [boxH] container while preserving aspect ratio and never upscaling.
 *
 * Each returned dimension is at least `1`. Callers must supply positive [srcW] and [srcH].
 */
public fun coverSize(srcW: Int, srcH: Int, boxW: Int, boxH: Int): Pair<Int, Int> {
    val scale = minOf(1.0, maxOf(boxW.toDouble() / srcW, boxH.toDouble() / srcH))
    return maxOf(1, (srcW * scale).toInt()) to maxOf(1, (srcH * scale).toInt())
}
