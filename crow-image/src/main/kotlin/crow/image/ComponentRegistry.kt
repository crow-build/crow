package crow.image

import kotlin.reflect.KClass

/**
 * Converts a domain input of type [T] into a lower-level representation of type [V] (for example
 * mapping a `UserAvatar` model to a URL [String]) before keying and fetching (IMAGE-V2.md §3.2).
 */
public fun interface Mapper<T : Any, V : Any> {
    /** Returns the mapped value for [data], or `null` if this mapper does not apply. */
    public fun map(data: T, options: DecodeOptions): V?
}

/**
 * Produces a stable cache key segment for a mapped input of type [T] (IMAGE-V2.md §3.2).
 *
 * Returning `null` falls through to subsequent keyers or the mapped value's own
 * `equals`/`hashCode`.
 */
public fun interface Keyer<T : Any> {
    /** Returns a stable string cache key for [data], or `null` to defer to the next keyer. */
    public fun key(data: T, options: DecodeOptions): String?
}

/**
 * Pure-JVM encoded image payload produced by a [Fetcher] and consumed by a [Decoder] (IMAGE-V2.md
 * §3.2).
 *
 * Implementations may back the payload with an in-memory [ByteArray] ([ByteArrayImageSource]), a
 * local file path ([FileImageSource]) to avoid eager copying when platform decoders can stream
 * directly from disk, or a lazy byte producer ([StreamImageSource]).
 */
public sealed interface ImageSource : AutoCloseable {
    /** Optional disk cache key associated with this source, if backed by a [DiskCache] entry. */
    public val diskCacheKey: String?

    /** Local filesystem path if this source is backed by a file on disk, or `null` otherwise. */
    public val filePathOrNull: String?

    /** Reads the complete encoded bytes of this source. */
    public fun readBytes(): ByteArray

    override fun close() {}
}

/** In-memory [ImageSource] backed directly by an encoded [bytes] array. */
public class ByteArrayImageSource(
    public val bytes: ByteArray,
    override val diskCacheKey: String? = null,
) : ImageSource {
    override val filePathOrNull: String?
        get() = null

    override fun readBytes(): ByteArray = bytes
}

/**
 * File-backed [ImageSource] pointing at [path] on the local filesystem without eagerly loading the
 * entire file into heap memory.
 */
public class FileImageSource(
    public val path: String,
    override val diskCacheKey: String? = null,
    private val reader: (() -> ByteArray)? = null,
    private val onClose: (() -> Unit)? = null,
) : ImageSource {
    override val filePathOrNull: String
        get() = path

    override fun readBytes(): ByteArray =
        reader?.invoke()
            ?: platformReadFile(path)
            ?: throw IllegalStateException("Unable to read image file at '$path'")

    override fun close() {
        onClose?.invoke()
    }
}

/**
 * Lazily-evaluated [ImageSource] that reads bytes on demand via [reader] and releases resources via
 * [onClose].
 */
public class StreamImageSource(
    private val reader: () -> ByteArray,
    override val diskCacheKey: String? = null,
    private val onClose: (() -> Unit)? = null,
) : ImageSource {
    private var cached: ByteArray? = null

    override val filePathOrNull: String?
        get() = null

    override fun readBytes(): ByteArray = cached ?: reader().also { cached = it }

    override fun close() {
        onClose?.invoke()
    }
}

/**
 * Output of a [Fetcher.fetch] invocation: either an encoded [SourceFetchResult] to hand to a
 * [Decoder], or an already-decoded [DecodedFetchResult].
 */
public sealed interface FetchResult {
    /** Origin from which the data was satisfied. */
    public val dataSource: DataSource
}

/**
 * Encoded byte/file payload returned by a [Fetcher] to be decoded by a matching [Decoder].
 *
 * @param source Encoded [ImageSource] (closed by the pipeline after decoding finishes).
 * @param mimeType Optional MIME type hint (for example `"image/svg+xml"` or `"video/mp4"`).
 * @param dataSource Origin of the fetched data.
 */
