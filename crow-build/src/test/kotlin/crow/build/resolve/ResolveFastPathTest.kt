package crow.build.resolve

import com.sun.net.httpserver.HttpServer
import crow.codegen.manifest.ManifestFormat
import crow.codegen.manifest.ManifestLoader
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * A warm `crow.lock` must make resolution local and quick, without serving stale artifacts. Found
 * by `crow new` + `crow run`: every build spent over a minute in "Resolving dependencies".
 */
class ResolveFastPathTest {

    @Test
    fun aPlatformBomDependencyDoesNotDefeatTheLockFastPath() = withTempDir { root ->
        val repo = File(root, "repo")
        // Like kotlinx-coroutines-core, which depends on the kotlinx-coroutines-bom platform.
        publishLibrary(repo, "core", platformDependency = "core-bom")
        publishPlatform(repo, "core-bom")
        val manifest = manifestFor(repo.absolutePath.replace("\\", "/"), "com.example:core")
        val resolver = MavenResolver(cacheDir = File(root, "cache"))
        val proj = File(root, "app").apply { mkdirs() }

        val first =
            resolver.resolve(proj, manifest, ResolutionQuery.AndroidRuntime, existingLock = null)
        val coreEdges =
            first.lock.artifacts
                .getValue("com.example:core:1.0.0")
                .variants
                .values
                .single()
                .dependencies
        assertFalse(
            coreEdges.any { "core-bom" in it },
            "crow.lock records an edge to a platform with no artifact: $coreEdges",
        )

        // Without metadata, only the lock fast path can resolve.
        File(repo, "com/example/core/1.0.0/core-1.0.0.module").delete()
        File(repo, "com/example/core-bom/1.0.0/core-bom-1.0.0.module").delete()
        val second =
            resolver.resolve(
                proj,
                manifest,
                ResolutionQuery.AndroidRuntime,
                existingLock = first.lock,
            )
        assertEquals(listOf("com.example:core:1.0.0"), second.artifacts.map { it.gav })
    }

    @Test
    fun aLocalArtifactRepublishedUnderTheSameVersionIsNotServedStale() = withTempDir { root ->
        val repo = File(root, "repo")
        publishLibrary(repo, "core", payload = "first")
        val manifest = manifestFor(repo.absolutePath.replace("\\", "/"), "com.example:core")
        val resolver = MavenResolver(cacheDir = File(root, "cache"))
        val proj = File(root, "app").apply { mkdirs() }
        val first =
            resolver.resolve(proj, manifest, ResolutionQuery.AndroidRuntime, existingLock = null)

        // As `gradle publishToMavenLocal` does for an unchanged version.
        publishLibrary(repo, "core", payload = "second")
        val jar = File(repo, "com/example/core/1.0.0/core-1.0.0.jar")
        val second =
            resolver.resolve(
                proj,
                manifest,
                ResolutionQuery.AndroidRuntime,
                existingLock = first.lock,
            )
        val artifact = second.artifacts.single()
        assertEquals(CrowLock.sha256Hex(jar), artifact.sha256)
        assertEquals(CrowLock.sha256Hex(jar), CrowLock.sha256Hex(artifact.localFile))
    }

    @Test
    fun aFullResolutionReusesRemoteArtifactsTheLockAlreadyPinned() = withTempDir { root ->
        val repo = File(root, "repo")
        publishLibrary(repo, "core")
        publishLibrary(repo, "extra")
        val jarRequests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val f = File(repo, ex.requestURI.path.removePrefix("/"))
            if (f.name == "core-1.0.0.jar") jarRequests.incrementAndGet()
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
            val url = "http://127.0.0.1:${server.address.port}"
            val resolver = MavenResolver(cacheDir = File(root, "cache"))
            val proj = File(root, "app").apply { mkdirs() }
            val first =
                resolver.resolve(
                    proj,
                    manifestFor(url, "com.example:core"),
                    ResolutionQuery.AndroidRuntime,
                    existingLock = null,
                )
            assertEquals(1, jarRequests.get())

            // A changed crow.jsonc (as after `crow add`) forces a full resolution.
            resolver.resolve(
                proj,
                manifestFor(url, "com.example:core", "com.example:extra"),
                ResolutionQuery.AndroidRuntime,
                existingLock = first.lock,
            )
            assertEquals(
                1,
                jarRequests.get(),
                "core-1.0.0.jar was downloaded again although crow.lock pinned it and it was cached",
            )
        } finally {
            server.stop(0)
        }
    }

    private fun manifestFor(repoUrl: String, vararg deps: String) =
        ManifestLoader.parseString(
            """
        {
          "name": "demo",
          "package": "com.example.demo",
          "crow": "0.1.0",
          "repositories": ["$repoUrl"],
          "dependencies": { ${deps.joinToString { "\"$it\": \"1.0.0\"" }} }
        }
        """
                .trimIndent(),
            ManifestFormat.Jsonc,
        )

    private fun publishLibrary(
        repo: File,
        artifact: String,
        platformDependency: String? = null,
        payload: String = artifact,
    ) {
        val base = File(repo, "com/example/$artifact/1.0.0").apply { mkdirs() }
        val deps =
            platformDependency
                ?.let {
                    """, "dependencies": [ { "group": "com.example", "module": "$it", "version": { "requires": "1.0.0" },
                "attributes": { "org.gradle.category": "platform" } } ]"""
                }
                .orEmpty()
        File(base, "$artifact-1.0.0.module")
            .writeText(
                """
            {
              "formatVersion": "1.1",
              "component": { "group": "com.example", "module": "$artifact", "version": "1.0.0" },
              "variants": [ {
                "name": "runtimeElements",
                "attributes": { "org.gradle.category": "library", "org.gradle.usage": "java-runtime", "org.gradle.libraryelements": "jar" },
                "files": [ { "name": "$artifact-1.0.0.jar", "url": "$artifact-1.0.0.jar" } ]$deps
              } ]
            }
            """
                    .trimIndent()
            )
        ZipOutputStream(FileOutputStream(File(base, "$artifact-1.0.0.jar"))).use { zos ->
            zos.putNextEntry(ZipEntry("payload.txt").apply { time = 0L })
            zos.write(payload.encodeToByteArray())
            zos.closeEntry()
        }
    }

    private fun publishPlatform(repo: File, artifact: String) {
        val base = File(repo, "com/example/$artifact/1.0.0").apply { mkdirs() }
        File(base, "$artifact-1.0.0.module")
            .writeText(
                """
            {
              "formatVersion": "1.1",
              "component": { "group": "com.example", "module": "$artifact", "version": "1.0.0" },
              "variants": [ {
                "name": "apiElements",
                "attributes": { "org.gradle.category": "platform", "org.gradle.usage": "java-api" },
                "dependencyConstraints": [ { "group": "com.example", "module": "core", "version": { "requires": "1.0.0" } } ]
              } ]
            }
            """
                    .trimIndent()
            )
    }

    private fun withTempDir(block: (File) -> Unit) {
        val root = Files.createTempDirectory("crow-resolve-fast-").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
