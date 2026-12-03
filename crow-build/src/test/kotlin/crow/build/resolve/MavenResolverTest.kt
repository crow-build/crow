package crow.build.resolve

import com.sun.net.httpserver.HttpServer
import crow.codegen.manifest.DependencySpec
import crow.codegen.manifest.ManifestFormat
import crow.codegen.manifest.ManifestLoader
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MavenResolverTest {
    @Test
    fun resolvesModuleV11BomPomTransitiveHighestVersionAndUnpacksAar() {
        val root = Files.createTempDirectory("crow-resolver-test-").toFile()
        try {
            val repo = File(root, "mock-repo").apply { mkdirs() }
            val cache = File(root, "cache").apply { mkdirs() }
            val sibling = File(root, "sibling-lib").apply { mkdirs() }
            val proj = File(root, "app").apply { mkdirs() }

            // 1. Publish crow-bom:0.1.0 (.module with dependencyConstraints)
            writeRepoFile(
                repo,
                "build/crow/crow-bom/0.1.0/crow-bom-0.1.0.module",
                """
                {
                  "formatVersion": "1.1",
                  "component": { "group": "build.crow", "module": "crow-bom", "version": "0.1.0" },
                  "variants": [
                    {
                      "name": "apiElements",
                      "attributes": { "org.gradle.category": "platform" },
                      "dependencyConstraints": [
                        { "group": "build.crow", "module": "crow-ui", "version": { "requires": "0.1.0" } }
                      ]
                    }
                  ]
                }
                """
                    .trimIndent(),
            )

            // 2. Publish KMP root crow-ui:0.1.0 (.module with available-at redirects for Android
            // AAR + JVM JAR)
            writeRepoFile(
                repo,
                "build/crow/crow-ui/0.1.0/crow-ui-0.1.0.module",
                """
                {
                  "formatVersion": "1.1",
                  "component": { "group": "build.crow", "module": "crow-ui", "version": "0.1.0" },
                  "variants": [
                    {
                      "name": "androidRuntimeElements",
                      "attributes": {
                        "org.gradle.usage": "java-runtime",
                        "org.jetbrains.kotlin.platform.type": "androidJvm",
                        "org.gradle.jvm.environment": "android",
                        "com.android.build.api.attributes.BuildTypeAttr": "release"
                      },
                      "available-at": {
                        "url": "../../crow-ui-android/0.1.0/crow-ui-android-0.1.0.module",
                        "group": "build.crow",
                        "module": "crow-ui-android",
                        "version": "0.1.0"
                      }
                    },
                    {
                      "name": "jvmRuntimeElements",
                      "attributes": {
                        "org.gradle.usage": "java-runtime",
                        "org.jetbrains.kotlin.platform.type": "jvm",
                        "org.gradle.jvm.environment": "standard-jvm"
                      },
                      "available-at": {
                        "url": "../../crow-ui-jvm/0.1.0/crow-ui-jvm-0.1.0.module",
                        "group": "build.crow",
                        "module": "crow-ui-jvm",
                        "version": "0.1.0"
                      }
                    }
                  ]
                }
                """
                    .trimIndent(),
            )

            // 3. Publish crow-ui-android:0.1.0 (.module + .aar depending on com.example:util:2.0.0)
            writeRepoFile(
                repo,
                "build/crow/crow-ui-android/0.1.0/crow-ui-android-0.1.0.module",
                """
                {
                  "formatVersion": "1.1",
                  "component": { "group": "build.crow", "module": "crow-ui-android", "version": "0.1.0" },
                  "variants": [
                    {
                      "name": "releaseRuntimeElements",
                      "attributes": {
                        "org.gradle.usage": "java-runtime",
                        "org.jetbrains.kotlin.platform.type": "androidJvm",
                        "org.gradle.jvm.environment": "android"
                      },
                      "dependencies": [
                        { "group": "com.example", "module": "util", "version": { "requires": "2.0.0" } }
                      ],
                      "files": [
                        { "name": "crow-ui-android-0.1.0.aar", "url": "crow-ui-android-0.1.0.aar" }
                      ]
                    }
                  ]
                }
                """
                    .trimIndent(),
            )
            createFakeAar(
                File(repo, "build/crow/crow-ui-android/0.1.0/crow-ui-android-0.1.0.aar"),
                pkg = "crow.ui.lib",
            )

            // 4. Publish crow-ui-jvm:0.1.0 (.module + .jar)
            writeRepoFile(
                repo,
                "build/crow/crow-ui-jvm/0.1.0/crow-ui-jvm-0.1.0.module",
                """
                {
                  "formatVersion": "1.1",
                  "component": { "group": "build.crow", "module": "crow-ui-jvm", "version": "0.1.0" },
                  "variants": [
                    {
                      "name": "jvmRuntimeElements",
                      "attributes": {
                        "org.gradle.usage": "java-runtime",
                        "org.jetbrains.kotlin.platform.type": "jvm",
                        "org.gradle.jvm.environment": "standard-jvm"
                      },
                      "files": [
                        { "name": "crow-ui-jvm-0.1.0.jar", "url": "crow-ui-jvm-0.1.0.jar" }
                      ]
                    }
                  ]
                }
                """
                    .trimIndent(),
            )
            createFakeJar(
                File(repo, "build/crow/crow-ui-jvm/0.1.0/crow-ui-jvm-0.1.0.jar"),
                "JvmMarker.txt",
            )

            // 5. Publish POM-only com.example:util:1.0.0 AND 2.0.0 (highest-version mediation must
            // select 2.0.0)
            for (v in listOf("1.0.0", "2.0.0")) {
                writeRepoFile(
                    repo,
                    "com/example/util/$v/util-$v.pom",
                    """
                    <project>
                      <modelVersion>4.0.0</modelVersion>
                      <groupId>com.example</groupId>
                      <artifactId>util</artifactId>
                      <version>$v</version>
                      <packaging>jar</packaging>
                    </project>
                    """
                        .trimIndent(),
                )
                createFakeJar(File(repo, "com/example/util/$v/util-$v.jar"), "util-$v.txt")
            }

            val repoPath = repo.absolutePath.replace("\\", "/")
            val manifestJsonc =
                """
                {
                  "name": "demo",
                  "package": "com.example.demo",
                  "crow": "0.1.0",
                  "repositories": ["$repoPath"],
                  "dependencies": {
                    "crow-ui": "bom",
                    "com.example:util": "1.0.0",
                    "sibling": { "path": "../sibling-lib" }
                  }
                }
            """
                    .trimIndent()
            val manifestToml =
                """
                name = "demo"
                package = "com.example.demo"
                crow = "0.1.0"
                repositories = ["$repoPath"]

                [dependencies]
                "crow-ui" = "bom"
                "com.example:util" = "1.0.0"
                sibling = { path = "../sibling-lib" }
            """
                    .trimIndent()

            val mJsonc = ManifestLoader.parseString(manifestJsonc, ManifestFormat.Jsonc)
            val mToml = ManifestLoader.parseString(manifestToml, ManifestFormat.Toml)

            val resolver = MavenResolver(cacheDir = cache)
            val androidFromJsonc = resolver.resolve(proj, mJsonc, ResolutionQuery.AndroidRuntime)
            val androidFromToml = resolver.resolve(proj, mToml, ResolutionQuery.AndroidRuntime)

            // Byte-identical crow.lock parity between JSONC and TOML!
            assertEquals(androidFromJsonc.lock.toJson(), androidFromToml.lock.toJson())

            // Verify highest-version mediation selected com.example:util:2.0.0
            val utilArt = androidFromJsonc.artifacts.firstOrNull { it.ga == "com.example:util" }
            assertNotNull(utilArt)
            assertEquals("2.0.0", utilArt.version)

            // Verify AAR unpacked cleanly into content-addressed cache
            val uiArt = androidFromJsonc.artifacts.firstOrNull { it.ga == "build.crow:crow-ui" }
            assertNotNull(uiArt)
            assertEquals("aar", uiArt.packaging)
            val aar = assertNotNull(uiArt.unpackedAar)
            assertEquals(1, aar.jars.size)
            assertNotNull(aar.resDir)
            assertNotNull(aar.manifestFile)
            assertNotNull(aar.rTxtFile)
            assertEquals(1, aar.proguardFiles.size)
            assertNotNull(aar.jniDir)
            assertNotNull(aar.assetsDir)
            assertEquals(listOf(sibling.canonicalFile), androidFromJsonc.localProjects)

            // Verify --locked mode succeeds with matching lock and fails when manifest mutates
            val lockedGraph =
                resolver.resolve(
                    projectDir = proj,
                    manifest = mJsonc,
                    query = ResolutionQuery.AndroidRuntime,
                    existingLock = androidFromJsonc.lock,
                    locked = true,
                )
            assertEquals(androidFromJsonc.artifacts.size, lockedGraph.artifacts.size)

            val mutated = mJsonc.copy(app = mJsonc.app.copy(version = "9.9.9"))
            assertFailsWith<IllegalStateException> {
                resolver.resolve(
                    proj,
                    mutated,
                    ResolutionQuery.AndroidRuntime,
                    existingLock = androidFromJsonc.lock,
                    locked = true,
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsUnsafeCacheSha256AndFileNames() {
        val validSha = "0123456789abcdef".repeat(4)
        assertEquals(validSha, MavenResolver.validateSha256(validSha.uppercase()))
        assertFailsWith<DependencyResolutionException> { MavenResolver.validateSha256("../escape") }
        assertFailsWith<DependencyResolutionException> { MavenResolver.validateSha256("not-hex") }
        assertFailsWith<DependencyResolutionException> { MavenResolver.validateSha256("abcd") }

        assertEquals("demo-1.0.jar", MavenResolver.validateCacheFileName("demo-1.0.jar"))
        assertFailsWith<DependencyResolutionException> {
            MavenResolver.validateCacheFileName("../evil.jar")
        }
        assertFailsWith<DependencyResolutionException> {
            MavenResolver.validateCacheFileName("a/b.jar")
        }
        assertFailsWith<DependencyResolutionException> {
            MavenResolver.validateCacheFileName("a\\b.jar")
        }
        assertFailsWith<DependencyResolutionException> {
            MavenResolver.validateCacheFileName("bad\u0000.jar")
        }

        val tmp = Files.createTempDirectory("crow-aar-val-").toFile()
        try {
            assertFailsWith<IllegalArgumentException> {
                AarUnpacker.unpack("com.example:bad:1.0", File(tmp, "x.aar"), "../bad", tmp)
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun inheritsParentPomPropertiesGuardsCyclesFallsBackOnRepoErrorAndChecksExtraDeps() {
        val root = Files.createTempDirectory("crow-resolver-pom-").toFile()
        try {
            val repo = File(root, "repo").apply { mkdirs() }
            val cache = File(root, "cache").apply { mkdirs() }
            val proj = File(root, "app").apply { mkdirs() }

            // Parent POM defines <leaf.version> and points to a cycle back to child to verify cycle
            // guard.
            writeRepoFile(
                repo,
                "com/example/parent-bom/1.0.0/parent-bom-1.0.0.pom",
                """
                <project>
                  <groupId>com.example</groupId>
                  <artifactId>parent-bom</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <parent>
                    <groupId>com.example</groupId>
                    <artifactId>child-lib</artifactId>
                    <version>1.0.0</version>
                  </parent>
                  <properties>
                    <leaf.version>2.3.4</leaf.version>
                  </properties>
                </project>
                """
                    .trimIndent(),
            )
            writeRepoFile(
                repo,
                "com/example/child-lib/1.0.0/child-lib-1.0.0.pom",
                """
                <project>
                  <groupId>com.example</groupId>
                  <artifactId>child-lib</artifactId>
                  <version>1.0.0</version>
                  <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent-bom</artifactId>
                    <version>1.0.0</version>
                  </parent>
                  <dependencies>
                    <dependency>
                      <groupId>com.example</groupId>
                      <artifactId>leaf</artifactId>
                      <version>${'$'}{leaf.version}</version>
                    </dependency>
                  </dependencies>
                </project>
                """
                    .trimIndent(),
            )
            createFakeJar(
                File(repo, "com/example/child-lib/1.0.0/child-lib-1.0.0.jar"),
                "child.txt",
            )

            writeRepoFile(
                repo,
                "com/example/leaf/2.3.4/leaf-2.3.4.pom",
                """
                <project>
                  <groupId>com.example</groupId>
                  <artifactId>leaf</artifactId>
                  <version>2.3.4</version>
                </project>
                """
                    .trimIndent(),
            )
            createFakeJar(File(repo, "com/example/leaf/2.3.4/leaf-2.3.4.jar"), "leaf.txt")

            writeRepoFile(
                repo,
                "com/example/extra/1.0.0/extra-1.0.0.pom",
                """
                <project>
                  <groupId>com.example</groupId>
                  <artifactId>extra</artifactId>
                  <version>1.0.0</version>
                </project>
                """
                    .trimIndent(),
            )
            createFakeJar(File(repo, "com/example/extra/1.0.0/extra-1.0.0.jar"), "extra.txt")

            // First repo is an unreachable loopback port (causes IOException); second repo is valid
            // local dir.
            val repoPath = repo.absolutePath.replace("\\", "/")
            val manifest =
                ManifestLoader.parseString(
                    """
                {
                  "name": "pom-test",
                  "package": "com.example.pomtest",
                  "repositories": ["http://127.0.0.1:1/unreachable", "$repoPath"],
                  "dependencies": {
                    "com.example:child-lib": "1.0.0"
                  }
                }
                """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )

            val resolver = MavenResolver(cacheDir = cache)
            val graph = resolver.resolve(proj, manifest, ResolutionQuery.AndroidRuntime)
            val leaf = graph.artifacts.firstOrNull { it.ga == "com.example:leaf" }
            assertNotNull(leaf, "Expected leaf resolved via inherited parent POM property")
            assertEquals("2.3.4", leaf.version)

            // Passing extraDependencies with an existing warm lock must NOT silently bypass
            // extraDependencies.
            val withExtra =
                resolver.resolve(
                    projectDir = proj,
                    manifest = manifest,
                    query = ResolutionQuery.AndroidRuntime,
                    extraDependencies =
                        mapOf("com.example:extra" to DependencySpec.Version("1.0.0")),
                    existingLock = graph.lock,
                    locked = false,
                )
            assertNotNull(
                withExtra.artifacts.firstOrNull { it.ga == "com.example:extra" },
                "extraDependencies must be resolved even when existingLock matches manifestHash",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun resolvesUnversionedDependencyConstrainedByPlatformModuleBom() {
        val root = Files.createTempDirectory("crow-mod-bom-").toFile()
        try {
            val repo = File(root, "repo")
            val cache = File(root, "cache")
            val proj = File(root, "proj").apply { mkdirs() }

            // Root library declares a platform BOM and an unversioned sibling dependency
            // (matching org.robolectric:robolectric:4.18.1 -> bc-jdk18on-bom + bcprov-jdk18on).
            writeRepoFile(
                repo,
                "com/example/host/1.0.0/host-1.0.0.module",
                """
                {
                  "formatVersion": "1.1",
                  "variants": [
                    {
                      "name": "runtimeElements",
                      "attributes": {
                        "org.gradle.category": "library",
                        "org.gradle.usage": "java-runtime"
                      },
                      "dependencies": [
                        {
                          "group": "com.example",
                          "module": "crypto-bom",
                          "version": { "requires": "2.0.0" },
                          "attributes": { "org.gradle.category": "platform" }
                        },
                        {
                          "group": "com.example",
                          "module": "crypto-impl"
                        }
                      ],
                      "files": [
                        { "name": "host-1.0.0.jar", "url": "host-1.0.0.jar" }
                      ]
                    }
                  ]
                }
                """
                    .trimIndent(),
            )
            createFakeJar(File(repo, "com/example/host/1.0.0/host-1.0.0.jar"), "host.txt")

            writeRepoFile(
                repo,
                "com/example/crypto-bom/2.0.0/crypto-bom-2.0.0.module",
                """
                {
                  "formatVersion": "1.1",
                  "variants": [
                    {
                      "name": "runtimeElements",
                      "attributes": {
                        "org.gradle.category": "platform",
                        "org.gradle.usage": "java-runtime"
                      },
                      "dependencyConstraints": [
                        {
                          "group": "com.example",
                          "module": "crypto-impl",
                          "version": { "requires": "1.86" }
                        }
                      ]
                    }
                  ]
                }
                """
                    .trimIndent(),
            )

            writeRepoFile(
                repo,
                "com/example/crypto-impl/1.86/crypto-impl-1.86.pom",
                """
                <project>
                  <groupId>com.example</groupId>
                  <artifactId>crypto-impl</artifactId>
                  <version>1.86</version>
                </project>
                """
                    .trimIndent(),
            )
            createFakeJar(
                File(repo, "com/example/crypto-impl/1.86/crypto-impl-1.86.jar"),
                "crypto.txt",
            )

            val repoPath = repo.absolutePath.replace("\\", "/")
            val manifest =
                ManifestLoader.parseString(
                    """
                    {
                      "name": "mod-bom-test",
                      "package": "com.example.modbom",
                      "repositories": ["$repoPath"],
                      "dependencies": {
                        "com.example:host": "1.0.0"
                      }
                    }
                    """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )

            val graph =
                MavenResolver(cacheDir = cache)
                    .resolve(proj, manifest, ResolutionQuery.AndroidTest)
            val crypto = graph.artifacts.firstOrNull { it.ga == "com.example:crypto-impl" }
            assertNotNull(crypto, "Unversioned dependency must resolve via sibling .module BOM")
            assertEquals("1.86", crypto.version)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun retryingStreamedArtifactDownloadTruncatesPriorLargerErrorBody() {
        val root = Files.createTempDirectory("crow-retry-trunc-").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val cache = File(root, "cache")
            val proj = File(root, "proj").apply { mkdirs() }
            val jarFile = File(root, "source.jar").also { createFakeJar(it, "ok.txt") }
            val jarBytes = jarFile.readBytes()
            val expectedSha = CrowLock.sha256Hex(jarBytes)
            val pomBytes =
                """
                <project>
                  <groupId>com.example</groupId>
                  <artifactId>tiny</artifactId>
                  <version>1.0.0</version>
                </project>
                """
                    .trimIndent()
                    .encodeToByteArray()

            val jarAttempts = AtomicInteger(0)
            server.createContext("/repo/") { ex ->
                val path = ex.requestURI.path
                when {
                    path.endsWith(".pom") -> {
                        ex.sendResponseHeaders(200, pomBytes.size.toLong())
                        ex.responseBody.use { it.write(pomBytes) }
                    }
                    path.endsWith(".jar") -> {
                        if (jarAttempts.incrementAndGet() == 1) {
                            // Larger than jarBytes: without truncation, trailing bytes would corrupt the file.
                            val bigErr = "503 Service Unavailable ".repeat(200).encodeToByteArray()
                            assertTrue(bigErr.size > jarBytes.size)
                            ex.sendResponseHeaders(503, bigErr.size.toLong())
                            ex.responseBody.use { it.write(bigErr) }
                        } else {
                            ex.sendResponseHeaders(200, jarBytes.size.toLong())
                            ex.responseBody.use { it.write(jarBytes) }
                        }
                    }
                    else -> {
                        ex.sendResponseHeaders(404, -1)
                        ex.close()
                    }
                }
            }
            server.start()

            val baseUrl = "http://127.0.0.1:${server.address.port}/repo"
            val manifest =
                ManifestLoader.parseString(
                    """
                    {
                      "name": "retry-trunc-test",
                      "package": "com.example.retrytrunc",
                      "repositories": ["$baseUrl"],
                      "dependencies": {
                        "com.example:tiny": "1.0.0"
                      }
                    }
                    """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )

            val resolver =
                MavenResolver(cacheDir = cache).apply {
                    retryDelays = listOf(Duration.ofMillis(10))
                    rateLimitDelays = listOf(Duration.ofMillis(10))
                }
            val graph = resolver.resolve(proj, manifest, ResolutionQuery.AndroidTest)
            val art = graph.artifacts.single { it.ga == "com.example:tiny" }
            assertEquals(2, jarAttempts.get(), "Expected one 503 followed by 200 retry")
            assertEquals(expectedSha, art.sha256)
            assertContentEquals(jarBytes, art.localFile.readBytes())
        } finally {
            server.stop(0)
            root.deleteRecursively()
        }
    }

    @Test
    fun mirror404AfterPrimary429FallsBackToPrimaryRepository() {
        val root = Files.createTempDirectory("crow-mirror-404-").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val cache = File(root, "cache")
            val proj = File(root, "proj").apply { mkdirs() }
            val jarFile = File(root, "fresh.jar").also { createFakeJar(it, "fresh.txt") }
            val jarBytes = jarFile.readBytes()
            val expectedSha = CrowLock.sha256Hex(jarBytes)
            val pomBytes =
                """
                <project>
                  <groupId>com.example</groupId>
                  <artifactId>fresh</artifactId>
                  <version>1.0.0</version>
                </project>
                """
                    .trimIndent()
                    .encodeToByteArray()

            val primaryJarHits = AtomicInteger(0)
            val mirrorJarHits = AtomicInteger(0)
            server.createContext("/primary/") { ex ->
                val path = ex.requestURI.path
                when {
                    path.endsWith(".pom") -> {
                        ex.sendResponseHeaders(200, pomBytes.size.toLong())
                        ex.responseBody.use { it.write(pomBytes) }
                    }
                    path.endsWith(".jar") -> {
                        if (primaryJarHits.incrementAndGet() == 1) {
                            val rateBody = "429 Too Many Requests ".repeat(150).encodeToByteArray()
                            ex.sendResponseHeaders(429, rateBody.size.toLong())
                            ex.responseBody.use { it.write(rateBody) }
                        } else {
                            ex.sendResponseHeaders(200, jarBytes.size.toLong())
                            ex.responseBody.use { it.write(jarBytes) }
                        }
                    }
                    else -> {
                        ex.sendResponseHeaders(404, -1)
                        ex.close()
                    }
                }
            }
            server.createContext("/mirror/") { ex ->
                if (ex.requestURI.path.endsWith(".jar")) {
                    mirrorJarHits.incrementAndGet()
                }
                val notFound = "Not Found".encodeToByteArray()
                ex.sendResponseHeaders(404, notFound.size.toLong())
                ex.responseBody.use { it.write(notFound) }
            }
            server.start()

            val primaryPrefix = "http://127.0.0.1:${server.address.port}/primary/"
            val mirrorPrefix = "http://127.0.0.1:${server.address.port}/mirror/"
            val manifest =
                ManifestLoader.parseString(
                    """
                    {
                      "name": "mirror-404-test",
                      "package": "com.example.mirror404",
                      "repositories": ["${primaryPrefix.removeSuffix("/")}"],
                      "dependencies": {
                        "com.example:fresh": "1.0.0"
                      }
                    }
                    """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )

            val resolver =
                MavenResolver(cacheDir = cache).apply {
                    retryDelays = listOf(Duration.ofMillis(10))
                    rateLimitDelays = listOf(Duration.ofMillis(10))
                    mavenCentralPrefixForTest = primaryPrefix
                    googleMirrorPrefixForTest = mirrorPrefix
                }
            val graph = resolver.resolve(proj, manifest, ResolutionQuery.AndroidTest)
            val art = graph.artifacts.single { it.ga == "com.example:fresh" }
            assertEquals(1, mirrorJarHits.get(), "Expected one mirror attempt after primary 429")
            assertEquals(2, primaryJarHits.get(), "Expected fallback to primary after mirror 404")
            assertEquals(expectedSha, art.sha256)
            assertContentEquals(jarBytes, art.localFile.readBytes())
        } finally {
            server.stop(0)
            root.deleteRecursively()
        }
    }

    private fun writeRepoFile(repo: File, rel: String, content: String) {
        val f = File(repo, rel)
        f.parentFile.mkdirs()
        f.writeText(content)
    }

    private fun createFakeJar(dest: File, entryName: String) {
        dest.parentFile.mkdirs()
        ZipOutputStream(FileOutputStream(dest)).use { zos ->
            zos.putNextEntry(ZipEntry(entryName).apply { time = 0L })
            zos.write("hello".encodeToByteArray())
            zos.closeEntry()
        }
    }

    private fun createFakeAar(dest: File, pkg: String) {
        dest.parentFile.mkdirs()
        val classesJarBytes = run {
            val tmp = File.createTempFile("classes-", ".jar")
            try {
                createFakeJar(tmp, "Marker.txt")
                tmp.readBytes()
            } finally {
                tmp.delete()
            }
        }
        ZipOutputStream(FileOutputStream(dest)).use { zos ->
            fun add(name: String, bytes: ByteArray) {
                zos.putNextEntry(ZipEntry(name).apply { time = 0L })
                zos.write(bytes)
                zos.closeEntry()
            }
            add("classes.jar", classesJarBytes)
            add(
                "AndroidManifest.xml",
                """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$pkg"><application /></manifest>"""
                    .encodeToByteArray(),
            )
            add(
                "res/values/strings.xml",
                """<resources><string name="lib_title">Lib</string></resources>"""
                    .encodeToByteArray(),
            )
            add("R.txt", "int string lib_title 0x7f010001\n".encodeToByteArray())
            add("proguard.txt", "-keep class $pkg.** { *; }\n".encodeToByteArray())
            add("jni/arm64-v8a/libdemo.so", ByteArray(64) { 0x7F })
            add("assets/hello.txt", "world".encodeToByteArray())
        }
    }
}
