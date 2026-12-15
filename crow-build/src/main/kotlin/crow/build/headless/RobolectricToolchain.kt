package crow.build.headless

import crow.build.android.BuildCancellation
import crow.build.android.BuildCancelledException
import crow.codegen.CrowVersion
import crow.build.resolve.CrowLock
import crow.build.resolve.DependencyResolutionException
import crow.build.resolve.MavenResolver
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Resolves, verifies, and caches Robolectric's offline Android 15 (SDK 35) instrumented framework
 * jar (`android-all-instrumented`) for zero-Gradle headless tests, `crow preview --out`, and the
 * `crow dev --headless` device (`DX-TESTING-0.1.1.md §2.4`, `AGENTIC-CLOUD.md §3`).
 *
 * SDK 35 is pinned by default because it runs on both Java 17 and Java 21 while supporting full
 * AGSL shaders, `RenderEffect` blur, and Lens `Modifier.glass` in host HWUI/Skia. The jar
 * (~197 MB; ~360 MB total with `nativeruntime-dist-compat` and Robolectric dependencies) is cached
 * once globally under `<cacheDir>/robolectric/sdk-35/`, verified against [SHA256], and reused from
 * `~/.m2` when a matching copy is already present.
 */
public object RobolectricToolchain {
    /** Default Android API level pinned for Robolectric headless execution. */
    public const val DEFAULT_SDK: Int = 35

    /** Maven group ID of the Robolectric offline framework jar. */
    public const val ARTIFACT_GROUP: String = "org.robolectric"

    /** Maven artifact ID of the Robolectric offline framework jar. */
    public const val ARTIFACT_NAME: String = "android-all-instrumented"

    /** Pinned SDK 35 `android-all-instrumented` artifact version for Robolectric 4.18.1. */
    public const val ARTIFACT_VERSION: String = "15-robolectric-14663667-2-i7"

    /** File name expected by Robolectric's `LocalDependencyResolver` (`-Drobolectric.dependency.dir`). */
    public const val JAR_NAME: String = "$ARTIFACT_NAME-$ARTIFACT_VERSION.jar"

    internal const val SHA256: String =
        "725bfeef52877008fda3ee2ab764577f50d4195ac8954ee54b937f1266bf48bb"

    internal const val URL: String =
        "https://repo1.maven.org/maven2/org/robolectric/$ARTIFACT_NAME/$ARTIFACT_VERSION/$JAR_NAME"

    private const val MAVEN_CENTRAL_PREFIX: String = "https://repo1.maven.org/maven2/"
    private const val GOOGLE_MAVEN_CENTRAL_MIRROR_PREFIX: String =
        "https://maven-central.storage-download.googleapis.com/maven2/"
    private const val ESTIMATED_TOTAL_RUNTIME_MB: Int = 360
    private const val PROGRESS_INTERVAL_MS: Long = 400L

    private data class VerifiedStamp(val length: Long, val lastModified: Long, val sha256: String)

    private val verifiedFiles = ConcurrentHashMap<String, VerifiedStamp>()
    private val tmpCounter = AtomicLong(0L)

    private val httpClient: HttpClient by lazy {
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()
    }

    /** Returns the offline SDK directory under [cacheDir] passed to `-Drobolectric.dependency.dir`. */
    public fun sdkDir(cacheDir: File = MavenResolver.defaultCacheDir()): File =
        File(cacheDir, "robolectric/sdk-$DEFAULT_SDK")

    /**
     * Ensures the SHA-256-verified SDK 34 `android-all-instrumented` jar exists in
     * `<cacheDir>/robolectric/sdk-34/` and returns that directory.
     *
     * Lookup order:
     * 1. Verified copy already in `<cacheDir>/robolectric/sdk-34/`.
     * 2. Verified copy in Crow's shared default cache (reused for isolated test caches).
     * 3. Matching verified copy in `~/.m2/repository/org/robolectric/android-all-instrumented/...`.
     * 4. Streaming download from Maven Central with SHA-256 verification and progress updates
     *    (refused with a clear offline error when [locked] is `true`).
     */
    public fun ensureOfflineSdkDir(
        cacheDir: File = MavenResolver.defaultCacheDir(),
        locked: Boolean = false,
        onProgress: (String) -> Unit = {},
    ): File =
        ensureOfflineSdkDir(
            cacheDir = cacheDir,
            locked = locked,
            onProgress = onProgress,
            url = URL,
            sha256 = SHA256,
            sharedCacheDir = MavenResolver.defaultCacheDir(),
            m2RepoDir = defaultM2Repository(),
        )

