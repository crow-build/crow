package crow.build.format

import crow.build.resolve.CrowLock
import crow.build.resolve.MavenResolver
import java.io.File

/**
 * Resolves and verifies the pinned standalone `ktfmt` uberjar (`com.facebook:ktfmt`) used by `crow
 * format`.
 *
 * `ktfmt` bundles its own Kotlin PSI compiler and crashes (`Extensions storage is not registered`)
 * when loaded alongside `crow-build`'s `kotlin-compiler-embeddable` 2.4.21, so it is never placed
 * on `crow-build`'s compile or runtime classpath. Instead, this object downloads the pinned
 * `with-dependencies` jar once into the Crow artifact cache, verifies its SHA-256 digest against
 * [SHA256], and returns the verified local jar for isolated execution by [KotlinFormatter].
 */
public object KtfmtToolchain {
    /** Pinned `com.facebook:ktfmt` version. */
    public const val VERSION: String = "0.64"

    internal const val SHA256: String =
        "5b3d5286fd2defcc7dc8e28c21ddf156cc6b2d8682bdcd929ce4333e7a6201f2"

    internal const val JAR_NAME: String = "ktfmt-$VERSION-with-dependencies.jar"

    internal const val URL: String =
        "https://repo1.maven.org/maven2/com/facebook/ktfmt/$VERSION/$JAR_NAME"

    /**
     * Returns the pinned `ktfmt` jar, downloading it once into [cacheDir] and verifying its SHA-256
     * against [SHA256]. Throws [crow.build.resolve.DependencyResolutionException] when the jar
     * cannot be fetched or its checksum does not match.
     */
    public fun jar(cacheDir: File = MavenResolver.defaultCacheDir()): File =
        jar(cacheDir = cacheDir, url = URL, sha256 = SHA256)

    internal fun jar(
        cacheDir: File,
        url: String,
        sha256: String,
        sharedCacheDir: File = MavenResolver.defaultCacheDir(),
    ): File =
        sharedCopy(sharedCacheDir, cacheDir, sha256)
            ?: MavenResolver(cacheDir = cacheDir).fetchVerified(url, JAR_NAME, sha256)

    /**
     * Reuses the user cache's verified copy when a test or isolated `CROW_HOME` has its own
     * [cacheDir]. The file is addressed and verified by [sha256], so the bytes are identical and
     * isolated runs avoid re-downloading the ~68 MB uberjar.
     */
    private fun sharedCopy(sharedCacheDir: File, cacheDir: File, sha256: String): File? {
        if (sharedCacheDir.canonicalFile == cacheDir.canonicalFile) return null
        val jar = File(sharedCacheDir, "artifacts/$sha256/$JAR_NAME")
        return jar.takeIf { it.isFile && CrowLock.sha256Hex(it).equals(sha256, ignoreCase = true) }
    }
}
