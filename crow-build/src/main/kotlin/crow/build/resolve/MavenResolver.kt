package crow.build.resolve

import crow.build.android.BuildCancellation
import crow.build.android.BuildCancelledException
import crow.build.android.BuildProgressEvent
import crow.build.daemon.DaemonDiscovery
import crow.codegen.CrowVersion
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.CrowManifest
import crow.codegen.manifest.DependencySpec
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.RepositorySpec
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/** Target/scope variant query for Gradle Module Metadata (`.module` v1.1) attribute matching. */
public data class ResolutionQuery(
    public val variantKey: String,
    public val preferredUsages: List<String>,
    public val preferredPlatforms: List<String>,
    public val preferredJvmEnvironments: List<String> = emptyList(),
    public val nativeTarget: String? = null,
) {
    public companion object {
        public val AndroidCompile: ResolutionQuery =
            ResolutionQuery(
                variantKey = "android-compile",
                preferredUsages =
                    listOf("java-api", "kotlin-api", "java-runtime", "kotlin-runtime"),
                preferredPlatforms = listOf("androidJvm", "jvm"),
                preferredJvmEnvironments = listOf("android", "standard-jvm"),
            )

        public val AndroidRuntime: ResolutionQuery =
            ResolutionQuery(
                variantKey = "android-runtime",
                preferredUsages =
                    listOf("java-runtime", "kotlin-runtime", "java-api", "kotlin-api"),
                preferredPlatforms = listOf("androidJvm", "jvm"),
                preferredJvmEnvironments = listOf("android", "standard-jvm"),
            )

        /**
         * Test runtime query used by `crow test` (`manifest.dependencies` plus
         * `manifest.testDependencies`). Kept under its own `crow.lock` variant (`"android-test"`)
         * so `crow build` and `crow test` share one lockfile without clobbering each other's extra
         * dependencies.
         */
        public val AndroidTest: ResolutionQuery =
            ResolutionQuery(
                variantKey = "android-test",
                preferredUsages =
                    listOf("java-runtime", "kotlin-runtime", "java-api", "kotlin-api"),
                preferredPlatforms = listOf("androidJvm", "jvm"),
                preferredJvmEnvironments = listOf("android", "standard-jvm"),
            )
    }
}

/** A single resolved binary artifact (JAR, AAR, or KLIB) cached on disk with its SHA-256 digest. */
public data class ResolvedArtifact(
    public val group: String,
    public val artifact: String,
    public val version: String,
    public val packaging: String,
    public val url: String,
    public val sha256: String,
    public val localFile: File,
    public val metadataKind: String,
    public val dependencies: List<String>,
    public val unpackedAar: UnpackedAar? = null,
) {
    /** Canonical `"group:artifact:version"` Maven coordinate. */
    public val gav: String
        get() = "$group:$artifact:$version"

    /** Canonical `"group:artifact"` key. */
    public val ga: String
        get() = "$group:$artifact"
}

/** Complete resolved dependency graph for a target, including updated [CrowLock]. */
public data class ResolvedGraph(
    public val lock: CrowLock,
    public val artifacts: List<ResolvedArtifact>,
    public val localProjects: List<File>,
) {
    /**
     * All JVM/Android `.jar` classpath files (plain JARs + unpacked AAR `classes.jar` and `libs`
     * JARs).
     */
    public val classpathJars: List<File>
        get() = buildList {
            for (art in artifacts) {
                val aar = art.unpackedAar
                if (aar != null) {
                    addAll(aar.jars)
                } else if (art.localFile.extension.equals("jar", ignoreCase = true)) {
                    add(art.localFile)
                }
            }
        }
            .distinctBy { it.canonicalPath }

    /** All unpacked Android `.aar` libraries in deterministic order. */
    public val unpackedAars: List<UnpackedAar>
        get() = artifacts.mapNotNull { it.unpackedAar }
}

/**
 * Structured incremental progress snapshot emitted by [MavenResolver] during cold metadata
 * discovery or binary artifact downloads. Never emitted for cache hits.
 */
internal data class ResolveProgress(
    val message: String,
    val label: String? = null,
    val done: Long? = null,
    val total: Long? = null,
    val bytesDone: Long? = null,
    val bytesTotal: Long? = null,
    val item: String? = null,
    val unit: String? = null,
) {
    fun toBuildProgressEvent(phase: String, percent: Int): BuildProgressEvent =
        BuildProgressEvent(
            phase = phase,
            message = message,
            percent = percent,
            status = BuildProgressEvent.STATUS_RUNNING,
            done = done,
            total = total,
            bytesDone = bytesDone,
            bytesTotal = bytesTotal,
            item = item,
            unit = unit,
            label = label,
        )
}

/**
 * Aggregates per-artifact download bytes and completion counts across parallel HTTP transfers,
 * throttling emitted [ResolveProgress] snapshots and only reporting `bytesTotal` once every
 * artifact in the batch has a reliable, non-exceeded `Content-Length`.
 */
internal class DownloadProgressTracker(
    private val total: Int,
    firstItem: String,
    private val minIntervalNs: Long = DEFAULT_INTERVAL_NS,
    private val clockNs: () -> Long = System::nanoTime,
    private val onEmit: (ResolveProgress) -> Unit,
) {
    private val lock = Any()
    private val bytesDoneByIndex = LongArray(total)
    private val bytesTotalByIndex = LongArray(total) { -1L }
    private val completedByIndex = BooleanArray(total)
    private val activeItemByIndex = arrayOfNulls<String>(total)
    private var completedCount: Int = 0
    private var currentItem: String = firstItem
    private var lastEmitNs: Long = 0L
    private var emittedAny: Boolean = false

    fun emitStart() {
        if (total <= 0) return
        val snap =
            synchronized(lock) {
                lastEmitNs = clockNs()
                emittedAny = true
                snapshotLocked()
            }
        onEmit(snap)
    }

    fun onChunk(index: Int, item: String, downloadedBytes: Long, contentLength: Long) {
        if (index !in 0 until total) return
        val snap =
            synchronized(lock) {
                bytesDoneByIndex[index] = downloadedBytes.coerceAtLeast(0L)
                bytesTotalByIndex[index] = if (contentLength >= 0L) contentLength else -1L
                activeItemByIndex[index] = item
                currentItem = item
                val now = clockNs()
                if (!emittedAny || now - lastEmitNs >= minIntervalNs) {
                    lastEmitNs = now
                    emittedAny = true
                    snapshotLocked()
                } else {
                    null
                }
            }
        if (snap != null) onEmit(snap)
    }

    fun onComplete(index: Int, item: String, finalSize: Long) {
        if (index !in 0 until total) return
        val snap =
            synchronized(lock) {
                val safeSize = finalSize.coerceAtLeast(0L)
                if (safeSize > bytesDoneByIndex[index]) {
                    bytesDoneByIndex[index] = safeSize
                }
                if (bytesTotalByIndex[index] < 0L) {
                    bytesTotalByIndex[index] = safeSize
                }
                activeItemByIndex[index] = null
                if (!completedByIndex[index]) {
                    completedByIndex[index] = true
                    completedCount++
                }
                currentItem = activeItemByIndex.firstOrNull { it != null } ?: item
                val now = clockNs()
                if (!emittedAny || completedCount == total || now - lastEmitNs >= minIntervalNs) {
                    lastEmitNs = now
                    emittedAny = true
                    snapshotLocked()
                } else {
                    null
                }
            }
        if (snap != null) onEmit(snap)
    }

    private fun snapshotLocked(): ResolveProgress {
        var sumDone = 0L
        var sumTotal = 0L
        var allKnown = total > 0
        for (i in 0 until total) {
            sumDone += bytesDoneByIndex[i]
            val t = bytesTotalByIndex[i]
            if (t < 0L) {
                allKnown = false
            } else {
                sumTotal += t
            }
        }
        val knownTotal: Long? =
            if (allKnown && sumTotal > 0L && sumDone <= sumTotal) sumTotal else null
        val reportedDoneBytes: Long? = if (sumDone > 0L || knownTotal != null) sumDone else null
        val sizePart =
            when {
                knownTotal != null ->
                    "${formatDecimalBytes(sumDone)} / ${formatDecimalBytes(knownTotal)}"
                sumDone > 0L -> formatDecimalBytes(sumDone)
                else -> null
            }
        val msg =
            if (sizePart != null) {
                "Downloading $completedCount/$total ($sizePart): $currentItem"
            } else {
                "Downloading $completedCount/$total: $currentItem"
            }
        return ResolveProgress(
            message = msg,
            label = "Downloading",
            done = completedCount.toLong(),
            total = total.toLong(),
            bytesDone = reportedDoneBytes,
            bytesTotal = knownTotal,
            item = currentItem,
        )
    }

    companion object {
        const val DEFAULT_INTERVAL_NS: Long = 100_000_000L

        /** Decimal byte formatting matching `crow-cli/src/human.rs` (`512 B`, `1.4 KB`, `3.1 MB`). */
        fun formatDecimalBytes(bytes: Long): String {
            val safe = bytes.coerceAtLeast(0L)
            return when {
                safe < 1_000L -> "$safe B"
                safe < 1_000_000L ->
                    String.format(java.util.Locale.US, "%.1f KB", safe / 1_000.0)
                safe < 1_000_000_000L ->
                    String.format(java.util.Locale.US, "%.1f MB", safe / 1_000_000.0)
                else ->
                    String.format(java.util.Locale.US, "%.1f GB", safe / 1_000_000_000.0)
            }
        }
    }
}

/** Thrown when dependency resolution or `--locked` verification fails. */
public class DependencyResolutionException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

/**
 * Zero-Gradle Maven + Gradle Module Metadata (`.module` JSON v1.1) + POM + BOM + `mavenLocal` +
 * `.aar` dependency resolver (`BUILD.md §5`).
 */