    internal fun ensureOfflineSdkDir(
        cacheDir: File,
        locked: Boolean,
        onProgress: (String) -> Unit = {},
        url: String = URL,
        sha256: String = SHA256,
        sharedCacheDir: File = MavenResolver.defaultCacheDir(),
        m2RepoDir: File = defaultM2Repository(),
    ): File {
        BuildCancellation.checkCancelled()
        val targetDir = sdkDir(cacheDir)
        val targetJar = File(targetDir, JAR_NAME)

        // 1. Already present and verified in this cache.
        if (isVerifiedCopy(targetJar, sha256)) {
            return targetDir
        }

        // 2. Reuse verified copy from the shared default Crow cache (e.g. isolated test caches).
        if (sharedCacheDir.canonicalFile != cacheDir.canonicalFile) {
            val sharedJar = File(sdkDir(sharedCacheDir), JAR_NAME)
            if (isVerifiedCopy(sharedJar, sha256)) {
                copyAtomically(sharedJar, targetJar, sha256)
                return targetDir
            }
        }

        // 3. Reuse matching verified copy from ~/.m2 if already present.
        val m2Jar =
            File(
                m2RepoDir,
                "${ARTIFACT_GROUP.replace('.', '/')}/$ARTIFACT_NAME/$ARTIFACT_VERSION/$JAR_NAME",
            )
        if (isVerifiedCopy(m2Jar, sha256)) {
            onProgress("Reusing cached Android 15 headless runtime from ~/.m2")
            copyAtomically(m2Jar, targetJar, sha256)
            return targetDir
        }

        // 4. Network download is needed; honor --locked.
        if (locked) {
            throw DependencyResolutionException(
                "Missing cached Android 15 headless runtime ($ARTIFACT_GROUP:$ARTIFACT_NAME:$ARTIFACT_VERSION / $JAR_NAME) " +
                    "at ${targetJar.absolutePath} while running with --locked. " +
                    "Re-run once without --locked while online to download and cache it, or place the verified jar there."
            )
        }

        downloadVerified(
            url = url,
            targetJar = targetJar,
            expectedSha256 = sha256,
            onProgress = onProgress,
        )
        return targetDir
    }

    /**
     * Checks whether a project's own `src/test/resources/robolectric.properties` requests Android
     * SDK 36+ while running on a JDK older than Java 21 (which Robolectric's SDK 36 jars
     * require), and fails fast with an actionable message naming Java 21.
     */
    public fun validateProjectRobolectricProperties(
        projectDir: File,
        javaFeatureVersion: Int = Runtime.version().feature(),
    ) {
        val propsFile = File(projectDir, "src/test/resources/robolectric.properties")
        if (!propsFile.isFile) return
        val props = Properties()
        try {
            propsFile.inputStream().use(props::load)
        } catch (_: Throwable) {
            return
        }
        val rawSdk = props.getProperty("sdk")?.trim().orEmpty()
        if (rawSdk.isEmpty()) return
        val requestedSdks =
            rawSdk
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .mapNotNull { it.toIntOrNull() }
        val highSdk = requestedSdks.firstOrNull { it >= 36 }
        if (highSdk != null && javaFeatureVersion < 21) {
            throw IllegalStateException(
                "src/test/resources/robolectric.properties configures sdk=$highSdk, which requires Java 21 " +
                    "(current JVM is Java $javaFeatureVersion). " +
                    "Install/use Java 21 or set sdk=$DEFAULT_SDK in src/test/resources/robolectric.properties."
            )
        }
    }

