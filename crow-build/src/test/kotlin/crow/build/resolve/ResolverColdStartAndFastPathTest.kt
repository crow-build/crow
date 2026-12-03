package crow.build.resolve

import com.sun.net.httpserver.HttpServer
import crow.codegen.manifest.ManifestFormat
import crow.codegen.manifest.ManifestLoader
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ResolverColdStartAndFastPathTest {

    @Test
    fun warmLockWithBomMakesZeroHttpRequestsAndZeroRedundantHashes() {
        val root = Files.createTempDirectory("crow-warm-bom-").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val cache = File(root, "cache").apply { mkdirs() }
            val proj = File(root, "app").apply { mkdirs() }
            val jarBytes = fakeJarBytes("Ui.txt")
            val bomPom =
                """
                <project>
                  <groupId>build.crow</groupId>
                  <artifactId>crow-bom</artifactId>
                  <version>0.1.2</version>
                  <packaging>pom</packaging>
                  <dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>build.crow</groupId>
                        <artifactId>crow-ui</artifactId>
                        <version>0.1.2</version>
                      </dependency>
                    </dependencies>
                  </dependencyManagement>
                </project>
                """
                    .trimIndent()
                    .encodeToByteArray()
            val uiPom =
                """
                <project>
                  <groupId>build.crow</groupId>
                  <artifactId>crow-ui</artifactId>
                  <version>0.1.2</version>
                </project>
                """
                    .trimIndent()
                    .encodeToByteArray()

            val httpHits = AtomicInteger(0)
            server.createContext("/repo/") { ex ->
                httpHits.incrementAndGet()
                val p = ex.requestURI.path
                when {
                    p.endsWith("crow-bom-0.1.2.pom") -> {
                        ex.sendResponseHeaders(200, bomPom.size.toLong())
                        ex.responseBody.use { it.write(bomPom) }
                    }
                    p.endsWith("crow-ui-0.1.2.pom") -> {
                        ex.sendResponseHeaders(200, uiPom.size.toLong())
                        ex.responseBody.use { it.write(uiPom) }
                    }
                    p.endsWith("crow-ui-0.1.2.jar") -> {
                        ex.sendResponseHeaders(200, jarBytes.size.toLong())
                        ex.responseBody.use { it.write(jarBytes) }
                    }
                    else -> {
                        ex.sendResponseHeaders(404, -1)
                        ex.close()
                    }
                }
            }
            server.start()
            val repoUrl = "http://127.0.0.1:${server.address.port}/repo"
            val manifest =
                ManifestLoader.parseString(
                    """
                    {
                      "name": "warm-bom",
                      "package": "com.example.warmbom",
                      "crow": "0.1.2",
                      "repositories": ["$repoUrl"],
                      "dependencies": {
                        "build.crow:crow-ui": "bom"
                      }
                    }
                    """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )

            MavenResolver.clearVerifiedFileCache()
            MavenResolver.clearNegativeCache(cache)

            val coldResolver = MavenResolver(cacheDir = cache)
            val coldGraph = coldResolver.resolve(proj, manifest, ResolutionQuery.AndroidRuntime)
            assertEquals(1, coldGraph.artifacts.size)
            assertTrue(httpHits.get() > 0, "Cold resolution must hit HTTP server")

            // Warm run with existing lock: must skip BOM lookup and make ZERO HTTP requests and
            // ZERO SHA-256 re-hashes on unchanged cached files.
            httpHits.set(0)
            val warmResolver = MavenResolver(cacheDir = cache)
            val warmGraph =
                warmResolver.resolve(
                    projectDir = proj,
                    manifest = manifest,
                    query = ResolutionQuery.AndroidRuntime,
                    existingLock = coldGraph.lock,
                )
            assertEquals(0, httpHits.get(), "Warm lock fast path must make ZERO HTTP requests")
            assertEquals(
                0,
                warmResolver.hashComputations.get(),
                "Warm lock fast path must reuse verified file memo instead of re-hashing",
            )
            assertEquals(
                coldGraph.artifacts.map { it.gav },
                warmGraph.artifacts.map { it.gav },
            )
        } finally {
            server.stop(0)
            root.deleteRecursively()
        }
    }

    @Test
    fun negative404CachePreventsRepeatedNotFoundRequestsAcrossResolvers() {
        val root = Files.createTempDirectory("crow-neg404-").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val cache = File(root, "cache").apply { mkdirs() }
            val proj = File(root, "app").apply { mkdirs() }
            val jarBytes = fakeJarBytes("OnlyPom.txt")
            val pomBytes =
                """
                <project>
                  <groupId>com.example</groupId>
                  <artifactId>only-pom</artifactId>
                  <version>1.0.0</version>
                </project>
                """
                    .trimIndent()
                    .encodeToByteArray()

            val notFoundHits = AtomicInteger(0)
            server.createContext("/r1/") { ex ->
                notFoundHits.incrementAndGet()
                ex.sendResponseHeaders(404, -1)
                ex.close()
            }
            server.createContext("/r2/") { ex ->
                val p = ex.requestURI.path
                when {
                    p.endsWith(".pom") -> {
                        ex.sendResponseHeaders(200, pomBytes.size.toLong())
                        ex.responseBody.use { it.write(pomBytes) }
                    }
                    p.endsWith(".jar") -> {
                        ex.sendResponseHeaders(200, jarBytes.size.toLong())
                        ex.responseBody.use { it.write(jarBytes) }
                    }
                    else -> {
                        notFoundHits.incrementAndGet()
                        ex.sendResponseHeaders(404, -1)
                        ex.close()
                    }
                }
            }
            server.start()
            val r1 = "http://127.0.0.1:${server.address.port}/r1"
            val r2 = "http://127.0.0.1:${server.address.port}/r2"
            val manifest =
                ManifestLoader.parseString(
                    """
                    {
                      "name": "neg404",
                      "package": "com.example.neg404",
                      "repositories": ["$r1", "$r2"],
                      "dependencies": {
                        "com.example:only-pom": "1.0.0"
                      }
                    }
                    """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )

            MavenResolver.clearNegativeCache(cache)
            val first = MavenResolver(cacheDir = cache)
            first.resolve(proj, manifest, ResolutionQuery.AndroidRuntime)
            val firstNotFound = notFoundHits.get()
            assertTrue(firstNotFound >= 2, "Expected 404 probes on first cold run, got $firstNotFound")

            // Clear in-memory cache so we also verify on-disk negative 404 cache persistence!
            MavenResolver.clearNegativeCache(cache)
            notFoundHits.set(0)
            val second = MavenResolver(cacheDir = cache)
            second.resolve(proj, manifest, ResolutionQuery.AndroidRuntime)
            assertEquals(
                0,
                notFoundHits.get(),
                "Second cold resolve (no lock) must skip previously-404 URLs via negative cache",
            )
        } finally {
            server.stop(0)
            root.deleteRecursively()
        }
    }

    @Test
    fun directAndTransitivePomOnlyAggregatorsSurviveWarmLockAndLockedMode() {
        val root = Files.createTempDirectory("crow-pom-agg-").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val cache = File(root, "cache").apply { mkdirs() }
            val proj = File(root, "app").apply { mkdirs() }
            val leafBytes = fakeJarBytes("Leaf.txt")
            val topPom =
                """
                <project>
                  <groupId>com.example</groupId>
                  <artifactId>root-agg</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <dependencies>
                    <dependency>
                      <groupId>com.example</groupId>
                      <artifactId>mid-agg</artifactId>
                      <version>1.0.0</version>
                      <type>pom</type>
                    </dependency>
                  </dependencies>
                </project>
                """
                    .trimIndent()
                    .encodeToByteArray()
            val midPom =
                """
                <project>
                  <groupId>com.example</groupId>
                  <artifactId>mid-agg</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <dependencies>
                    <dependency>
                      <groupId>com.example</groupId>
                      <artifactId>leaf</artifactId>
                      <version>1.0.0</version>
                    </dependency>
                  </dependencies>
                </project>
                """
                    .trimIndent()
                    .encodeToByteArray()
            val leafPom =
                """
                <project>
                  <groupId>com.example</groupId>
                  <artifactId>leaf</artifactId>
                  <version>1.0.0</version>
                </project>
                """
                    .trimIndent()
                    .encodeToByteArray()

            val httpHits = AtomicInteger(0)
            server.createContext("/repo/") { ex ->
                httpHits.incrementAndGet()
                val p = ex.requestURI.path
                val body =
                    when {
                        p.endsWith("root-agg-1.0.0.pom") -> topPom
                        p.endsWith("mid-agg-1.0.0.pom") -> midPom
                        p.endsWith("leaf-1.0.0.pom") -> leafPom
                        p.endsWith("leaf-1.0.0.jar") -> leafBytes
                        else -> null
                    }
                if (body != null) {
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                } else {
                    ex.sendResponseHeaders(404, -1)
                    ex.close()
                }
            }
            server.start()
            val repoUrl = "http://127.0.0.1:${server.address.port}/repo"
            val manifest =
                ManifestLoader.parseString(
                    """
                    {
                      "name": "pom-agg",
                      "package": "com.example.pomagg",
                      "repositories": ["$repoUrl"],
                      "dependencies": {
                        "com.example:root-agg": "1.0.0"
                      }
                    }
                    """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )

            val cold = MavenResolver(cacheDir = cache).resolve(proj, manifest, ResolutionQuery.AndroidRuntime)
            assertEquals(listOf("com.example:leaf:1.0.0"), cold.artifacts.map { it.gav })
            assertTrue("com.example:root-agg:1.0.0" in cold.lock.artifacts)
            assertFalse("com.example:mid-agg:1.0.0" in cold.lock.artifacts)

            // Warm fast path AND --locked mode both succeed with zero HTTP calls and return leaf!
            httpHits.set(0)
            val warm =
                MavenResolver(cacheDir = cache)
                    .resolve(proj, manifest, ResolutionQuery.AndroidRuntime, existingLock = cold.lock)
            assertEquals(0, httpHits.get(), "Warm lock fast path must resolve POM aggregator without HTTP")
            assertEquals(listOf("com.example:leaf:1.0.0"), warm.artifacts.map { it.gav })

            val locked =
                MavenResolver(cacheDir = cache)
                    .resolve(
                        proj,
                        manifest,
                        ResolutionQuery.AndroidRuntime,
                        existingLock = cold.lock,
                        locked = true,
                    )
            assertEquals(0, httpHits.get(), "--locked mode must resolve POM aggregator without HTTP")
            assertEquals(listOf("com.example:leaf:1.0.0"), locked.artifacts.map { it.gav })
        } finally {
            server.stop(0)
            root.deleteRecursively()
        }
    }

    @Test
    fun localFileRepublishInvalidatesWarmLockEvenWithMemoizedVerification() {
        val root = Files.createTempDirectory("crow-local-repub-").toFile()
        try {
            val repo = File(root, "m2").apply { mkdirs() }
            val cache = File(root, "cache").apply { mkdirs() }
            val proj = File(root, "app").apply { mkdirs() }

            val pomFile = File(repo, "com/example/local-lib/1.0.0/local-lib-1.0.0.pom").apply {
                parentFile.mkdirs()
                writeText(
                    "<project><groupId>com.example</groupId><artifactId>local-lib</artifactId><version>1.0.0</version></project>"
                )
            }
            val jarFile = File(repo, "com/example/local-lib/1.0.0/local-lib-1.0.0.jar").apply {
                writeBytes(fakeJarBytes("V1.txt"))
            }
            // Backdate mtime outside racy-clean window so memo kicks in on warm run.
            val oldTime = FileTime.from(Instant.now().minusSeconds(60))
            Files.setLastModifiedTime(jarFile.toPath(), oldTime)
            Files.setLastModifiedTime(pomFile.toPath(), oldTime)

            val manifest =
                ManifestLoader.parseString(
                    """
                    {
                      "name": "local-repub",
                      "package": "com.example.localrepub",
                      "repositories": ["${repo.toURI()}"],
                      "dependencies": {
                        "com.example:local-lib": "1.0.0"
                      }
                    }
                    """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )

            MavenResolver.clearVerifiedFileCache()
            val g1 = MavenResolver(cacheDir = cache).resolve(proj, manifest, ResolutionQuery.AndroidRuntime)
            val sha1 = g1.artifacts.single().sha256

            // Warm run with untouched old local jar -> 0 hashes!
            val warmResolver = MavenResolver(cacheDir = cache)
            val g2 =
                warmResolver.resolve(
                    proj,
                    manifest,
                    ResolutionQuery.AndroidRuntime,
                    existingLock = g1.lock,
                )
            assertEquals(sha1, g2.artifacts.single().sha256)
            assertEquals(0, warmResolver.hashComputations.get(), "Unchanged racy-clean local jar should hit memo")

            // Republish local jar with new content -> must detect change and update SHA!
            jarFile.writeBytes(fakeJarBytes("V2-longer-content.txt"))
            val g3 =
                MavenResolver(cacheDir = cache)
                    .resolve(proj, manifest, ResolutionQuery.AndroidRuntime, existingLock = g1.lock)
            assertTrue(g3.artifacts.single().sha256 != sha1, "Republished local jar must produce a new SHA-256")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun fetchesMultipleMetadataAndArtifactsConcurrently() {
        val root = Files.createTempDirectory("crow-parallel-").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val exec = Executors.newFixedThreadPool(8)
        server.executor = exec
        try {
            val cache = File(root, "cache").apply { mkdirs() }
            val proj = File(root, "app").apply { mkdirs() }
            val inFlight = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val twoArrived = CountDownLatch(2)

            server.createContext("/repo/") { ex ->
                val cur = inFlight.incrementAndGet()
                maxConcurrent.accumulateAndGet(cur, ::maxOf)
                val p = ex.requestURI.path
                try {
                    if (p.endsWith(".pom")) {
                        twoArrived.countDown()
                        twoArrived.await(1500, TimeUnit.MILLISECONDS)
                        val name = p.substringAfterLast('/').removeSuffix("-1.0.0.pom")
                        val bytes =
                            "<project><groupId>com.example</groupId><artifactId>$name</artifactId><version>1.0.0</version></project>"
                                .encodeToByteArray()
                        ex.sendResponseHeaders(200, bytes.size.toLong())
                        ex.responseBody.use { it.write(bytes) }
                    } else if (p.endsWith(".jar")) {
                        val bytes = fakeJarBytes(p.substringAfterLast('/'))
                        ex.sendResponseHeaders(200, bytes.size.toLong())
                        ex.responseBody.use { it.write(bytes) }
                    } else {
                        ex.sendResponseHeaders(404, -1)
                        ex.close()
                    }
                } finally {
                    inFlight.decrementAndGet()
                }
            }
            server.start()
            val repoUrl = "http://127.0.0.1:${server.address.port}/repo"
            val manifest =
                ManifestLoader.parseString(
                    """
                    {
                      "name": "parallel-test",
                      "package": "com.example.parallel",
                      "repositories": ["$repoUrl"],
                      "dependencies": {
                        "com.example:a": "1.0.0",
                        "com.example:b": "1.0.0",
                        "com.example:c": "1.0.0"
                      }
                    }
                    """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )

            val g = MavenResolver(cacheDir = cache).resolve(proj, manifest, ResolutionQuery.AndroidRuntime)
            assertEquals(3, g.artifacts.size)
            assertTrue(
                maxConcurrent.get() >= 2,
                "Expected concurrent metadata fetches >= 2, observed ${maxConcurrent.get()}",
            )
        } finally {
            server.stop(0)
            exec.shutdownNow()
            root.deleteRecursively()
        }
    }

    private fun fakeJarBytes(entryName: String): ByteArray {
        val tmp = File.createTempFile("fake-", ".jar")
        return try {
            ZipOutputStream(FileOutputStream(tmp)).use { zos ->
                zos.putNextEntry(ZipEntry(entryName).apply { time = 0L })
                zos.write("content-$entryName".encodeToByteArray())
                zos.closeEntry()
            }
            tmp.readBytes()
        } finally {
            tmp.delete()
        }
    }
}
