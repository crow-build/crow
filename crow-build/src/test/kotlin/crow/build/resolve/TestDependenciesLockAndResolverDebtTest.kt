package crow.build.resolve

import com.sun.net.httpserver.HttpServer
import crow.build.android.BuildProgressEvent
import crow.build.android.K2BuildCompiler
import crow.build.android.TestRunner
import crow.codegen.manifest.DependencySpec
import crow.codegen.manifest.ManifestFormat
import crow.codegen.manifest.ManifestLoader
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies Item 1 of Crow 0.1.1:
 * - `crow test` locks `testDependencies` in `crow.lock` under `android-test` and hits the fast path
 *   without clobbering `crow build`'s `android-runtime` lock entries.
 * - BOM lookup is skipped on the lock fast path and in `--locked` mode.
 * - Negative 404 cache prevents repeated HTTP 404 round-trips for absent `.module` metadata while
 *   never poisoning failed resolutions.
 * - `crow-ui-test` / Robolectric in `testDependencies` fails fast with a clear, actionable message
 *   instead of hanging in resolution.
 * - Slow dependency resolution emits intermediate progress events.
 */
class TestDependenciesLockAndResolverDebtTest {

    @Test
    fun testRunnerWritesTestDependenciesToCrowLockAndHitsFastPathOnSecondRun() =
        withTempDir { root ->
            val repo = File(root, "repo")
            publishKotlinJar(
                repo,
                "com.example",
                "core",
                "1.0.0",
                "package com.example.core\nobject Core { fun v() = 1 }\n",
            )
            publishKotlinJar(
                repo,
                "com.example",
                "test-helper",
                "1.0.0",
                "package com.example.helper\nobject Helper { fun offset() = 41 }\n",
            )
            publishKotlinJar(
                repo,
                "com.example",
                "test-helper",
                "1.0.1",
                "package com.example.helper\nobject Helper { fun offset() = 99 }\n",
            )

            val requests = AtomicInteger()
            withHttpRepo(repo, onRequest = { requests.incrementAndGet() }) { url ->
                val proj = File(root, "app").apply { mkdirs() }
                val cache = File(root, "cache").apply { mkdirs() }
                writeTestProject(proj, url, helperVersion = "1.0.0", expectedSum = 42)

                val runner = TestRunner()
                val first =
                    runner.run(
                        proj,
                        TestRunner.Options(cacheDir = cache, crowCompilerPluginJar = null),
                    )
                assertTrue(first.ok, "First test run should pass: ${first.errorMessage}")
                assertEquals(1, first.passed)

                val lockFile = File(proj, CrowLock.FILENAME)
                assertTrue(lockFile.isFile, "TestRunner must write crow.lock after resolving")
                val lock = CrowLock.readOrNull(lockFile)
                assertNotNull(lock)
                assertTrue(
                    "com.example:test-helper:1.0.0" in lock.artifacts,
                    "crow.lock must contain testDependencies: ${lock.artifacts.keys}",
                )
                assertTrue(
                    "android-test" in
                        lock.artifacts.getValue("com.example:test-helper:1.0.0").variants,
                    "testDependencies must be locked under android-test variant",
                )

                // Second run with a brand-new TestRunner (cold in-memory cache, warm crow.lock)
                // must
                // make ZERO HTTP requests.
                val afterFirst = requests.get()
                val second =
                    TestRunner()
                        .run(
                            proj,
                            TestRunner.Options(cacheDir = cache, crowCompilerPluginJar = null),
                        )
                assertTrue(second.ok, "Second test run should pass: ${second.errorMessage}")
                assertEquals(
                    afterFirst,
                    requests.get(),
                    "Warm crow test run must hit crow.lock fast path with 0 HTTP requests",
                )

                // --locked mode also succeeds with 0 HTTP requests.
                val lockedRun =
                    TestRunner()
                        .run(
                            proj,
                            TestRunner.Options(
                                locked = true,
                                cacheDir = cache,
                                crowCompilerPluginJar = null,
                            ),
                        )
                assertTrue(lockedRun.ok, "--locked test run should pass: ${lockedRun.errorMessage}")
                assertEquals(afterFirst, requests.get())

                // Changing testDependencies in crow.jsonc invalidates the lock and resolves the new
                // version.
                writeTestProject(proj, url, helperVersion = "1.0.1", expectedSum = 100)
                val updated =
                    runner.run(
                        proj,
                        TestRunner.Options(cacheDir = cache, crowCompilerPluginJar = null),
                    )
                assertTrue(updated.ok, "Updated test run should pass: ${updated.errorMessage}")
                val updatedLock = CrowLock.readOrNull(lockFile)
                assertNotNull(updatedLock)
                assertTrue("com.example:test-helper:1.0.1" in updatedLock.artifacts)
                assertFalse("com.example:test-helper:1.0.0" in updatedLock.artifacts)
            }
        }