public data class SourceFetchResult(
    val source: ImageSource,
    val mimeType: String? = null,
    override val dataSource: DataSource = DataSource.Disk,
) : FetchResult

/**
 * Pre-decoded image returned directly by a [Fetcher] (for example a platform drawable resource or
 * an in-memory bitmap), bypassing [Decoder] lookup.
 *
 * @param image Platform-decoded image object (for example `android.graphics.Bitmap`).
 * @param isSampled `true` if [image] was downsampled or decoded at reduced quality.
 * @param dataSource Origin of the decoded image.
 */
public data class DecodedFetchResult(
    val image: Any,
    val isSampled: Boolean = false,
    override val dataSource: DataSource = DataSource.Memory,
) : FetchResult

/**
 * Output of a [Decoder.decode] invocation.
 *
 * @param image Platform-decoded image object (for example `android.graphics.Bitmap`).
 * @param isSampled `true` if the decoded image was downsampled relative to source dimensions.
 */
public data class DecodeResult(
    val image: Any,
    val isSampled: Boolean = false,
)

/**
 * Runtime services exposed to [Fetcher.Factory] and [Decoder.Factory] during pipeline execution
 * without coupling pure-JVM `:crow-image` to Android or any UI toolkit.
 */
public interface PipelineContext {
    /** Active [DiskCache], or `null` if disk caching is disabled. */
    public val diskCache: DiskCache?

    /** Active ordered [ComponentRegistry] for this loader/pipeline. */
    public val components: ComponentRegistry
}

/**
 * Suspending transport stage that retrieves encoded data ([SourceFetchResult]) or a pre-decoded
 * image ([DecodedFetchResult]) for a mapped input (IMAGE-V2.md §3.2).
 */
public fun interface Fetcher {
    /** Executes the fetch on a background worker dispatcher. */
    public suspend fun fetch(): FetchResult

    /** Factory consulted in registration order to claim a mapped `data` item. */
    public fun interface Factory {
        /**
         * Returns a [Fetcher] if this factory handles [data], or `null` to defer to the next
         * factory.
         */
        public fun create(data: Any, options: DecodeOptions, context: PipelineContext): Fetcher?
    }
}

/**
 * Suspending decode stage that turns an encoded [SourceFetchResult] into a platform image
 * ([DecodeResult]) on a background worker dispatcher (IMAGE-V2.md §3.2).
 */
public fun interface Decoder {
    /** Decodes the source payload into a platform image. */
    public suspend fun decode(): DecodeResult

    /** Factory consulted in registration order to claim a [SourceFetchResult]. */
    public fun interface Factory {
        /**
         * Returns a [Decoder] if this factory handles [result], or `null` to defer to the next
         * factory.
         */
        public fun create(
            result: SourceFetchResult,
            options: DecodeOptions,
            context: PipelineContext,
        ): Decoder?
    }
}

/**
 * Post-decode image transformation (for example circle crop, rounded corners, grayscale, or blur)
 * (IMAGE-V2.md §3.2).
 *
 * [cacheKey] must uniquely and deterministically capture the transformation type and all of its
 * parameters so [ImageEngine] never reuses an incompatible cached variant.
 */
public interface Transformation {
    /** Deterministic cache key segment identifying this transformation and its parameters. */
    public val cacheKey: String

    /**
     * Transforms [input] for a target box of [targetWidth] × [targetHeight] px and returns the
     * transformed platform image. Runs off the UI thread.
     */
    public suspend fun transform(input: Any, targetWidth: Int, targetHeight: Int): Any
}

/**
 * Immutable, ordered registry of [Mapper]s, [Keyer]s, [Fetcher.Factory]s, and [Decoder.Factory]s
 * executed by an image loader or standalone [ImagePipeline] (IMAGE-V2.md §3.2).
 *
 * Entries are evaluated strictly in registration order: user-registered components placed first
 * override built-in defaults placed afterward.
 */
