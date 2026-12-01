package crow.image

/**
 * Controls whether a cache tier (memory, disk, or network) may be read from and/or written to for a
 * given [ImageRequest] (IMAGE-V2.md §3.1).
 *
 * @param readEnabled Whether this tier may be consulted to satisfy the request.
 * @param writeEnabled Whether a newly fetched/decoded result may be written back to this tier.
 */
public enum class CachePolicy(
    public val readEnabled: Boolean,
    public val writeEnabled: Boolean,
) {
    /** Read from and write to this cache tier. */
    Enabled(readEnabled = true, writeEnabled = true),

    /** Read from this cache tier on a hit, but do not write new entries into it. */
    ReadOnly(readEnabled = true, writeEnabled = false),

    /**
     * Skip reading existing entries (force a fresh load), then write the new result to the cache.
     */
    WriteOnly(readEnabled = false, writeEnabled = true),

    /** Bypass this cache tier for both reads and writes. */
    Disabled(readEnabled = false, writeEnabled = false),
}

/** Identifies the origin from which an image payload or decoded image was satisfied. */
public enum class DataSource {
    /** Served synchronously from the in-memory LRU or weak cache. */
    MemoryCache,

    /** Served from the local [DiskCache] (either fresh or revalidated via `304 Not Modified`). */
    DiskCache,

    /** Loaded directly from local disk, content provider, or bundled application resources. */
    Disk,

    /** Downloaded over the network. */
    Network,

    /** Provided directly in memory (for example a pre-decoded bitmap or in-memory byte array). */
    Memory,
}

/**
 * Immutable, type-safe bag of extra parameters passed through [ImageRequest] and [DecodeOptions] to
 * custom [Fetcher]s and [Decoder]s (for example video frame timestamps or SVG viewport hints).
 *
 * Keys use object identity so independent feature modules cannot collide.
 */
public class Extras private constructor(private val entries: Map<Key<*>, Any>) {

    /**
     * Typed key for looking up an entry in [Extras].
     *
     * @param T Value type stored under this key.
     * @param default Value returned by [Extras.get] when this key is not explicitly present.
     */
    public class Key<T : Any>(public val default: T)

    /** Returns the value stored under [key], or [Key.default] if absent. */
    @Suppress("UNCHECKED_CAST") // Builder.set enforces that entries[key] has type T.
    public operator fun <T : Any> get(key: Key<T>): T = (entries[key] as? T) ?: key.default

    /** Returns the explicitly stored value under [key], or `null` if absent. */
    @Suppress("UNCHECKED_CAST") // Builder.set enforces that entries[key] has type T.
    public fun <T : Any> getOrNull(key: Key<T>): T? = entries[key] as? T

    /** Returns `true` if no explicit entries are stored. */
    public fun isEmpty(): Boolean = entries.isEmpty()

    /** Returns an immutable map view of all explicitly stored entries. */
    public fun asMap(): Map<Key<*>, Any> = entries

    /** Creates a mutable [Builder] seeded with the entries of this [Extras]. */
    public fun newBuilder(): Builder = Builder(entries)

    override fun equals(other: Any?): Boolean =
        this === other || (other is Extras && entries == other.entries)

    override fun hashCode(): Int = entries.hashCode()

    override fun toString(): String = "Extras($entries)"

    /** Mutable builder for constructing an immutable [Extras] instance. */
    public class Builder internal constructor(initial: Map<Key<*>, Any>) {
        private val map = LinkedHashMap<Key<*>, Any>(initial)

        /** Creates an empty [Builder]. */
        public constructor() : this(emptyMap())

        /** Sets [key] to [value], or removes [key] when [value] is `null`. */
        public fun <T : Any> set(key: Key<T>, value: T?): Builder = apply {
            if (value == null) map.remove(key) else map[key] = value
        }

        /** Builds an immutable [Extras] snapshot. */
        public fun build(): Extras = if (map.isEmpty()) Empty else Extras(LinkedHashMap(map))
    }

    public companion object {
        /** Shared empty [Extras] instance. */
        public val Empty: Extras = Extras(emptyMap())
    }
}

/**
 * Resolved per-load parameters passed to [Mapper], [Keyer], [Fetcher], and [Decoder] components
 * (IMAGE-V2.md §3.2).
 *
 * @param widthPx Target decode width in pixels (always positive).
 * @param heightPx Target decode height in pixels (always positive).
 * @param allowHardware Whether hardware-backed decoded bitmaps are permitted when supported.
 * @param headers Custom request headers (for example `Authorization` or `Accept`).
 * @param memoryCachePolicy Memory cache read/write policy for this load.
 * @param diskCachePolicy Disk cache read/write policy for this load.
 * @param networkCachePolicy Network read policy for this load (`ReadOnly`/`Enabled` allow network;
 *   `WriteOnly`/`Disabled` forbid network access and require cache hits).
 * @param diskCacheKey Optional explicit disk cache key overriding the default derived key.
 * @param extras Typed extension parameters forwarded to fetchers and decoders.
 */