    @Test
    fun buildAndTestPreserveEachOthersVariantsInCrowLockWithoutPingPong() = withTempDir { root ->
        val repo = File(root, "repo")
        publishKotlinJar(
            repo,
            "com.example",
            "core",
            "1.0.0",
            "package com.example.core\nobject Core { fun v() = 1 }\n",
        )
        publishKotlinJar(
            repo,
            "build.crow",
            "crow-live-android",
            "0.1.0",
            "package crow.live.android\nobject DevAgent\n",
        )
        publishKotlinJar(
            repo,
            "com.example",
            "test-helper",
            "1.0.0",
            "package com.example.helper\nobject Helper { fun offset() = 41 }\n",
        )

        val requests = AtomicInteger()
        withHttpRepo(repo, onRequest = { requests.incrementAndGet() }) { url ->
            val proj = File(root, "app").apply { mkdirs() }
            val cache = File(root, "cache").apply { mkdirs() }
            writeTestProject(proj, url, helperVersion = "1.0.0", expectedSum = 42)
            val manifest = ManifestLoader.load(proj).manifest
            val lockFile = File(proj, CrowLock.FILENAME)
            val resolver = MavenResolver(cacheDir = cache)

            // 1. Simulate debug `crow build` (writes android-runtime with crow-live-android).
            val build1 =
                resolver.resolve(
                    projectDir = proj,
                    manifest = manifest,
                    query = ResolutionQuery.AndroidRuntime,
                    extraDependencies =
                        mapOf("build.crow:crow-live-android" to DependencySpec.Version("0.1.0")),
                    existingLock = null,
                )
            build1.lock.writeTo(lockFile)

            // 2. Run `crow test` (adds android-test while preserving android-runtime).
            val test1 =
                TestRunner()
                    .run(proj, TestRunner.Options(cacheDir = cache, crowCompilerPluginJar = null))
            assertTrue(test1.ok, "Test run should pass: ${test1.errorMessage}")

            val afterBothFirst = requests.get()

            // 3. Subsequent `crow build` (debug) AND `crow test` must BOTH make 0 HTTP requests.
            val build2 =
                resolver.resolve(
                    projectDir = proj,
                    manifest = manifest,
                    query = ResolutionQuery.AndroidRuntime,
                    extraDependencies =
                        mapOf("build.crow:crow-live-android" to DependencySpec.Version("0.1.0")),
                    existingLock = CrowLock.readOrNull(lockFile),
                )
            assertEquals(2, build2.artifacts.size)
            assertEquals(
                afterBothFirst,
                requests.get(),
                "crow build after crow test must not re-resolve (no ping-pong)",
            )

            val test2 =
                TestRunner()
                    .run(proj, TestRunner.Options(cacheDir = cache, crowCompilerPluginJar = null))
            assertTrue(test2.ok)
            assertEquals(
                afterBothFirst,
                requests.get(),
                "crow test after crow build must not re-resolve (no ping-pong)",
            )
        }
    }

