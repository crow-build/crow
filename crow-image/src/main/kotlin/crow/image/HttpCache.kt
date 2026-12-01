package crow.image

import kotlin.coroutines.cancellation.CancellationException

/** Exception thrown by [HttpFetcher] when an HTTP request returns a non-2xx/304 status code. */
public class ImageHttpException(
    public val statusCode: Int,
    public val url: String,
    message: String = "HTTP $statusCode for $url",
) : RuntimeException(message)

/** Parsed HTTP `Cache-Control` directives relevant to image disk caching (IMAGE-V2.md §3.3). */
public data class CacheControlDirectives(
    val noStore: Boolean = false,
    val noCache: Boolean = false,
    val maxAgeSeconds: Long? = null,
    val immutable: Boolean = false,
) {
    public companion object {
        /** Parses a `Cache-Control` header value (case-insensitive, comma-separated). */
        public fun parse(header: String?): CacheControlDirectives {
            if (header.isNullOrBlank()) return CacheControlDirectives()
            var noStore = false
            var noCache = false
            var maxAge: Long? = null
            var immutable = false
            for (rawPart in header.split(',')) {
                val part = rawPart.trim()
                if (part.isEmpty()) continue
                val eq = part.indexOf('=')
                val name = (if (eq >= 0) part.substring(0, eq) else part).trim().lowercase()
                val value = if (eq >= 0) part.substring(eq + 1).trim().trim('"') else null
                when (name) {
                    "no-store" -> noStore = true
                    "no-cache" -> noCache = true
                    "max-age" -> value?.toLongOrNull()?.let { maxAge = it.coerceAtLeast(0L) }
                    "immutable" -> immutable = true
                }
            }
            return CacheControlDirectives(
                noStore = noStore,
                noCache = noCache,
                maxAgeSeconds = maxAge,
                immutable = immutable,
            )
        }
    }
}

/**
 * Serializable HTTP response metadata stored alongside cached image payloads in [DiskCache] to
 * support `Cache-Control` freshness checks and conditional `ETag`/`If-None-Match` (`304`)
 * revalidation (IMAGE-V2.md §3.3).
 */
public data class HttpCacheMetadata(
    val etag: String? = null,
    val lastModified: String? = null,
    val contentType: String? = null,
    val cacheControl: String? = null,
    val receivedAtMillis: Long = 0L,
) {
    /** Parsed [CacheControlDirectives] from [cacheControl]. */
    public val directives: CacheControlDirectives
        get() = CacheControlDirectives.parse(cacheControl)

    /**
     * Returns `true` if this cached entry is fresh at [nowMillis] and may be served without
     * contacting the origin server.
     */
    public fun isFresh(nowMillis: Long): Boolean {
        val d = directives
        if (d.noStore || d.noCache) return false
        val maxAge = d.maxAgeSeconds
        if (maxAge != null) {
            if (maxAge <= 0L) return false
            val ageMillis = (nowMillis - receivedAtMillis).coerceAtLeast(0L)
            return ageMillis < maxAge * 1000L
        }
        return true
    }

    /** Serializes this metadata into a compact UTF-8 byte representation for [DiskCache]. */
    public fun encode(): ByteArray {
        val text = buildString {
            append(META_HEADER)
            append("receivedAt=").append(receivedAtMillis).append('\n')
            etag?.let { append("etag=").append(it.replace('\n', ' ')).append('\n') }
            lastModified?.let { append("lastModified=").append(it.replace('\n', ' ')).append('\n') }
            contentType?.let { append("contentType=").append(it.replace('\n', ' ')).append('\n') }
            cacheControl?.let { append("cacheControl=").append(it.replace('\n', ' ')).append('\n') }
        }
        return text.encodeToByteArray()
    }

    public companion object {
        private const val META_HEADER = "crow-http-meta/v1\n"

        /** Decodes metadata bytes written by [encode], returning `null` if malformed. */
        public fun decode(bytes: ByteArray?): HttpCacheMetadata? {
            if (bytes == null || bytes.isEmpty()) return null
            val text = bytes.decodeToString()
            if (!text.startsWith(META_HEADER)) return null
            var etag: String? = null
            var lastModified: String? = null
            var contentType: String? = null
            var cacheControl: String? = null
            var receivedAt = 0L
            for (line in text.substring(META_HEADER.length).split('\n')) {
                val eq = line.indexOf('=')
                if (eq <= 0) continue
                val k = line.substring(0, eq)
                val v = line.substring(eq + 1)
                when (k) {
                    "receivedAt" -> receivedAt = v.toLongOrNull() ?: 0L
                    "etag" -> etag = v.ifEmpty { null }
                    "lastModified" -> lastModified = v.ifEmpty { null }
                    "contentType" -> contentType = v.ifEmpty { null }
                    "cacheControl" -> cacheControl = v.ifEmpty { null }
                }
            }
            return HttpCacheMetadata(
                etag = etag,
                lastModified = lastModified,
                contentType = contentType,
                cacheControl = cacheControl,
                receivedAtMillis = receivedAt,
            )
        }
    }
}