    private fun downloadVerified(
        url: String,
        targetJar: File,
        expectedSha256: String,
        onProgress: (String) -> Unit,
    ) {
        targetJar.parentFile?.mkdirs()
        val tmp =
            File(
                targetJar.parentFile,
                "$JAR_NAME.tmp-${ProcessHandle.current().pid()}-${tmpCounter.incrementAndGet()}",
            )
        onProgress("Downloading Android 15 headless runtime ($ESTIMATED_TOTAL_RUNTIME_MB MB)…")
        try {
            var activeUrl = url
            var resp = sendDownloadRequest(activeUrl, targetJar)
            if (resp.statusCode() == 429 && activeUrl.startsWith(MAVEN_CENTRAL_PREFIX)) {
                try {
                    resp.body().close()
                } catch (_: Throwable) {}
                activeUrl =
                    GOOGLE_MAVEN_CENTRAL_MIRROR_PREFIX + activeUrl.removePrefix(MAVEN_CENTRAL_PREFIX)
                resp = sendDownloadRequest(activeUrl, targetJar)
            }
            if (resp.statusCode() != 200) {
                try {
                    resp.body().close()
                } catch (_: Throwable) {}
                throw DependencyResolutionException(
                    "HTTP ${resp.statusCode()} downloading Android 15 headless runtime ($JAR_NAME) from $activeUrl"
                )
            }
            val totalBytes = resp.headers().firstValueAsLong("content-length").orElse(-1L)
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastEmitMs = System.currentTimeMillis()
            resp.body().use { input ->
                tmp.outputStream().buffered(64 * 1024).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        BuildCancellation.checkCancelled()
                        val read = input.read(buf)
                        if (read < 0) break
                        digest.update(buf, 0, read)
                        output.write(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= PROGRESS_INTERVAL_MS) {
                            lastEmitMs = now
                            val dlMb = downloaded / (1024L * 1024L)
                            if (totalBytes > 0L) {
                                val totalMb = maxOf(1L, totalBytes / (1024L * 1024L))
                                onProgress(
                                    "Downloading Android 15 headless runtime ($dlMb / $totalMb MB)…"
                                )
                            } else {
                                onProgress(
                                    "Downloading Android 15 headless runtime ($dlMb MB)…"
                                )
                            }
                        }
                    }
                }
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
                throw DependencyResolutionException(
                    "Checksum mismatch for downloaded $JAR_NAME from $activeUrl: expected $expectedSha256, actual $actualSha"
                )
            }
            moveAtomically(tmp, targetJar)
            verifiedFiles[targetJar.canonicalPath] =
                VerifiedStamp(targetJar.length(), targetJar.lastModified(), actualSha)
        } catch (t: Throwable) {
            if (tmp.exists()) {
                try {
                    tmp.delete()
                } catch (_: Throwable) {}
            }
            throw t
        }
    }

    private fun sendDownloadRequest(
        url: String,
        targetJar: File,
    ): HttpResponse<java.io.InputStream> {
        val req =
            HttpRequest.newBuilder(URI.create(url))
                .GET()
                .timeout(Duration.ofSeconds(60))
                .header("User-Agent", "crow-build/${CrowVersion.CURRENT}")
                .build()
        return try {
            httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw BuildCancelledException()
        } catch (e: Exception) {
            throw DependencyResolutionException(
                "Failed to download Android 15 headless runtime ($JAR_NAME) from $url: ${e.message}. " +
                    "Check network connectivity or pre-populate ${targetJar.absolutePath}.",
                e,
            )
        }
    }

    private fun isVerifiedCopy(file: File, expectedSha256: String): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        val key = file.canonicalPath
        val len = file.length()
        val mtime = file.lastModified()
        val existing = verifiedFiles[key]
        if (
            existing != null &&
                existing.length == len &&
                existing.lastModified == mtime &&
                existing.sha256.equals(expectedSha256, ignoreCase = true)
        ) {
            return true
        }
        val actual = CrowLock.sha256Hex(file)
        if (!actual.equals(expectedSha256, ignoreCase = true)) return false
        verifiedFiles[key] = VerifiedStamp(len, mtime, actual)
        return true
    }

    private fun copyAtomically(source: File, target: File, expectedSha256: String) {
        target.parentFile?.mkdirs()
        val tmp =
            File(
                target.parentFile,
                "$JAR_NAME.copy-${ProcessHandle.current().pid()}-${tmpCounter.incrementAndGet()}",
            )
        try {
            Files.copy(source.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
            moveAtomically(tmp, target)
            verifiedFiles[target.canonicalPath] =
                VerifiedStamp(target.length(), target.lastModified(), expectedSha256)
        } finally {
            if (tmp.exists()) {
                try {
                    tmp.delete()
                } catch (_: Throwable) {}
            }
        }
    }

    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun defaultM2Repository(): File = File(System.getProperty("user.home"), ".m2/repository")
}
