package crow.build.resolve

import com.sun.net.httpserver.HttpServer
import crow.build.android.AndroidSdkLocator
import crow.build.android.BuildProgressEvent
import crow.build.android.InProcessD8
import crow.build.daemon.CrowDaemonClient
import crow.build.daemon.CrowDaemonConfig
import crow.build.daemon.CrowDaemonServer
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.ManifestFormat
import crow.codegen.manifest.ManifestLoader
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

/**
 * Verifies honest inner-step progress reporting across `MavenResolver`, `InProcessD8`, and
 * `CrowDaemonServer`:
 * - `DownloadProgressTracker`: artifacts done/total, bytes done, `bytesTotal` ONLY when every
 *   artifact has a reliable non-exceeded `Content-Length`, retry byte reset, active item switching,
 *   and rate throttling.
 * - `MavenResolver`: known vs unknown (chunked) `Content-Length`, locked cold downloads, and zero
 *   download flashes on cache hits.
 * - `InProcessD8`: per-jar batch progress with mapped artifact labels (never `classes.jar`),
 *   app-class & merge sub-stages on cold runs, and zero pre-dex progress flashes on warm cache.
 * - `CrowDaemonServer`: additive protocol v1 `build/progress` fields serialized when set and
 *   omitted when null.
 */
class BuildProgressReportingTest {

    @Test
    fun downloadTrackerReportsKnownTotalOnlyWhenAllSizesKnownAndHandlesRetriesAndThrottling() {
        val nowNs = AtomicLong(1_000_000_000L)
        val emitted = ArrayList<ResolveProgress>()
        val tracker =
            DownloadProgressTracker(
                total = 3,
                firstItem = "crow-signals",
                minIntervalNs = 100_000_000L, // 100ms
                clockNs = { nowNs.get() },
                onEmit = { emitted += it },
            )

        tracker.emitStart()
        assertEquals(1, emitted.size)
        assertEquals(0L, emitted.last().done)
        assertEquals(3L, emitted.last().total)
        assertNull(emitted.last().bytesDone, "before bytes arrive, bytesDone stays null")
        assertNull(emitted.last().bytesTotal)
        assertEquals("crow-signals", emitted.last().item)

        // Rapid burst within 100ms window is throttled.
        nowNs.addAndGet(10_000_000L) // +10ms
        tracker.onChunk(0, "crow-signals", 400L, 1_000L)
        assertEquals(1, emitted.size, "update within throttle window must not emit")

        // Advance past throttle window: artifact 0 and 1 have Content-Length, artifact 2 still unknown -> bytesTotal MUST stay null.
        nowNs.addAndGet(100_000_000L)
        tracker.onChunk(1, "crow-ui", 500L, 2_000L)
        assertEquals(2, emitted.size)
        assertEquals(0L, emitted.last().done)
        assertEquals(3L, emitted.last().total)
        assertEquals(900L, emitted.last().bytesDone)
        assertNull(emitted.last().bytesTotal, "bytesTotal must remain null until all 3 artifacts report Content-Length")

        // Artifact 2 reports Content-Length -> now all 3 are known -> bytesTotal == 6000!
        nowNs.addAndGet(100_000_000L)
        tracker.onChunk(2, "crow-lens", 100L, 3_000L)
        assertEquals(3, emitted.size)
        assertEquals(1_000L, emitted.last().bytesDone)
        assertEquals(6_000L, emitted.last().bytesTotal)

        // Retry on artifact 1 resets its bytes (does not double-count previous 500 bytes).
        nowNs.addAndGet(100_000_000L)
        tracker.onChunk(1, "crow-ui", 50L, 2_000L)
        assertEquals(4, emitted.size)
        assertEquals(550L, emitted.last().bytesDone)
        assertEquals(6_000L, emitted.last().bytesTotal)

        // Server exceeds declared Content-Length -> bytesTotal drops back to null (never >100%).
        nowNs.addAndGet(100_000_000L)
        tracker.onChunk(2, "crow-lens", 6_500L, 3_000L)
        assertEquals(5, emitted.size)
        assertEquals(6_950L, emitted.last().bytesDone)
        assertNull(emitted.last().bytesTotal, "exceeded Content-Length must drop bytesTotal to null")

        // Restore sane size on artifact 2 and complete artifact 0 -> currentItem switches to active artifact.
        nowNs.addAndGet(100_000_000L)
        tracker.onChunk(2, "crow-lens", 1_500L, 3_000L)
        nowNs.addAndGet(100_000_000L)
        tracker.onComplete(0, "crow-signals", 1_000L)
        assertEquals(1L, emitted.last().done)
        assertEquals(3L, emitted.last().total)
        assertEquals(6_000L, emitted.last().bytesTotal)
        assertTrue(
            emitted.last().item == "crow-ui" || emitted.last().item == "crow-lens",
            "after artifact 0 completes, item should reflect an in-flight artifact, got ${emitted.last().item}",
        )

        // Completing final artifact always emits even within throttle window.
        tracker.onComplete(1, "crow-ui", 2_000L)
        tracker.onComplete(2, "crow-lens", 3_000L)
        assertEquals(3L, emitted.last().done)
        assertEquals(3L, emitted.last().total)
        assertEquals(6_000L, emitted.last().bytesDone)
        assertEquals(6_000L, emitted.last().bytesTotal)
    }

