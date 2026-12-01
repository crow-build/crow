package crow.image

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class FileDiskCacheTest {
    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("crow-image-cache-test-").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun atomicCommitAbortLruEvictionAndPersistenceAcrossRestarts() = withTempDir { dir ->
        // Leave an orphaned .tmp file to verify startup sweep.
        File(dir, "orphan.123.tmp").writeText("half-written")

        val cache = FileDiskCache(dir, maxSize = 25L)

        // Commit entry A (10 bytes data + 2 bytes meta = 12 bytes) and entry B (10 bytes data = 10
        // bytes).
        cache.openEditor("a")!!.apply {
            writeData(ByteArray(10) { 1 })
            writeMetadata(byteArrayOf(7, 8))
            assertTrue(commit())
        }
        cache.openEditor("b")!!.apply {
            writeData(ByteArray(10) { 2 })
            assertTrue(commit())
        }
        assertFalse(
            File(dir, "orphan.123.tmp").exists(),
            "Orphaned .tmp file should be swept on startup",
        )
        assertEquals(22L, cache.size)

        // Aborted edit must not overwrite A.
        cache.openEditor("a")!!.apply {
            writeData(ByteArray(5) { 9 })
            abort()
        }
        cache.openSnapshot("a")!!.use { snap ->
            assertContentEquals(ByteArray(10) { 1 }, snap.readData())
            assertContentEquals(byteArrayOf(7, 8), snap.readMetadata())
        }

        // Touching A promoted it to MRU, so B is now the oldest. Inserting C (10 bytes) evicts B,
        // keeps A.
        cache.openEditor("c")!!.apply {
            writeData(ByteArray(10) { 3 })
            assertTrue(commit())
        }
        assertNull(cache.openSnapshot("b"))
        assertNotNull(cache.openSnapshot("a"))
        assertNotNull(cache.openSnapshot("c"))
        assertEquals(22L, cache.size)
        cache.close()

        // Reopen a fresh FileDiskCache on the same directory: entries and LRU order persist!
        val reopened = FileDiskCache(dir, maxSize = 25L)
        assertEquals(22L, reopened.size)
        assertNotNull(reopened.openSnapshot("a"))
        assertNotNull(reopened.openSnapshot("c"))

        // Oversized entry (> maxSize) is rejected without wiping existing cache.
        val oversized =
            reopened.openEditor("huge")!!.apply {
                writeData(ByteArray(100) { 5 })
            }
        assertFalse(oversized.commit())
        assertNull(reopened.openSnapshot("huge"))
        assertNotNull(reopened.openSnapshot("a"))

        // Remove and clear.
        assertTrue(reopened.remove("a"))
        assertNull(reopened.openSnapshot("a"))
        reopened.clear()
        assertEquals(0L, reopened.size)
        assertNull(reopened.openSnapshot("c"))
        reopened.close()
    }

    @Test
    fun jvmHttpTransportEndToEndHeadersEtag304AndNoStore() = withTempDir { dir ->
        val hitCount = AtomicInteger(0)
        val seenAuth = ArrayList<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/img.png") { ex ->
            hitCount.incrementAndGet()
            seenAuth += ex.requestHeaders.getFirst("Authorization")
            val inm = ex.requestHeaders.getFirst("If-None-Match")
            if (inm == "\"etag-42\"") {
                ex.responseHeaders.add("Cache-Control", "max-age=60")
                ex.responseHeaders.add("ETag", "\"etag-42\"")
                ex.sendResponseHeaders(304, -1)
            } else {
                val payload = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
                ex.responseHeaders.add("Content-Type", "image/png")
                ex.responseHeaders.add("Cache-Control", "no-cache")
                ex.responseHeaders.add("ETag", "\"etag-42\"")
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            ex.close()
        }
        server.createContext("/nostore.png") { ex ->
            val payload = byteArrayOf(11, 22, 33)
            ex.responseHeaders.add("Cache-Control", "no-store")
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
            ex.close()
        }
        server.start()
        val cache = FileDiskCache(dir, maxSize = 1024 * 1024)
        try {
            val port = server.address.port
            val transport = JvmHttpTransport()
            val url = "http://127.0.0.1:$port/img.png"
            val opts =
                DecodeOptions(
                    widthPx = 64,
                    heightPx = 64,
                    headers = mapOf("Authorization" to "Bearer live-token"),
                )
            runBlocking {
                // First request: 200 OK, written to FileDiskCache with ETag and Cache-Control:
                // no-cache.
                val r1 = HttpFetcher(url, opts, cache, transport).fetch() as SourceFetchResult
                assertEquals(DataSource.Network, r1.dataSource)
                assertEquals("image/png", r1.mimeType)
                assertEquals(7, r1.source.readBytes().size)
                r1.source.close()

                // Second request: no-cache forces conditional GET with If-None-Match -> 304 ->
                // DiskCache + max-age=60.
                val r2 = HttpFetcher(url, opts, cache, transport).fetch() as SourceFetchResult
                assertEquals(DataSource.DiskCache, r2.dataSource)
                assertEquals(7, r2.source.readBytes().size)
                r2.source.close()
                assertEquals(2, hitCount.get())

                // Third request: now fresh under refreshed max-age=60 -> zero network requests!
                val r3 = HttpFetcher(url, opts, cache, transport).fetch() as SourceFetchResult
                assertEquals(DataSource.DiskCache, r3.dataSource)
                r3.source.close()
                assertEquals(2, hitCount.get())
                assertEquals(listOf<String?>("Bearer live-token", "Bearer live-token"), seenAuth)

                // no-store endpoint never populates FileDiskCache.
                val nsUrl = "http://127.0.0.1:$port/nostore.png"
                val r4 = HttpFetcher(nsUrl, opts, cache, transport).fetch() as SourceFetchResult
                assertEquals(DataSource.Network, r4.dataSource)
                assertNull(cache.openSnapshot(nsUrl))
            }
        } finally {
            cache.close()
            server.stop(0)
        }
    }

    @Test
    fun hitsDoNotRewriteTheIndexWhichIsSavedOnCloseAndEveryFewChanges() = withTempDir { dir ->
        val index = File(dir, "index.v1")
        FileDiskCache(dir.path, maxSize = 1_000L).apply {
            // Saved order a, b, c; recovered without an index it would be hash order (c, b, a).
            for (k in listOf("a", "b", "c")) openEditor(k)!!.apply {
                writeData(ByteArray(10))
                assertTrue(commit())
            }
            close()
        }
        val cache = FileDiskCache(dir.path, maxSize = 1_000L)
        assertEquals(30L, cache.size)
        val saved = index.readBytes()

        // A hit reorders the LRU in memory only: no index write (and fsync) per image read.
        repeat(10) { cache.openSnapshot("b")!!.close() }
        assertContentEquals(saved, index.readBytes())

        // close() saves the order: a, c, b.
        cache.close()
        assertEquals(
            listOf("a", "c", "b").map(::sha256Hex),
            index.readText().trim().lines().drop(1),
        )

        // Enough changes save it without a close, so a long-lived cache keeps its order roughly
        // fresh.
        val busy = FileDiskCache(dir.path, maxSize = 1_000L)
        busy.size
        val beforeHits = index.readBytes()
        repeat(40) { busy.openSnapshot("a")!!.close() } // order c, b, a
        assertFalse(
            beforeHits.contentEquals(index.readBytes()),
            "the index is saved every few changes",
        )
    }

    @Test
    fun entriesCommittedWithoutCloseSurviveAProcessDeath() = withTempDir { dir ->
        val crashed = FileDiskCache(dir.path, maxSize = 1_000L)
        crashed.openEditor("x")!!.apply {
            writeData(byteArrayOf(1, 2, 3))
            assertTrue(commit())
        }
        // No close(): the index may not list "x", but its data file is found on the next start.
        val restarted = FileDiskCache(dir.path, maxSize = 1_000L)
        restarted.openSnapshot("x")!!.use {
            assertContentEquals(byteArrayOf(1, 2, 3), it.readData())
        }
        assertEquals(3L, restarted.size)
    }
}