/**
 * Platform-independent HTTP response returned by an [HttpTransport].
 *
 * @param statusCode HTTP status code (for example `200`, `304`, `404`).
 * @param headers Response headers (matched case-insensitively by [header]).
 * @param body Response body bytes (empty for `304 Not Modified`).
 */
public class HttpResponse(
    public val statusCode: Int,
    public val headers: Map<String, String> = emptyMap(),
    public val body: ByteArray = ByteArray(0),
) {
    /** Case-insensitive lookup for a response header by [name]. */
    public fun header(name: String): String? {
        headers[name]?.let {
            return it
        }
        for ((k, v) in headers) {
            if (k.equals(name, ignoreCase = true)) return v
        }
        return null
    }
}

/**
 * Minimal suspending HTTP transport contract plugged into [HttpFetcher] (IMAGE-V2.md §3.3).
 *
 * Keeping the transport behind this interface lets [HttpFetcher] implement `Cache-Control`,
 * `ETag`/`If-None-Match` (`304 Not Modified`), custom headers, and `CachePolicy` handling once
 * while the JVM, OkHttp, Ktor, or tests supply the underlying socket call.
 */
public fun interface HttpTransport {
    /** Executes an HTTP GET for [url] with [headers] and returns the [HttpResponse]. */
    public suspend fun execute(url: String, headers: Map<String, String>): HttpResponse
}

/**
 * Pure-JVM HTTP/HTTPS [Fetcher] with built-in [DiskCache] integration, `Cache-Control` (`max-age`,
 * `no-store`, `no-cache`), conditional `ETag` / `If-None-Match` (`304 Not Modified`) and
 * `Last-Modified` / `If-Modified-Since` revalidation, and custom [ImageRequest.headers]
 * (IMAGE-V2.md §3.3).
 *
 * When revalidating a stale entry fails (the transport throws, or the server answers 5xx), the
 * stale entry is served instead of an error, unless its response said `no-cache` or
 * `must-revalidate`: offline, cached images keep showing.
 */