    @Test
    fun bomLookupIsSkippedOnWarmLockFastPathAndInLockedMode() = withTempDir { root ->
        val repo = File(root, "repo")
        publishBom(repo, "build.crow", "crow-bom", "0.1.0", mapOf("build.crow:crow-ui" to "0.1.0"))
        publishPomJar(repo, "build.crow", "crow-ui", "0.1.0")

        val bomRequests = AtomicInteger()
        withHttpRepo(
            repo,
            onRequest = { path -> if ("crow-bom" in path) bomRequests.incrementAndGet() },
        ) { url ->
            val manifest =
                ManifestLoader.parseString(
                    """
                    {
                      "name": "bom-demo",
                      "package": "com.example.bom",
                      "crow": "0.1.0",
                      "repositories": ["$url"],
                      "dependencies": { "build.crow:crow-ui": "bom" }
                    }
                    """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )
            val proj = File(root, "app").apply { mkdirs() }
            val cache = File(root, "cache").apply { mkdirs() }
            val resolver = MavenResolver(cacheDir = cache)

            val first = resolver.resolve(proj, manifest, ResolutionQuery.AndroidRuntime)
            assertTrue(bomRequests.get() > 0, "Cold resolve should fetch BOM")

            // Wipe metadata cache so any BOM lookup would have to hit HTTP.
            File(cache, "meta").deleteRecursively()
            val countBeforeFast = bomRequests.get()

            val fast =
                resolver.resolve(
                    proj,
                    manifest,
                    ResolutionQuery.AndroidRuntime,
                    existingLock = first.lock,
                    locked = false,
                )
            assertEquals(listOf("build.crow:crow-ui:0.1.0"), fast.artifacts.map { it.gav })
            assertEquals(
                countBeforeFast,
                bomRequests.get(),
                "Warm lock fast path must not fetch crow-bom",
            )

            val lockedRes =
                resolver.resolve(
                    proj,
                    manifest,
                    ResolutionQuery.AndroidRuntime,
                    existingLock = first.lock,
                    locked = true,
                )
            assertEquals(listOf("build.crow:crow-ui:0.1.0"), lockedRes.artifacts.map { it.gav })
            assertEquals(
                countBeforeFast,
                bomRequests.get(),
                "--locked mode must not fetch crow-bom",
            )
        }
    }

    @Test
    fun negativeCacheAvoidsRepeated404RequestsForMissingModuleMetadata() = withTempDir { root ->
        val repo = File(root, "repo")
        // POM-only artifact: .module returns 404.
        publishPomJar(repo, "com.example", "pomonly", "1.0.0")

        val module404Count = AtomicInteger()
        withHttpRepo(
            repo,
            onRequest = { path -> if (path.endsWith(".module")) module404Count.incrementAndGet() },
        ) { url ->
            val manifest =
                ManifestLoader.parseString(
                    """
                    {
                      "name": "neg-cache",
                      "package": "com.example.neg",
                      "repositories": ["$url"],
                      "dependencies": { "com.example:pomonly": "1.0.0" }
                    }
                    """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )
            val proj = File(root, "app").apply { mkdirs() }
            val cache = File(root, "cache").apply { mkdirs() }
            val resolver = MavenResolver(cacheDir = cache)

            resolver.resolve(proj, manifest, ResolutionQuery.AndroidRuntime, existingLock = null)
            assertEquals(1, module404Count.get(), "First cold resolve checks .module once")

            // Fresh full resolve (no lock) with a new MavenResolver must use disk 404 negative
            // cache.
            MavenResolver(cacheDir = cache)
                .resolve(proj, manifest, ResolutionQuery.AndroidRuntime, existingLock = null)
            assertEquals(
                1,
                module404Count.get(),
                "Second resolve must not re-request 404 .module from HTTP",
            )

            // A missing required POM that fails resolution must NOT poison retries once published.
            val missingManifest =
                ManifestLoader.parseString(
                    """
                    {
                      "name": "neg-cache",
                      "package": "com.example.neg",
                      "repositories": ["$url"],
                      "dependencies": { "com.example:just-published": "1.0.0" }
                    }
                    """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )
            assertFailsWith<DependencyResolutionException> {
                MavenResolver(cacheDir = cache)
                    .resolve(proj, missingManifest, ResolutionQuery.AndroidRuntime)
            }
            publishPomJar(repo, "com.example", "just-published", "1.0.0")
            val retried =
                MavenResolver(cacheDir = cache)
                    .resolve(proj, missingManifest, ResolutionQuery.AndroidRuntime)
            assertEquals(
                listOf("com.example:just-published:1.0.0"),
                retried.artifacts.map { it.gav },
            )
        }
    }