public class ComponentRegistry
private constructor(
    internal val mappers: List<Pair<Mapper<Any, Any>, KClass<out Any>>>,
    internal val keyers: List<Pair<Keyer<Any>, KClass<out Any>>>,
    public val fetcherFactories: List<Fetcher.Factory>,
    public val decoderFactories: List<Decoder.Factory>,
) {
    /**
     * Applies all matching [Mapper]s in registration order, threading each non-null output to
     * subsequent mappers.
     */
    public fun map(data: Any, options: DecodeOptions): Any {
        var mapped = data
        for ((mapper, type) in mappers) {
            if (type.isInstance(mapped)) {
                val next = mapper.map(mapped, options)
                if (next != null) mapped = next
            }
        }
        return mapped
    }

    /**
     * Returns the first non-null cache key produced by a matching [Keyer] in registration order, or
     * `null` if no keyer claims [data].
     */
    public fun key(data: Any, options: DecodeOptions): String? {
        for ((keyer, type) in keyers) {
            if (type.isInstance(data)) {
                val result = keyer.key(data, options)
                if (result != null) return result
            }
        }
        return null
    }

    /**
     * Finds the first [Fetcher.Factory] starting at [startIndex] that claims [data], returning the
     * created [Fetcher] paired with its index, or `null` if none matched.
     */
    public fun newFetcher(
        data: Any,
        options: DecodeOptions,
        context: PipelineContext,
        startIndex: Int = 0,
    ): Pair<Fetcher, Int>? {
        for (i in startIndex until fetcherFactories.size) {
            val fetcher = fetcherFactories[i].create(data, options, context)
            if (fetcher != null) return fetcher to i
        }
        return null
    }

    /**
     * Finds the first [Decoder.Factory] starting at [startIndex] that claims [result], returning
     * the created [Decoder] paired with its index, or `null` if none matched.
     */
    public fun newDecoder(
        result: SourceFetchResult,
        options: DecodeOptions,
        context: PipelineContext,
        startIndex: Int = 0,
    ): Pair<Decoder, Int>? {
        for (i in startIndex until decoderFactories.size) {
            val decoder = decoderFactories[i].create(result, options, context)
            if (decoder != null) return decoder to i
        }
        return null
    }

    /** Returns a mutable [Builder] initialized with all components of this registry. */
    public fun newBuilder(): Builder = Builder(this)

    /** Mutable builder for assembling an ordered [ComponentRegistry]. */
    public class Builder internal constructor(registry: ComponentRegistry?) {
        private val mappers = ArrayList<Pair<Mapper<Any, Any>, KClass<out Any>>>()
        private val keyers = ArrayList<Pair<Keyer<Any>, KClass<out Any>>>()
        private val fetcherFactories = ArrayList<Fetcher.Factory>()
        private val decoderFactories = ArrayList<Decoder.Factory>()

        /** Creates an empty [Builder]. */
        public constructor() : this(null)

        init {
            if (registry != null) {
                mappers.addAll(registry.mappers)
                keyers.addAll(registry.keyers)
                fetcherFactories.addAll(registry.fetcherFactories)
                decoderFactories.addAll(registry.decoderFactories)
            }
        }

        /** Registers a [Mapper] for inputs assignable to [type]. */
        @Suppress("UNCHECKED_CAST") // Checked via type.isInstance(mapped) before invocation.
        public fun <T : Any, V : Any> add(mapper: Mapper<T, V>, type: KClass<T>): Builder = apply {
            mappers.add((mapper as Mapper<Any, Any>) to type)
        }

        /** Registers a [Mapper] for inputs of reified type [T]. */
        public inline fun <reified T : Any, V : Any> add(mapper: Mapper<T, V>): Builder =
            add(mapper, T::class)

        /** Registers a [Keyer] for inputs assignable to [type]. */
        @Suppress("UNCHECKED_CAST") // Checked via type.isInstance(data) before invocation.
        public fun <T : Any> add(keyer: Keyer<T>, type: KClass<T>): Builder = apply {
            keyers.add((keyer as Keyer<Any>) to type)
        }

        /** Registers a [Keyer] for inputs of reified type [T]. */
        public inline fun <reified T : Any> add(keyer: Keyer<T>): Builder = add(keyer, T::class)

        /** Appends a [Fetcher.Factory] to the ordered fetcher list. */
        public fun add(factory: Fetcher.Factory): Builder = apply {
            fetcherFactories.add(factory)
        }

        /** Appends a [Decoder.Factory] to the ordered decoder list. */
        public fun add(factory: Decoder.Factory): Builder = apply {
            decoderFactories.add(factory)
        }

        /** Appends all components from [other] after the components currently in this builder. */
        public fun addAll(other: ComponentRegistry): Builder = apply {
            mappers.addAll(other.mappers)
            keyers.addAll(other.keyers)
            fetcherFactories.addAll(other.fetcherFactories)
            decoderFactories.addAll(other.decoderFactories)
        }

        /** Builds an immutable [ComponentRegistry]. */
        public fun build(): ComponentRegistry =
            ComponentRegistry(
                mappers = mappers.toList(),
                keyers = keyers.toList(),
                fetcherFactories = fetcherFactories.toList(),
                decoderFactories = decoderFactories.toList(),
            )
    }

    public companion object {
        /** Shared empty [ComponentRegistry]. */
        public val Empty: ComponentRegistry =
            ComponentRegistry(
                mappers = emptyList(),
                keyers = emptyList(),
                fetcherFactories = emptyList(),
                decoderFactories = emptyList(),
            )
    }
}

