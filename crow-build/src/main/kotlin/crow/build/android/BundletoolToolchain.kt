package crow.build.android

import crow.build.resolve.DownloadProgressTracker
import crow.build.resolve.MavenResolver
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong

/**
 * Pinned `bundletool` library downloaded once into Crow's cache and verified by SHA-256
 * (`docs/proposal/AGENTIC-CLOUD.md §5.5, §5.6`).
 *
 * Used by `crow build --release --bundle` / `--apks`, `checkBuildParity`, and pre-fetched by
 * `crow setup --headless`.
 */
public object BundletoolToolchain {
    /** Pinned Google bundletool release version. */
    public const val VERSION: String = "1.18.3"

    internal const val SHA256: String =
        "a099cfa1543f55593bc2ed16a70a7c67fe54b1747bb7301f37fdfd6d91028e29"

    internal const val URL: String =
        "https://github.com/google/bundletool/releases/download/$VERSION/bundletool-all-$VERSION.jar"

    private const val JAR_NAME: String = "bundletool-all-$VERSION.jar"
    private const val PROGRESS_INTERVAL_MS: Long = 100L

    /** Returns `true` when the verified `bundletool` jar is already cached locally. */
    internal fun isCached(
        cacheDir: File,
        sharedCacheDir: File = MavenResolver.defaultCacheDir(),
        sha256: String = SHA256,
    ): Boolean {
        val local = File(cacheDir, "artifacts/$sha256/$JAR_NAME")
        if (local.isFile) return true
        if (sharedCacheDir.canonicalFile != cacheDir.canonicalFile) {
            val shared = File(sharedCacheDir, "artifacts/$sha256/$JAR_NAME")
            if (shared.isFile) return true
        }
        return false
    }

    /**
     * Ensures the SHA-256-verified `bundletool-all-<VERSION>.jar` exists in [cacheDir] and returns
     * its file path. Reuses a verified copy from the shared cache directory when available.
     */
    public fun ensureJar(
        cacheDir: File = MavenResolver.defaultCacheDir(),
        locked: Boolean = false,
        onProgress: (String) -> Unit = {},
    ): File =
        ensureJar(
            cacheDir = cacheDir,
            locked = locked,
            url = URL,
            sha256 = SHA256,
            sharedCacheDir = MavenResolver.defaultCacheDir(),
            onProgress = onProgress,
        )

    internal fun ensureJar(
        cacheDir: File,
        locked: Boolean = false,
        url: String = URL,
        sha256: String = SHA256,
        sharedCacheDir: File = MavenResolver.defaultCacheDir(),
        onProgress: (String) -> Unit = {},
    ): File {
        BuildCancellation.checkCancelled()
        val local = File(cacheDir, "artifacts/$sha256/$JAR_NAME")
        if (local.isFile && MavenResolver.cachedSha256Hex(local).equals(sha256, ignoreCase = true)) {
            return local
        }
        sharedCopy(sharedCacheDir, cacheDir, sha256)?.let { return it }
        if (locked) {
            throw IllegalStateException(
                "Missing cached bundletool $VERSION ($JAR_NAME) at ${local.absolutePath} while running with --locked. " +
                    "Run 'crow setup --headless' or build once while online."
            )
        }
        val lastEmitMs = AtomicLong(0L)
        return MavenResolver(cacheDir = cacheDir)
            .fetchVerified(
                url = url,
                fileName = JAR_NAME,
                sha256 = sha256,
                onDownloadProgress = { downloaded, total ->
                    val now = System.currentTimeMillis()
                    val prev = lastEmitMs.get()
                    if (
                        (prev == 0L || now - prev >= PROGRESS_INTERVAL_MS) &&
                            lastEmitMs.compareAndSet(prev, now)
                    ) {
                        val knownTotal = if (total > 0L && downloaded <= total) total else null
                        val msg =
                            if (knownTotal != null) {
                                "Downloading bundletool $VERSION (${DownloadProgressTracker.formatDecimalBytes(downloaded)} / ${DownloadProgressTracker.formatDecimalBytes(knownTotal)})"
                            } else {
                                "Downloading bundletool $VERSION"
                            }
                        onProgress(msg)
                    }
                },
            )
    }

    private fun sharedCopy(sharedCacheDir: File, cacheDir: File, sha256: String): File? {
        if (sharedCacheDir.canonicalFile == cacheDir.canonicalFile) return null
        val shared = File(sharedCacheDir, "artifacts/$sha256/$JAR_NAME")
        if (!shared.isFile) return null
        if (!MavenResolver.cachedSha256Hex(shared).equals(sha256, ignoreCase = true)) return null
        val dest = File(cacheDir, "artifacts/$sha256/$JAR_NAME")
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, "$JAR_NAME.copy-${ProcessHandle.current().pid()}-${System.nanoTime()}")
        return try {
            Files.copy(shared.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
            try {
                Files.move(
                    tmp.toPath(),
                    dest.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            dest
        } finally {
            if (tmp.exists()) {
                try {
                    tmp.delete()
                } catch (_: Throwable) {}
            }
        }
    }
}
