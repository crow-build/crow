package crow.image

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

private data class FakeImg(val w: Int, val h: Int, val tag: String = "")

private class TagTransformation(private val label: String) : Transformation {
    override val cacheKey: String = "tag:$label"

    override suspend fun transform(input: Any, targetWidth: Int, targetHeight: Int): Any {
        val img = input as FakeImg
        return img.copy(tag = "${img.tag}|$label")
    }
}

private class InMemoryDiskCache(override val maxSize: Long = 1024 * 1024) : DiskCache {
    private data class Slot(val data: ByteArray, val meta: ByteArray?)

    private val map = LinkedHashMap<String, Slot>()

    override val size: Long
        get() = map.values.sumOf { it.data.size.toLong() + (it.meta?.size?.toLong() ?: 0L) }

    override fun openSnapshot(key: String): DiskCache.Snapshot? {
        val slot = map[key] ?: return null
        return object : DiskCache.Snapshot {
            override val dataPath: String = "mem://$key.d"
            override val metadataPath: String = "mem://$key.m"

            override fun readData(): ByteArray = slot.data

            override fun readMetadata(): ByteArray? = slot.meta

            override fun closeAndOpenEditor(): DiskCache.Editor? = openEditor(key)
        }
    }

    override fun openEditor(key: String): DiskCache.Editor {
        val existing = map[key]
        return object : DiskCache.Editor {
            private var d: ByteArray? = null
            private var m: ByteArray? = null
            override val dataPath: String = "mem://$key.d"
            override val metadataPath: String = "mem://$key.m"

            override fun writeData(bytes: ByteArray) {
                d = bytes
            }

            override fun writeMetadata(bytes: ByteArray) {
                m = bytes
            }

            override fun commit(): Boolean {
                val finalData = d ?: existing?.data ?: return false
                val finalMeta = m ?: existing?.meta
                map[key] = Slot(finalData, finalMeta)
                return true
            }

            override fun commitAndOpenSnapshot(): DiskCache.Snapshot? =
                if (commit()) openSnapshot(key) else null

            override fun abort() {
                d = null
                m = null
            }
        }
    }

    override fun remove(key: String): Boolean = map.remove(key) != null

    override fun clear() {
        map.clear()
    }
}