public class MavenResolver(
    public val cacheDir: File = defaultCacheDir(),
    public val mavenLocalDir: File = File(System.getProperty("user.home"), ".m2/repository"),
    private val httpClient: HttpClient = defaultHttpClient,
) {
    /**
     * How long a response body may go without a single new byte before the download fails.
     * `HttpRequest.timeout` only bounds the wait for headers, so a body that stops arriving used to
     * block forever (a stalled R8 download hung a test run for 12 minutes, 2026-11-30). This is an
     * idle limit, not a total one: a large jar on a slow but working network still finishes.
     */
    internal var bodyStallTimeout: Duration = Duration.ofSeconds(30)

    /**
     * Pauses between attempts of a download that failed transiently (a stall, a connection error,
     * or HTTP 408/429/5xx): one attempt more than there are pauses. Public repositories and home
     * networks drop a request now and then; a first build must not fail on one such blip.
     */
    internal var retryDelays: List<Duration> = listOf(Duration.ofSeconds(1), Duration.ofSeconds(4))

    /**
     * How long a negative HTTP 404/410 metadata lookup stays cached in memory and on disk so
     * repeated cold resolutions don't re-query absent `.module` files or non-matching repositories.
     */
    internal var negativeCacheTtl: Duration = Duration.ofHours(24)

    /**
     * Racy-clean window for mutable local `file:` (`mavenLocal`) artifacts: a file modified within
     * this window is always re-hashed to catch same-tick republishes with identical size/mtime;
     * older unchanged files reuse the in-memory `(path, size, mtimeNanos, fileKey)` verification
     * memo.
     */
    internal var racyCleanWindowMs: Long = DEFAULT_RACY_CLEAN_WINDOW_MS

    /**
     * Number of on-disk SHA-256 computations performed by this resolver instance (used by tests to
     * assert zero redundant re-hashing on warm lock runs).
     */
    internal val hashComputations = AtomicInteger(0)

    /** Maximum concurrent metadata/artifact fetches (tests may lower or verify concurrency). */
    internal var maxConcurrentFetches: Int = MAX_CONCURRENT_FETCHES

    /**
     * Pauses after an HTTP 429 (rate limited), used before [retryDelays]: Maven Central throttles
     * busy addresses (shared CI runners) for longer than a blip, and a few seconds aren't enough. A
     * `Retry-After` in seconds, up to [MAX_RETRY_AFTER], stretches a pause.
     */
    internal var rateLimitDelays: List<Duration> =
        listOf(5, 15, 30, 60).map { Duration.ofSeconds(it.toLong()) }

    private data class ModuleDep(
        val group: String,
        val artifact: String,
        val version: String?,
        val excludes: Set<String> = emptySet(),
    )

    private data class ParsedModuleVariant(
        val name: String,
        val attributes: Map<String, String>,
        val files: List<Pair<String, String>>, // name to relative url
        val dependencies: List<ModuleDep>,
        val dependencyConstraints: Map<String, String> = emptyMap(),
        val availableAtUrl: String?,
        val availableAtGroup: String?,
        val availableAtModule: String?,
        val availableAtVersion: String?,
    )

    private data class ParsedMetadata(
        val kind: String, // "module" or "pom"
        val packaging: String,
        val artifactUrl: String?,
        val artifactFileName: String?,
        val dependencies: List<ModuleDep>,
        val bomConstraints: Map<String, String>,
        val properties: Map<String, String> = emptyMap(),
    )

    /**
     * Resolves all dependencies declared in [manifest] for [query], optionally enforcing [locked]
     * mode against [existingLock], and returns a deterministic [ResolvedGraph].
     */
    public fun resolve(
        projectDir: File,
        manifest: CrowManifest,
        query: ResolutionQuery,
        extraDependencies: Map<String, DependencySpec> = emptyMap(),
        existingLock: CrowLock? = null,
        locked: Boolean = false,
    ): ResolvedGraph =
        resolve(
            projectDir = projectDir,
            manifest = manifest,
            query = query,
            extraDependencies = extraDependencies,
            existingLock = existingLock,
            locked = locked,
            onResolveProgress = {},
        )

    /**
     * Internal entry point emitting structured [ResolveProgress] updates during cold metadata
     * discovery and remote binary downloads (never for cache hits).
     */
    internal fun resolve(
        projectDir: File,
        manifest: CrowManifest,
        query: ResolutionQuery,
        extraDependencies: Map<String, DependencySpec> = emptyMap(),
        existingLock: CrowLock? = null,
        locked: Boolean = false,
        onResolveProgress: (ResolveProgress) -> Unit,
    ): ResolvedGraph =
        ThrottleNotices.with(ThrottleNotices(onResolveProgress)) {
            resolveReporting(
                projectDir,
                manifest,
                query,
                extraDependencies,
                existingLock,
                locked,
                onResolveProgress,
            )
        }

    private fun resolveReporting(
        projectDir: File,
        manifest: CrowManifest,
        query: ResolutionQuery,
        extraDependencies: Map<String, DependencySpec>,
        existingLock: CrowLock?,
        locked: Boolean,
        onResolveProgress: (ResolveProgress) -> Unit,
    ): ResolvedGraph {
        if (locked) {
            val lock =
                existingLock
                    ?: throw DependencyResolutionException(
                        "Missing ${CrowLock.FILENAME} in ${projectDir.canonicalPath} while --locked is enabled."
                    )
            lock.verifyMatches(manifest)
        }

        val combinedDeps = LinkedHashMap<String, DependencySpec>()
        combinedDeps.putAll(manifest.dependencies)
        combinedDeps.putAll(extraDependencies)

        val localProjects = ArrayList<File>()
        val fastPathRequests = ArrayList<ModuleDep>()
        for ((rawCoord, spec) in combinedDeps) {
            val coord = ManifestLoader.normalizeDependencyCoordinate(rawCoord)
            when (spec) {
                is DependencySpec.LocalPath -> {
                    val rawPath = File(spec.path)
                    val dir =
                        (if (rawPath.isAbsolute) rawPath else File(projectDir, spec.path))
                            .canonicalFile
                    if (!dir.exists()) {
                        throw DependencyResolutionException(
                            "Local path dependency '$coord' not found at ${dir.absolutePath}"
                        )
                    }
                    localProjects += dir
                }
                is DependencySpec.Bom -> {
                    val (g, a) = splitGa(coord)
                    val ver =
                        manifest.overrides[coord]
                            ?: (if (g == "build.crow") manifest.crow.version else null)
                    fastPathRequests += ModuleDep(g, a, ver, spec.excludes.toSet())
                }
                is DependencySpec.Version -> {
                    val (g, a) = splitGa(coord)
                    val ver = manifest.overrides[coord] ?: spec.version
                    fastPathRequests += ModuleDep(g, a, ver, spec.excludes.toSet())
                }
            }
        }

        // Strict --locked mode: resolve exclusively from existingLock BEFORE any BOM or repository
        // metadata lookup (downloading cold-cache artifacts only from their locked URLs and
        // verifying SHA-256). Never fall through to mutable repository metadata or accept unlocked
        // artifacts.
        if (locked) {
            val lock = requireNotNull(existingLock)
            if (fastPathRequests.isEmpty()) {
                return ResolvedGraph(
                    lock = lock,
                    artifacts = emptyList(),
                    localProjects = localProjects,
                )
            }
            return tryResolveFromLock(
                lock = lock,
                query = query,
                localProjects = localProjects,
                rootRequests = fastPathRequests,
                allowDownload = true,
                strictVerify = true,
                onResolveProgress = onResolveProgress,
            )
                ?: throw DependencyResolutionException(
                    "crow.lock is missing one or more required artifacts for variant '${query.variantKey}' (--locked mode). " +
                        "Re-run without --locked to update crow.lock."
                )
        }

        // Fast path: warm lockfile with matching manifestHash & repositories & all reachable
        // artifacts cached locally. Runs BEFORE BOM lookup so warm builds/tests never touch remote
        // BOM metadata.
        val expectedRepoUrls = manifest.repositories.map { it.url }
        if (
            existingLock != null &&
                existingLock.manifestHash == manifest.manifestHash() &&
                existingLock.repositories == expectedRepoUrls
        ) {
            val fast =
                tryResolveFromLock(
                    lock = existingLock,
                    query = query,
                    localProjects = localProjects,
                    rootRequests = fastPathRequests,
                    allowDownload = false,
                    strictVerify = false,
                    onResolveProgress = onResolveProgress,
                )
            if (fast != null) return fast
        }

        val resolveStartNs = System.nanoTime()
        val progressLock = Any()
        var lastProgressNs = 0L
        fun maybeEmitMetaProgress(resolvedCount: Int, artifact: String) {
            val emit =
                synchronized(progressLock) {
                    val now = System.nanoTime()
                    val sinceStartMs = (now - resolveStartNs) / 1_000_000L
                    if (sinceStartMs < PROGRESS_INITIAL_DELAY_MS) return@synchronized false
                    val sinceLastMs = (now - lastProgressNs) / 1_000_000L
                    if (lastProgressNs != 0L && sinceLastMs < PROGRESS_INTERVAL_MS) {
                        return@synchronized false
                    }
                    lastProgressNs = now
                    true
                }
            if (emit) {
                val msg =
                    if (resolvedCount > 0) {
                        "Resolving dependencies ($resolvedCount resolved): $artifact"
                    } else {
                        "Resolving dependencies: $artifact"
                    }
                onResolveProgress(
                    ResolveProgress(
                        message = msg,
                        label = "Resolving dependencies",
                        done = resolvedCount.toLong().takeIf { it > 0L },
                        total = null,
                        item = artifact,
                        unit = if (resolvedCount > 0) "resolved" else null,
                    )
                )
            }
        }

        val rootRequests = ArrayList<ModuleDep>()
        val bomMap = HashMap<String, String>()

        // Load Crow BOM only when full resolution is actually needed.
        val needsBom = combinedDeps.values.any { it is DependencySpec.Bom }
        if (needsBom) {
            val loadedBom =
                loadBomConstraints(
                    group = "build.crow",
                    artifact = "crow-bom",
                    version = manifest.crow.version,
                    repositories = manifest.repositories,
                    projectDir = projectDir,
                )
            bomMap.putAll(loadedBom)
        }

        for ((rawCoord, spec) in combinedDeps) {
            val coord = ManifestLoader.normalizeDependencyCoordinate(rawCoord)
            when (spec) {
                is DependencySpec.LocalPath -> Unit
                is DependencySpec.Bom -> {
                    val (g, a) = splitGa(coord)
                    val ver =
                        manifest.overrides[coord]
                            ?: bomMap[coord]
                            ?: (if (g == "build.crow") manifest.crow.version else null)
                            ?: throw DependencyResolutionException(
                                "Cannot resolve BOM version for '$coord': not found in build.crow:crow-bom:${manifest.crow.version}"
                            )
                    rootRequests += ModuleDep(g, a, ver, spec.excludes.toSet())
                }
                is DependencySpec.Version -> {
                    val (g, a) = splitGa(coord)
                    val ver = manifest.overrides[coord] ?: spec.version
                    rootRequests += ModuleDep(g, a, ver, spec.excludes.toSet())
                }
            }
        }

        // Full transitive resolution with highest-version mediation and diamond exclude
        // intersection.
        val selectedVersion = LinkedHashMap<String, String>()
        val excludesByGa = HashMap<String, MutableSet<String>>()
        val metadataByGav = HashMap<String, ParsedMetadata>()
        val queue = ArrayDeque<ModuleDep>()
        val visitedGav = HashSet<String>()
        val pendingUnversioned = ArrayList<Pair<ModuleDep, Set<String>>>()

        fun enqueue(dep: ModuleDep, inheritedExcludes: Set<String>) {
            if (isExcluded(dep.group, dep.artifact, inheritedExcludes)) {
                return
            }
            val ga = "${dep.group}:${dep.artifact}"
            val ver =
                manifest.overrides[ga]
                    ?: dep.version?.takeIf { it.isNotBlank() }
                    ?: bomMap[ga]
            if (ver == null) {
                // Defer until sibling/transitive platform BOMs (e.g. Gradle Module Metadata
                // dependencyConstraints like bc-jdk18on-bom -> bcprov-jdk18on) populate bomMap.
                pendingUnversioned += dep to inheritedExcludes
                return
            }
            val pathExcludes =
                HashSet<String>(inheritedExcludes.size + dep.excludes.size).apply {
                    addAll(inheritedExcludes)
                    addAll(dep.excludes)
                }
            val existing = selectedVersion[ga]
            if (existing == null) {
                selectedVersion[ga] = ver
                excludesByGa[ga] = pathExcludes
                queue.addLast(dep.copy(version = ver, excludes = pathExcludes.toSet()))
            } else {
                val existingExcludes = excludesByGa.getOrPut(ga) { HashSet(pathExcludes) }
                val excludesShrunk = existingExcludes.retainAll(pathExcludes)
                val upgraded = compareVersions(ver, existing) > 0
                if (upgraded) {
                    selectedVersion[ga] = ver
                    queue.addLast(dep.copy(version = ver, excludes = existingExcludes.toSet()))
                } else if (excludesShrunk) {
                    // A second path reaches this GA without excluding some transitive dependency:
                    // re-visit the active version so previously excluded children can be traversed.
                    visitedGav.remove("$ga:$existing")
                    queue.addLast(dep.copy(version = existing, excludes = existingExcludes.toSet()))
                }
            }
        }

        for (r in rootRequests) enqueue(r, emptySet())

        var resolvedMetaCount = 0
        while (queue.isNotEmpty()) {
            BuildCancellation.checkCancelled()
            // Drain a wave of distinct unvisited GAVs to fetch metadata concurrently, then process
            // results in exact queue order so highest-version mediation and diamond exclude
            // intersection remain deterministic.
            val wave = ArrayList<Triple<ModuleDep, String, String>>()
            val waveGavs = HashSet<String>()
            val waveLimit = maxConcurrentFetches.coerceAtLeast(1)
            while (queue.isNotEmpty() && wave.size < waveLimit) {
                val cur = queue.removeFirst()
                val ga = "${cur.group}:${cur.artifact}"
                val activeVersion = selectedVersion[ga] ?: continue
                val gav = "$ga:$activeVersion"
                if (gav in visitedGav || !waveGavs.add(gav)) continue
                wave += Triple(cur, ga, gav)
            }
            if (wave.isEmpty()) continue

            val toFetch = wave.filter { (_, _, gav) -> gav !in metadataByGav }
            if (toFetch.size == 1) {
                val (cur, _, gav) = toFetch[0]
                val activeVersion = gav.substringAfterLast(':')
                maybeEmitMetaProgress(resolvedMetaCount, cur.artifact)
                metadataByGav[gav] =
                    resolveMetadata(
                        group = cur.group,
                        artifact = cur.artifact,
                        version = activeVersion,
                        repositories = manifest.repositories,
                        query = query,
                        projectDir = projectDir,
                    )
            } else if (toFetch.size > 1) {
                val waveDone = AtomicInteger(0)
                val baseResolved = resolvedMetaCount
                maybeEmitMetaProgress(baseResolved, toFetch.first().first.artifact)
                val fetched =
                    fetchInParallel(toFetch) { (cur, _, gav) ->
                        val activeVersion = gav.substringAfterLast(':')
                        val meta =
                            resolveMetadata(
                                group = cur.group,
                                artifact = cur.artifact,
                                version = activeVersion,
                                repositories = manifest.repositories,
                                query = query,
                                projectDir = projectDir,
                            )
                        val doneInWave = waveDone.incrementAndGet()
                        maybeEmitMetaProgress(baseResolved + doneInWave, cur.artifact)
                        gav to meta
                    }
                for ((gav, meta) in fetched) {
                    metadataByGav[gav] = meta
                }
            }

            for ((_, ga, gav) in wave) {
                // An earlier item in this wave may have upgraded this GA to a newer version; skip
                // the superseded version now and resolve the upgraded version in the next wave.
                if (selectedVersion[ga] != gav.substringAfterLast(':')) continue
                if (!visitedGav.add(gav)) continue
                val meta = metadataByGav[gav] ?: continue
                resolvedMetaCount++
                if (meta.bomConstraints.isNotEmpty()) {
                    var addedConstraint = false
                    for ((k, v) in meta.bomConstraints) {
                        if (bomMap.putIfAbsent(k, v) == null) {
                            addedConstraint = true
                        }
                    }
                    if (addedConstraint && pendingUnversioned.isNotEmpty()) {
                        val ready = ArrayList<Pair<ModuleDep, Set<String>>>()
                        val iter = pendingUnversioned.iterator()
                        while (iter.hasNext()) {
                            val item = iter.next()
                            val pendingGa = "${item.first.group}:${item.first.artifact}"
                            if (pendingGa in bomMap) {
                                iter.remove()
                                ready += item
                            }
                        }
                        for ((pendingDep, pendingExcludes) in ready) {
                            enqueue(pendingDep, pendingExcludes)
                        }
                    }
                }
                val childExcludes = excludesByGa[ga].orEmpty()
                for (child in meta.dependencies) {
                    enqueue(child, childExcludes)
                }
            }
        }

        // Prune unreachable "ghost" dependencies left behind when an earlier lower version of a
        // library was superseded by a higher version that no longer depends on them.
        val reachableGa = LinkedHashSet<String>()
        val pruneQueue = ArrayDeque<String>()
        for (r in rootRequests) {
            val ga = "${r.group}:${r.artifact}"
            if (ga in selectedVersion && reachableGa.add(ga)) {
                pruneQueue.addLast(ga)
            }
        }
        while (pruneQueue.isNotEmpty()) {
            val ga = pruneQueue.removeFirst()
            val ver = selectedVersion[ga] ?: continue
            val meta = metadataByGav["$ga:$ver"] ?: continue
            val excl = excludesByGa[ga].orEmpty()
            for (child in meta.dependencies) {
                if (isExcluded(child.group, child.artifact, excl)) continue
                val childGa = "${child.group}:${child.artifact}"
                if (childGa in selectedVersion && reachableGa.add(childGa)) {
                    pruneQueue.addLast(childGa)
                }
            }
        }

        // Download / cache binary artifacts & construct CrowLock.
        val resolvedArtifacts = ArrayList<ResolvedArtifact>()
        val lockedArtifacts = LinkedHashMap<String, LockedArtifact>()
        if (existingLock != null && existingLock.manifestHash == manifest.manifestHash()) {
            // Preserve previously locked variants for OTHER targets, dropping stale entries for
            // the current variantKey so removed extraDependencies never linger in crow.lock.
            for ((gav, lockedArt) in existingLock.artifacts) {
                val otherVariants = lockedArt.variants.filterKeys { it != query.variantKey }
                if (otherVariants.isNotEmpty()) {
                    lockedArtifacts[gav] = lockedArt.copy(variants = otherVariants)
                }
            }
        }

        // SHA-256 the existing lock pinned for each remote URL, so a full resolution (after any
        // crow.jsonc change) reuses the cache instead of downloading every jar again. Local
        // `file:` artifacts are always read fresh: a republish to mavenLocal keeps the same URL.
        val lockedShaByRemoteUrl = HashMap<String, String>()
        existingLock?.artifacts?.values?.forEach { art ->
            for (v in art.variants.values) {
                if (v.url.isNotEmpty() && v.sha256.isNotEmpty() && !v.url.startsWith("file:")) {
                    lockedShaByRemoteUrl[v.url] = v.sha256
                }
            }
        }

        // Flattens transitive edges across POM-only / artifactless nodes (e.g. POM aggregators or
        // platform BOMs) with cycle detection and diamond exclude intersection so transitive
        // concrete children are never dropped on subsequent warm lock runs while platform BOMs with
        // no dependencies cleanly vanish.
        fun collectConcreteDepGavs(startGa: String): List<String> {
            val startVer = selectedVersion[startGa] ?: return emptyList()
            val startMeta = metadataByGav["$startGa:$startVer"] ?: return emptyList()
            val startExcl = excludesByGa[startGa].orEmpty()
            val concrete = LinkedHashSet<String>()
            val activeStack = HashSet<String>()
            val seenExcludesByArtifactless = HashMap<String, MutableSet<String>>()

            fun walk(deps: List<ModuleDep>, inheritedExcludes: Set<String>) {
                for (d in deps) {
                    if (isExcluded(d.group, d.artifact, inheritedExcludes)) continue
                    val dga = "${d.group}:${d.artifact}"
                    if (dga !in reachableGa) continue
                    val dv = selectedVersion[dga] ?: continue
                    val dMeta = metadataByGav["$dga:$dv"] ?: continue
                    if (dMeta.artifactUrl != null) {
                        concrete += "$dga:$dv"
                    } else {
                        if (dga in activeStack) continue
                        val childExcl =
                            if (d.excludes.isEmpty()) {
                                inheritedExcludes
                            } else {
                                HashSet<String>(inheritedExcludes.size + d.excludes.size).apply {
                                    addAll(inheritedExcludes)
                                    addAll(d.excludes)
                                }
                            }
                        val prevExcl = seenExcludesByArtifactless[dga]
                        if (prevExcl != null) {
                            if (!prevExcl.retainAll(childExcl)) continue
                        } else {
                            seenExcludesByArtifactless[dga] = HashSet(childExcl)
                        }
                        activeStack.add(dga)
                        walk(dMeta.dependencies, seenExcludesByArtifactless.getValue(dga))
                        activeStack.remove(dga)
                    }
                }
            }

            walk(startMeta.dependencies, startExcl)
            return concrete.sorted()
        }

        val rootGaSet = rootRequests.mapTo(HashSet()) { "${it.group}:${it.artifact}" }
        val sortedReachable = reachableGa.sorted()

        data class ArtifactDownloadPlan(
            val ga: String,
            val group: String,
            val artifact: String,
            val version: String,
            val gav: String,
            val meta: ParsedMetadata,
            val url: String,
            val fileName: String,
        )

        val downloadPlans = ArrayList<ArtifactDownloadPlan>()
        val cachedMaterialized = HashMap<String, Triple<File, String, UnpackedAar?>>()
        val needsNetworkOrLocalFetch = ArrayList<ArtifactDownloadPlan>()
        for (ga in sortedReachable) {
            val version = selectedVersion.getValue(ga)
            val gav = "$ga:$version"
            val meta = metadataByGav[gav] ?: continue
            val url = meta.artifactUrl ?: continue
            val (group, artifact) = splitGa(ga)
            val fileName = meta.artifactFileName ?: "$artifact-$version.${meta.packaging}"
            val plan = ArtifactDownloadPlan(ga, group, artifact, version, gav, meta, url, fileName)
            downloadPlans += plan
            val cached = cachedRemoteArtifact(url, fileName, lockedShaByRemoteUrl[url])
            if (cached != null) {
                val (localFile, sha256) = cached
                val unpacked =
                    if (
                        meta.packaging.equals("aar", ignoreCase = true) ||
                            localFile.extension.equals("aar", ignoreCase = true)
                    ) {
                        AarUnpacker.unpack(gav, localFile, sha256, cacheDir)
                    } else {
                        null
                    }
                cachedMaterialized[ga] = Triple(localFile, sha256, unpacked)
            } else {
                needsNetworkOrLocalFetch += plan
            }
        }

        if (needsNetworkOrLocalFetch.isNotEmpty()) {
            val (localPlans, remotePlans) =
                needsNetworkOrLocalFetch.partition { it.url.startsWith("file:") }

            fun unpackIfAar(
                plan: ArtifactDownloadPlan,
                localFile: File,
                sha256: String,
            ): UnpackedAar? =
                if (
                    plan.meta.packaging.equals("aar", ignoreCase = true) ||
                        localFile.extension.equals("aar", ignoreCase = true)
                ) {
                    AarUnpacker.unpack(plan.gav, localFile, sha256, cacheDir)
                } else {
                    null
                }

            for (p in localPlans) {
                val (localFile, sha256) =
                    fetchArtifactFile(
                        url = p.url,
                        fileName = p.fileName,
                        expectedSha256 = null,
                    )
                cachedMaterialized[p.ga] = Triple(localFile, sha256, unpackIfAar(p, localFile, sha256))
            }

            if (remotePlans.isNotEmpty()) {
                val indexedRemote = remotePlans.mapIndexed { idx, plan -> idx to plan }
                val tracker =
                    DownloadProgressTracker(
                        total = remotePlans.size,
                        firstItem = remotePlans.first().artifact,
                        onEmit = onResolveProgress,
                    )
                tracker.emitStart()
                fun materializeRemote(
                    entry: Pair<Int, ArtifactDownloadPlan>
                ): Pair<String, Triple<File, String, UnpackedAar?>> {
                    val (idx, plan) = entry
                    val (localFile, sha256) =
                        fetchArtifactFile(
                            url = plan.url,
                            fileName = plan.fileName,
                            expectedSha256 = null,
                            onDownloadProgress = { downloaded, total ->
                                tracker.onChunk(idx, plan.artifact, downloaded, total)
                            },
                        )
                    val unpacked = unpackIfAar(plan, localFile, sha256)
                    tracker.onComplete(idx, plan.artifact, localFile.length())
                    return plan.ga to Triple(localFile, sha256, unpacked)
                }

                if (indexedRemote.size == 1) {
                    val (ga, res) = materializeRemote(indexedRemote[0])
                    cachedMaterialized[ga] = res
                } else {
                    for ((ga, res) in fetchInParallel(indexedRemote, ::materializeRemote)) {
                        cachedMaterialized[ga] = res
                    }
                }
            }
        }

        for (ga in sortedReachable) {
            val version = selectedVersion.getValue(ga)
            val gav = "$ga:$version"
            val meta = metadataByGav[gav] ?: continue
            val depGavs = collectConcreteDepGavs(ga)
            val url = meta.artifactUrl
            if (url == null) {
                // Direct root POM-only / artifactless aggregators must be recorded in crow.lock so
                // subsequent warm fast-path and --locked resolutions find the root and traverse to
                // its flattened concrete children without emitting a fake binary artifact.
                if (ga in rootGaSet) {
                    val prevVariants =
                        lockedArtifacts[gav]?.variants?.toMutableMap() ?: LinkedHashMap()
                    prevVariants[query.variantKey] =
                        LockedVariant(
                            url = "",
                            sha256 = "",
                            packaging = "pom",
                            dependencies = depGavs,
                        )
                    lockedArtifacts[gav] =
                        LockedArtifact(metadata = meta.kind, variants = prevVariants)
                }
                continue
            }
            val (group, artifact) = splitGa(ga)
            val (localFile, sha256, unpacked) = cachedMaterialized.getValue(ga)

            resolvedArtifacts +=
                ResolvedArtifact(
                    group = group,
                    artifact = artifact,
                    version = version,
                    packaging = meta.packaging,
                    url = url,
                    sha256 = sha256,
                    localFile = localFile,
                    metadataKind = meta.kind,
                    dependencies = depGavs,
                    unpackedAar = unpacked,
                )

            val prevVariants = lockedArtifacts[gav]?.variants?.toMutableMap() ?: LinkedHashMap()
            prevVariants[query.variantKey] =
                LockedVariant(
                    url = url,
                    sha256 = sha256,
                    packaging = meta.packaging,
                    dependencies = depGavs,
                )
            lockedArtifacts[gav] = LockedArtifact(metadata = meta.kind, variants = prevVariants)
        }

        val lock =
            CrowLock(
                lockVersion = 1,
                manifestHash = manifest.manifestHash(),
                repositories = manifest.repositories.map { it.url },
                artifacts = lockedArtifacts,
            )
        return ResolvedGraph(
            lock = lock,
            artifacts = resolvedArtifacts,
            localProjects = localProjects,
        )
    }

    private fun isExcluded(group: String, artifact: String, excludes: Set<String>): Boolean =
        excludes.isNotEmpty() &&
            ("$group:$artifact" in excludes ||
                "$group:*" in excludes ||
                "*:$artifact" in excludes ||
                "*:*" in excludes)

    private fun tryResolveFromLock(
        lock: CrowLock,
        query: ResolutionQuery,
        localProjects: List<File>,
        rootRequests: List<ModuleDep>,
        allowDownload: Boolean,
        strictVerify: Boolean = false,
        onResolveProgress: (ResolveProgress) -> Unit = {},
    ): ResolvedGraph? {
        if (rootRequests.isEmpty()) {
            return ResolvedGraph(
                lock = lock,
                artifacts = emptyList(),
                localProjects = localProjects,
            )
        }
        if (lock.artifacts.isEmpty()) return null

        // Index locked entries for this variant by group:artifact.
        val lockedByGa = LinkedHashMap<String, Pair<String, LockedArtifact>>()
        for (gav in lock.artifacts.keys.sorted()) {
            val art = lock.artifacts.getValue(gav)
            if (query.variantKey !in art.variants) continue
            val parts = gav.split(':')
            if (parts.size != 3) return null
            val ga = "${parts[0]}:${parts[1]}"
            val existing = lockedByGa[ga]
            if (
                existing == null ||
                    compareVersions(parts[2], existing.first.substringAfterLast(':')) > 0
            ) {
                lockedByGa[ga] = gav to art
            }
        }

        // Walk ONLY the transitive closure reachable from rootRequests so extra artifacts recorded
        // by another invocation (such as debug hot-reload's crow-live-android) never leak into
        // builds that did not request them (such as --release).
        val reachableGavs = LinkedHashSet<String>()
        val bfs = ArrayDeque<String>()
        for (req in rootRequests) {
            val reqGa = "${req.group}:${req.artifact}"
            val (gav, _) = lockedByGa[reqGa] ?: return null
            val lockedVer = gav.substringAfterLast(':')
            if (req.version != null && compareVersions(lockedVer, req.version) < 0) {
                return null
            }
            if (reachableGavs.add(gav)) bfs.addLast(gav)
        }
        while (bfs.isNotEmpty()) {
            val gav = bfs.removeFirst()
            val variant = lock.artifacts[gav]?.variants?.get(query.variantKey) ?: return null
            for (depGav in variant.dependencies) {
                val depArt = lock.artifacts[depGav]
                if (depArt != null && query.variantKey in depArt.variants) {
                    if (reachableGavs.add(depGav)) bfs.addLast(depGav)
                } else {
                    val depGa = depGav.substringBeforeLast(':')
                    val matched = lockedByGa[depGa] ?: return null
                    if (reachableGavs.add(matched.first)) bfs.addLast(matched.first)
                }
            }
        }

        data class LockedMaterializePlan(
            val gav: String,
            val group: String,
            val artifact: String,
            val version: String,
            val art: LockedArtifact,
            val variant: LockedVariant,
            val safeSha: String,
            val fileName: String,
            val cached: File,
        )

        val plans = ArrayList<LockedMaterializePlan>(reachableGavs.size)
        val cachedFiles = HashMap<String, File>()
        val toDownload = ArrayList<LockedMaterializePlan>()

        for (gav in reachableGavs.sorted()) {
            val art = lock.artifacts.getValue(gav)
            val variant = art.variants[query.variantKey] ?: return null
            // Direct root POM-only / artifactless aggregator: used to traverse to its concrete
            // transitive children above, but produces no binary artifact itself.
            if (
                variant.packaging.equals("pom", ignoreCase = true) &&
                    variant.url.isEmpty() &&
                    variant.sha256.isEmpty()
            ) {
                continue
            }
            val parts = gav.split(':')
            if (parts.size != 3) return null
            val safeSha = validateSha256(variant.sha256)
            val fileName = validateCacheFileName(variant.url.substringAfterLast('/'))
            val cached = File(cacheDir, "artifacts/$safeSha/$fileName")
            // A local (mavenLocal or directory) artifact republished under the same version has new
            // bytes at the same URL: fall back to full resolution rather than serve the stale copy.
            if (variant.url.startsWith("file:")) {
                val source = fileFromFileUrl(variant.url)
                if (!source.isFile || !isLocalSourceVerified(source, safeSha, strictVerify)) {
                    return null
                }
            }
            val plan =
                LockedMaterializePlan(
                    gav = gav,
                    group = parts[0],
                    artifact = parts[1],
                    version = parts[2],
                    art = art,
                    variant = variant,
                    safeSha = safeSha,
                    fileName = fileName,
                    cached = cached,
                )
            plans += plan
            if (cached.isFile) {
                verifyCachedArtifactOrThrow(
                    cached = cached,
                    expectedSha = safeSha,
                    label = "$gav ($fileName)",
                    forceHash = strictVerify,
                )
                cachedFiles[gav] = cached
            } else if (allowDownload) {
                toDownload += plan
            } else {
                return null
            }
        }

        if (toDownload.isNotEmpty()) {
            val (localToCopy, remoteToDownload) =
                toDownload.partition { it.variant.url.startsWith("file:") }
            for (p in localToCopy) {
                val file =
                    fetchArtifactFile(
                            url = p.variant.url,
                            fileName = p.fileName,
                            expectedSha256 = p.safeSha,
                        )
                        .first
                cachedFiles[p.gav] = file
            }
            if (remoteToDownload.isNotEmpty()) {
                val indexedRemote = remoteToDownload.mapIndexed { idx, p -> idx to p }
                val tracker =
                    DownloadProgressTracker(
                        total = remoteToDownload.size,
                        firstItem = remoteToDownload.first().artifact,
                        onEmit = onResolveProgress,
                    )
                tracker.emitStart()
                fun fetchOne(entry: Pair<Int, LockedMaterializePlan>): Pair<String, File> {
                    val (idx, p) = entry
                    val file =
                        fetchArtifactFile(
                                url = p.variant.url,
                                fileName = p.fileName,
                                expectedSha256 = p.safeSha,
                                onDownloadProgress = { downloaded, total ->
                                    tracker.onChunk(idx, p.artifact, downloaded, total)
                                },
                            )
                            .first
                    tracker.onComplete(idx, p.artifact, file.length())
                    return p.gav to file
                }
                if (indexedRemote.size == 1) {
                    val (gav, file) = fetchOne(indexedRemote[0])
                    cachedFiles[gav] = file
                } else {
                    for ((gav, file) in fetchInParallel(indexedRemote, ::fetchOne)) {
                        cachedFiles[gav] = file
                    }
                }
            }
        }

        val resolved = ArrayList<ResolvedArtifact>(plans.size)
        for (p in plans) {
            val localFile = cachedFiles.getValue(p.gav)
            val unpacked =
                if (p.variant.packaging.equals("aar", ignoreCase = true)) {
                    AarUnpacker.unpack(p.gav, localFile, p.safeSha, cacheDir)
                } else {
                    null
                }
            resolved +=
                ResolvedArtifact(
                    group = p.group,
                    artifact = p.artifact,
                    version = p.version,
                    packaging = p.variant.packaging,
                    url = p.variant.url,
                    sha256 = p.safeSha,
                    localFile = localFile,
                    metadataKind = p.art.metadata,
                    dependencies = p.variant.dependencies,
                    unpackedAar = unpacked,
                )
        }
        return ResolvedGraph(lock = lock, artifacts = resolved, localProjects = localProjects)
    }

    private fun loadBomConstraints(
        group: String,
        artifact: String,
        version: String,
        repositories: List<RepositorySpec>,
        projectDir: File? = null,
        visitedPoms: Set<String> = emptySet(),
    ): Map<String, String> {
        val bomGav = "$group:$artifact:$version"
        if (bomGav in visitedPoms || visitedPoms.size >= 32) return emptyMap()
        val nextVisited = visitedPoms + bomGav
        val out = LinkedHashMap<String, String>()
        val relBase = mavenRelativeBase(group, artifact, version)
        val orderedRepos = orderRepositoriesForGroup(repositories, group)
        // 1. Try .module dependencyConstraints first
        val pomPath = "$relBase/$artifact-$version.pom"
        val (modFetch, earlyPom) = fetchModule(orderedRepos, pomPath, projectDir)
        if (modFetch != null) {
            val root =
                JsoncParser.parseObject(
                    modFetch.second.decodeToString(),
                    "$artifact-$version.module",
                )
            val variants = (root.entries["variants"] as? ConfigNode.ArrayNode)?.elements.orEmpty()
            for (vNode in variants) {
                val obj = vNode as? ConfigNode.ObjectNode ?: continue
                val constraints =
                    (obj.entries["dependencyConstraints"] as? ConfigNode.ArrayNode)
                        ?.elements
                        .orEmpty()
                for (cNode in constraints) {
                    val cObj = cNode as? ConfigNode.ObjectNode ?: continue
                    val g = (cObj.entries["group"] as? ConfigNode.StringNode)?.value ?: continue
                    val m = (cObj.entries["module"] as? ConfigNode.StringNode)?.value ?: continue
                    val v = extractModuleVersion(cObj.entries["version"]) ?: continue
                    out["$g:$m"] = v
                }
            }
            if (out.isNotEmpty()) return out
        }
        // 2. Fall back to .pom dependencyManagement
        val pomFetch =
            if (modFetch == null) earlyPom else fetchFirstBytes(orderedRepos, pomPath, projectDir)
        if (pomFetch != null) {
            val pom =
                parsePom(pomFetch.second.decodeToString(), repositories, nextVisited, projectDir)
            out.putAll(pom.bomConstraints)
        }
        return out
    }

    private fun resolveMetadata(
        group: String,
        artifact: String,
        version: String,
        repositories: List<RepositorySpec>,
        query: ResolutionQuery,
        projectDir: File? = null,
        depth: Int = 0,
    ): ParsedMetadata {
        if (depth > 4) {
            throw DependencyResolutionException(
                "Exceeded Gradle Module Metadata redirect depth for $group:$artifact:$version"
            )
        }
        val relBase = mavenRelativeBase(group, artifact, version)
        val orderedRepos = orderRepositoriesForGroup(repositories, group)

        // 1. Try Gradle Module Metadata (.module JSON v1.1) first.
        val pomPath = "$relBase/$artifact-$version.pom"
        val (modFetch, earlyPom) = fetchModule(orderedRepos, pomPath, projectDir)
        if (modFetch != null) {
            val (repoBaseUrl, bytes) = modFetch
            val root = JsoncParser.parseObject(bytes.decodeToString(), "$artifact-$version.module")
            val variants = parseModuleVariants(root)
            val best = selectBestVariant(variants, query)
            if (best != null) {
                if (
                    best.availableAtGroup != null &&
                        best.availableAtModule != null &&
                        best.availableAtVersion != null
                ) {
                    return resolveMetadata(
                        group = best.availableAtGroup,
                        artifact = best.availableAtModule,
                        version = best.availableAtVersion,
                        repositories = repositories,
                        query = query,
                        projectDir = projectDir,
                        depth = depth + 1,
                    )
                }
                val primaryFile =
                    best.files.firstOrNull { (name, _) ->
                        name.endsWith(".aar") || name.endsWith(".jar") || name.endsWith(".klib")
                    } ?: best.files.firstOrNull()
                val artifactUrl = primaryFile?.let { (_, relUrl) ->
                    joinUrl(repoBaseUrl, "$relBase/$relUrl")
                }
                val packaging =
                    primaryFile?.first?.substringAfterLast('.', missingDelimiterValue = "jar")
                        ?: "jar"
                return ParsedMetadata(
                    kind = "module",
                    packaging = packaging,
                    artifactUrl = artifactUrl,
                    artifactFileName = primaryFile?.first,
                    dependencies = best.dependencies,
                    bomConstraints = best.dependencyConstraints,
                )
            }
        }

        // 2. Fallback to Maven POM (.pom XML).
        val pomFetch =
            (if (modFetch == null) earlyPom else fetchFirstBytes(orderedRepos, pomPath, projectDir))
                ?: throw DependencyResolutionException(
                    "Could not find $group:$artifact:$version (.module or .pom) in repositories: ${repositories.joinToString { it.url }}"
                )
        val (repoBaseUrl, pomBytes) = pomFetch
        val pom = parsePom(pomBytes.decodeToString(), repositories, emptySet(), projectDir)
        val ext =
            when (pom.packaging.lowercase()) {
                "pom" -> null
                "aar" -> "aar"
                "bundle",
                "jar",
                "" -> "jar"
                else -> pom.packaging
            }
        val fileName = ext?.let { "$artifact-$version.$it" }
        val artifactUrl = fileName?.let { joinUrl(repoBaseUrl, "$relBase/$it") }
        return pom.copy(
            artifactUrl = artifactUrl,
            artifactFileName = fileName,
        )
    }

    private fun parseModuleVariants(root: ConfigNode.ObjectNode): List<ParsedModuleVariant> {
        val rawVariants = (root.entries["variants"] as? ConfigNode.ArrayNode)?.elements.orEmpty()
        val out = ArrayList<ParsedModuleVariant>(rawVariants.size)
        for (vNode in rawVariants) {
            val obj = vNode as? ConfigNode.ObjectNode ?: continue
            val name = (obj.entries["name"] as? ConfigNode.StringNode)?.value ?: continue
            val attrs = LinkedHashMap<String, String>()
            val attrsObj = obj.entries["attributes"] as? ConfigNode.ObjectNode
            if (attrsObj != null) {
                for ((k, v) in attrsObj.entries) {
                    val s =
                        when (v) {
                            is ConfigNode.StringNode -> v.value
                            is ConfigNode.IntNode -> v.value.toString()
                            is ConfigNode.BoolNode -> v.value.toString()
                            else -> null
                        }
                    if (s != null) attrs[k] = s
                }
            }
            val files = ArrayList<Pair<String, String>>()
            val filesArr = (obj.entries["files"] as? ConfigNode.ArrayNode)?.elements.orEmpty()
            for (fNode in filesArr) {
                val fObj = fNode as? ConfigNode.ObjectNode ?: continue
                val fName = (fObj.entries["name"] as? ConfigNode.StringNode)?.value ?: continue
                val fUrl = (fObj.entries["url"] as? ConfigNode.StringNode)?.value ?: fName
                files += fName to fUrl
            }
            val deps = ArrayList<ModuleDep>()
            val depsArr = (obj.entries["dependencies"] as? ConfigNode.ArrayNode)?.elements.orEmpty()
            for (dNode in depsArr) {
                val dObj = dNode as? ConfigNode.ObjectNode ?: continue
                val g = (dObj.entries["group"] as? ConfigNode.StringNode)?.value ?: continue
                val m = (dObj.entries["module"] as? ConfigNode.StringNode)?.value ?: continue
                val v = extractModuleVersion(dObj.entries["version"])
                val excludes = HashSet<String>()
                val exArr = (dObj.entries["excludes"] as? ConfigNode.ArrayNode)?.elements.orEmpty()
                for (eNode in exArr) {
                    val eObj = eNode as? ConfigNode.ObjectNode ?: continue
                    val eg = (eObj.entries["group"] as? ConfigNode.StringNode)?.value ?: "*"
                    val em = (eObj.entries["module"] as? ConfigNode.StringNode)?.value ?: "*"
                    excludes += "$eg:$em"
                }
                deps += ModuleDep(g, m, v, excludes)
            }
            val constraints = LinkedHashMap<String, String>()
            val constraintsArr =
                (obj.entries["dependencyConstraints"] as? ConfigNode.ArrayNode)?.elements.orEmpty()
            for (cNode in constraintsArr) {
                val cObj = cNode as? ConfigNode.ObjectNode ?: continue
                val cg = (cObj.entries["group"] as? ConfigNode.StringNode)?.value ?: continue
                val cm = (cObj.entries["module"] as? ConfigNode.StringNode)?.value ?: continue
                val cv = extractModuleVersion(cObj.entries["version"]) ?: continue
                constraints.putIfAbsent("$cg:$cm", cv)
            }
            val avail = obj.entries["available-at"] as? ConfigNode.ObjectNode
            out +=
                ParsedModuleVariant(
                    name = name,
                    attributes = attrs,
                    files = files,
                    dependencies = deps,
                    dependencyConstraints = constraints,
                    availableAtUrl = (avail?.entries?.get("url") as? ConfigNode.StringNode)?.value,
                    availableAtGroup =
                        (avail?.entries?.get("group") as? ConfigNode.StringNode)?.value,
                    availableAtModule =
                        (avail?.entries?.get("module") as? ConfigNode.StringNode)?.value,
                    availableAtVersion =
                        (avail?.entries?.get("version") as? ConfigNode.StringNode)?.value,
                )
        }
        return out
    }

    private fun selectBestVariant(
        variants: List<ParsedModuleVariant>,
        query: ResolutionQuery,
    ): ParsedModuleVariant? {
        var best: ParsedModuleVariant? = null
        var bestScore = Int.MIN_VALUE

        for (v in variants) {
            // Skip documentation/sources/platform-only variants when looking for binaries.
            val category = v.attributes["org.gradle.category"]
            if (category == "documentation" || category == "verification") continue
            val usage = v.attributes["org.gradle.usage"]
            val platform = v.attributes["org.jetbrains.kotlin.platform.type"]
            val jvmEnv = v.attributes["org.gradle.jvm.environment"]
            val nativeTarget = v.attributes["org.jetbrains.kotlin.native.target"]

            // Reject incompatible explicit platform or native target.
            if (platform != null && platform !in query.preferredPlatforms) continue
            if (query.nativeTarget != null) {
                if (nativeTarget != null && nativeTarget != query.nativeTarget) continue
            } else if (nativeTarget != null) {
                continue
            }
            if (usage != null && usage !in query.preferredUsages) continue

            var score = 0
            if (usage != null) {
                val idx = query.preferredUsages.indexOf(usage)
                if (idx >= 0) score += (query.preferredUsages.size - idx) * 100
            }
            if (platform != null) {
                val idx = query.preferredPlatforms.indexOf(platform)
                if (idx >= 0) score += (query.preferredPlatforms.size - idx) * 80
            }
            if (jvmEnv != null && query.preferredJvmEnvironments.isNotEmpty()) {
                val idx = query.preferredJvmEnvironments.indexOf(jvmEnv)
                if (idx >= 0) {
                    score += (query.preferredJvmEnvironments.size - idx) * 50
                } else {
                    score -= 40
                }
            }
            if (query.nativeTarget != null && nativeTarget == query.nativeTarget) {
                score += 200
            }
            // Prefer release buildType on Android when both debug/release exist.
            val buildType = v.attributes["com.android.build.api.attributes.BuildTypeAttr"]
            if (buildType == "release") score += 20
            if (v.files.isNotEmpty() || v.availableAtModule != null) score += 10

            if (score > bestScore) {
                bestScore = score
                best = v
            }
        }
        return best
    }

    private fun extractModuleVersion(node: ConfigNode?): String? =
        when (node) {
            is ConfigNode.StringNode -> node.value
            is ConfigNode.ObjectNode -> {
                (node.entries["requires"] as? ConfigNode.StringNode)?.value
                    ?: (node.entries["strictly"] as? ConfigNode.StringNode)?.value
                    ?: (node.entries["prefers"] as? ConfigNode.StringNode)?.value
            }
            else -> null
        }

    private fun parsePom(
        xmlText: String,
        repositories: List<RepositorySpec>,
        visitedParents: Set<String> = emptySet(),
        projectDir: File? = null,
    ): ParsedMetadata {
        val dbf =
            DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                // Disable external entities for safe XML parsing.
                runCatching {
                    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                }
            }
        val doc = dbf.newDocumentBuilder().parse(ByteArrayInputStream(xmlText.encodeToByteArray()))
        val root = doc.documentElement

        val props = HashMap<String, String>()
        val parentBomConstraints = LinkedHashMap<String, String>()
        val bomConstraints = LinkedHashMap<String, String>()

        val rawGroupId = childText(root, "groupId")
        val rawArtifactId = childText(root, "artifactId")
        val rawVersion = childText(root, "version")
        val selfGav =
            if (rawGroupId != null && rawArtifactId != null && rawVersion != null) {
                "$rawGroupId:$rawArtifactId:$rawVersion"
            } else {
                null
            }
        val nextVisited = if (selfGav != null) visitedParents + selfGav else visitedParents

        // Resolve <parent> if present to inherit properties & dependencyManagement (with cycle
        // guard).
        val parentEl = firstChildElement(root, "parent")
        if (parentEl != null) {
            val pg = childText(parentEl, "groupId")
            val pa = childText(parentEl, "artifactId")
            val pv = childText(parentEl, "version")
            if (pg != null && pa != null && pv != null) {
                val parentGav = "$pg:$pa:$pv"
                if (parentGav !in nextVisited && nextVisited.size < 32) {
                    val parentRel = "${mavenRelativeBase(pg, pa, pv)}/$pa-$pv.pom"
                    val parentFetch =
                        fetchFirstBytes(
                            orderRepositoriesForGroup(repositories, pg),
                            parentRel,
                            projectDir,
                        )
                    if (parentFetch != null) {
                        val parentParsed =
                            parsePom(
                                parentFetch.second.decodeToString(),
                                repositories,
                                nextVisited + parentGav,
                                projectDir,
                            )
                        props.putAll(parentParsed.properties)
                        parentBomConstraints.putAll(parentParsed.bomConstraints)
                    }
                }
                props["project.parent.groupId"] = pg
                props["project.parent.artifactId"] = pa
                props["project.parent.version"] = pv
            }
        }

        val groupId = rawGroupId ?: props["project.parent.groupId"].orEmpty()
        val artifactId = rawArtifactId.orEmpty()
        val version = rawVersion ?: props["project.parent.version"].orEmpty()
        val packaging = childText(root, "packaging")?.trim()?.ifEmpty { "jar" } ?: "jar"

        props["project.groupId"] = groupId
        props["project.artifactId"] = artifactId
        props["project.version"] = version
        props["pom.groupId"] = groupId
        props["pom.artifactId"] = artifactId
        props["pom.version"] = version

        val propertiesEl = firstChildElement(root, "properties")
        if (propertiesEl != null) {
            val children = propertiesEl.childNodes
            for (i in 0 until children.length) {
                val n = children.item(i)
                if (n is Element) {
                    props[n.tagName] = n.textContent.trim()
                }
            }
        }

        fun subst(raw: String?): String? {
            if (raw == null) return null
            var cur = raw.trim()
            repeat(4) {
                val next =
                    Regex("""\$\{([^}]+)\}""").replace(cur) { m ->
                        props[m.groupValues[1]] ?: m.value
                    }
                if (next == cur) return cur
                cur = next
            }
            return cur
        }

        val dmEl = firstChildElement(root, "dependencyManagement")
        val dmDepsEl = dmEl?.let { firstChildElement(it, "dependencies") }
        if (dmDepsEl != null) {
            for (depEl in childElements(dmDepsEl, "dependency")) {
                val dg = subst(childText(depEl, "groupId")) ?: continue
                val da = subst(childText(depEl, "artifactId")) ?: continue
                val dv = subst(childText(depEl, "version")) ?: continue
                val scope = subst(childText(depEl, "scope"))?.lowercase()
                val type = subst(childText(depEl, "type"))?.lowercase()
                if (scope == "import" && type == "pom") {
                    for ((k, v) in
                        loadBomConstraints(dg, da, dv, repositories, projectDir, nextVisited)) {
                        bomConstraints.putIfAbsent(k, v)
                    }
                } else {
                    bomConstraints.putIfAbsent("$dg:$da", dv)
                }
            }
        }
        // Parent POM dependencyManagement applies only where this POM did not declare or import
        // one.
        for ((k, v) in parentBomConstraints) {
            bomConstraints.putIfAbsent(k, v)
        }

        val deps = ArrayList<ModuleDep>()
        val depsEl = firstChildElement(root, "dependencies")
        if (depsEl != null) {
            for (depEl in childElements(depsEl, "dependency")) {
                val scope = subst(childText(depEl, "scope"))?.lowercase() ?: "compile"
                if (scope != "compile" && scope != "runtime") continue
                val optional =
                    subst(childText(depEl, "optional"))?.equals("true", ignoreCase = true) == true
                if (optional) continue
                val dg = subst(childText(depEl, "groupId")) ?: continue
                val da = subst(childText(depEl, "artifactId")) ?: continue
                val dv = subst(childText(depEl, "version")) ?: bomConstraints["$dg:$da"]
                val excludes = HashSet<String>()
                val exEl = firstChildElement(depEl, "exclusions")
                if (exEl != null) {
                    for (e in childElements(exEl, "exclusion")) {
                        val eg = subst(childText(e, "groupId")) ?: "*"
                        val ea = subst(childText(e, "artifactId")) ?: "*"
                        excludes += "$eg:$ea"
                    }
                }
                deps += ModuleDep(dg, da, dv, excludes)
            }
        }

        return ParsedMetadata(
            kind = "pom",
            packaging = packaging,
            artifactUrl = null,
            artifactFileName = null,
            dependencies = deps,
            bomConstraints = bomConstraints,
            properties = props,
        )
    }

    private data class AbsentMarker(val memKey: String, val diskFile: File)

    /**
     * Orders the declared repositories for one [group], preserving custom/local repositories in
     * their exact declared order:
     * - For `androidx.*` and `com.android.*`, tries Google Maven before Maven Central (Maven
     *   Central does not host AndroidX/Android tools).
     * - `maven.crow.build` is asked only for `build.crow` groups: it hosts nothing else, so any
     *   other answer from it would be a wasted request at best and, at worst, an artifact that
     *   shadows the real one (the same rule as the `content` filter in generated Gradle settings).
     */
    internal fun orderRepositoriesForGroup(
        repositories: List<RepositorySpec>,
        group: String,
    ): List<RepositorySpec> {
        var ordered = repositories

        val isGoogleOnlyGroup =
            group == "androidx" ||
                group.startsWith("androidx.") ||
                group == "com.android" ||
                group.startsWith("com.android.")
        if (isGoogleOnlyGroup) {
            val centralIdx =
                ordered.indexOfFirst {
                    it.url.trimEnd('/').equals(RepositorySpec.MAVEN_CENTRAL.url, ignoreCase = true)
                }
            val googleIdx =
                ordered.indexOfFirst {
                    it.url.trimEnd('/').equals(RepositorySpec.GOOGLE.url, ignoreCase = true)
                }
            if (centralIdx >= 0 && googleIdx > centralIdx) {
                val copy = ArrayList(ordered)
                val tmp = copy[centralIdx]
                copy[centralIdx] = copy[googleIdx]
                copy[googleIdx] = tmp
                ordered = copy
            }
        }

        val isCrowGroup = group == "build.crow" || group.startsWith("build.crow.")
        if (!isCrowGroup) {
            ordered = ordered.filterNot { it.url.trimEnd('/').equals(CROW_MAVEN_URL, ignoreCase = true) }
        }
        return ordered
    }

    /**
     * Runs [task] over [items] with bounded concurrency on [fetchExecutor], inheriting the caller's
     * [BuildCancellation] job and [ThrottleNotices] and returning results in exact input order.
     * Cancels remaining tasks promptly if any task throws or the build is cancelled.
     */
    private fun <I, O> fetchInParallel(items: List<I>, task: (I) -> O): List<O> {
        if (items.isEmpty()) return emptyList()
        if (items.size == 1 || maxConcurrentFetches <= 1) {
            return items.map(task)
        }
        val parentJob = BuildCancellation.currentJob()
        val notices = ThrottleNotices.current()
        val futures = ArrayList<Future<O>>(items.size)
        var firstError: Throwable? = null
        try {
            for (item in items) {
                BuildCancellation.checkCancelled()
                futures +=
                    fetchExecutor.submit(
                        Callable {
                            BuildCancellation.withInheritedJob(parentJob) {
                                BuildCancellation.checkCancelled()
                                ThrottleNotices.with(notices) { task(item) }
                            }
                        }
                    )
            }
            val results = ArrayList<O>(items.size)
            for (future in futures) {
                try {
                    results += future.get()
                } catch (e: InterruptedException) {
                    firstError =
                        if (BuildCancellation.isCancelled()) {
                            BuildCancelledException()
                        } else {
                            Thread.currentThread().interrupt()
                            e
                        }
                    break
                } catch (e: ExecutionException) {
                    val cause = e.cause ?: e
                    firstError =
                        if (BuildCancellation.isCancelled()) {
                            BuildCancelledException()
                        } else {
                            cause
                        }
                    break
                } catch (e: java.util.concurrent.CancellationException) {
                    firstError =
                        if (BuildCancellation.isCancelled()) {
                            BuildCancelledException()
                        } else {
                            e
                        }
                    break
                }
            }
            if (firstError != null) {
                for (f in futures) f.cancel(true)
                throw firstError
            }
            return results
        } catch (t: Throwable) {
            for (f in futures) f.cancel(true)
            throw t
        }
    }

    /**
     * The first of [repositories] that has [relativePath], with its bytes, or `null` when none has
     * it. A repository that couldn't answer (a 5xx or 429 after retries, a dropped connection)
     * isn't the same as one without the file: if no repository had a [required] file and one of
     * them failed, the failure is the error, so an outage doesn't read as a missing artifact. An
     * optional lookup (Gradle `.module` metadata, with the `.pom` as fallback) just misses.
     *
     * A file that a throttled Maven Central may have, but its mirror doesn't, is worth minutes of
     * waiting only if it's [required] and no other repository has it, or if the caller knows it
     * exists ([patient]).
     */
    private fun fetchFirstBytes(
        repositories: List<RepositorySpec>,
        relativePath: String,
        projectDir: File? = null,
        required: Boolean = true,
        patient: Boolean = false,
    ): Pair<String, ByteArray>? {
        var failure: String? = null
        var notOnMirror = false
        val checkedAbsentMarkers = ArrayList<AbsentMarker>()
        for (repo in repositories) {
            val base = resolveRepoBase(repo, projectDir)
            val bytes =
                try {
                    readFromRepo(base, relativePath, checkedAbsentMarkers, patient)
                } catch (e: RepositoryUnavailableException) {
                    failure = failure ?: e.message
                    if (e is NotOnMirrorException) notOnMirror = true
                    null
                } catch (e: IOException) {
                    failure = failure ?: "${joinUrl(base, relativePath)}: ${e.message ?: e}"
                    null
                }
            if (bytes != null) return base to bytes
        }
        if (required && notOnMirror) {
            return fetchFirstBytes(repositories, relativePath, projectDir, patient = true)
        }
        if (required) {
            // If a required file (e.g. .pom) was not found in ANY repository, clear both in-memory
            // and on-disk negative 404 markers for this lookup so publishing or fixing a repo and
            // retrying works right away without waiting for TTL expiry.
            for (marker in checkedAbsentMarkers) {
                absentUrlCache.remove(marker.memKey)
                runCatching { marker.diskFile.delete() }
            }
            if (failure != null) {
                throw DependencyResolutionException(
                    "Couldn't reach a repository while resolving dependencies ($failure). It's " +
                        "likely temporary: check the network and retry."
                )
            }
        }
        return null
    }

    /**
     * The Gradle `.module` metadata next to the `.pom` at [pomPath]; if there is none, `null` and
     * that `.pom` (or `null` too).
     *
     * Many packages have no `.module`, so a repository that can't say whether it has one isn't
     * waited for, unless the `.pom` says there is one: the `.pom` alone can name the wrong file (it
     * knows no Android variants).
     */
    private fun fetchModule(
        repositories: List<RepositorySpec>,
        pomPath: String,
        projectDir: File?,
    ): Pair<Pair<String, ByteArray>?, Pair<String, ByteArray>?> {
        val path = pomPath.removeSuffix(".pom") + ".module"
        fetchFirstBytes(repositories, path, projectDir, required = false)?.let {
            return it to null
        }
        val pom = fetchFirstBytes(repositories, pomPath, projectDir) ?: return null to null
        if (GRADLE_METADATA_MARKER !in pom.second.decodeToString()) return null to pom
        // A repository that answered "not here" is remembered and not asked again.
        val module =
            fetchFirstBytes(repositories, path, projectDir, required = false, patient = true)
        return module to pom
    }

    /** A repository answered with an error that isn't "not here" (see [ABSENT_STATUSES]). */
    private open class RepositoryUnavailableException(message: String) : IOException(message)

    /**
     * Maven Central is throttling, and its mirror doesn't have the file: most likely nobody does,
     * but a release published minutes ago looks the same. So this isn't remembered as absent, and
     * who needs the file asks again, patiently.
     */
    private class NotOnMirrorException(message: String) : RepositoryUnavailableException(message)

    private fun resolveRepoBase(repo: RepositorySpec, projectDir: File? = null): String {
        val raw = repo.url.trim()
        return if (raw.equals("mavenLocal", ignoreCase = true)) {
            mavenLocalDir.toURI().toString().trimEnd('/')
        } else if (raw.startsWith("http://") || raw.startsWith("https://")) {
            raw.trimEnd('/')
        } else if (raw.startsWith("file:")) {
            fileFromFileUrl(raw).toURI().toString().trimEnd('/')
        } else {
            val f = File(raw)
            val resolved = if (f.isAbsolute || projectDir == null) f else File(projectDir, raw)
            resolved.canonicalFile.toURI().toString().trimEnd('/')
        }
    }

    private fun fileFromFileUrl(url: String): File =
        try {
            File(URI(url))
        } catch (_: URISyntaxException) {
            val stripped = url.removePrefix("file://").removePrefix("file:")
            File(URLDecoder.decode(stripped, Charsets.UTF_8))
        }

    private fun readFromRepo(
        baseUrl: String,
        relativePath: String,
        absentMarkersOut: MutableList<AbsentMarker>?,
        patient: Boolean,
    ): ByteArray? {
        val fullUrl = joinUrl(baseUrl, relativePath)
        if (fullUrl.startsWith("file:")) {
            val f = fileFromFileUrl(fullUrl)
            return if (f.isFile) f.readBytes() else null
        }
        // Check metadata disk cache for HTTP repositories.
        val cacheKey = CrowLock.sha256Hex(fullUrl.encodeToByteArray())
        val metaCacheFile = File(cacheDir, "meta/$cacheKey")
        if (metaCacheFile.isFile) return metaCacheFile.readBytes()

        val cacheableNegative = !fullUrl.contains("SNAPSHOT", ignoreCase = true)
        val ttlMs = negativeCacheTtl.toMillis()
        val memKey = "${cacheDir.canonicalPath}|$fullUrl"
        val absentCacheFile = File(cacheDir, "meta/$cacheKey.404")
        if (cacheableNegative && ttlMs > 0L) {
            val now = System.currentTimeMillis()
            val memTs = absentUrlCache[memKey]
            if (memTs != null) {
                if ((now - memTs) in 0L until ttlMs) {
                    absentMarkersOut?.add(AbsentMarker(memKey, absentCacheFile))
                    return null
                }
                absentUrlCache.remove(memKey, memTs)
            }
            if (absentCacheFile.isFile) {
                val diskTs = absentCacheFile.lastModified()
                if ((now - diskTs) in 0L until ttlMs) {
                    absentUrlCache[memKey] = diskTs
                    absentMarkersOut?.add(AbsentMarker(memKey, absentCacheFile))
                    return null
                }
            }
        }

        val resp = httpGet(fullUrl, headerTimeout = Duration.ofSeconds(30), patient = patient)
        if (resp.statusCode() == 200) {
            val body = resp.body()
            writeBytesAtomically(metaCacheFile, body)
            absentUrlCache.remove(memKey)
            if (absentCacheFile.isFile) runCatching { absentCacheFile.delete() }
            return body
        }
        if (resp.statusCode() in ABSENT_STATUSES) {
            if (cacheableNegative && ttlMs > 0L && (resp.statusCode() == 404 || resp.statusCode() == 410)) {
                absentUrlCache[memKey] = System.currentTimeMillis()
                runCatching { writeBytesAtomically(absentCacheFile, ByteArray(0)) }
                absentMarkersOut?.add(AbsentMarker(memKey, absentCacheFile))
            }
            return null
        }
        throw RepositoryUnavailableException("$fullUrl answered HTTP ${resp.statusCode()}")
    }

    /**
     * Downloads [url] into the cache as [fileName] unless it's already there, failing unless its
     * SHA-256 is [sha256]: for pinned tools such as [crow.build.android.R8Toolchain].
     */
    internal fun fetchVerified(
        url: String,
        fileName: String,
        sha256: String,
        onDownloadProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): File = fetchArtifactFile(url, fileName, sha256, onDownloadProgress).first

    /**
     * The cached copy of remote [url] pinned to [lockedSha256] by crow.lock, or `null` to download
     * it.
     */
    private fun cachedRemoteArtifact(
        url: String,
        fileName: String,
        lockedSha256: String?,
    ): Pair<File, String>? {
        val candidateSha = lockedSha256 ?: readCachedUrlSha256(url) ?: return null
        val sha = runCatching { validateSha256(candidateSha) }.getOrNull() ?: return null
        val cached = File(cacheDir, "artifacts/$sha/${validateCacheFileName(fileName)}")
        if (!cached.isFile) return null
        return if (isCachedArtifactVerified(cached, sha)) cached to sha else null
    }

    private fun isImmutableRemoteReleaseUrl(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) && !url.contains("SNAPSHOT", ignoreCase = true)

    private fun urlIndexFile(url: String): File {
        val key = CrowLock.sha256Hex(url.encodeToByteArray())
        return File(cacheDir, "url-index/$key.sha256")
    }

    private fun readCachedUrlSha256(url: String): String? {
        if (!isImmutableRemoteReleaseUrl(url)) return null
        val indexFile = urlIndexFile(url)
        if (!indexFile.isFile) return null
        return runCatching { indexFile.readText().trim().takeIf { it.length == 64 } }.getOrNull()
    }

    private fun recordCachedUrlSha256(url: String, sha256: String) {
        if (!isImmutableRemoteReleaseUrl(url)) return
        val indexFile = urlIndexFile(url)
        if (indexFile.isFile) {
            val existing = runCatching { indexFile.readText().trim() }.getOrNull()
            if (existing.equals(sha256, ignoreCase = true)) return
        }
        try {
            writeBytesAtomically(indexFile, sha256.encodeToByteArray())
        } catch (_: Throwable) {}
    }

    private fun sha256OfFile(file: File): String {
        hashComputations.incrementAndGet()
        return CrowLock.sha256Hex(file)
    }

    private fun sha256OfLocalFile(file: File, forceHash: Boolean): String {
        val key = file.canonicalPath
        val stamp = readFileMeta(file)
        if (!forceHash && stamp != null) {
            val existing = verifiedCacheFiles[key]
            val ageMs = System.currentTimeMillis() - stamp.lastModifiedMillis
            if (
                existing != null &&
                    existing.matches(stamp) &&
                    ageMs >= racyCleanWindowMs
            ) {
                return existing.sha256
            }
        }
        val actual = sha256OfFile(file)
        if (stamp != null) {
            verifiedCacheFiles[key] =
                VerifiedFileStamp(stamp.length, stamp.lastModifiedNanos, stamp.fileKey, actual)
        }
        return actual
    }

    private fun isLocalSourceVerified(source: File, expectedSha: String, strictVerify: Boolean): Boolean {
        val actual = sha256OfLocalFile(source, forceHash = strictVerify)
        return actual.equals(expectedSha, ignoreCase = true)
    }

    private fun isCachedArtifactVerified(cached: File, expectedSha: String): Boolean {
        val key = cached.canonicalPath
        val stamp = readFileMeta(cached)
        if (stamp != null) {
            val existing = verifiedCacheFiles[key]
            if (
                existing != null &&
                    existing.matches(stamp) &&
                    existing.sha256.equals(expectedSha, ignoreCase = true)
            ) {
                return true
            }
        }
        val actual = sha256OfFile(cached)
        if (!actual.equals(expectedSha, ignoreCase = true)) return false
        if (stamp != null) {
            verifiedCacheFiles[key] =
                VerifiedFileStamp(stamp.length, stamp.lastModifiedNanos, stamp.fileKey, actual)
        }
        return true
    }

    private fun verifyCachedArtifactOrThrow(
        cached: File,
        expectedSha: String,
        label: String,
        forceHash: Boolean = false,
    ) {
        val key = cached.canonicalPath
        val stamp = readFileMeta(cached)
        if (!forceHash && stamp != null) {
            val existing = verifiedCacheFiles[key]
            if (
                existing != null &&
                    existing.matches(stamp) &&
                    existing.sha256.equals(expectedSha, ignoreCase = true)
            ) {
                return
            }
        }
        val actual = sha256OfFile(cached)
        if (!actual.equals(expectedSha, ignoreCase = true)) {
            verifiedCacheFiles.remove(key)
            throw DependencyResolutionException(
                "Checksum mismatch for cached artifact $label: expected $expectedSha, actual $actual"
            )
        }
        if (stamp != null) {
            verifiedCacheFiles[key] =
                VerifiedFileStamp(stamp.length, stamp.lastModifiedNanos, stamp.fileKey, actual)
        }
    }

    private fun fetchArtifactFile(
        url: String,
        fileName: String,
        expectedSha256: String?,
        onDownloadProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): Pair<File, String> {
        val safeFileName = validateCacheFileName(fileName)
        val normalizedExpected = expectedSha256?.let { validateSha256(it) }
        if (normalizedExpected != null) {
            val cached = File(cacheDir, "artifacts/$normalizedExpected/$safeFileName")
            if (cached.isFile) {
                verifyCachedArtifactOrThrow(cached, normalizedExpected, safeFileName)
                return cached to normalizedExpected
            }
        }

        if (url.startsWith("file:")) {
            val f = fileFromFileUrl(url)
            if (!f.isFile) throw DependencyResolutionException("Artifact not found at $url")
            val sha256 = validateSha256(sha256OfLocalFile(f, forceHash = false))
            if (normalizedExpected != null && !sha256.equals(normalizedExpected, ignoreCase = true)) {
                throw DependencyResolutionException(
                    "Checksum mismatch for downloaded $url: expected $normalizedExpected, actual $sha256"
                )
            }
            val dest = File(cacheDir, "artifacts/$sha256/$safeFileName")
            if (!dest.isFile) {
                copyFileAtomically(f, dest)
            }
            recordVerifiedFile(dest, sha256)
            return dest to sha256
        }

        // Stream binary artifacts (e.g. 157 MB nativeruntime-dist-compat) to a temp file rather
        // than buffering the entire payload in JVM heap.
        val tmpDir = File(cacheDir, "tmp").apply { mkdirs() }
        val tmp =
            File(
                tmpDir,
                "$safeFileName.dl-${ProcessHandle.current().pid()}-${tmpCounter.incrementAndGet()}",
            )
        try {
            val resp =
                httpGetToFile(
                    url = url,
                    targetFile = tmp,
                    headerTimeout = Duration.ofSeconds(60),
                    onDownloadProgress = onDownloadProgress,
                )
            if (resp.statusCode() != 200) {
                throw DependencyResolutionException(
                    "HTTP ${resp.statusCode()} fetching artifact $url"
                )
            }
            val sha256 = validateSha256(sha256OfFile(tmp))
            if (normalizedExpected != null && !sha256.equals(normalizedExpected, ignoreCase = true)) {
                throw DependencyResolutionException(
                    "Checksum mismatch for downloaded $url: expected $normalizedExpected, actual $sha256"
                )
            }
            val dest = File(cacheDir, "artifacts/$sha256/$safeFileName")
            if (!dest.isFile) {
                moveFileAtomically(tmp, dest)
            } else {
                tmp.delete()
            }
            recordCachedUrlSha256(url, sha256)
            recordVerifiedFile(dest, sha256)
            return dest to sha256
        } finally {
            if (tmp.exists()) {
                try {
                    tmp.delete()
                } catch (_: Throwable) {}
            }
        }
    }

    internal var mavenCentralPrefixForTest: String = MAVEN_CENTRAL_PREFIX
    internal var googleMirrorPrefixForTest: String = GOOGLE_MAVEN_CENTRAL_MIRROR_PREFIX

    private fun mavenCentralMirrorUrlOrNull(url: String): String? =
        if (url.startsWith(mavenCentralPrefixForTest)) {
            googleMirrorPrefixForTest + url.removePrefix(mavenCentralPrefixForTest)
        } else {
            null
        }

    /**
     * GETs [url] into memory, retrying transient failures after each of [retryDelays]. The last
     * attempt's response or failure is what the caller sees, so a 404 or a persistent stall still
     * fails the build with its own message. Unless [patient], [NotOnMirrorException] cuts the long
     * waits for a throttled Maven Central short.
     */
    private fun httpGet(
        url: String,
        headerTimeout: Duration,
        patient: Boolean,
    ): HttpResponse<ByteArray> =
        httpGetWithRetry(url, headerTimeout, patient = patient) {
            HttpResponse.BodySubscribers.ofByteArray()
        }

    /** Streams [url] directly into [targetFile] with retry, stall detection, and mirror fallback. */
    private fun httpGetToFile(
        url: String,
        targetFile: File,
        headerTimeout: Duration,
        onDownloadProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): HttpResponse<java.nio.file.Path> =
        httpGetWithRetry(url, headerTimeout, onDownloadProgress) {
            targetFile.parentFile?.mkdirs()
            // Unlink any partial or error body written by an earlier attempt and truncate explicitly
            // because BodySubscribers.ofFile(Path) defaults to CREATE + WRITE without TRUNCATE_EXISTING.
            Files.deleteIfExists(targetFile.toPath())
            HttpResponse.BodySubscribers.ofFile(
                targetFile.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            )
        }

    private fun <T> httpGetWithRetry(
        url: String,
        headerTimeout: Duration,
        onDownloadProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
        patient: Boolean = true,
        subscriberFactory: () -> HttpResponse.BodySubscriber<T>,
    ): HttpResponse<T> {
        val server =
            if (url.startsWith(mavenCentralPrefixForTest)) "Maven Central" else URI(url).host
        val throttled = ThrottleNotices.current()?.Download(server, url.substringAfterLast('/'))
        try {
            return httpGetAttempts(
                url,
                headerTimeout,
                onDownloadProgress,
                patient,
                throttled,
                subscriberFactory,
            )
        } finally {
            throttled?.finished()
        }
    }

    private fun <T> httpGetAttempts(
        url: String,
        headerTimeout: Duration,
        onDownloadProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)?,
        patient: Boolean,
        throttled: ThrottleNotices.Download?,
        subscriberFactory: () -> HttpResponse.BodySubscriber<T>,
    ): HttpResponse<T> {
        var activeUrl = url
        var mirrorTried = false
        var mirrorLacksIt = false
        var retries = 0
        var rateLimited = 0
        while (true) {
            BuildCancellation.checkCancelled()
            val resp =
                try {
                    httpGetOnce(activeUrl, headerTimeout, onDownloadProgress, subscriberFactory)
                } catch (e: StalledDownloadException) {
                    if (retries >= retryDelays.size) {
                        throw DependencyResolutionException(
                            "${e.message} Tried ${retries + rateLimited + 1} times; check the " +
                                "network and retry."
                        )
                    }
                    null
                } catch (e: IOException) {
                    // Connection reset, refused, or header timeout: retried below.
                    if (retries >= retryDelays.size) throw e
                    null
                }
            val status = resp?.statusCode()
            if (activeUrl != url && (status == 404 || status == 403)) {
                // Mirror may not have synced a newly published release yet; revert to the primary URL.
                activeUrl = url
                mirrorLacksIt = status == 404
            } else if (resp != null && status !in RETRYABLE_STATUSES) {
                return resp
            }
            // Maven Central (Cloudflare) throttles large artifacts like nativeruntime-dist-compat
            // with 24-hour HTTP 429s; switch immediately to Google's official Maven Central mirror.
            if (status == 429 && !mirrorTried) {
                val mirror = mavenCentralMirrorUrlOrNull(activeUrl)
                if (mirror != null) {
                    mirrorTried = true
                    activeUrl = mirror
                    continue
                }
            }
            if (status == 429 && mirrorLacksIt && !patient) {
                throw NotOnMirrorException("$url answered HTTP 429")
            }
            val delay =
                if (status == 429 && rateLimited < rateLimitDelays.size) {
                    val retryAfter =
                        resp
                            .headers()
                            .firstValue("Retry-After")
                            .orElse(null)
                            ?.trim()
                            ?.toLongOrNull()
                    val planned = rateLimitDelays[rateLimited++]
                    retryAfter
                        ?.let { Duration.ofSeconds(it.coerceIn(0, MAX_RETRY_AFTER.seconds)) }
                        ?.takeIf { it > planned } ?: planned
                } else if (retries < retryDelays.size) {
                    retryDelays[retries++]
                } else {
                    // Out of attempts: the caller sees the last answer.
                    return checkNotNull(resp)
                }
            try {
                if (status == 429 && throttled != null) {
                    throttled.sleep(delay)
                } else {
                    Thread.sleep(delay.toMillis())
                }
            } catch (e: InterruptedException) {
                if (BuildCancellation.isCancelled()) {
                    throw BuildCancelledException()
                }
                Thread.currentThread().interrupt()
                throw e
            }
        }
    }

    /**
     * Thrown by [httpGetOnce] when a body stops arriving; a [DependencyResolutionException] for
     * callers.
     */
    private class StalledDownloadException(message: String) : RuntimeException(message)

    /**
     * One GET of [url]. [headerTimeout] bounds the wait for the response headers; after that the
     * body fails once it has gone [bodyStallTimeout] without new bytes.
     */
    private fun <T> httpGetOnce(
        url: String,
        headerTimeout: Duration,
        onDownloadProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
        subscriberFactory: () -> HttpResponse.BodySubscriber<T>,
    ): HttpResponse<T> {
        BuildCancellation.checkCancelled()
        val req =
            HttpRequest.newBuilder(URI(url))
                .header("User-Agent", "crow-build/${CrowVersion.CURRENT}")
                .GET()
                .build()
        // NO_PROGRESS until the headers arrive: before that, headerTimeout is in charge.
        val requestStartNanos = System.nanoTime()
        val headerTimeoutNanos = headerTimeout.toNanos()
        val lastProgress = AtomicLong(NO_PROGRESS)
        val bodyRef = AtomicReference<ProgressBody<T>?>(null)
        val future =
            httpClient.sendAsync(req) { responseInfo ->
                lastProgress.set(System.nanoTime())
                val totalBytes =
                    if (responseInfo.statusCode() == 200) {
                        responseInfo.headers().firstValueAsLong("content-length").orElse(-1L)
                    } else {
                        -1L
                    }
                val progressCb = if (responseInfo.statusCode() == 200) onDownloadProgress else null
                ProgressBody(subscriberFactory(), lastProgress, totalBytes, progressCb).also {
                    bodyRef.set(it)
                }
            }
        val job = BuildCancellation.currentJob()
        val cancelHook = Runnable {
            bodyRef.get()?.cancel()
            future.cancel(true)
        }
        job?.registerCancelHook(cancelHook)
        val stallNanos = bodyStallTimeout.toNanos()
        val pollMillis = (bodyStallTimeout.toMillis() / 4).coerceIn(10L, 1_000L)
        try {
            while (true) {
                BuildCancellation.checkCancelled()
                try {
                    return future.get(pollMillis, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    val now = System.nanoTime()
                    val since = lastProgress.get()
                    if (since == NO_PROGRESS && now - requestStartNanos > headerTimeoutNanos) {
                        bodyRef.get()?.cancel()
                        future.cancel(true)
                        throw java.net.http.HttpTimeoutException(
                            "Timed out waiting for response headers from $url after ${headerTimeout.seconds} s"
                        )
                    }
                    if (since != NO_PROGRESS && now - since > stallNanos) {
                        bodyRef.get()?.cancel()
                        future.cancel(true)
                        throw StalledDownloadException(
                            "Download stalled: no data for ${bodyStallTimeout.seconds} s from $url."
                        )
                    }
                } catch (e: InterruptedException) {
                    bodyRef.get()?.cancel()
                    future.cancel(true)
                    if (BuildCancellation.isCancelled()) {
                        throw BuildCancelledException()
                    }
                    Thread.currentThread().interrupt()
                    throw e
                } catch (e: java.util.concurrent.CancellationException) {
                    if (BuildCancellation.isCancelled()) {
                        throw BuildCancelledException()
                    }
                    throw IOException("GET $url cancelled", e)
                } catch (e: ExecutionException) {
                    if (BuildCancellation.isCancelled()) {
                        throw BuildCancelledException()
                    }
                    // Rethrow what httpClient.send would have thrown, so callers' handling is
                    // unchanged.
                    throw when (val cause = e.cause) {
                        is IOException,
                        is RuntimeException -> cause
                        else -> IOException("GET $url failed: ${cause?.message}", cause ?: e)
                    }
                }
            }
        } finally {
            job?.unregisterCancelHook(cancelHook)
        }
    }

    /**
     * Forwards to [inner], stamping [lastProgress] on every chunk so [httpGetWithRetry] can spot a
     * stall.
     */
    private class ProgressBody<T>(
        private val inner: HttpResponse.BodySubscriber<T>,
        private val lastProgress: AtomicLong,
        private val totalBytes: Long = -1L,
        private val onDownloadProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
    ) : HttpResponse.BodySubscriber<T> {
        @Volatile private var subscription: Flow.Subscription? = null
        private var receivedBytes: Long = 0L

        fun cancel() {
            subscription?.cancel()
        }

        override fun getBody(): CompletionStage<T> = inner.body

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            onDownloadProgress?.invoke(0L, totalBytes)
            inner.onSubscribe(subscription)
        }

        override fun onNext(item: List<ByteBuffer>) {
            lastProgress.set(System.nanoTime())
            if (onDownloadProgress != null) {
                var chunk = 0L
                for (buf in item) chunk += buf.remaining().toLong()
                receivedBytes += chunk
                onDownloadProgress.invoke(receivedBytes, totalBytes)
            }
            inner.onNext(item)
        }

        override fun onError(throwable: Throwable) = inner.onError(throwable)

        override fun onComplete() = inner.onComplete()
    }

    private fun copyFileAtomically(src: File, dest: File) {
        val parent = dest.absoluteFile.parentFile
        parent?.mkdirs()
        val tmp =
            File(
                parent ?: File("."),
                "${dest.name}.tmp-${ProcessHandle.current().pid()}-${tmpCounter.incrementAndGet()}",
            )
        try {
            Files.copy(src.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
            moveFileAtomically(tmp, dest)
        } finally {
            if (tmp.exists()) {
                try {
                    tmp.delete()
                } catch (_: Throwable) {}
            }
        }
    }

    private fun moveFileAtomically(src: File, dest: File) {
        dest.absoluteFile.parentFile?.mkdirs()
        try {
            Files.move(
                src.toPath(),
                dest.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(src.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun writeBytesAtomically(dest: File, bytes: ByteArray) {
        val parent = dest.absoluteFile.parentFile
        parent?.mkdirs()
        val tmp =
            File(
                parent ?: File("."),
                "${dest.name}.tmp-${ProcessHandle.current().pid()}-${tmpCounter.incrementAndGet()}",
            )
        try {
            tmp.writeBytes(bytes)
            try {
                Files.move(
                    tmp.toPath(),
                    dest.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    private fun mavenRelativeBase(group: String, artifact: String, version: String): String =
        "${group.replace('.', '/')}/$artifact/$version"

    private fun joinUrl(base: String, rel: String): String =
        "${base.trimEnd('/')}/${rel.trimStart('/')}"

    private fun splitGa(coord: String): Pair<String, String> {
        val idx = coord.indexOf(':')
        if (idx <= 0 || idx == coord.lastIndex) {
            throw DependencyResolutionException(
                "Invalid Maven coordinate '$coord' (expected 'group:artifact')"
            )
        }
        return coord.substring(0, idx) to coord.substring(idx + 1)
    }

    private fun firstChildElement(parent: Element, name: String): Element? {
        val list = parent.childNodes
        for (i in 0 until list.length) {
            val n = list.item(i)
            if (n is Element && n.tagName == name) return n
        }
        return null
    }

    private fun childElements(parent: Element, name: String): List<Element> {
        val out = ArrayList<Element>()
        val list = parent.childNodes
        for (i in 0 until list.length) {
            val n = list.item(i)
            if (n is Element && n.tagName == name) out += n
        }
        return out
    }

    private fun childText(parent: Element, name: String): String? =
        firstChildElement(parent, name)?.textContent?.trim()?.takeIf { it.isNotEmpty() }

    public companion object {
        private data class FileMeta(
            val length: Long,
            val lastModifiedNanos: Long,
            val lastModifiedMillis: Long,
            val fileKey: Any?,
        )

        private data class VerifiedFileStamp(
            val length: Long,
            val lastModifiedNanos: Long,
            val fileKey: Any?,
            val sha256: String,
        ) {
            fun matches(meta: FileMeta): Boolean =
                length == meta.length &&
                    lastModifiedNanos == meta.lastModifiedNanos &&
                    fileKey == meta.fileKey
        }

        /**
         * Shared HTTP/2-capable client across daemon builds so TLS handshakes and connections stay
         * warm instead of spawning a new selector pool per `MavenResolver` instance.
         */
        private val defaultHttpClient: HttpClient by lazy {
            HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build()
        }

        private const val MAX_CONCURRENT_FETCHES: Int = 8

        private val fetchThreadSeq = AtomicInteger(0)

        /**
         * Bounded daemon worker pool for concurrent Maven metadata and binary artifact fetches;
         * core threads time out when idle so no idle threads linger.
         */
        internal val fetchExecutor: ThreadPoolExecutor by lazy {
            ThreadPoolExecutor(
                    MAX_CONCURRENT_FETCHES,
                    MAX_CONCURRENT_FETCHES,
                    30L,
                    TimeUnit.SECONDS,
                    LinkedBlockingQueue(),
                ) { r ->
                    Thread(r, "crow-resolve-${fetchThreadSeq.incrementAndGet()}").apply {
                        isDaemon = true
                    }
                }
                .apply { allowCoreThreadTimeOut(true) }
        }

        private val tmpCounter = AtomicLong(0L)

        /**
         * Process-wide verification memo for immutable content-addressed cache files and racy-clean
         * local files so warm daemon builds and tests don't re-hash megabytes of unchanged
         * JARs/AARs on every run.
         */
        private val verifiedCacheFiles = ConcurrentHashMap<String, VerifiedFileStamp>()

        /**
         * Process-wide in-memory negative 404/410 cache keyed by `"<canonicalCacheDir>|<url>"` to
         * epoch-ms timestamp, backed by `<cacheDir>/meta/<sha>.404` on disk.
         */
        private val absentUrlCache = ConcurrentHashMap<String, Long>()

        private const val DEFAULT_RACY_CLEAN_WINDOW_MS: Long = 2_000L

        private val CROW_MAVEN_URL: String = RepositorySpec.CROW_MAVEN.url

        /** Wait briefly before streaming intermediate resolution lines so warm runs stay quiet. */
        private const val PROGRESS_INITIAL_DELAY_MS: Long = 150L

        /** Minimum gap between intermediate metadata resolution progress lines. */
        private const val PROGRESS_INTERVAL_MS: Long = 120L

        private fun readFileMeta(file: File): FileMeta? =
            runCatching {
                val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
                val mtime = attrs.lastModifiedTime()
                val inst = mtime.toInstant()
                FileMeta(
                    length = attrs.size(),
                    lastModifiedNanos = inst.epochSecond * 1_000_000_000L + inst.nano,
                    lastModifiedMillis = mtime.toMillis(),
                    fileKey = attrs.fileKey(),
                )
            }
                .getOrNull()

        private fun recordVerifiedFile(file: File, sha256: String) {
            val meta = readFileMeta(file) ?: return
            verifiedCacheFiles[file.canonicalPath] =
                VerifiedFileStamp(meta.length, meta.lastModifiedNanos, meta.fileKey, sha256)
        }

        /**
         * Returns the cached SHA-256 of [file] when its `(path, size, mtimeNanos, fileKey)` stamp
         * matches and is outside the racy-clean window; otherwise hashes [file] and updates the
         * memo. Used by `InProcessD8` and `R8Toolchain` to avoid re-hashing unchanged JARs on warm
         * runs.
         */
        internal fun cachedSha256Hex(file: File): String {
            val key = file.canonicalPath
            val meta = readFileMeta(file)
            if (meta != null) {
                val existing = verifiedCacheFiles[key]
                val ageMs = System.currentTimeMillis() - meta.lastModifiedMillis
                if (
                    existing != null &&
                        existing.matches(meta) &&
                        ageMs >= DEFAULT_RACY_CLEAN_WINDOW_MS
                ) {
                    return existing.sha256
                }
            }
            val actual = CrowLock.sha256Hex(file)
            if (meta != null) {
                verifiedCacheFiles[key] =
                    VerifiedFileStamp(meta.length, meta.lastModifiedNanos, meta.fileKey, actual)
            }
            return actual
        }

        /**
         * Verifies that [file] matches [expectedSha256], reusing the `(path, size, mtimeNanos,
         * fileKey)` memo when unchanged.
         */
        internal fun isFileVerified(file: File, expectedSha256: String): Boolean {
            if (!file.isFile) return false
            val key = file.canonicalPath
            val meta = readFileMeta(file)
            if (meta != null) {
                val existing = verifiedCacheFiles[key]
                if (
                    existing != null &&
                        existing.matches(meta) &&
                        existing.sha256.equals(expectedSha256, ignoreCase = true)
                ) {
                    return true
                }
            }
            val actual = CrowLock.sha256Hex(file)
            if (!actual.equals(expectedSha256, ignoreCase = true)) return false
            if (meta != null) {
                verifiedCacheFiles[key] =
                    VerifiedFileStamp(meta.length, meta.lastModifiedNanos, meta.fileKey, actual)
            }
            return true
        }

        /** Clears in-memory negative 404 entries (all or for a specific [cacheDir]). */
        internal fun clearNegativeCache(cacheDir: File? = null) {
            if (cacheDir == null) {
                absentUrlCache.clear()
            } else {
                val prefix = "${cacheDir.canonicalPath}|"
                absentUrlCache.keys.removeIf { it.startsWith(prefix) }
            }
        }

        /** Clears the in-memory file SHA-256 verification memo (for tests). */
        internal fun clearVerifiedFileCache() {
            verifiedCacheFiles.clear()
        }

        /**
         * [httpGet]'s "headers not here yet" marker; never a real [System.nanoTime] reading in
         * practice.
         */
        private const val NO_PROGRESS: Long = Long.MIN_VALUE

        /** The comment Gradle leaves in the `.pom` of a release that also has a `.module`. */
        private const val GRADLE_METADATA_MARKER: String = "published-with-gradle-metadata"

        private const val MAVEN_CENTRAL_PREFIX: String = "https://repo1.maven.org/maven2/"

        private const val GOOGLE_MAVEN_CENTRAL_MIRROR_PREFIX: String =
            "https://maven-central.storage-download.googleapis.com/maven2/"

        /**
         * Responses worth another try: request timeout, rate limiting, and server-side failures.
         */
        private val RETRYABLE_STATUSES: Set<Int> = setOf(408, 429, 500, 502, 503, 504)

        /**
         * The longest `Retry-After` honoured: a server asking for more is retried sooner anyway.
         */
        private val MAX_RETRY_AFTER: Duration = Duration.ofSeconds(60)

        /**
         * The answers that mean "this repository doesn't have it": not found or gone, and the 401
         * or 403 that object stores and private repositories give for a missing path.
         */
        private val ABSENT_STATUSES: Set<Int> = setOf(401, 403, 404, 410)

        private val SHA256_REGEX = Regex("""^[0-9a-fA-F]{64}$""")

        internal fun validateSha256(sha256: String): String {
            if (!SHA256_REGEX.matches(sha256)) {
                throw DependencyResolutionException(
                    "Invalid SHA-256 digest '$sha256' (expected 64 hexadecimal characters)"
                )
            }
            return sha256.lowercase()
        }

        internal fun validateCacheFileName(fileName: String): String {
            if (
                fileName.isEmpty() ||
                    fileName == "." ||
                    fileName == ".." ||
                    '/' in fileName ||
                    '\\' in fileName ||
                    ".." in fileName ||
                    '\u0000' in fileName
            ) {
                throw DependencyResolutionException("Unsafe artifact file name '$fileName'")
            }
            return fileName
        }

        /**
         * Default global Crow artifact & metadata cache directory (`$CROW_HOME/cache`, else
         * `~/.crow/cache`).
         */
        public fun defaultCacheDir(): File = File(DaemonDiscovery.defaultCrowHome(), "cache")

        /**
         * Compares two Maven / semantic versions for Gradle-compatible highest-version mediation.
         */
        public fun compareVersions(a: String, b: String): Int {
            if (a == b) return 0
            val pa = tokenizeVersion(a)
            val pb = tokenizeVersion(b)
            val max = maxOf(pa.size, pb.size)
            for (i in 0 until max) {
                val sa = pa.getOrNull(i)
                val sb = pb.getOrNull(i)
                if (sa == sb) continue
                if (sa == null) return if (isQualifier(sb)) 1 else -1
                if (sb == null) return if (isQualifier(sa)) -1 else 1
                val na = sa.toLongOrNull()
                val nb = sb.toLongOrNull()
                val cmp =
                    when {
                        na != null && nb != null -> na.compareTo(nb)
                        na != null -> 1
                        nb != null -> -1
                        else ->
                            qualifierRank(sa).compareTo(qualifierRank(sb)).takeIf { it != 0 }
                                ?: sa.lowercase().compareTo(sb.lowercase()).takeIf { it != 0 }
                                ?: sa.compareTo(sb)
                    }
                if (cmp != 0) return cmp
            }
            return 0
        }

        private fun tokenizeVersion(version: String): List<String> {
            val tokens = ArrayList<String>()
            val cur = StringBuilder()
            var lastWasDigit: Boolean? = null
            for (ch in version) {
                if (ch == '.' || ch == '-' || ch == '_') {
                    if (cur.isNotEmpty()) {
                        tokens += cur.toString()
                        cur.setLength(0)
                    }
                    lastWasDigit = null
                    continue
                }
                val isDigit = ch in '0'..'9'
                if (lastWasDigit != null && lastWasDigit != isDigit && cur.isNotEmpty()) {
                    tokens += cur.toString()
                    cur.setLength(0)
                }
                cur.append(ch)
                lastWasDigit = isDigit
            }
            if (cur.isNotEmpty()) tokens += cur.toString()
            return tokens
        }

        private fun isQualifier(token: String?): Boolean =
            token != null && token.toLongOrNull() == null

        private fun qualifierRank(q: String): Int =
            when (q.lowercase()) {
                "snapshot" -> 0
                "alpha",
                "a" -> 1
                "beta",
                "b" -> 2
                "milestone",
                "m" -> 3
                "rc",
                "cr" -> 4
                "final",
                "ga",
                "release" -> 5
                else -> 3
            }
    }
}