/**
 * Standalone, platform-free execution pipeline that runs [Mapper] → [Keyer] → [Fetcher] → [Decoder]
 * → [Transformation] for any [ImageRequest] (IMAGE-V2.md §3.2, §6).
 *
 * Can be used directly in CLI tools, tests, servers, or custom renderers without `:crow-ui`, or
 * embedded inside a platform `ImageLoader`.
 */
public class ImagePipeline(
    override val components: ComponentRegistry,
    override val diskCache: DiskCache? = null,
) : PipelineContext {

    /**
     * Resolves the canonical [ImageKey] for [request] at target dimensions [widthPx] × [heightPx]
     * by applying registered [Mapper]s and [Keyer]s plus [ImageRequest.computeVariantKey].
     */
    public fun keyFor(
        request: ImageRequest,
        widthPx: Int,
        heightPx: Int,
        roundSize: (Int) -> Int = { it },
    ): ImageKey {
        val options = request.toDecodeOptions(widthPx, heightPx)
        val mapped = components.map(request.data, options)
        val memoryKey = request.memoryCacheKey ?: components.key(mapped, options) ?: mapped
        return ImageKey(
            source = memoryKey,
            width = roundSize(maxOf(1, widthPx)),
            height = roundSize(maxOf(1, heightPx)),
            variantKey = request.computeVariantKey(),
        )
    }

    /**
     * Executes the full suspending fetch → decode → transform chain for [request] at [widthPx] ×
     * [heightPx], returning the resulting decoded image and its [DataSource].
     *
     * Closes any [ImageSource] returned by the winning [Fetcher] in a `finally` block.
     */
    public suspend fun execute(
        request: ImageRequest,
        widthPx: Int,
        heightPx: Int,
    ): Pair<Any, DataSource> {
        val options = request.toDecodeOptions(widthPx, heightPx)
        val mapped = components.map(request.data, options)
        val (fetcher, _) =
            components.newFetcher(mapped, options, this)
                ?: throw IllegalArgumentException("No Fetcher registered for image data: $mapped")
        val fetchResult = fetcher.fetch()
        var decoded: Any =
            when (fetchResult) {
                is DecodedFetchResult -> fetchResult.image
                is SourceFetchResult -> {
                    fetchResult.source.use {
                        val (decoder, _) =
                            components.newDecoder(fetchResult, options, this)
                                ?: throw IllegalArgumentException(
                                    "No Decoder registered for mimeType=${fetchResult.mimeType}, source=${fetchResult.source}"
                                )
                        decoder.decode().image
                    }
                }
            }
        for (transformation in request.transformations) {
            decoded = transformation.transform(decoded, options.widthPx, options.heightPx)
        }
        return decoded to fetchResult.dataSource
    }
}