class ImageV2Test {
    @Test
    fun sha256MatchesStandardTestVectors() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            sha256Hex(""),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256Hex("abc"),
        )
    }

    @Test
    fun imageRequestDslEqualityExtrasAndVariantKeys() {
        val k1 = Extras.Key(42)
        val k2 = Extras.Key("default")
        val t1 = TagTransformation("circle")
        val t2 = TagTransformation("blur")

        val plain = ImageRequest("https://example.com/a.png")
        assertEquals("", plain.computeVariantKey())
        assertTrue(plain.allowHardware)
        assertEquals(CachePolicy.Enabled, plain.memoryCachePolicy)
        assertEquals(CachePolicy.Enabled, plain.diskCachePolicy)
        assertEquals(CachePolicy.Enabled, plain.networkCachePolicy)

        val reqA =
            ImageRequest("https://example.com/a.png") {
                memoryCacheKey = "avatar-1"
                diskCacheKey = "avatar-disk-1"
                header("Authorization", "Bearer tok")
                diskCachePolicy = CachePolicy.ReadOnly
                allowHardware = false
                transformations(t1, t2)
                extra(k1, 99)
            }
        val reqB = reqA.newBuilder().build()
        assertEquals(reqA, reqB)
        assertEquals(reqA.hashCode(), reqB.hashCode())
        assertEquals("sw;tx:tag:circle|tag:blur", reqA.computeVariantKey())
        assertEquals(99, reqA.extras[k1])
        assertEquals("default", reqA.extras[k2])
        assertNull(reqA.extras.getOrNull(k2))
        assertEquals(mapOf("Authorization" to "Bearer tok"), reqA.headers)

        // Swapping transformation order changes variantKey and equality.
        val reversed = reqA.newBuilder().transformations(t2, t1).build()
        assertNotEquals(reqA, reversed)
        assertNotEquals(reqA.computeVariantKey(), reversed.computeVariantKey())
    }

    @Test
    fun imageEngineVariantKeyIsolatesReuseAndPlaceholders() {
        val loads = ArrayList<ImageKey>()
        val engine =
            ImageEngine<FakeImg>(
                maxBytes = 1_000_000,
                sizeOf = { (it.w * it.h).toLong() },
                widthOf = { it.w },
                heightOf = { it.h },
                workers = Dispatchers.Unconfined,
                main = Dispatchers.Unconfined,
            ) { key ->
                loads += key
                FakeImg(key.width, key.height, "${key.source}:${key.variantKey}")
            }

        // Load a large untransformed hardware variant (400x400, variantKey="").
        val hwBig = ImageKey("photo", 400, 400, variantKey = "")
        var hwResult: FakeImg? = null
        engine.request(hwBig) { hwResult = it.getOrNull() }
        assertNotNull(hwResult)

        // Smaller request with SAME variantKey reuses hwBig synchronously.
        val hwSmall = ImageKey("photo", 100, 100, variantKey = "")
        assertSame(hwResult, engine.cached(hwSmall))

        // Smaller request with DIFFERENT variantKey (software or transformed) MUST NOT reuse hwBig!
        val swSmall = ImageKey("photo", 100, 100, variantKey = "sw")
        val circleSmall = ImageKey("photo", 100, 100, variantKey = "tx:circle")
        assertNull(engine.cached(swSmall))
        assertNull(engine.cached(circleSmall))

        // Placeholders must also isolate variantKey so a raw/hardware image isn't returned for a
        // circle or sw request.
        assertNull(engine.placeholder(ImageKey("photo", 800, 800, variantKey = "sw")))
        assertNull(engine.placeholder(ImageKey("photo", 800, 800, variantKey = "tx:circle")))
        assertSame(hwResult, engine.placeholder(ImageKey("photo", 800, 800, variantKey = "")))

        // Loading circleBig (400x400, tx:circle) satisfies circleSmall (100x100, tx:circle) and NOT
        // blurSmall.
        val circleBig = ImageKey("photo", 400, 400, variantKey = "tx:circle")
        var circleResult: FakeImg? = null
        engine.request(circleBig) { circleResult = it.getOrNull() }
        assertNotNull(circleResult)
        assertSame(circleResult, engine.cached(circleSmall))
        assertNull(engine.cached(ImageKey("photo", 100, 100, variantKey = "tx:blur")))
        assertEquals(2, loads.size)
    }

    @Test
    fun imageEngineHonorsMemoryCachePolicies() {
        var counter = 0
        val engine =
            ImageEngine<FakeImg>(
                maxBytes = 1_000_000,
                sizeOf = { (it.w * it.h).toLong() },
                widthOf = { it.w },
                heightOf = { it.h },
                workers = Dispatchers.Unconfined,
                main = Dispatchers.Unconfined,
            ) { key ->
                FakeImg(key.width, key.height, "load-${++counter}")
            }

        val key = ImageKey("item", 100, 100)

        // ReadOnly on cold miss: loads, delivers result, but does NOT write to memory cache.
        var r1: FakeImg? = null
        engine.request(key, CachePolicy.ReadOnly) { r1 = it.getOrNull() }
        assertEquals("load-1", r1?.tag)
        assertNull(engine.cached(key))

        // Disabled on cold miss: loads and does NOT write.
        var r2: FakeImg? = null
        engine.request(key, CachePolicy.Disabled) { r2 = it.getOrNull() }
        assertEquals("load-2", r2?.tag)
        assertNull(engine.cached(key))

        // Enabled writes to cache.
        var r3: FakeImg? = null
        engine.request(key, CachePolicy.Enabled) { r3 = it.getOrNull() }
        assertEquals("load-3", r3?.tag)
        assertSame(r3, engine.cached(key))

        // ReadOnly on warm hit serves cached without loading.
        var r4: FakeImg? = null
        engine.request(key, CachePolicy.ReadOnly) { r4 = it.getOrNull() }
        assertSame(r3, r4)
        assertEquals(3, counter)

        // WriteOnly skips cache read, runs fresh load, and overwrites cache.
        var r5: FakeImg? = null
        engine.request(key, CachePolicy.WriteOnly) { r5 = it.getOrNull() }
        assertEquals("load-4", r5?.tag)
        assertSame(r5, engine.cached(key))
    }

    @Test
    fun componentRegistryRunsMappersKeyersFetchersDecodersAndTransformationsInOrder() =
        runBlocking {
            data class UserAvatar(val id: Int)
            data class AvatarUrl(val url: String)

            var sourceClosed = false
            val registry =
                ComponentRegistry.Builder()
                    .add(
                        Mapper<UserAvatar, AvatarUrl> { u, _ ->
                            AvatarUrl("custom://avatar/${u.id}")
                        }
                    )
                    .add(Mapper<AvatarUrl, String> { a, _ -> a.url })
                    .add(
                        Keyer<String> { s, _ -> if (s.startsWith("custom://")) "key:$s" else null }
                    )
                    .add(Keyer<String> { s, _ -> "fallback:$s" })
                    .add(
                        Fetcher.Factory { data, _, _ ->
                            if (data is String && data.startsWith("custom://")) {
                                Fetcher {
                                    SourceFetchResult(
                                        source =
                                            StreamImageSource(
                                                reader = { data.encodeToByteArray() },
                                                onClose = { sourceClosed = true },
                                            ),
                                        mimeType = "application/x-fake",
                                        dataSource = DataSource.Disk,
                                    )
                                }
                            } else {
                                null
                            }
                        }
                    )
                    .add(
                        Decoder.Factory { result, options, _ ->
                            if (result.mimeType == "application/x-fake") {
                                Decoder {
                                    val text = result.source.readBytes().decodeToString()
                                    DecodeResult(FakeImg(options.widthPx, options.heightPx, text))
                                }
                            } else {
                                null
                            }
                        }
                    )
                    .build()

            val pipeline = ImagePipeline(registry)
            val request =
                ImageRequest(UserAvatar(7)) {
                    transformations(TagTransformation("first"), TagTransformation("second"))
                }

            val key = pipeline.keyFor(request, 64, 64)
            assertEquals("key:custom://avatar/7", key.source)
            assertEquals("tx:tag:first|tag:second", key.variantKey)

            val (img, ds) = pipeline.execute(request, 64, 64)
            assertEquals(DataSource.Disk, ds)
            assertEquals(FakeImg(64, 64, "custom://avatar/7|first|second"), img)
            assertTrue(sourceClosed, "ImageSource must be closed after decode completes")
        }

    @Test
    fun httpFetcherHonorsCacheControlMaxAgeNoStoreEtag304AndCustomHeaders() = runBlocking {
        var now = 1_000_000L
        val calls = ArrayList<Pair<String, Map<String, String>>>()
        var nextResponse: (Map<String, String>) -> HttpResponse = {
            HttpResponse(
                statusCode = 200,
                headers =
                    mapOf(
                        "Cache-Control" to "public, max-age=60",
                        "ETag" to "\"v1\"",
                        "Content-Type" to "image/png; charset=binary",
                    ),
                body = byteArrayOf(1, 2, 3, 4),
            )
        }
        val transport = HttpTransport { url, headers ->
            calls += url to headers
            nextResponse(headers)
        }
        val disk = InMemoryDiskCache()
        val url = "https://cdn.example.com/pic.png"
        val options =
            DecodeOptions(
                widthPx = 100,
                heightPx = 100,
                headers = mapOf("Authorization" to "Bearer secret"),
            )

        // 1. Cold fetch -> Network, writes to disk cache, forwards Authorization header.
        val f1 =
            HttpFetcher(url, options, disk, transport, clockMillis = { now }).fetch()
                as SourceFetchResult
        assertEquals(DataSource.Network, f1.dataSource)
        assertEquals("image/png", f1.mimeType)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), f1.source.readBytes())
        assertEquals(1, calls.size)
        assertEquals("Bearer secret", calls[0].second["Authorization"])

        // 2. Within max-age (30s later) -> DiskCache hit, zero network calls.
        now += 30_000L
        val f2 =
            HttpFetcher(url, options, disk, transport, clockMillis = { now }).fetch()
                as SourceFetchResult
        assertEquals(DataSource.DiskCache, f2.dataSource)
        assertEquals(1, calls.size)

        // 3. Past max-age (65s after initial) -> conditional GET with If-None-Match -> 304 Not
        // Modified!
        now += 35_000L
        nextResponse = { reqHeaders ->
            assertEquals("\"v1\"", reqHeaders["If-None-Match"])
            assertEquals("Bearer secret", reqHeaders["Authorization"])
            HttpResponse(
                statusCode = 304,
                headers = mapOf("Cache-Control" to "max-age=120", "ETag" to "\"v1\""),
            )
        }
        val f3 =
            HttpFetcher(url, options, disk, transport, clockMillis = { now }).fetch()
                as SourceFetchResult
        assertEquals(DataSource.DiskCache, f3.dataSource)
        assertEquals(2, calls.size)
        assertEquals(DataSource.DiskCache, f3.dataSource)

        // 4. Refreshed max-age=120 -> 60s later still serves from disk with zero network calls.
        now += 60_000L
        val f4 =
            HttpFetcher(url, options, disk, transport, clockMillis = { now }).fetch()
                as SourceFetchResult
        assertEquals(DataSource.DiskCache, f4.dataSource)
        assertEquals(2, calls.size)

        // 5. Cache-Control: no-store must NOT write to disk.
        val noStoreUrl = "https://cdn.example.com/private.png"
        nextResponse = {
            HttpResponse(
                statusCode = 200,
                headers = mapOf("Cache-Control" to "no-store"),
                body = byteArrayOf(9, 8, 7),
            )
        }
        val f5 =
            HttpFetcher(noStoreUrl, options, disk, transport, clockMillis = { now }).fetch()
                as SourceFetchResult
        assertEquals(DataSource.Network, f5.dataSource)
        assertNull(disk.openSnapshot(noStoreUrl))

        // 6. Offline mode (networkCachePolicy = Disabled) fails cleanly on cache miss.
        val offlineOptions = options.copy(networkCachePolicy = CachePolicy.Disabled)
        assertFailsWith<IllegalStateException> {
            HttpFetcher(noStoreUrl, offlineOptions, disk, transport, clockMillis = { now }).fetch()
        }

        // 7. HTTP 404 throws ImageHttpException with statusCode 404.
        nextResponse = { HttpResponse(statusCode = 404) }
        val err =
            assertFailsWith<ImageHttpException> {
                HttpFetcher(
                        "https://cdn.example.com/missing.png",
                        options,
                        disk,
                        transport,
                        clockMillis = { now },
                    )
                    .fetch()
            }
        assertEquals(404, err.statusCode)
    }

    @Test
    fun httpFetcherServesStaleEntriesWhenRevalidationFailsUnlessTheOriginForbidsIt(): Unit =
        runBlocking {
            var now = 0L
            var fail: (() -> HttpResponse)? = null
            var cacheControl = "max-age=60"
            val transport = HttpTransport { _, _ ->
                fail?.invoke()
                    ?: HttpResponse(
                        200,
                        mapOf("Cache-Control" to cacheControl, "ETag" to "\"v1\""),
                        byteArrayOf(4, 2),
                    )
            }
            val disk = InMemoryDiskCache()
            val options = DecodeOptions(widthPx = 10, heightPx = 10)
            suspend fun fetch(url: String) =
                HttpFetcher(url, options, disk, transport, clockMillis = { now }).fetch()
                    as SourceFetchResult

            fetch("https://cdn.example.com/a.png")
            now += 120_000L // stale

            fail = { throw java.io.IOException("offline") }
            val offline = fetch("https://cdn.example.com/a.png")
            assertEquals(DataSource.DiskCache, offline.dataSource)
            assertContentEquals(byteArrayOf(4, 2), offline.source.readBytes())

            fail = { HttpResponse(503) }
            assertEquals(DataSource.DiskCache, fetch("https://cdn.example.com/a.png").dataSource)

            // A 4xx is an answer, not a failure to get one.
            fail = { HttpResponse(404) }
            assertFailsWith<ImageHttpException> { fetch("https://cdn.example.com/a.png") }

            // The origin can forbid stale use; cancellation is never swallowed.
            for (directive in listOf("max-age=60, must-revalidate", "no-cache")) {
                fail = null
                cacheControl = directive
                fetch("https://cdn.example.com/b.png")
                now += 120_000L
                fail = { throw java.io.IOException("offline") }
                assertFailsWith<java.io.IOException> { fetch("https://cdn.example.com/b.png") }
                disk.remove("https://cdn.example.com/b.png")
            }
            fail = { throw kotlinx.coroutines.CancellationException("left the screen") }
            assertFailsWith<kotlinx.coroutines.CancellationException> {
                fetch("https://cdn.example.com/a.png")
            }
        }

    @Test
    fun cacheControlParserHandlesDirectivesCaseInsensitively() {
        val d = CacheControlDirectives.parse("Public, MAX-AGE=\"300\", Immutable")
        assertFalse(d.noStore)
        assertFalse(d.noCache)
        assertEquals(300L, d.maxAgeSeconds)
        assertTrue(d.immutable)

        val d2 = CacheControlDirectives.parse("no-cache, no-store")
        assertTrue(d2.noCache)
        assertTrue(d2.noStore)
    }
}
