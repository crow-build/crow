package crow.build.resolve

import com.sun.net.httpserver.HttpServer
import crow.codegen.manifest.ManifestFormat
import crow.codegen.manifest.ManifestLoader
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Maven Central answering 429 while its mirror doesn't have a file. Every lookup used to wait out
 * all of Central's pauses (almost two minutes), and packages without a `.module` have such a file
 * each, so a first build stalled for a quarter of an hour.
 */
class ThrottledCentralTest {
    private val root = Files.createTempDirectory("crow-throttled-").toFile()
    private val cache = File(root, "cache")
    private val central = HashMap<String, ByteArray>()
    private val mirror = HashMap<String, ByteArray>()
    private val other = HashMap<String, ByteArray>()

    /** How often Central was asked for each file; it throttles the first [throttled] of them. */
    private val asked = ConcurrentHashMap<String, Int>()
    private var throttled = Int.MAX_VALUE

    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            fun serve(name: String, files: Map<String, ByteArray>) =
                createContext("/$name/") { ex ->
                    val file = ex.requestURI.path.substringAfterLast('/')
                    val count = if (name == "central") asked.merge(file, 1, Int::plus)!! else null
                    val body = files[file]
                    val status =
                        if (count != null && count <= throttled) 429
                        else if (body == null) 404 else 200
                    if (status == 200 && body != null) {
                        ex.sendResponseHeaders(status, body.size.toLong())
                        ex.responseBody.use { it.write(body) }
                    } else {
                        ex.sendResponseHeaders(status, -1)
                        ex.close()
                    }
                }
            serve("central", central)
            serve("mirror", mirror)
            serve("other", other)
            start()
        }

    @AfterTest
    fun tearDown() {
        server.stop(0)
        root.deleteRecursively()
    }

    private fun url(name: String) = "http://127.0.0.1:${server.address.port}/$name"

    private fun resolve(vararg repositories: String = arrayOf("central")): ResolvedArtifact {
        val resolver =
            MavenResolver(cacheDir = cache).apply {
                retryDelays = List(2) { Duration.ofMillis(5) }
                rateLimitDelays = List(4) { Duration.ofMillis(5) }
                mavenCentralPrefixForTest = "${url("central")}/"
                googleMirrorPrefixForTest = "${url("mirror")}/"
            }
        val manifest =
            ManifestLoader.parseString(
                """
                {
                  "name": "throttled",
                  "package": "com.example.throttled",
                  "repositories": [${repositories.joinToString { "\"${url(it)}\"" }}],
                  "dependencies": { "com.example:lib": "1.0" }
                }
                """
                    .trimIndent(),
                ManifestFormat.Jsonc,
            )
        val project = File(root, "project").apply { mkdirs() }
        return resolver.resolve(project, manifest, ResolutionQuery.AndroidTest).artifacts.single()
    }

    private fun pom(comment: String = "") =
        """
        <project>
          $comment
          <groupId>com.example</groupId>
          <artifactId>lib</artifactId>
          <version>1.0</version>
        </project>
        """
            .trimIndent()
            .encodeToByteArray()

    private fun jar(entry: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use {
            it.putNextEntry(ZipEntry(entry))
            it.closeEntry()
        }
        return out.toByteArray()
    }

    @Test
    fun aPackageWithoutAModuleFileIsNotWaitedForNorRememberedAsMissingOne() {
        mirror["lib-1.0.pom"] = pom()
        mirror["lib-1.0.jar"] = jar("lib.txt")
        assertEquals("lib-1.0.jar", resolve().localFile.name)
        assertEquals(2, asked["lib-1.0.module"], "asked once more, in case it was a blip")
        // It might be a new release, so the next build has to look again.
        val absent = File(cache, "meta").listFiles().orEmpty().filter { it.name.endsWith(".404") }
        assertEquals(emptyList(), absent)
    }

    @Test
    fun aReleaseTheMirrorDoesNotHaveYetIsWaitedFor() {
        throttled = 4
        central["lib-1.0.pom"] = pom()
        central["lib-1.0.jar"] = jar("lib.txt")
        assertEquals("lib-1.0.jar", resolve().localFile.name)
    }

    // The .pom names lib-1.0.jar; only the .module knows the file for Android.
    @Test
    fun aModuleFileThePomPromisesIsWaitedFor() {
        throttled = 4
        mirror["lib-1.0.pom"] = pom("<!-- do_not_remove: published-with-gradle-metadata -->")
        mirror["lib-1.0.jar"] = jar("jvm.txt")
        mirror["lib-android-1.0.jar"] = jar("android.txt")
        central["lib-1.0.module"] =
            """
            {
              "formatVersion": "1.1",
              "component": { "group": "com.example", "module": "lib", "version": "1.0" },
              "variants": [
                {
                  "name": "runtimeElements",
                  "attributes": {
                    "org.gradle.category": "library",
                    "org.gradle.usage": "java-runtime"
                  },
                  "files": [{ "name": "lib-android-1.0.jar", "url": "lib-android-1.0.jar" }]
                }
              ]
            }
            """
                .trimIndent()
                .encodeToByteArray()
        assertEquals("lib-android-1.0.jar", resolve().localFile.name)
    }

    @Test
    fun aPackageOfAnotherRepositoryIsNotWaitedForAtCentral() {
        other["lib-1.0.pom"] = pom()
        other["lib-1.0.jar"] = jar("lib.txt")
        assertEquals("lib-1.0.jar", resolve("central", "other").localFile.name)
        assertEquals(2, asked["lib-1.0.pom"])
    }

    @Test
    fun aPackageNobodyCouldConfirmFailsAsUnreachableAfterAllAttempts() {
        val e = assertFailsWith<DependencyResolutionException> { resolve() }
        assertTrue("Couldn't reach a repository" in e.message.orEmpty(), e.message)
        assertTrue("429" in e.message.orEmpty(), e.message)
        assertTrue(asked.getValue("lib-1.0.pom") > 6, "$asked")
    }
}
