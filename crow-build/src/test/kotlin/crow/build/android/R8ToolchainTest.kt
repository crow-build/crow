package crow.build.android

import crow.build.resolve.CrowLock
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * crow-build dexes with the R8 AGP runs (BUILD-PATHS.md parity), downloaded once and verified, and
 * says so when it has to fall back to the SDK build-tools D8. Its per-library DEX cache is keyed by
 * D8 version, so a newer D8 never reuses an older one's output.
 */
class R8ToolchainTest {

    private fun fakeD8Jar(
        file: File,
        version: String?,
        sha: String = "61dc59bf271ddb314b5e0953231bd22df0ffb17e",
    ): File {
        ZipOutputStream(file.outputStream()).use { zip ->
            if (version != null) {
                zip.putNextEntry(ZipEntry("r8-version.properties"))
                zip.write("version.sha=$sha\nversion.version=$version\n".toByteArray())
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("com/android/tools/r8/D8.class"))
            zip.write(byteArrayOf(1, 2, 3))
            zip.closeEntry()
        }
        return file
    }

    @Test
    fun thePinnedJarIsDownloadedOnceVerifiedAndReusedOffline() {
        val tmp = Files.createTempDirectory("crow-r8").toFile()
        try {
            val source = fakeD8Jar(File(tmp, "r8-source.jar"), "9.4.24")
            val sha = CrowLock.sha256Hex(source)
            val fallback = File(tmp, "build-tools-d8.jar")
            val messages = ArrayList<String>()
            val cache = File(tmp, "cache")

            val jar =
                R8Toolchain.jar(cache, fallback, { messages += it }, source.toURI().toString(), sha)
            assertTrue(jar.isFile && jar.canonicalPath.startsWith(cache.canonicalPath), "$jar")
            assertEquals(sha, CrowLock.sha256Hex(jar))
            assertEquals(emptyList(), messages)

            // Offline now (the source is gone): the cached, verified copy is used.
            source.delete()
            val again =
                R8Toolchain.jar(cache, fallback, { messages += it }, source.toURI().toString(), sha)
            assertEquals(jar.canonicalPath, again.canonicalPath)
            assertEquals(emptyList(), messages)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun aBuildWithItsOwnCacheReusesTheUserCachesVerifiedCopyWithoutDownloading() {
        val tmp = Files.createTempDirectory("crow-r8").toFile()
        try {
            val jarBytes = fakeD8Jar(File(tmp, "r8.jar"), "9.4.24")
            val sha = CrowLock.sha256Hex(jarBytes)
            val shared = File(tmp, "user-cache")
            val sharedJar = File(shared, "artifacts/$sha/r8-${R8Toolchain.VERSION}.jar")
            sharedJar.parentFile.mkdirs()
            jarBytes.copyTo(sharedJar)
            val fallback = File(tmp, "build-tools-d8.jar")
            val messages = ArrayList<String>()
            val offline = File(tmp, "missing.jar").toURI().toString()

            val own = File(tmp, "test-cache")
            val jar =
                R8Toolchain.jar(
                    own,
                    fallback,
                    { messages += it },
                    offline,
                    sha,
                    sharedCacheDir = shared,
                )
            assertEquals(sharedJar.canonicalPath, jar.canonicalPath)
            assertEquals(emptyList(), messages)
            assertTrue(!own.exists(), "nothing is downloaded into the build's own cache")

            // A corrupted shared copy is never used: the build downloads (here: falls back)
            // instead.
            sharedJar.writeBytes(byteArrayOf(0))
            val refused =
                R8Toolchain.jar(
                    own,
                    fallback,
                    { messages += it },
                    offline,
                    sha,
                    sharedCacheDir = shared,
                )
            assertSame(fallback, refused)
            assertEquals(1, messages.size)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun aJarThatDoesntMatchThePinIsRefusedAndTheFallbackIsAnnounced() {
        val tmp = Files.createTempDirectory("crow-r8").toFile()
        try {
            val tampered = fakeD8Jar(File(tmp, "r8-source.jar"), "9.4.24")
            val fallback = File(tmp, "build-tools-d8.jar")
            val messages = ArrayList<String>()
            val jar =
                R8Toolchain.jar(
                    File(tmp, "cache"),
                    fallback,
                    { messages += it },
                    tampered.toURI().toString(),
                    "0".repeat(64),
                )
            assertSame(fallback, jar)
            assertEquals(1, messages.size)
            assertTrue(
                "R8 ${R8Toolchain.VERSION} unavailable" in messages.single() &&
                    "mismatch" in messages.single(),
                messages.single(),
            )
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun theDexCacheIsKeyedByD8Version() {
        val tmp = Files.createTempDirectory("crow-r8").toFile()
        try {
            val old =
                fakeD8Jar(
                    File(tmp, "old.jar"),
                    "9.2.4-dev",
                    sha = "084a89126ae0596c599143df57a654646af28313",
                )
            val pinned = fakeD8Jar(File(tmp, "new.jar"), "9.4.24")
            val unversioned = fakeD8Jar(File(tmp, "plain.jar"), version = null)
            assertEquals("9.2.4-dev-084a8912", InProcessD8.d8VersionOf(old))
            assertEquals("9.4.24-61dc59bf", InProcessD8.d8VersionOf(pinned))
            assertTrue(InProcessD8.d8VersionOf(unversioned).startsWith("jar-"))
            assertNotEquals(InProcessD8.d8VersionOf(old), InProcessD8.d8VersionOf(pinned))
            val cache = File(tmp, "cache")
            assertNotEquals(
                InProcessD8.libraryDexCacheDir(cache, old, minSdk = 26, release = false),
                InProcessD8.libraryDexCacheDir(cache, pinned, minSdk = 26, release = false),
            )
        } finally {
            tmp.deleteRecursively()
        }
    }
}