public data class DecodeOptions(
    val widthPx: Int,
    val heightPx: Int,
    val allowHardware: Boolean = true,
    val headers: Map<String, String> = emptyMap(),
    val memoryCachePolicy: CachePolicy = CachePolicy.Enabled,
    val diskCachePolicy: CachePolicy = CachePolicy.Enabled,
    val networkCachePolicy: CachePolicy = CachePolicy.Enabled,
    val diskCacheKey: String? = null,
    val extras: Extras = Extras.Empty,
)

/**
 * Immutable, value-comparable description of an image load (IMAGE-V2.md §3.1).
 *
 * Replaces ad-hoc source wrappers (such as v1's `SoftwareSource`) with a single typed request
 * carrying cache policies, custom HTTP headers, ordered post-decode [transformations],
 * hardware-bitmap preference, explicit cache keys, and typed [extras].
 *
 * Construct via [ImageRequest] DSL factory or [ImageRequest.Builder]:
 * ```kotlin
 * val req = ImageRequest(avatarUrl) {
 *     header("Authorization", "Bearer $token")
 *     diskCachePolicy = CachePolicy.ReadOnly
 *     allowHardware = false
 *     transformations(CircleCropTransformation())
 * }
 * ```
 *
 * @param data Input model (URL string, file path, platform URI, resource ID, pre-decoded image, or
 *   domain object mapped by a [Mapper]).
 * @param memoryCacheKey Optional explicit memory cache key segment overriding [Keyer] output.
 * @param diskCacheKey Optional explicit disk cache key overriding the URL/path key.
 * @param headers Custom headers forwarded to network fetchers.
 * @param memoryCachePolicy Read/write policy for the in-memory [ImageEngine] cache.
 * @param diskCachePolicy Read/write policy for the [DiskCache].
 * @param networkCachePolicy Read policy controlling whether network fetchers may go over the wire.
 * @param transformations Ordered list of [Transformation]s applied after decoding.
 * @param allowHardware Whether platform hardware-backed bitmaps are permitted (`false` forces
 *   CPU-readable software bitmaps). Automatically treated as software when [transformations] is
 *   non-empty.
 * @param extras Typed extension parameters forwarded to fetchers and decoders.
 */
