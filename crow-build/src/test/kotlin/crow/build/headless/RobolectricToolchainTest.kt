package crow.build.headless

import com.sun.net.httpserver.HttpServer
import crow.build.resolve.CrowLock
import crow.build.resolve.DependencyResolutionException
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RobolectricToolchainTest {
    @Test
    fun downloadsVerifiesCachesAndReportsProgress() {
        val root = Files.createTempDirectory("crow-robo-tc-").toFile()
        try {
            val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
            val sha256 = CrowLock.sha256Hex(payload)
            val hits = AtomicInteger(0)

            withHttpBytes(payload, hits) { url ->
                val cacheDir = File(root, "cache")
                val isolatedShared = File(root, "shared")
                val isolatedM2 = File(root, "m2")
                val progress = ArrayList<String>()

                val sdkDir =
                    RobolectricToolchain.ensureOfflineSdkDir(
                        cacheDir = cacheDir,
                        locked = false,
                        onProgress = { progress += it },
                        url = url,
                        sha256 = sha256,
                        sharedCacheDir = isolatedShared,
                        m2RepoDir = isolatedM2,
                    )

                val jar = File(sdkDir, RobolectricToolchain.JAR_NAME)
                assertTrue(jar.isFile, "Expected downloaded jar at $jar")
                assertEquals(payload.size.toLong(), jar.length())
                assertEquals(1, hits.get(), "Expected exactly 1 HTTP download")
                assertTrue(
                    progress.any { "Downloading Android 14 headless runtime" in it },
                    "Expected visible download progress line, got: $progress",
                )

                // Second call hits local cache with zero HTTP calls (even with locked = true).
                val secondDir =
                    RobolectricToolchain.ensureOfflineSdkDir(
                        cacheDir = cacheDir,
                        locked = true,
                        url = url,
                        sha256 = sha256,
                        sharedCacheDir = isolatedShared,
                        m2RepoDir = isolatedM2,
                    )
                assertEquals(sdkDir.canonicalFile, secondDir.canonicalFile)
                assertEquals(1, hits.get(), "Cached jar must not re-download")
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsChecksumMismatchAndLeavesNoPartialJar() {
        val root = Files.createTempDirectory("crow-robo-badsha-").toFile()
        try {
            val payload = "corrupted-jar-bytes".encodeToByteArray()
            val expectedSha = "0".repeat(64)
            withHttpBytes(payload, AtomicInteger()) { url ->
                val cacheDir = File(root, "cache")
                val ex =
                    assertFailsWith<DependencyResolutionException> {
                        RobolectricToolchain.ensureOfflineSdkDir(
                            cacheDir = cacheDir,
                            locked = false,
                            url = url,
                            sha256 = expectedSha,
                            sharedCacheDir = File(root, "shared"),
                            m2RepoDir = File(root, "m2"),
                        )
                    }
                assertTrue(
                    "Checksum mismatch" in ex.message.orEmpty(),
                    "Expected checksum mismatch error, got: ${ex.message}",
                )
                assertFalse(
                    File(RobolectricToolchain.sdkDir(cacheDir), RobolectricToolchain.JAR_NAME)
                        .exists(),
                    "Corrupted jar must not be committed to cache",
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun reusesMatchingM2CopyWithoutNetwork() {
        val root = Files.createTempDirectory("crow-robo-m2-").toFile()
        try {
            val payload = "verified-m2-jar-contents".encodeToByteArray()
            val sha256 = CrowLock.sha256Hex(payload)
            val m2Dir = File(root, "m2")
            val m2Jar =
                File(
                        m2Dir,
                        "org/robolectric/${RobolectricToolchain.ARTIFACT_NAME}/${RobolectricToolchain.ARTIFACT_VERSION}/${RobolectricToolchain.JAR_NAME}",
                    )
                    .apply {
                        parentFile.mkdirs()
                        writeBytes(payload)
                    }
            assertTrue(m2Jar.isFile)

            val hits = AtomicInteger(0)
            withHttpBytes(payload, hits) { url ->
                val cacheDir = File(root, "cache")
                val sdkDir =
                    RobolectricToolchain.ensureOfflineSdkDir(
                        cacheDir = cacheDir,
                        locked = true,
                        url = url,
                        sha256 = sha256,
                        sharedCacheDir = File(root, "shared"),
                        m2RepoDir = m2Dir,
                    )
                val cachedJar = File(sdkDir, RobolectricToolchain.JAR_NAME)
                assertTrue(cachedJar.isFile)
                assertEquals(sha256, CrowLock.sha256Hex(cachedJar))
                assertEquals(0, hits.get(), "Matching ~/.m2 copy must avoid network download")
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun lockedModeFailsClearlyWhenMissingFromAllCaches() {
        val root = Files.createTempDirectory("crow-robo-locked-").toFile()
        try {
            val cacheDir = File(root, "cache")
            val ex =
                assertFailsWith<DependencyResolutionException> {
                    RobolectricToolchain.ensureOfflineSdkDir(
                        cacheDir = cacheDir,
                        locked = true,
                        url = "http://127.0.0.1:1/unreachable",
                        sha256 = "a".repeat(64),
                        sharedCacheDir = File(root, "shared"),
                        m2RepoDir = File(root, "m2"),
                    )
                }
            val msg = ex.message.orEmpty()
            assertTrue(
                RobolectricToolchain.JAR_NAME in msg && "--locked" in msg,
                "Expected clear offline/locked error naming missing jar, got: $msg",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun detectsSdk35PlusOnJava17WithClearError() {
        val root = Files.createTempDirectory("crow-robo-jdk-").toFile()
        try {
            val props = File(root, "src/test/resources/robolectric.properties")
            props.parentFile.mkdirs()
            props.writeText("sdk=36\ngraphicsMode=NATIVE\n")

            val ex =
                assertFailsWith<IllegalStateException> {
                    RobolectricToolchain.validateProjectRobolectricProperties(
                        projectDir = root,
                        javaFeatureVersion = 17,
                    )
                }
            assertTrue(
                "Java 21" in ex.message.orEmpty() && "36" in ex.message.orEmpty(),
                "Expected clear Java 21 error for sdk=36 on Java 17, got: ${ex.message}",
            )

            // Same properties pass on Java 21.
            RobolectricToolchain.validateProjectRobolectricProperties(
                projectDir = root,
                javaFeatureVersion = 21,
            )
        } finally {
            root.deleteRecursively()
        }
    }

    private fun withHttpBytes(
        bytes: ByteArray,
        hits: AtomicInteger,
        block: (String) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/sdk.jar") { ex ->
            hits.incrementAndGet()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}/sdk.jar")
        } finally {
            server.stop(0)
        }
    }
}