    @Test
    fun crowUiTestInTestDependenciesFailsFastWithClearMessageInsteadOfHanging() =
        withTempDir { root ->
            val requests = AtomicInteger()
            // Repository that would stall if contacted; fast-fail must never touch it.
            withHttpRepo(
                File(root, "empty-repo").apply { mkdirs() },
                onRequest = { requests.incrementAndGet() },
            ) { url ->
                for (depLine in
                    listOf(
                        """"build.crow:crow-ui-test": "bom"""",
                        """"crow-ui-test": "bom"""",
                        """"org.robolectric:robolectric": "4.14.1"""",
                    )) {
                    val proj = File(root, "app-${depLine.hashCode()}").apply { mkdirs() }
                    File(proj, "crow.jsonc")
                        .writeText(
                            """
                        {
                          "name": "uitest-app",
                          "package": "com.example.uitest",
                          "crow": "0.1.0",
                          "repositories": ["$url"],
                          "testDependencies": {
                            $depLine
                          }
                        }
                        """
                                .trimIndent()
                        )
                    File(proj, "src/test/kotlin/com/example/uitest/SampleTest.kt").apply {
                        parentFile.mkdirs()
                        writeText(
                            "package com.example.uitest\nimport kotlin.test.Test\nclass SampleTest { @Test fun ok() {} }\n"
                        )
                    }

                    val res =
                        TestRunner()
                            .run(
                                proj,
                                TestRunner.Options(
                                    cacheDir = File(root, "cache"),
                                    crowCompilerPluginJar = null,
                                ),
                            )
                    assertFalse(res.ok, "Expected fast failure for $depLine")
                    val msg = res.errorMessage.orEmpty()
                    assertTrue(
                        "Robolectric" in msg && "Gradle" in msg,
                        "Error message must explain Robolectric + Gradle for $depLine, got: $msg",
                    )
                }
                assertEquals(
                    0,
                    requests.get(),
                    "Fast-fail on Robolectric/crow-ui-test must never hit Maven repositories",
                )
            }
        }