    @Test
    fun mavenResolverReportsKnownAndUnknownContentLengthAndEmitsZeroDownloadEventsOnCacheHits() {
        val root = Files.createTempDirectory("crow-prog-resolve-").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val exec = Executors.newFixedThreadPool(4)
        server.executor = exec
        try {
            val jarA = fakeJarBytes("A.class", 64 * 1024)
            val jarB = fakeJarBytes("B.class", 96 * 1024)
            val pomA =
                "<project><groupId>com.example</groupId><artifactId>alpha</artifactId><version>1.0.0</version></project>"
                    .encodeToByteArray()
            val pomB =
                "<project><groupId>com.example</groupId><artifactId>beta</artifactId><version>1.0.0</version></project>"
                    .encodeToByteArray()

            // /known/ sends exact Content-Length; /chunked/ sends chunked transfer (unknown total).
            fun installRepo(prefix: String, chunked: Boolean) {
                server.createContext(prefix) { ex ->
                    val p = ex.requestURI.path
                    val body =
                        when {
                            p.endsWith("alpha-1.0.0.pom") -> pomA
                            p.endsWith("beta-1.0.0.pom") -> pomB
                            p.endsWith("alpha-1.0.0.jar") -> jarA
                            p.endsWith("beta-1.0.0.jar") -> jarB
                            else -> null
                        }
                    if (body == null) {
                        ex.sendResponseHeaders(404, -1)
                        ex.close()
                        return@createContext
                    }
                    val lenHeader = if (chunked && p.endsWith(".jar")) 0L else body.size.toLong()
                    ex.sendResponseHeaders(200, lenHeader)
                    ex.responseBody.use { out ->
                        if (p.endsWith(".jar")) {
                            // Stream in chunks with tiny pauses so onChunk sees both artifacts in flight.
                            var off = 0
                            while (off < body.size) {
                                val n = minOf(16 * 1024, body.size - off)
                                out.write(body, off, n)
                                out.flush()
                                off += n
                                Thread.sleep(25)
                            }
                        } else {
                            out.write(body)
                        }
                    }
                }
            }
            installRepo("/known/", chunked = false)
            installRepo("/chunked/", chunked = true)
            server.start()

            fun manifestFor(path: String) =
                ManifestLoader.parseString(
                    """
                    {
                      "name": "prog-app",
                      "package": "com.example.prog",
                      "repositories": ["http://127.0.0.1:${server.address.port}$path"],
                      "dependencies": {
                        "com.example:alpha": "1.0.0",
                        "com.example:beta": "1.0.0"
                      }
                    }
                    """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )

            val proj = File(root, "app").apply { mkdirs() }

            // 1. Cold resolve with known Content-Length: reports done/total, bytesDone, exact bytesTotal, artifact name.
            val cacheKnown = File(root, "cache-known").apply { mkdirs() }
            val knownEvents = CopyOnWriteArrayList<ResolveProgress>()
            val knownGraph =
                MavenResolver(cacheDir = cacheKnown).resolve(
                    projectDir = proj,
                    manifest = manifestFor("/known"),
                    query = ResolutionQuery.AndroidRuntime,
                    onResolveProgress = { knownEvents += it },
                )
            val knownDownloads = knownEvents.filter { it.label == "Downloading" }
            assertTrue(knownDownloads.isNotEmpty(), "expected Downloading events: $knownEvents")
            assertTrue(knownDownloads.all { it.total == 2L }, "total must be 2: $knownDownloads")
            assertTrue(
                knownDownloads.any { it.bytesTotal == (jarA.size + jarB.size).toLong() },
                "expected exact combined bytesTotal=${jarA.size + jarB.size} in $knownDownloads",
            )
            assertTrue(
                knownDownloads.any { it.item == "alpha" || it.item == "beta" },
                "expected artifact name in $knownDownloads",
            )
            assertEquals(2L, knownDownloads.last().done)

            // 2. Warm lock fast path: ZERO progress events (cache hits must not flash!).
            val warmEvents = CopyOnWriteArrayList<ResolveProgress>()
            MavenResolver(cacheDir = cacheKnown).resolve(
                projectDir = proj,
                manifest = manifestFor("/known"),
                query = ResolutionQuery.AndroidRuntime,
                existingLock = knownGraph.lock,
                onResolveProgress = { warmEvents += it },
            )
            assertTrue(warmEvents.isEmpty(), "warm cache hit must emit zero progress events: $warmEvents")

            // 3. Full resolution (manifestHash changed so warm-lock fast path is bypassed) with
            //    artifacts already cached via lockedShaByRemoteUrl: ZERO Downloading events!
            val changedManifest =
                ManifestLoader.parseString(
                    """
                    {
                      "name": "prog-app-renamed",
                      "package": "com.example.prog",
                      "repositories": ["http://127.0.0.1:${server.address.port}/known"],
                      "dependencies": {
                        "com.example:alpha": "1.0.0",
                        "com.example:beta": "1.0.0"
                      }
                    }
                    """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )
            val warmFullEvents = CopyOnWriteArrayList<ResolveProgress>()
            MavenResolver(cacheDir = cacheKnown).resolve(
                projectDir = proj,
                manifest = changedManifest,
                query = ResolutionQuery.AndroidRuntime,
                existingLock = knownGraph.lock,
                onResolveProgress = { warmFullEvents += it },
            )
            assertTrue(
                warmFullEvents.none { it.label == "Downloading" },
                "cached artifacts must never emit Downloading events: $warmFullEvents",
            )

            // 4. Cold resolve with chunked transfer (unknown Content-Length): bytesDone > 0, bytesTotal == null while downloading!
            val cacheChunked = File(root, "cache-chunked").apply { mkdirs() }
            val chunkedEvents = CopyOnWriteArrayList<ResolveProgress>()
            val chunkedGraph =
                MavenResolver(cacheDir = cacheChunked).resolve(
                    projectDir = proj,
                    manifest = manifestFor("/chunked"),
                    query = ResolutionQuery.AndroidRuntime,
                    onResolveProgress = { chunkedEvents += it },
                )
            val chunkedInFlight =
                chunkedEvents.filter { it.label == "Downloading" && (it.done ?: 0L) < 2L }
            assertTrue(chunkedInFlight.isNotEmpty(), "expected in-flight chunked events: $chunkedEvents")
            assertTrue(
                chunkedInFlight.all { it.bytesTotal == null },
                "chunked downloads must NEVER invent bytesTotal while in flight: $chunkedInFlight",
            )
            assertTrue(
                chunkedEvents.any { (it.bytesDone ?: 0L) > 0L },
                "expected positive bytesDone during chunked download: $chunkedEvents",
            )

            // 5. --locked cold cache download emits structured Downloading events.
            val cacheLocked = File(root, "cache-locked").apply { mkdirs() }
            val lockedEvents = CopyOnWriteArrayList<ResolveProgress>()
            MavenResolver(cacheDir = cacheLocked).resolve(
                projectDir = proj,
                manifest = manifestFor("/known"),
                query = ResolutionQuery.AndroidRuntime,
                existingLock = knownGraph.lock,
                locked = true,
                onResolveProgress = { lockedEvents += it },
            )
            val lockedDownloads = lockedEvents.filter { it.label == "Downloading" }
            assertTrue(lockedDownloads.isNotEmpty(), "expected Downloading events in --locked cold download")
            assertEquals(2L, lockedDownloads.last().done)
            assertEquals(2L, lockedDownloads.last().total)
            assertEquals(2, chunkedGraph.artifacts.size)
        } finally {
            server.stop(0)
            exec.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test
    fun inProcessD8ReportsUncachedJarBatchesWithLibraryLabelsAndStaysQuietOnWarmCache() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val androidJar =
            listOf(37, 36, 35, 34).firstNotNullOfOrNull { api ->
                runCatching { sdkTools.androidJar(api) }.getOrNull()
            } ?: return

        val root = Files.createTempDirectory("crow-prog-d8-").toFile()
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            // Simulate an AAR's classes.jar (which used to render as "classes.jar") plus a plain jar.
            val aarDir = File(root, "unpacked/abc").apply { mkdirs() }
            val aarClassesJar = writeTinyClassJar(File(aarDir, "classes.jar"), "com/example/LibOne")
            val plainJar = writeTinyClassJar(File(root, "plain-lib.jar"), "com/example/LibTwo")
            val appClassesDir = File(root, "app-classes").apply { mkdirs() }
            val appClassFile = File(appClassesDir, "com/example/App.class").apply {
                parentFile.mkdirs()
                writeBytes(minimalClassBytes("com/example/App"))
            }
            assertTrue(appClassFile.isFile)

            val labels =
                mapOf(
                    aarClassesJar.canonicalPath to "crow-ui",
                    plainJar.canonicalPath to "crow-signals",
                )
            val d8 = InProcessD8(sdkTools.d8Jar, cacheDir)

            // Cold D8 run: must report 0/2, 1/2, 2/2 with mapped labels (never "classes.jar"),
            // followed by honest indeterminate app classes & merge sub-stages.
            val coldEvents = ArrayList<BuildProgressEvent>()
            val outCold = File(root, "dex-cold")
            val coldOutcome =
                d8.dexAndMerge(
                    appClassDirsOrJars = listOf(appClassesDir),
                    libraryJars = listOf(aarClassesJar, plainJar),
                    androidJar = androidJar,
                    outputDir = outCold,
                    minSdk = 26,
                    libraryLabels = labels,
                    onProgressEvent = { coldEvents += it },
                )
            assertEquals(0, coldOutcome.cachedLibCount)
            assertEquals(2, coldOutcome.freshlyDexedLibCount)

            val jarEvents = coldEvents.filter { it.total == 2L }
            assertEquals(listOf(0L, 1L, 2L), jarEvents.map { it.done }, "jar progress sequence: $coldEvents")
            assertTrue(jarEvents.all { it.unit == "jars" && it.label == "Dexing" }, "$jarEvents")
            val seenItems = jarEvents.mapNotNull { it.item }.toSet()
            assertEquals(setOf("crow-ui", "crow-signals"), seenItems, "must show mapped names, never classes.jar: $jarEvents")
            assertTrue(coldEvents.none { it.item == "classes.jar" }, "classes.jar leaked: $coldEvents")
            assertTrue(
                coldEvents.any { it.message == "Dexing app classes" && it.total == null },
                "expected indeterminate app-classes sub-stage: $coldEvents",
            )
            assertTrue(
                coldEvents.any { it.message.startsWith("Merging ") && it.total == null },
                "expected indeterminate merge sub-stage: $coldEvents",
            )

            // Warm D8 run: both libraries cached -> ZERO pre-dexing progress events!
            val warmEvents = ArrayList<BuildProgressEvent>()
            val outWarm = File(root, "dex-warm")
            val warmOutcome =
                d8.dexAndMerge(
                    appClassDirsOrJars = listOf(appClassesDir),
                    libraryJars = listOf(aarClassesJar, plainJar),
                    androidJar = androidJar,
                    outputDir = outWarm,
                    minSdk = 26,
                    libraryLabels = labels,
                    onProgressEvent = { warmEvents += it },
                )
            assertEquals(2, warmOutcome.cachedLibCount)
            assertEquals(0, warmOutcome.freshlyDexedLibCount)
            assertTrue(warmEvents.isEmpty(), "warm D8 cache hits must emit zero progress flashes: $warmEvents")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun crowDaemonServerSerializesAdditiveProgressFieldsOverProtocolV1() {
        val root = Files.createTempDirectory("crow-prog-daemon-").toFile()
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val server = CrowDaemonServer(CrowDaemonConfig(crowHome = root, forceTcp = true))
        try {
            val jarBytes = fakeJarBytes("Demo.txt", 48 * 1024)
            val pomBytes =
                "<project><groupId>com.example</groupId><artifactId>demo-lib</artifactId><version>1.0.0</version></project>"
                    .encodeToByteArray()
            http.createContext("/repo/") { ex ->
                val p = ex.requestURI.path
                val body =
                    when {
                        p.endsWith(".pom") -> pomBytes
                        p.endsWith(".jar") -> jarBytes
                        else -> null
                    }
                if (body == null) {
                    ex.sendResponseHeaders(404, -1)
                    ex.close()
                } else {
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
            }
            http.start()

            val proj = File(root, "app").apply { mkdirs() }
            File(proj, "crow.jsonc").writeText(
                """
                {
                  "name": "app",
                  "package": "com.example.app",
                  "crow": "0.1.2",
                  "repositories": ["http://127.0.0.1:${http.address.port}/repo"],
                  "android": { "applicationId": "com.example.app", "minSdk": 26, "compileSdk": 36, "targetSdk": 36 },
                  "dependencies": {}
                }
                """
                    .trimIndent()
            )

            val info = server.startAsync()
            CrowDaemonClient.connect(info).use { client ->
                val notifications = ArrayList<ConfigNode.ObjectNode>()
                val res =
                    client.callRpc(
                        method = "build/add",
                        params =
                            mapOf(
                                "projectDir" to ConfigNode.StringNode(proj.absolutePath),
                                "coordinate" to ConfigNode.StringNode("com.example:demo-lib"),
                                "version" to ConfigNode.StringNode("1.0.0"),
                            ),
                        streamId = 1,
                    ) { m, p ->
                        if (m == "build/progress") notifications += p
                    } as ConfigNode.ObjectNode

                assertEquals(true, (res.entries["ok"] as? ConfigNode.BoolNode)?.value)
                val dl =
                    notifications.firstOrNull {
                        (it.entries["label"] as? ConfigNode.StringNode)?.value == "Downloading" &&
                            (it.entries["done"] as? ConfigNode.IntNode)?.value == 1L
                    }
                assertNotNull(dl, "expected structured Downloading notification over RPC: $notifications")
                assertEquals(1L, (dl.entries["total"] as? ConfigNode.IntNode)?.value)
                assertEquals(jarBytes.size.toLong(), (dl.entries["bytesDone"] as? ConfigNode.IntNode)?.value)
                assertEquals(jarBytes.size.toLong(), (dl.entries["bytesTotal"] as? ConfigNode.IntNode)?.value)
                assertEquals("demo-lib", (dl.entries["item"] as? ConfigNode.StringNode)?.value)
                // Legacy fields remain present for older CLIs.
                assertNotNull((dl.entries["message"] as? ConfigNode.StringNode)?.value)
                assertNotNull((dl.entries["phase"] as? ConfigNode.StringNode)?.value)

                // Settled steps omit the inner-progress fields cleanly.
                val settled =
                    notifications.firstOrNull {
                        (it.entries["status"] as? ConfigNode.StringNode)?.value ==
                            BuildProgressEvent.STATUS_DONE
                    }
                assertNotNull(settled)
                assertFalse("done" in settled.entries)
                assertFalse("bytesDone" in settled.entries)
                assertFalse("bytesTotal" in settled.entries)
            }
        } finally {
            server.stop()
            http.stop(0)
            root.deleteRecursively()
        }
    }

    private fun fakeJarBytes(entryName: String, payloadSize: Int): ByteArray {
        val tmp = File.createTempFile("fake-", ".jar")
        return try {
            ZipOutputStream(FileOutputStream(tmp)).use { zos ->
                zos.putNextEntry(ZipEntry(entryName).apply { time = 0L })
                zos.write(ByteArray(payloadSize) { (it % 251).toByte() })
                zos.closeEntry()
            }
            tmp.readBytes()
        } finally {
            tmp.delete()
        }
    }

    private fun writeTinyClassJar(jarFile: File, internalClassName: String): File {
        ZipOutputStream(FileOutputStream(jarFile)).use { zos ->
            zos.putNextEntry(ZipEntry("$internalClassName.class").apply { time = 0L })
            zos.write(minimalClassBytes(internalClassName))
            zos.closeEntry()
        }
        return jarFile
    }

    private fun minimalClassBytes(internalName: String): ByteArray {
        val cw = ClassWriter(0)
        cw.visit(
            Opcodes.V11,
            Opcodes.ACC_PUBLIC,
            internalName,
            null,
            "java/lang/Object",
            null,
        )
        val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
        mv.visitCode()
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(1, 1)
        mv.visitEnd()
        cw.visitEnd()
        return cw.toByteArray()
    }
}