public class HttpFetcher(
    private val url: String,
    private val options: DecodeOptions,
    private val diskCache: DiskCache?,
    private val transport: HttpTransport,
    private val clockMillis: () -> Long = ::platformCurrentTimeMillis,
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        val cacheKey = options.diskCacheKey ?: url
        val now = clockMillis()

        val snapshot =
            if (options.diskCachePolicy.readEnabled) {
                diskCache?.openSnapshot(cacheKey)
            } else {
                null
            }
        val cachedMeta = snapshot?.let { HttpCacheMetadata.decode(it.readMetadata()) }

        // 1. Fresh disk cache hit (or network disabled with any disk entry available).
        if (
            snapshot != null &&
                (!options.networkCachePolicy.readEnabled ||
                    cachedMeta == null ||
                    cachedMeta.isFresh(now))
        ) {
            return SourceFetchResult(
                source = snapshotToImageSource(snapshot, cacheKey),
                mimeType = cleanMimeType(cachedMeta?.contentType) ?: guessMimeTypeFromUrl(url),
                dataSource = DataSource.DiskCache,
            )
        }

        // 2. Network disabled and no usable disk cache hit.
        if (!options.networkCachePolicy.readEnabled) {
            snapshot?.close()
            throw IllegalStateException("Network fetch disabled and no cached entry for $url")
        }

        // 3. Build request headers, adding conditional revalidation headers when a stale snapshot
        // exists.
        val reqHeaders = LinkedHashMap<String, String>(options.headers.size + 2)
        reqHeaders.putAll(options.headers)
        if (snapshot != null && cachedMeta != null) {
            val hasIfNoneMatch =
                reqHeaders.keys.any { it.equals("If-None-Match", ignoreCase = true) }
            val hasIfModifiedSince =
                reqHeaders.keys.any { it.equals("If-Modified-Since", ignoreCase = true) }
            if (!hasIfNoneMatch && !cachedMeta.etag.isNullOrBlank()) {
                reqHeaders["If-None-Match"] = cachedMeta.etag
            }
            if (!hasIfModifiedSince && !cachedMeta.lastModified.isNullOrBlank()) {
                reqHeaders["If-Modified-Since"] = cachedMeta.lastModified
            }
        }

        val response =
            try {
                transport.execute(url, reqHeaders)
            } catch (t: Throwable) {
                // Offline or a dropped connection: a stale image beats no image (stale-if-error).
                if (t !is CancellationException && snapshot != null && mayServeStale(cachedMeta)) {
                    return staleResult(snapshot, cachedMeta)
                }
                snapshot?.close()
                throw t
            }
        if (response.statusCode >= 500 && snapshot != null && mayServeStale(cachedMeta)) {
            return staleResult(snapshot, cachedMeta)
        }

        val responseNow = clockMillis()

        // 4. Handle 304 Not Modified: refresh metadata and serve the existing disk payload.
        if (response.statusCode == 304 && snapshot != null) {
            val mergedMeta =
                HttpCacheMetadata(
                    etag = response.header("ETag") ?: cachedMeta?.etag,
                    lastModified = response.header("Last-Modified") ?: cachedMeta?.lastModified,
                    contentType = response.header("Content-Type") ?: cachedMeta?.contentType,
                    cacheControl = response.header("Cache-Control") ?: cachedMeta?.cacheControl,
                    receivedAtMillis = responseNow,
                )
            val mime = cleanMimeType(mergedMeta.contentType) ?: guessMimeTypeFromUrl(url)
            if (options.diskCachePolicy.writeEnabled && !mergedMeta.directives.noStore) {
                val editor = snapshot.closeAndOpenEditor()
                if (editor != null) {
                    editor.writeMetadata(mergedMeta.encode())
                    val refreshed = editor.commitAndOpenSnapshot()
                    if (refreshed != null) {
                        return SourceFetchResult(
                            source = snapshotToImageSource(refreshed, cacheKey),
                            mimeType = mime,
                            dataSource = DataSource.DiskCache,
                        )
                    }
                }
            }
            return SourceFetchResult(
                source = snapshotToImageSource(snapshot, cacheKey),
                mimeType = mime,
                dataSource = DataSource.DiskCache,
            )
        }

        snapshot?.close()

        // 5. Handle 2xx responses.
        if (response.statusCode !in 200..299) {
            throw ImageHttpException(response.statusCode, url)
        }

        val newMeta =
            HttpCacheMetadata(
                etag = response.header("ETag"),
                lastModified = response.header("Last-Modified"),
                contentType = response.header("Content-Type"),
                cacheControl = response.header("Cache-Control"),
                receivedAtMillis = responseNow,
            )
        val mime = cleanMimeType(newMeta.contentType) ?: guessMimeTypeFromUrl(url)

        if (
            options.diskCachePolicy.writeEnabled && !newMeta.directives.noStore && diskCache != null
        ) {
            val editor = diskCache.openEditor(cacheKey)
            if (editor != null) {
                editor.writeData(response.body)
                editor.writeMetadata(newMeta.encode())
                val committed = editor.commitAndOpenSnapshot()
                if (committed != null) {
                    return SourceFetchResult(
                        source = snapshotToImageSource(committed, cacheKey),
                        mimeType = mime,
                        dataSource = DataSource.Network,
                    )
                }
            }
        }

        return SourceFetchResult(
            source = ByteArrayImageSource(response.body),
            mimeType = mime,
            dataSource = DataSource.Network,
        )
    }

    /** [Fetcher.Factory] matching `http://` and `https://` URL [String]s. */
    /**
     * Whether a stale entry may stand in when revalidation fails: not when the origin demanded
     * validation on every use (`no-cache`) or once stale (`must-revalidate`, RFC 9111 §5.2.2.2).
     */
    private fun mayServeStale(meta: HttpCacheMetadata?): Boolean {
        if (meta == null) return true
        if (meta.directives.noCache) return false
        return meta.cacheControl?.contains("must-revalidate", ignoreCase = true) != true
    }

    private fun staleResult(
        snapshot: DiskCache.Snapshot,
        meta: HttpCacheMetadata?,
    ): SourceFetchResult =
        SourceFetchResult(
            source = snapshotToImageSource(snapshot, options.diskCacheKey ?: url),
            mimeType = cleanMimeType(meta?.contentType) ?: guessMimeTypeFromUrl(url),
            dataSource = DataSource.DiskCache,
        )

    public class Factory(
        private val transport: HttpTransport,
        private val clockMillis: () -> Long = ::platformCurrentTimeMillis,
    ) : Fetcher.Factory {
        override fun create(data: Any, options: DecodeOptions, context: PipelineContext): Fetcher? {
            if (data !is String) return null
            if (
                !data.startsWith("https://", ignoreCase = true) &&
                    !data.startsWith("http://", ignoreCase = true)
            ) {
                return null
            }
            return HttpFetcher(
                url = data,
                options = options,
                diskCache = context.diskCache,
                transport = transport,
                clockMillis = clockMillis,
            )
        }
    }
}

private fun snapshotToImageSource(snapshot: DiskCache.Snapshot, cacheKey: String): ImageSource =
    if (platformFileExists(snapshot.dataPath)) {
        FileImageSource(
            path = snapshot.dataPath,
            diskCacheKey = cacheKey,
            reader = { snapshot.readData() },
            onClose = { snapshot.close() },
        )
    } else {
        StreamImageSource(
            reader = { snapshot.readData() },
            diskCacheKey = cacheKey,
            onClose = { snapshot.close() },
        )
    }

private fun cleanMimeType(contentType: String?): String? {
    if (contentType.isNullOrBlank()) return null
    val semi = contentType.indexOf(';')
    return (if (semi >= 0) contentType.substring(0, semi) else contentType)
        .trim()
        .lowercase()
        .ifEmpty { null }
}

internal fun guessMimeTypeFromUrl(url: String): String? {
    val clean = url.substringBefore('?').substringBefore('#').lowercase()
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
