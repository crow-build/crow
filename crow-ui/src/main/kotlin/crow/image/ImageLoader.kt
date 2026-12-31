package crow.image

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import crow.runtime.MemoryPressure
import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.signals.Crow
import crow.signals.Resource
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.asCoroutineDispatcher

/**
 * Legacy wrapper forcing [ImageLoader] to decode [source] into a software [Bitmap] (`ARGB_8888`).
 *
 * Retained for source compatibility with v1 callers; prefer [ImageRequest] with `allowHardware =
 * false` (IMAGE-V2.md §3.1).
 */
@Deprecated(
    message = "Use ImageRequest(source) { allowHardware = false } instead.",
    replaceWith = ReplaceWith("ImageRequest(source) { allowHardware = false }"),
)
public data class SoftwareSource(val source: Any)

/**
 * Legacy synchronous transport that fetches raw encoded image bytes for a source (v1 API).
 *
 * Prefer registering a suspending [Fetcher.Factory] on [ImageLoader.Builder.components] for full
 * streaming, MIME type, header, and [DiskCache] integration (IMAGE-V2.md §6).
 */
@Deprecated(
    "Register a Fetcher.Factory via ImageLoader.Builder(context).components { add(...) } instead."
)
public fun interface ImageFetcher {
    /**
     * Returns the encoded image bytes for [source], or `null` to fall back to [ImageLoader]'s
     * built-in fetchers. Runs on a background worker thread.
     */
    public fun fetch(source: Any): ByteArray?
}

/**
 * Android image loader for Crow (RFC §11.2, IMAGE-V2.md), backed by pure-JVM [ImageEngine],
 * [ComponentRegistry], and crash-safe [FileDiskCache].
 *
 * [ImageEngine] owns the strong LRU + weak memory cache, `variantKey`-isolated reuse, in-flight
 * request coalescing, priority scheduling, and cancellation. This class adds Android fetching, HTTP
 * caching (`Cache-Control`, `ETag`/`If-None-Match` `304`, custom headers), platform decoding
 * (`ImageDecoder` on API 28+ with hardware FD guard and `AnimatedImageDrawable`; `BitmapFactory` +
 * `ExifInterface` on API 26–27), and post-decode [Transformation] execution.
 *
 * Obtain an instance via:
 * - [crow.ui.LocalImageLoader] (explicit DI / test override),
 * - [ProcessHost] via [ImageLoader.ProcessKey] (automatic inside `CrowApplication`),
 * - [ImageLoader.get] (fallback for plain `android.app.Application` hosts), or
 * - [ImageLoader.Builder] for custom caches, transports, decoders, and fetchers.
 */