    @Test
    fun slowResolutionEmitsProgressUpdates() = withTempDir { root ->
        val repo = File(root, "repo")
        for (i in 1..6) {
            publishPomJar(repo, "com.example", "lib$i", "1.0.0")
        }
        withHttpRepo(repo, delayMs = 60L) { url ->
            val proj = File(root, "app").apply { mkdirs() }
            val depsJson = (1..6).joinToString(",\n") { """    "com.example:lib$it": "1.0.0"""" }
            File(proj, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "progress-app",
                      "package": "com.example.progress",
                      "repositories": ["$url"],
                      "testDependencies": {
                    $depsJson
                      }
                    }
                    """
                        .trimIndent()
                )
            File(proj, "src/test/kotlin/com/example/progress/SimpleTest.kt").apply {
                parentFile.mkdirs()
                writeText(
                    "package com.example.progress\nimport kotlin.test.Test\nclass SimpleTest { @Test fun ok() {} }\n"
                )
            }

            val events = CopyOnWriteArrayList<BuildProgressEvent>()
            val res =
                TestRunner()
                    .run(
                        proj,
                        TestRunner.Options(
                            cacheDir = File(root, "cache"),
                            crowCompilerPluginJar = null,
                        ),
                        onProgress = { events += it },
                    )
            assertTrue(res.ok, "Test run should pass: ${res.errorMessage}")
            val runningResolveEvents = events.filter {
                it.phase == "resolve" && it.status == BuildProgressEvent.STATUS_RUNNING
            }
            assertTrue(
                runningResolveEvents.size >= 2,
                "Slow resolution must emit intermediate running progress events, got: $runningResolveEvents",
            )
        }
    }

    @Test
    fun warmResolvedGraphCacheReusesUnchangedGraphAndInvalidatesOnChange() = withTempDir { root ->
        val repo = File(root, "repo")
        publishKotlinJar(
            repo,
            "com.example",
            "core",
            "1.0.0",
            "package com.example.core\nobject Core { fun v() = 1 }\n",
        )
        publishKotlinJar(
            repo,
            "com.example",
            "test-helper",
            "1.0.0",
            "package com.example.helper\nobject Helper { fun offset() = 41 }\n",
        )
        withHttpRepo(repo) { url ->
            val proj = File(root, "app").apply { mkdirs() }
            val cache = File(root, "cache").apply { mkdirs() }
            writeTestProject(proj, url, helperVersion = "1.0.0", expectedSum = 42)
            val manifest = ManifestLoader.load(proj).manifest
            val lockFile = File(proj, CrowLock.FILENAME)

            val sharedCache = ResolvedGraphCache()
            val runner = TestRunner().apply { graphCache = sharedCache }
            val first =
                runner.run(proj, TestRunner.Options(cacheDir = cache, crowCompilerPluginJar = null))
            assertTrue(first.ok, "First run should pass: ${first.errorMessage}")

            // Warm cache now holds the resolved test graph for unchanged manifest + crow.lock.
            val cached =
                sharedCache.get(
                    projectDir = proj,
                    manifest = manifest,
                    query = ResolutionQuery.AndroidTest,
                    extraDependencies = manifest.testDependencies,
                    cacheDir = cache,
                    lockFile = lockFile,
                    locked = false,
                )
            assertNotNull(cached, "Warm ResolvedGraphCache must hold test graph after TestRunner")
            assertEquals(2, cached.artifacts.size)

            // Deleting or modifying crow.lock invalidates the warm cache entry immediately.
            lockFile.writeText(lockFile.readText() + "\n")
            val afterLockEdit =
                sharedCache.get(
                    projectDir = proj,
                    manifest = manifest,
                    query = ResolutionQuery.AndroidTest,
                    extraDependencies = manifest.testDependencies,
                    cacheDir = cache,
                    lockFile = lockFile,
                    locked = false,
                )
            assertEquals(
                null,
                afterLockEdit,
                "Modifying crow.lock must invalidate warm ResolvedGraphCache",
            )
        }
    }

    private fun writeTestProject(
        proj: File,
        repoUrl: String,
        helperVersion: String,
        expectedSum: Int,
    ) {
        File(proj, "crow.jsonc")
            .writeText(
                """
                {
                  "name": "lock-test-app",
                  "package": "com.example.locktest",
                  "crow": "0.1.0",
                  "repositories": ["$repoUrl"],
                  "dependencies": {
                    "com.example:core": "1.0.0"
                  },
                  "testDependencies": {
                    "com.example:test-helper": "$helperVersion"
                  }
                }
                """
                    .trimIndent()
            )
        File(proj, "src/main/kotlin/com/example/locktest/Math.kt").apply {
            parentFile.mkdirs()
            writeText(
                "package com.example.locktest\nimport com.example.core.Core\nfun base(): Int = Core.v()\n"
            )
        }
        File(proj, "src/test/kotlin/com/example/locktest/MathTest.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package com.example.locktest
                import com.example.helper.Helper
                import kotlin.test.Test
                import kotlin.test.assertEquals
                class MathTest {
                    @Test fun computes() {
                        assertEquals($expectedSum, base() + Helper.offset())
                    }
                }
                """
                    .trimIndent()
            )
        }
    }

