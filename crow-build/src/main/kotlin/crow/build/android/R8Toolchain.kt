package crow.build.android

import crow.build.resolve.DownloadProgressTracker
import crow.build.resolve.MavenResolver
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * The D8/R8 that crow-build dexes and shrinks with: the version the AGP of Crow's ship path runs
 * (`docs/proposal/BUILD-PATHS.md`), so a `crow dev` build has the same bytecode as a Gradle build:
 * the same API stubs for older devices, the same desugaring. The SDK build-tools ship an older D8.
 *
 * `gradle checkBuildParity` fails when AGP's version moves away from [VERSION]; update [VERSION]
 * and [SHA256] together (the SHA-1 Google Maven publishes next to the jar confirms a download).
 */
public object R8Toolchain {
    /** The R8 version AGP 9.5.3 runs. */
    public const val VERSION: String = "9.5.29"

    internal const val SHA256: String =
        "f8c762ff84640b10083b934a47278758a7665977e618fab0c927fff00521dea3"

    internal const val URL: String =
        "https://dl.google.com/dl/android/maven2/com/android/tools/r8/$VERSION/r8-$VERSION.jar"

    private const val PROGRESS_INTERVAL_MS: Long = 100L

    /**
     * Returns `true` when the verified R8 jar is already present locally in [cacheDir] or
     * [sharedCacheDir] so callers know whether fetching it will hit the network.
     */
    internal fun isCached(
        cacheDir: File,
        sharedCacheDir: File = MavenResolver.defaultCacheDir(),
        sha256: String = SHA256,
    ): Boolean = cachedJarOrNull(cacheDir, sharedCacheDir, sha256) != null

    /**
     * Returns the locally cached R8 jar without hitting the network, or `null` when absent.
     */
    internal fun cachedJarOrNull(
        cacheDir: File,
        sharedCacheDir: File = MavenResolver.defaultCacheDir(),
        sha256: String = SHA256,
    ): File? {
        val local = File(cacheDir, "artifacts/$sha256/r8-$VERSION.jar")
        if (local.isFile && MavenResolver.isFileVerified(local, sha256)) return local
        return sharedCopy(sharedCacheDir, cacheDir, sha256)
    }

    /**
     * The pinned R8 jar, downloaded once into [cacheDir] and checked against [SHA256]. When it
     * can't be had (offline before the first download), returns [fallback] (the SDK build-tools
     * `d8.jar`) and tells [onFallback] why, so the difference is never silent.
     */
    public fun jar(cacheDir: File, fallback: File, onFallback: (String) -> Unit): File =
        jar(cacheDir, fallback, onFallback, URL, SHA256)

    internal fun jar(
        cacheDir: File,
        fallback: File,
        onFallback: (String) -> Unit,
        url: String = URL,
        sha256: String = SHA256,
        sharedCacheDir: File = MavenResolver.defaultCacheDir(),
        onProgress: (String) -> Unit = {},
        onProgressEvent: (BuildProgressEvent) -> Unit = {},
    ): File =
        try {
            sharedCopy(sharedCacheDir, cacheDir, sha256)
                ?: run {
                    val lastEmitMs = AtomicLong(0L)
                    val jarName = "r8-$VERSION.jar"
                    MavenResolver(cacheDir = cacheDir)
                        .fetchVerified(
                            url = url,
                            fileName = jarName,
                            sha256 = sha256,
                            onDownloadProgress = { downloaded, total ->
                                val now = System.currentTimeMillis()
                                val prev = lastEmitMs.get()
                                if (
                                    (prev == 0L || now - prev >= PROGRESS_INTERVAL_MS) &&
                                        lastEmitMs.compareAndSet(prev, now)
                                ) {
                                    val knownTotal =
                                        if (total > 0L && downloaded <= total) total else null
                                    val msg =
                                        if (knownTotal != null) {
                                            "Downloading D8/R8 $VERSION (${DownloadProgressTracker.formatDecimalBytes(downloaded)} / ${DownloadProgressTracker.formatDecimalBytes(knownTotal)})"
                                        } else if (downloaded > 0L) {
                                            "Downloading D8/R8 $VERSION (${DownloadProgressTracker.formatDecimalBytes(downloaded)})"
                                        } else {
                                            "Downloading D8/R8 $VERSION"
                                        }
                                    onProgress(msg)
                                    onProgressEvent(
                                        BuildProgressEvent(
                                            phase = "dex-toolchain",
                                            message = msg,
                                            percent = 81,
                                            status = BuildProgressEvent.STATUS_RUNNING,
                                            bytesDone = downloaded.takeIf { it > 0L || knownTotal != null },
                                            bytesTotal = knownTotal,
                                            label = "Downloading D8/R8 $VERSION",
                                        )
                                    )
                                }
                            },
                        )
                }
        } catch (e: BuildCancelledException) {
            throw e
        } catch (e: Exception) {
            onFallback(
                "Using the SDK build-tools D8 (${fallback.absolutePath}): R8 $VERSION unavailable (${e.message})"
            )
            fallback
        }

    /**
     * The user cache's verified copy, when this build has its own cache (tests and isolated
     * builds). The jar is addressed by its checksum, so the copy is the same file; without this
     * every such build downloaded the 20 MB jar again.
     */
    private fun sharedCopy(sharedCacheDir: File, cacheDir: File, sha256: String): File? {
        if (sharedCacheDir.canonicalFile == cacheDir.canonicalFile) return null
        val jar = File(sharedCacheDir, "artifacts/$sha256/r8-$VERSION.jar")
        return jar.takeIf { MavenResolver.isFileVerified(it, sha256) }
    }
}