public class ImageLoader
private constructor(
    context: Context,
    memoryCacheMaxBytes: Long,
    override val diskCache: DiskCache?,
    userComponents: ComponentRegistry,
    private val httpTransport: HttpTransport,
    private val workerCount: Int,
    maxConcurrentPrefetches: Int,
    registerComponentCallbacks: Boolean,
) : PipelineContext, AutoCloseable {
    private val app: Context = context.applicationContext
    private val resources = app.resources
    private val configuredMemoryBudget: Long = memoryCacheMaxBytes
    private val lowRamDevice: Boolean = isLowRamDevice(app)
    private val fdCheckCount = AtomicInteger(0)
    @Volatile private var hasAvailableFds: Boolean = true

    /**
     * Legacy v1 custom fetcher consulted before built-in fetchers for non-[Bitmap], non-resource
     * sources. Bridged internally into the v2 [ComponentRegistry] pipeline for source
     * compatibility.
     */
    @Deprecated(
        "Register a Fetcher.Factory via ImageLoader.Builder(context).components { add(...) } instead."
    )
    @Suppress("DEPRECATION") // Property itself is deprecated alongside its legacy type.
    @Volatile
    public var fetcher: ImageFetcher? = null

    private val executor: ExecutorService =
        Executors.newFixedThreadPool(workerCount) { r ->
            Thread(r, "crow-image").apply { isDaemon = true }
        }
    private val workers = executor.asCoroutineDispatcher()

    /**
     * Effective ordered [ComponentRegistry] combining user-registered components (first) with
     * Crow's built-in Android mappers, keyers, fetchers, and decoders.
     */
    override val components: ComponentRegistry =
        ComponentRegistry.Builder()
            .addAll(userComponents)
            .add(
                Mapper<Uri, String> { uri, _ ->
                    if (
                        uri.scheme.equals("http", ignoreCase = true) ||
                            uri.scheme.equals("https", ignoreCase = true)
                    ) {
                        uri.toString()
                    } else {
                        null
                    }
                }
            )
            .add(Keyer<File> { file, _ -> "file:${file.absolutePath}" })
            .add(Fetcher.Factory { data, options, _ -> createLegacyFetcher(data, options) })
            .add(Fetcher.Factory { data, _, _ -> createBitmapFetcher(data) })
            .add(Fetcher.Factory { data, options, _ -> createResourceFetcher(data, options) })
            .add(Fetcher.Factory { data, _, _ -> createFileFetcher(data) })
            .add(Fetcher.Factory { data, _, _ -> createAndroidUriFetcher(data) })
            .add(HttpFetcher.Factory(httpTransport))
            .add(
                Decoder.Factory { result, options, _ ->
                    createPlatformBitmapDecoder(result, options)
                }
            )
            .build()

    // Reference-counted map from in-flight ImageKey to its full ImageRequest (headers, policies,
    // transformations, extras). Cleaned up when the last waiter finishes or cancels.
    private class RequestSlot(
        @Volatile var request: ImageRequest,
        val refs: AtomicInteger = AtomicInteger(1),
    )

    private val activeRequests = ConcurrentHashMap<ImageKey, RequestSlot>()

    /**
     * The underlying pure-JVM [ImageEngine] managing the in-memory [Bitmap] cache, request
     * coalescing, prefetch priority queue, and worker concurrency.
     */
    public val engine: ImageEngine<Bitmap> =
        ImageEngine(
            maxBytes = memoryCacheMaxBytes,
            sizeOf = { it.allocationByteCount.toLong() },
            widthOf = { it.width },
            heightOf = { it.height },
            workers = workers,
            main = kotlinx.coroutines.Dispatchers.Crow,
            maxWorkers = workerCount,
            maxConcurrentPrefetches = maxConcurrentPrefetches,
            load = { key -> decodeKey(key) },
        )

    private val componentCallbacks: ComponentCallbacks2? =
        if (registerComponentCallbacks) {
            object : ComponentCallbacks2 {
                    override fun onTrimMemory(level: Int) {
                        @Suppress(
                            "DEPRECATION"
                        ) // Platform trim constants remain the zero-AndroidX signal on API 26+.
                        when {
                            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> engine.trimTo(0)
                            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ->
                                engine.trimTo(engine.cachedBytes / 2)
                            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ->
                                engine.trimTo(0)
                            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ->
                                engine.trimTo(engine.cachedBytes / 2)
                        }
                    }

                    override fun onConfigurationChanged(newConfig: Configuration) {}

                    @Deprecated("Superseded by onTrimMemory")
                    override fun onLowMemory() = engine.trimTo(0)
                }
                .also { app.registerComponentCallbacks(it) }
        } else {
            null
        }

    /**
     * Releases worker threads, unregisters memory callbacks, and closes [diskCache].
     *
     * Invoked automatically when a [ProcessHost]-scoped loader's owner disposes; do not call on the
     * process-wide fallback singleton returned by [ImageLoader.get].
     */
    override fun close() {
        componentCallbacks?.let { app.unregisterComponentCallbacks(it) }
        executor.shutdown()
        diskCache?.close()
    }

    /**
     * Warms the memory and disk caches for [source] at [widthPx] × [heightPx] px at lower priority
     * than visible requests. Call on the main thread.
     */
    public fun prefetch(source: Any, widthPx: Int, heightPx: Int): ImageHandle {
        if (widthPx <= 0 || heightPx <= 0) return ImageHandle {}
        val request = normalizeRequest(source, allowHardware = true)
        return prefetch(request, widthPx, heightPx)
    }

    /**
     * Warms the memory and disk caches for [request] at [widthPx] × [heightPx] px at lower priority
     * than visible requests. Call on the main thread.
     */
    public fun prefetch(request: ImageRequest, widthPx: Int, heightPx: Int): ImageHandle {
        if (widthPx <= 0 || heightPx <= 0) return ImageHandle {}
        val normalized = normalizeRequest(request, request.allowHardware)
        val key = keyFor(normalized, widthPx, heightPx)
        retainRequest(key, normalized)
        val inner = engine.prefetch(key, normalized.memoryCachePolicy)
        var released = false
        return ImageHandle {
            if (!released) {
                released = true
                releaseRequest(key)
            }
            inner.cancel()
        }
    }

    /**
     * Starts an asynchronous load for [request] at [widthPx] × [heightPx] px and delivers the
     * [Bitmap] result to [onResult] on the main thread.
     */
    public fun request(
        request: ImageRequest,
        widthPx: Int,
        heightPx: Int,
        onResult: (Result<Bitmap>) -> Unit,
    ): ImageHandle {
        val normalized = normalizeRequest(request, request.allowHardware)
        val key = keyFor(normalized, widthPx, heightPx)
        if (normalized.memoryCachePolicy.readEnabled) {
            engine.cached(key)?.let { hit ->
                onResult(Result.success(hit))
                return ImageHandle {}
            }
        }
        retainRequest(key, normalized)
        var released = false
        fun releaseOnce() {
            if (!released) {
                released = true
                releaseRequest(key)
            }
        }
        val inner =
            engine.request(key, normalized.memoryCachePolicy) { result ->
                releaseOnce()
                onResult(result)
            }
        return ImageHandle {
            releaseOnce()
            inner.cancel()
        }
    }

    /**
     * Suspends until [request] is loaded and decoded for [widthPx] × [heightPx] px (returning
     * immediately without suspending on a memory-cache hit). Usable outside UI code.
     */
    public suspend fun execute(request: ImageRequest, widthPx: Int, heightPx: Int): Bitmap {
        val normalized = normalizeRequest(request, request.allowHardware)
        val key = keyFor(normalized, widthPx, heightPx)
        if (normalized.memoryCachePolicy.readEnabled) {
            engine.cached(key)?.let {
                return it
            }
        }
        retainRequest(key, normalized)
        return try {
            engine.await(key, normalized.memoryCachePolicy)
        } finally {
            releaseRequest(key)
        }
    }

    /**
     * Observes [source], decoded to cover [widthPx] × [heightPx] px (rounded up to a 32 px grid),
     * as a [Resource] scoped to the current reactive owner (RFC §11.2).
     */
    public fun imageResource(
        source: Any,
        widthPx: Int,
        heightPx: Int,
        allowHardware: Boolean = true,
    ): Resource<Bitmap> {
        val request = normalizeRequest(source, allowHardware)
        return imageResource(request, widthPx, heightPx)
    }

    /**
     * Reactive variant of [imageResource] whose [source] lambda is tracked inside the current owner
     * (RFC §5.8, §11.2).
     */
    public fun imageResource(
        source: () -> Any,
        widthPx: Int,
        heightPx: Int,
        allowHardware: Boolean = true,
    ): Resource<Bitmap> =
        crow.signals.resource(key = { normalizeRequest(source(), allowHardware) }) { req ->
            execute(req, widthPx, heightPx)
        }

    /**
     * Observes a typed [request], decoded to cover [widthPx] × [heightPx] px, as a [Resource]
     * scoped to the current reactive owner (IMAGE-V2.md §3.1).
     */
    public fun imageResource(
        request: ImageRequest,
        widthPx: Int,
        heightPx: Int,
    ): Resource<Bitmap> {
        val normalized = normalizeRequest(request, request.allowHardware)
        return crow.signals.resource { execute(normalized, widthPx, heightPx) }
    }

    /**
     * Reactive variant of [imageResource] whose [request] lambda is tracked inside the current
     * owner.
     */
    public fun imageResource(
        request: () -> ImageRequest,
        widthPx: Int,
        heightPx: Int,
    ): Resource<Bitmap> =
        crow.signals.resource(key = request) { req ->
            execute(req, widthPx, heightPx)
        }

    /**
     * Computes the canonical [ImageKey] (target bounds rounded up to a 32 px grid and deterministic
     * [ImageKey.variantKey]) for [request] at [widthPx] × [heightPx] px.
     */
    public fun keyFor(request: ImageRequest, widthPx: Int, heightPx: Int): ImageKey {
        val normalized = normalizeRequest(request, request.allowHardware)
        val w = roundUp(maxOf(1, widthPx))
        val h = roundUp(maxOf(1, heightPx))
        val options = normalized.toDecodeOptions(w, h)
        val mapped = components.map(normalized.data, options)
        val memoryKey = normalized.memoryCacheKey ?: components.key(mapped, options) ?: mapped
        val baseVariant = normalized.computeVariantKey()
        val variant =
            if (normalized.extras[FIT_DECODE_KEY]) {
                if (baseVariant.isEmpty()) "fit" else "$baseVariant;fit"
            } else {
                baseVariant
            }
        return ImageKey(
            source = memoryKey,
            width = w,
            height = h,
            variantKey = variant,
        )
    }

    internal fun keyFor(
        source: Any,
        widthPx: Int,
        heightPx: Int,
        allowHardware: Boolean,
    ): ImageKey = keyFor(normalizeRequest(source, allowHardware), widthPx, heightPx)

    @Suppress(
        "DEPRECATION"
    ) // Bridge v1 SoftwareSource seamlessly without leaking it into ImageKey.
    internal fun normalizeRequest(
        source: Any,
        allowHardware: Boolean,
        fitDecode: Boolean = false,
    ): ImageRequest =
        when (source) {
            is ImageRequest -> {
                val needSw = !allowHardware && source.allowHardware
                val needFit =
                    fitDecode &&
                        !source.extras[FIT_DECODE_KEY] &&
                        source.transformations.isEmpty()
                if (needSw || needFit) {
                    source
                        .newBuilder()
                        .apply {
                            if (needSw) this.allowHardware = false
                            if (needFit) extra(FIT_DECODE_KEY, true)
                        }
                        .build()
                } else {
                    source
                }
            }
            is SoftwareSource ->
                ImageRequest(source.source) {
                    this.allowHardware = false
                    if (fitDecode) extra(FIT_DECODE_KEY, true)
                }
            else ->
                ImageRequest(source) {
                    this.allowHardware = allowHardware
                    if (fitDecode) extra(FIT_DECODE_KEY, true)
                }
        }

    private fun retainRequest(key: ImageKey, request: ImageRequest) {
        activeRequests.compute(key) { _, existing ->
            if (existing == null) {
                RequestSlot(request)
            } else {
                existing.request = request
                existing.refs.incrementAndGet()
                existing
            }
        }
    }

    private fun releaseRequest(key: ImageKey) {
        activeRequests.computeIfPresent(key) { _, existing ->
            if (existing.refs.decrementAndGet() <= 0) null else existing
        }
    }

    /**
     * Rounds a decode bound up to a 32 px grid. An image whose box animates (an expanding card, a
     * resizing pane) asks again on every layout; on the grid, those requests hit the memory cache
     * until the box crosses the next 32 px step instead of decoding at every pixel.
     */
    private fun roundUp(px: Int): Int = (px + 31) / 32 * 32

    private class AnimatedEntry(
        val source: ImageDecoder.Source,
        val boxW: Int,
        val boxH: Int,
        val fitDecode: Boolean,
        val primary: Drawable,
    )

    private val animated = WeakHashMap<Bitmap, AnimatedEntry>()

    /**
     * The `AnimatedImageDrawable` decoded with [bitmap] (its first frame) on API 28+, or `null` for
     * a static image or below API 28.
     */
    internal fun animatedDrawable(bitmap: Bitmap): Drawable? {
        if (Build.VERSION.SDK_INT < 28) return null
        val entry = synchronized(animated) { animated[bitmap] } ?: return null
        if (entry.primary.callback == null) return entry.primary
        return decodeAnimatedDrawable(entry.source, entry.boxW, entry.boxH, entry.fitDecode)
    }

    @android.annotation.TargetApi(28)
    private fun decodeAnimatedDrawable(
        source: ImageDecoder.Source,
        boxW: Int,
        boxH: Int,
        fitDecode: Boolean,
    ): Drawable? =
        try {
            ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                val (w, h) = targetSize(info.size.width, info.size.height, boxW, boxH, fitDecode)
                if (w != info.size.width || h != info.size.height) decoder.setTargetSize(w, h)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } catch (_: IOException) {
            null
        }

    private suspend fun decodeKey(key: ImageKey): Bitmap {
        val request =
            activeRequests[key]?.request
                ?: normalizeRequest(
                    source = key.source,
                    allowHardware = !key.variantKey.startsWith("sw"),
                    fitDecode = key.variantKey == "fit" || key.variantKey.endsWith(";fit"),
                )
        val options = request.toDecodeOptions(key.width, key.height)
        val mapped = components.map(request.data, options)
        val (matchedFetcher, _) =
            components.newFetcher(mapped, options, this)
                ?: throw IllegalArgumentException("Unsupported image source: $mapped")
        val fetchResult = matchedFetcher.fetch()
        var bitmap: Bitmap =
            when (fetchResult) {
                is DecodedFetchResult ->
                    fetchResult.image as? Bitmap
                        ?: throw IllegalStateException(
                            "Expected Bitmap from Fetcher, got ${fetchResult.image::class.simpleName}"
                        )
                is SourceFetchResult -> {
                    fetchResult.source.use {
                        val (decoder, _) =
                            components.newDecoder(fetchResult, options, this)
                                ?: throw IllegalArgumentException(
                                    "No Decoder registered for mimeType=${fetchResult.mimeType}, source=${fetchResult.source}"
                                )
                        val decoded = decoder.decode().image
                        decoded as? Bitmap
                            ?: throw IllegalStateException(
                                "Expected Bitmap from Decoder, got ${decoded::class.simpleName}"
                            )
                    }
                }
            }
        for (transformation in request.transformations) {
            val transformed = transformation.transform(bitmap, options.widthPx, options.heightPx)
            bitmap =
                transformed as? Bitmap
                    ?: throw IllegalStateException(
                        "Expected Bitmap from Transformation ${transformation.cacheKey}, got ${transformed::class.simpleName}"
                    )
        }
        return bitmap
    }

    @Suppress("DEPRECATION")
    private fun createLegacyFetcher(
        data: Any,
        @Suppress("UNUSED_PARAMETER") options: DecodeOptions,
    ): Fetcher? {
        val legacy = fetcher ?: return null
        if (data is Bitmap || data is Drawable || data is Int) return null
        return Fetcher {
            val bytes = legacy.fetch(data)
            if (bytes != null) {
                SourceFetchResult(
                    source = ByteArrayImageSource(bytes),
                    mimeType = (data as? String)?.let(::guessMimeTypeFromPath),
                    dataSource = DataSource.Network,
                )
            } else {
                // Legacy fetcher returned null -> fall through to built-in fetchers after legacy
                // slot.
                val startIdx = components.fetcherFactories.indexOfFirst { true }
                val fallback =
                    findFallbackFetcher(data, options, startIdx)
                        ?: throw IllegalArgumentException("Unsupported image source: $data")
                fallback.fetch()
            }
        }
    }

    private fun findFallbackFetcher(
        data: Any,
        options: DecodeOptions,
        @Suppress("UNUSED_PARAMETER") from: Int,
    ): Fetcher? {
        // Consult built-in fetchers directly when legacy fetcher returned null.
        createBitmapFetcher(data)?.let {
            return it
        }
        createResourceFetcher(data, options)?.let {
            return it
        }
        createFileFetcher(data)?.let {
            return it
        }
        createAndroidUriFetcher(data)?.let {
            return it
        }
        return HttpFetcher.Factory(httpTransport).create(data, options, this)
    }

    private fun createBitmapFetcher(data: Any): Fetcher? {
        if (data !is Bitmap) return null
        return Fetcher {
            DecodedFetchResult(data, isSampled = false, dataSource = DataSource.Memory)
        }
    }

    private fun createResourceFetcher(data: Any, options: DecodeOptions): Fetcher? {
        if (data !is Int) return null
        return Fetcher {
            val bmp =
                decodeResource(
                    data,
                    options.widthPx,
                    options.heightPx,
                    options.allowHardware,
                    options.extras[FIT_DECODE_KEY],
                )
            DecodedFetchResult(bmp, isSampled = false, dataSource = DataSource.Disk)
        }
    }

    private fun createFileFetcher(data: Any): Fetcher? {
        if (data !is File) return null
        return Fetcher {
            if (!data.isFile) throw IOException("Image file does not exist: ${data.absolutePath}")
            SourceFetchResult(
                source = FileImageSource(data.absolutePath),
                mimeType = guessMimeTypeFromPath(data.name),
                dataSource = DataSource.Disk,
            )
        }
    }

    private fun createAndroidUriFetcher(data: Any): Fetcher? {
        if (data !is Uri) return null
        val scheme = data.scheme?.lowercase()
        if (scheme != "content" && scheme != "file" && scheme != "android.resource") return null
        return Fetcher {
            val path = data.path
            val asset = if (scheme == "file") path?.let(::assetPathOrNull) else null
            if (asset != null) {
                // Not a file on disk: Android's name for something packed in the APK's assets/.
                SourceFetchResult(
                    source = ByteArrayImageSource(app.assets.open(asset).use { it.readBytes() }),
                    mimeType = guessMimeTypeFromPath(asset),
                    dataSource = DataSource.Disk,
                )
            } else if (scheme == "file" && !path.isNullOrEmpty()) {
                SourceFetchResult(
                    source = FileImageSource(path),
                    mimeType = guessMimeTypeFromPath(path),
                    dataSource = DataSource.Disk,
                )
            } else {
                val bytes =
                    app.contentResolver.openInputStream(data)?.use { it.readBytes() }
                        ?: throw IOException("Can't open $data")
                val mime =
                    app.contentResolver.getType(data) ?: guessMimeTypeFromPath(data.toString())
                SourceFetchResult(
                    source = ByteArrayImageSource(bytes),
                    mimeType = mime,
                    dataSource = DataSource.Disk,
                )
            }
        }
    }

    /** The asset `file:///android_asset/images/01.png` names, or null for a real file's path. */
    private fun assetPathOrNull(path: String): String? =
        path.removePrefix("/android_asset/").takeIf { it != path && it.isNotEmpty() }

    private fun createPlatformBitmapDecoder(
        result: SourceFetchResult,
        options: DecodeOptions,
    ): Decoder = Decoder {
        val filePath = result.source.filePathOrNull
        val fitDecode = options.extras[FIT_DECODE_KEY]
        val bmp =
            if (filePath != null) {
                decodeFile(
                    File(filePath),
                    options.widthPx,
                    options.heightPx,
                    options.allowHardware,
                    fitDecode,
                )
            } else {
                decodeBytes(
                    result.source.readBytes(),
                    options.widthPx,
                    options.heightPx,
                    options.allowHardware,
                    fitDecode,
                )
            }
        DecodeResult(bmp, isSampled = true)
    }

    private fun decodeFile(
        file: File,
        boxW: Int,
        boxH: Int,
        allowHardware: Boolean,
        fitDecode: Boolean,
    ): Bitmap =
        if (Build.VERSION.SDK_INT >= 28) {
            decodeWithImageDecoder(
                ImageDecoder.createSource(file),
                boxW,
                boxH,
                allowHardware,
                fitDecode,
            )
        } else {
            decodeWithBitmapFactory(
                boxW = boxW,
                boxH = boxH,
                fitDecode = fitDecode,
                decode = { opts -> BitmapFactory.decodeFile(file.absolutePath, opts) },
                exif = { ExifInterface(file.absolutePath) },
            )
        }

    private fun decodeBytes(
        bytes: ByteArray,
        boxW: Int,
        boxH: Int,
        allowHardware: Boolean,
        fitDecode: Boolean,
    ): Bitmap =
        if (Build.VERSION.SDK_INT >= 28) {
            decodeWithImageDecoder(
                ImageDecoder.createSource(ByteBuffer.wrap(bytes)),
                boxW,
                boxH,
                allowHardware,
                fitDecode,
            )
        } else {
            decodeWithBitmapFactory(
                boxW = boxW,
                boxH = boxH,
                fitDecode = fitDecode,
                decode = { opts -> BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) },
                exif = { ExifInterface(ByteArrayInputStream(bytes)) },
            )
        }

    private fun decodeResource(
        id: Int,
        boxW: Int,
        boxH: Int,
        allowHardware: Boolean,
        fitDecode: Boolean,
    ): Bitmap =
        if (Build.VERSION.SDK_INT >= 28) {
            decodeWithImageDecoder(
                ImageDecoder.createSource(resources, id),
                boxW,
                boxH,
                allowHardware,
                fitDecode,
            )
        } else {
            decodeWithBitmapFactory(
                boxW = boxW,
                boxH = boxH,
                fitDecode = fitDecode,
                decode = { opts -> BitmapFactory.decodeResource(resources, id, opts) },
                exif = null,
            )
        }

    @android.annotation.TargetApi(28)
    private fun decodeWithImageDecoder(
        source: ImageDecoder.Source,
        boxW: Int,
        boxH: Int,
        allowHardware: Boolean,
        fitDecode: Boolean,
    ): Bitmap {
        val drawable =
            ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                val (w, h) = targetSize(info.size.width, info.size.height, boxW, boxH, fitDecode)
                if (w != info.size.width || h != info.size.height) decoder.setTargetSize(w, h)
                if (lowRamDevice) {
                    decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
                }
                decoder.allocator =
                    if (
                        !info.isAnimated &&
                            Build.VERSION.SDK_INT >= 29 &&
                            allowHardware &&
                            descriptorsAvailable()
                    ) {
                        ImageDecoder.ALLOCATOR_HARDWARE
                    } else {
                        ImageDecoder.ALLOCATOR_SOFTWARE
                    }
            } // EXIF orientation is applied by ImageDecoder
        if (drawable is BitmapDrawable) return drawable.bitmap
        val w = maxOf(1, drawable.intrinsicWidth)
        val h = maxOf(1, drawable.intrinsicHeight)
        val firstFrame = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, w, h)
        drawable.draw(Canvas(firstFrame))
        if (drawable is AnimatedImageDrawable) {
            synchronized(animated) {
                animated[firstFrame] = AnimatedEntry(source, boxW, boxH, fitDecode, drawable)
            }
        }
        return firstFrame
    }

    private fun decodeWithBitmapFactory(
        boxW: Int,
        boxH: Int,
        fitDecode: Boolean,
        decode: (BitmapFactory.Options) -> Bitmap?,
        exif: (() -> ExifInterface)?,
    ): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        decode(bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0)
            throw IOException("Not a decodable image")
        val (w, h) = targetSize(bounds.outWidth, bounds.outHeight, boxW, boxH, fitDecode)
        var sample = 1
        while (
            bounds.outWidth / (sample * 2) >= w && bounds.outHeight / (sample * 2) >= h
        ) sample *= 2
        var bitmap =
            decode(
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    if (lowRamDevice) inPreferredConfig = Bitmap.Config.RGB_565
                }
            ) ?: throw IOException("Decoding failed")
        if (bitmap.width > w || bitmap.height > h) {
            val scaled = Bitmap.createScaledBitmap(bitmap, w, h, true)
            if (scaled !== bitmap) {
                bitmap.recycle()
                bitmap = scaled
            }
        }
        val rotation = exif?.let { exifRotation(it()) } ?: 0
        if (rotation == 0) return bitmap
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    private fun exifRotation(exif: ExifInterface): Int =
        when (
            exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        ) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }

    /**
     * Fewer than ~750 open file descriptors (of ~1,024): room for a hardware bitmap. Sampled every
     * 50 checks so steady-state decodes don't allocate `/proc/self/fd` directory listings.
     */
    private fun descriptorsAvailable(): Boolean {
        if (fdCheckCount.getAndIncrement() % FD_CHECK_INTERVAL == 0) {
            hasAvailableFds = (File("/proc/self/fd").list()?.size ?: 0) < 750
        }
        return hasAvailableFds
    }

    /**
     * Builder for creating a customized [ImageLoader] with custom memory/disk caches, HTTP
     * transport, worker concurrency, and pluggable [ComponentRegistry] components (IMAGE-V2.md §2).
     */
    public class Builder(context: Context) {
        private val app: Context = context.applicationContext
        private var memoryCacheMaxBytes: Long = memoryBudget(app)
        private var diskCacheConfigured: Boolean = false
        private var diskCache: DiskCache? = null
        private var httpTransport: HttpTransport = JvmHttpTransport()
        private var workerCount: Int = maxOf(2, Runtime.getRuntime().availableProcessors() - 1)
        private var maxConcurrentPrefetches: Int = -1
        private val componentBuilder = ComponentRegistry.Builder()
        private var registerComponentCallbacks: Boolean = true

        /** Sets the maximum strong in-memory LRU cache budget in bytes. */
        public fun memoryCacheMaxBytes(bytes: Long): Builder = apply {
            require(bytes >= 0L) { "memoryCacheMaxBytes must be non-negative, got $bytes" }
            memoryCacheMaxBytes = bytes
        }

        /** Sets a custom [DiskCache], or `null` to disable disk caching. */
        public fun diskCache(cache: DiskCache?): Builder = apply {
            diskCacheConfigured = true
            diskCache = cache
        }

        /** Overrides the [HttpTransport] used by the built-in [HttpFetcher]. */
        public fun httpTransport(transport: HttpTransport): Builder = apply {
            httpTransport = transport
        }

        /** Sets the worker thread pool size for concurrent fetch/decode jobs. */
        public fun maxWorkers(count: Int): Builder = apply {
            require(count >= 1) { "maxWorkers must be >= 1, got $count" }
            workerCount = count
        }

        /** Sets the maximum concurrent background prefetch jobs. */
        public fun maxConcurrentPrefetches(count: Int): Builder = apply {
            require(count >= 0) { "maxConcurrentPrefetches must be >= 0, got $count" }
            maxConcurrentPrefetches = count
        }

        /** Registers custom [Mapper]s, [Keyer]s, [Fetcher.Factory]s, and [Decoder.Factory]s. */
        public fun components(block: ComponentRegistry.Builder.() -> Unit): Builder = apply {
            componentBuilder.apply(block)
        }

        internal fun registerComponentCallbacks(enabled: Boolean): Builder = apply {
            registerComponentCallbacks = enabled
        }

        /** Builds the configured [ImageLoader]. */
        public fun build(): ImageLoader {
            val resolvedDiskCache =
                if (diskCacheConfigured) {
                    diskCache
                } else {
                    FileDiskCache(
                        File(app.cacheDir, "crow-images"),
                        maxSize = DEFAULT_DISK_CACHE_BYTES,
                    )
                }
            val resolvedPrefetches =
                if (maxConcurrentPrefetches >= 0) {
                    maxConcurrentPrefetches
                } else {
                    minOf(2, maxOf(1, workerCount - 1))
                }
            return ImageLoader(
                context = app,
                memoryCacheMaxBytes = memoryCacheMaxBytes,
                diskCache = resolvedDiskCache,
                userComponents = componentBuilder.build(),
                httpTransport = httpTransport,
                workerCount = workerCount,
                maxConcurrentPrefetches = resolvedPrefetches,
                registerComponentCallbacks = registerComponentCallbacks,
            )
        }
    }

    public companion object {
        private const val DEFAULT_DISK_CACHE_BYTES: Long = 100L * 1024 * 1024
        private const val FD_CHECK_INTERVAL: Int = 50
        internal val FIT_DECODE_KEY: Extras.Key<Boolean> = Extras.Key(false)

        internal fun fitSize(srcW: Int, srcH: Int, boxW: Int, boxH: Int): Pair<Int, Int> {
            val scale = minOf(1.0, boxW.toDouble() / srcW, boxH.toDouble() / srcH)
            return maxOf(1, (srcW * scale).toInt()) to maxOf(1, (srcH * scale).toInt())
        }

        internal fun targetSize(
            srcW: Int,
            srcH: Int,
            boxW: Int,
            boxH: Int,
            fitDecode: Boolean,
        ): Pair<Int, Int> =
            if (fitDecode) fitSize(srcW, srcH, boxW, boxH) else coverSize(srcW, srcH, boxW, boxH)

        private fun isLowRamDevice(context: Context): Boolean {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            return am?.isLowRamDevice == true
        }

        /**
         * Process-scoped capability key storing the default [ImageLoader] on [ProcessHost] when
         * running under `CrowApplication` (IMAGE-V2.md §3.4).
         */
        public val ProcessKey: ProcessKey<ImageLoader> = ProcessKey("crow.image.ImageLoader")

        @Volatile private var instance: ImageLoader? = null

        /**
         * Returns the process-wide fallback [ImageLoader] for Tier 4 plain-`Application` Android
         * hosts without a `CrowApplication`, creating it lazily on first access. Safe to call from
         * any thread.
         */
        public fun get(context: Context): ImageLoader =
            instance
                ?: synchronized(this) {
                    instance ?: Builder(context).build().also { instance = it }
                }

        /**
         * Creates a [ProcessHost]-scoped [ImageLoader] whose memory trim hooks subscribe directly
         * to [ProcessHost.onMemoryPressure] rather than registering duplicate
         * `ComponentCallbacks2`.
         */
        internal fun createForProcess(context: Context, processHost: ProcessHost): ImageLoader {
            val loader = Builder(context).registerComponentCallbacks(false).build()
            processHost.onMemoryPressure { pressure ->
                val target =
                    if (pressure == MemoryPressure.Critical) 0L
                    else loader.configuredMemoryBudget / 2
                loader.engine.trimTo(target)
            }
            return loader
        }

        internal fun trimIfInitialized(fraction: Double) {
            val loader = instance ?: return
            loader.engine.trimTo((loader.configuredMemoryBudget * fraction).toLong())
        }

        /**
         * Strong memory cache budget: screen-proportional (1.5 screens of ARGB_8888, or 1 screen on
         * low-RAM devices), bounded by an eighth of the Java heap and a 20 MB cap (8 MB on low-RAM
         * devices), with a 4 MB floor. Matches Glide's screen-based sizing instead of hoarding up
         * to 48 MB of off-screen bitmaps in native heap and GPU texture memory.
         */
        internal fun memoryBudget(context: Context): Long {
            val dm = context.resources.displayMetrics
            val screenBytes = dm.widthPixels.toLong() * dm.heightPixels.toLong() * 4L
            val lowRam = isLowRamDevice(context)
            val screenBudget =
                if (screenBytes > 0L) {
                    if (lowRam) screenBytes else (screenBytes * 3L) / 2L
                } else {
                    (if (lowRam) 8L else 16L) * 1024 * 1024
                }
            val heapCap = Runtime.getRuntime().maxMemory() / 8
            val hardCap = (if (lowRam) 8L else 20L) * 1024 * 1024
            return minOf(screenBudget, heapCap, hardCap).coerceAtLeast(4L * 1024 * 1024)
        }
    }
}

internal fun guessMimeTypeFromPath(pathOrUrl: String): String? {
    val clean = pathOrUrl.substringBefore('?').substringBefore('#').lowercase()
    return when {
        clean.endsWith(".svg") -> "image/svg+xml"
        clean.endsWith(".png") -> "image/png"
        clean.endsWith(".jpg") || clean.endsWith(".jpeg") -> "image/jpeg"
        clean.endsWith(".webp") -> "image/webp"
        clean.endsWith(".gif") -> "image/gif"
        clean.endsWith(".mp4") || clean.endsWith(".m4v") -> "video/mp4"
        clean.endsWith(".webm") -> "video/webm"
        clean.endsWith(".mkv") -> "video/x-matroska"
        clean.endsWith(".mov") -> "video/quicktime"
        else -> null
    }
}