    private fun publishKotlinJar(
        repo: File,
        group: String,
        artifact: String,
        version: String,
        source: String,
    ) {
        val work = Files.createTempDirectory("crow-kt-jar-").toFile()
        try {
            val src = File(work, "Src.kt").apply { writeText(source) }
            val outDir = File(work, "classes")
            val outcome =
                K2BuildCompiler()
                    .compile(
                        moduleName = "${artifact}_$version",
                        sources = listOf(src),
                        classpath = emptyList(),
                        outputDir = outDir,
                        crowCompilerPluginJar = null,
                    )
            assertTrue(outcome.ok, "Failed to compile fixture $artifact: ${outcome.diagnostics}")
            val base =
                File(repo, "${group.replace('.', '/')}/$artifact/$version").apply { mkdirs() }
            File(base, "$artifact-$version.pom")
                .writeText(
                    "<project><modelVersion>4.0.0</modelVersion><groupId>$group</groupId><artifactId>$artifact</artifactId><version>$version</version></project>"
                )
            ZipOutputStream(FileOutputStream(File(base, "$artifact-$version.jar"))).use { zos ->
                outDir
                    .walkTopDown()
                    .filter { it.isFile }
                    .forEach { f ->
                        zos.putNextEntry(
                            ZipEntry(f.relativeTo(outDir).path.replace(File.separatorChar, '/'))
                                .apply { time = 0L }
                        )
                        zos.write(f.readBytes())
                        zos.closeEntry()
                    }
            }
        } finally {
            work.deleteRecursively()
        }
    }

    private fun publishPomJar(repo: File, group: String, artifact: String, version: String) {
        val base = File(repo, "${group.replace('.', '/')}/$artifact/$version").apply { mkdirs() }
        File(base, "$artifact-$version.pom")
            .writeText(
                "<project><modelVersion>4.0.0</modelVersion><groupId>$group</groupId><artifactId>$artifact</artifactId><version>$version</version></project>"
            )
        ZipOutputStream(FileOutputStream(File(base, "$artifact-$version.jar"))).use { zos ->
            zos.putNextEntry(ZipEntry("$artifact.txt").apply { time = 0L })
            zos.write("$group:$artifact:$version".encodeToByteArray())
            zos.closeEntry()
        }
    }

    private fun publishBom(
        repo: File,
        group: String,
        artifact: String,
        version: String,
        constraints: Map<String, String>,
    ) {
        val base = File(repo, "${group.replace('.', '/')}/$artifact/$version").apply { mkdirs() }
        val entries =
            constraints.entries.joinToString("\n") { (ga, v) ->
                val (g, a) = ga.split(':')
                "<dependency><groupId>$g</groupId><artifactId>$a</artifactId><version>$v</version></dependency>"
            }
        File(base, "$artifact-$version.pom")
            .writeText(
                """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>$group</groupId>
                  <artifactId>$artifact</artifactId>
                  <version>$version</version>
                  <packaging>pom</packaging>
                  <dependencyManagement><dependencies>$entries</dependencies></dependencyManagement>
                </project>
                """
                    .trimIndent()
            )
    }

    private fun withHttpRepo(
        repo: File,
        delayMs: Long = 0L,
        onRequest: (String) -> Unit = {},
        block: (String) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val rel = ex.requestURI.path.removePrefix("/")
            onRequest(rel)
            if (delayMs > 0L) Thread.sleep(delayMs)
            val f = File(repo, rel)
            if (f.isFile) {
                val bytes = f.readBytes()
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            } else {
                ex.sendResponseHeaders(404, -1)
                ex.close()
            }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    private fun withTempDir(block: (File) -> Unit) {
        val root = Files.createTempDirectory("crow-test-lock-").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