public class ImageRequest
private constructor(
    public val data: Any,
    public val memoryCacheKey: String?,
    public val diskCacheKey: String?,
    public val headers: Map<String, String>,
    public val memoryCachePolicy: CachePolicy,
    public val diskCachePolicy: CachePolicy,
    public val networkCachePolicy: CachePolicy,
    public val transformations: List<Transformation>,
    public val allowHardware: Boolean,
    public val extras: Extras,
) {
    /**
     * Computes the deterministic [ImageKey.variantKey] segment isolating this request's hardware
     * allocation mode and ordered [transformations] from other variants of the same source.
     *
     * Returns `""` for default requests (`allowHardware = true` and no transformations) so plain
     * `Image(source = url)` and `Image(request = ImageRequest(url))` share the exact same cache
     * key.
     */
    public fun computeVariantKey(): String {
        val needsSoftware = !allowHardware || transformations.isNotEmpty()
        if (!needsSoftware && transformations.isEmpty()) return ""
        return buildString {
            if (!allowHardware) append("sw")
            if (transformations.isNotEmpty()) {
                if (isNotEmpty()) append(';')
                append("tx:")
                for (i in transformations.indices) {
                    if (i > 0) append('|')
                    append(transformations[i].cacheKey)
                }
            }
        }
    }

    /** Builds [DecodeOptions] for this request at the given target pixel bounds. */
    public fun toDecodeOptions(widthPx: Int, heightPx: Int): DecodeOptions =
        DecodeOptions(
            widthPx = maxOf(1, widthPx),
            heightPx = maxOf(1, heightPx),
            allowHardware = allowHardware && transformations.isEmpty(),
            headers = headers,
            memoryCachePolicy = memoryCachePolicy,
            diskCachePolicy = diskCachePolicy,
            networkCachePolicy = networkCachePolicy,
            diskCacheKey = diskCacheKey,
            extras = extras,
        )

    /** Creates a mutable [Builder] initialized from this request's fields. */
    public fun newBuilder(data: Any = this.data): Builder =
        Builder(data).also { b ->
            b.memoryCacheKey = memoryCacheKey
            b.diskCacheKey = diskCacheKey
            b.headers(headers)
            b.memoryCachePolicy = memoryCachePolicy
            b.diskCachePolicy = diskCachePolicy
            b.networkCachePolicy = networkCachePolicy
            b.transformations(transformations)
            b.allowHardware = allowHardware
            b.extras = extras
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ImageRequest) return false
        return data == other.data &&
            memoryCacheKey == other.memoryCacheKey &&
            diskCacheKey == other.diskCacheKey &&
            headers == other.headers &&
            memoryCachePolicy == other.memoryCachePolicy &&
            diskCachePolicy == other.diskCachePolicy &&
            networkCachePolicy == other.networkCachePolicy &&
            transformations.map { it.cacheKey } == other.transformations.map { it.cacheKey } &&
            allowHardware == other.allowHardware &&
            extras == other.extras
    }

    override fun hashCode(): Int {
        var h = data.hashCode()
        h = 31 * h + (memoryCacheKey?.hashCode() ?: 0)
        h = 31 * h + (diskCacheKey?.hashCode() ?: 0)
        h = 31 * h + headers.hashCode()
        h = 31 * h + memoryCachePolicy.hashCode()
        h = 31 * h + diskCachePolicy.hashCode()
        h = 31 * h + networkCachePolicy.hashCode()
        for (t in transformations) h = 31 * h + t.cacheKey.hashCode()
        h = 31 * h + allowHardware.hashCode()
        h = 31 * h + extras.hashCode()
        return h
    }

    override fun toString(): String =
        "ImageRequest(data=$data, memoryCacheKey=$memoryCacheKey, diskCacheKey=$diskCacheKey, " +
            "allowHardware=$allowHardware, transformations=${transformations.map { it.cacheKey }}, " +
            "memoryCachePolicy=$memoryCachePolicy, diskCachePolicy=$diskCachePolicy, " +
            "networkCachePolicy=$networkCachePolicy)"

    /** Mutable DSL builder for constructing an immutable [ImageRequest]. */
    public class Builder(public val data: Any) {
        /** Explicit memory cache key segment, or `null` to derive via [Keyer] / mapped data. */
        public var memoryCacheKey: String? = null

        /** Explicit disk cache key, or `null` to derive from the fetched URL or path. */
        public var diskCacheKey: String? = null

        /** Memory cache policy (defaults to [CachePolicy.Enabled]). */
        public var memoryCachePolicy: CachePolicy = CachePolicy.Enabled

        /** Disk cache policy (defaults to [CachePolicy.Enabled]). */
        public var diskCachePolicy: CachePolicy = CachePolicy.Enabled

        /** Network policy (defaults to [CachePolicy.Enabled]). */
        public var networkCachePolicy: CachePolicy = CachePolicy.Enabled

        /** Whether hardware-backed decoded bitmaps are permitted (defaults to `true`). */
        public var allowHardware: Boolean = true

        /** Typed extension extras (defaults to [Extras.Empty]). */
        public var extras: Extras = Extras.Empty

        private val headersMap = LinkedHashMap<String, String>()
        private val transformsList = ArrayList<Transformation>()
        private var extrasBuilder: Extras.Builder? = null

        /** Adds or replaces a single request header. */
        public fun header(name: String, value: String): Builder = apply {
            headersMap[name] = value
        }

        /** Adds or replaces all entries from [headers]. */
        public fun headers(headers: Map<String, String>): Builder = apply {
            headersMap.putAll(headers)
        }

        /** Replaces the transformation list with [transformations]. */
        public fun transformations(vararg transformations: Transformation): Builder = apply {
            transformsList.clear()
            for (t in transformations) transformsList.add(t)
        }

        /** Replaces the transformation list with [transformations]. */
        public fun transformations(transformations: List<Transformation>): Builder = apply {
            transformsList.clear()
            transformsList.addAll(transformations)
        }

        /** Appends a single [transformation] to the pipeline. */
        public fun addTransformation(transformation: Transformation): Builder = apply {
            transformsList.add(transformation)
        }

        /** Sets a typed extra parameter on this request. */
        public fun <T : Any> extra(key: Extras.Key<T>, value: T?): Builder = apply {
            val eb = extrasBuilder ?: extras.newBuilder().also { extrasBuilder = it }
            eb.set(key, value)
        }

        /** Builds an immutable [ImageRequest]. */
        public fun build(): ImageRequest {
            val resolvedExtras = extrasBuilder?.build() ?: extras
            return ImageRequest(
                data = data,
                memoryCacheKey = memoryCacheKey,
                diskCacheKey = diskCacheKey,
                headers = if (headersMap.isEmpty()) emptyMap() else LinkedHashMap(headersMap),
                memoryCachePolicy = memoryCachePolicy,
                diskCachePolicy = diskCachePolicy,
                networkCachePolicy = networkCachePolicy,
                transformations =
                    if (transformsList.isEmpty()) emptyList() else transformsList.toList(),
                allowHardware = allowHardware,
                extras = resolvedExtras,
            )
        }
    }
}

/** Creates an immutable [ImageRequest] for [data], optionally configured via [block]. */
public fun ImageRequest(
    data: Any,
    block: ImageRequest.Builder.() -> Unit = {},
): ImageRequest = ImageRequest.Builder(data).apply(block).build()
