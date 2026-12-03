package crow.build.daemon

import java.io.File
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit

/**
 * Watches [roots] for changed source files (`.kt` by default) and optionally [configDir]
 * (non-recursively) for manifest/lock files (`crow.jsonc`, `crow.toml`, `crow.lock`) for `crow
 * dev`, reporting each channel in settled batches.
 *
 * Uses the platform's file events where the JDK has them (inotify on Linux, Windows). Where the
 * JDK's `WatchService` only polls (macOS, about every 10 seconds, which made every hot reload wait
 * ~1.5 s on average), it scans the roots itself every [scanIntervalMs], comparing each file's
 * modification time and size: cheap for a source tree, with the interval as the latency. Source
 * changes settle after [settleMs] (default 30 ms) while config changes settle after
 * [configSettleMs] (default 250 ms) so multi-file writes such as `crow add` (`crow.jsonc` +
 * `crow.lock`) trigger one rebuild.
 */
internal class SourceWatcher(
    private val roots: List<File>,
    private val extension: String = "kt",
    private val scanIntervalMs: Long = 50,
    private val settleMs: Long = 30,
    private val usePolling: Boolean = jdkWatcherPolls(),
    private val configDir: File? = null,
    private val configFileNames: Set<String> = DEFAULT_CONFIG_FILES,
    private val configSettleMs: Long = DEFAULT_CONFIG_SETTLE_MS,
) {
    /**
     * Blocks, calling [onChange] with each settled batch of changed source files and
     * [onConfigChange] with each settled batch of changed/deleted config files, until [stopped] is
     * true. [onReady] runs once the watcher can see changes (its directories are registered, or its
     * first scan is done): an edit before then may be missed.
     */
    fun run(
        stopped: () -> Boolean,
        onReady: () -> Unit = {},
        onConfigChange: (List<File>) -> Unit = {},
        onChange: (List<File>) -> Unit,
    ) {
        if (usePolling) {
            poll(stopped, onReady, onChange, onConfigChange)
        } else {
            watchEvents(stopped, onReady, onChange, onConfigChange)
        }
    }

    private fun poll(
        stopped: () -> Boolean,
        onReady: () -> Unit,
        onChange: (List<File>) -> Unit,
        onConfigChange: (List<File>) -> Unit,
    ) {
        var seenSources = scanSources()
        var seenConfig = scanConfig()
        val pendingSources = LinkedHashSet<File>()
        var sourceQuietSinceNs = 0L
        val pendingConfig = LinkedHashSet<File>()
        var configQuietSinceNs = 0L
        val sourceSettleNs = TimeUnit.MILLISECONDS.toNanos(settleMs)
        val configSettleNs = TimeUnit.MILLISECONDS.toNanos(configSettleMs)

        onReady()
        while (!stopped()) {
            if (!sleep(scanIntervalMs)) return
            val nowNs = System.nanoTime()

            val latestSources = scanSources()
            val moreSources = changedSourcesBetween(seenSources, latestSources)
            seenSources = latestSources
            if (moreSources.isNotEmpty()) {
                pendingSources += moreSources
                sourceQuietSinceNs = nowNs
            }

            if (configDir != null) {
                val latestConfig = scanConfig()
                val moreConfig = changedConfigBetween(seenConfig, latestConfig)
                seenConfig = latestConfig
                if (moreConfig.isNotEmpty()) {
                    pendingConfig += moreConfig
                    configQuietSinceNs = nowNs
                }
            }

            if (pendingConfig.isNotEmpty() && nowNs - configQuietSinceNs >= configSettleNs) {
                val batch = pendingConfig.map { canonicalOrAbsolute(it) }.distinct()
                pendingConfig.clear()
                if (batch.isNotEmpty()) {
                    onConfigChange(batch)
                    if (stopped()) return
                    // Re-scan sources after a config callback so edits made while rebuilding
                    // coalesce cleanly on the next tick.
                    seenSources = scanSources()
                }
            }

            if (
                pendingSources.isNotEmpty() &&
                    pendingConfig.isEmpty() &&
                    nowNs - sourceQuietSinceNs >= sourceSettleNs
            ) {
                val batch = pendingSources.toSet()
                pendingSources.clear()
                reportSources(batch, onChange)
                if (stopped()) return
            }
        }
    }

    private fun watchEvents(
        stopped: () -> Boolean,
        onReady: () -> Unit,
        onChange: (List<File>) -> Unit,
        onConfigChange: (List<File>) -> Unit,
    ) {
        FileSystems.getDefault().newWatchService().use { ws ->
            val sourceDirs = HashMap<WatchKey, Path>()
            for (root in roots) registerRecursive(ws, root.toPath(), sourceDirs)
            val configKey: WatchKey? =
                configDir
                    ?.takeIf { it.isDirectory }
                    ?.toPath()
                    ?.let { dir ->
                        runCatching {
                                dir.register(
                                    ws,
                                    StandardWatchEventKinds.ENTRY_CREATE,
                                    StandardWatchEventKinds.ENTRY_MODIFY,
                                    StandardWatchEventKinds.ENTRY_DELETE,
                                )
                            }
                            .getOrNull()
                    }
            onReady()

            val pendingSources = LinkedHashSet<File>()
            var sourceQuietSinceNs = 0L
            val pendingConfig = LinkedHashSet<File>()
            var configQuietSinceNs = 0L
            val sourceSettleNs = TimeUnit.MILLISECONDS.toNanos(settleMs)
            val configSettleNs = TimeUnit.MILLISECONDS.toNanos(configSettleMs)

            while (!stopped()) {
                val nowNs = System.nanoTime()
                var waitMs = 250L
                if (pendingSources.isNotEmpty()) {
                    val remMs =
                        TimeUnit.NANOSECONDS.toMillis(
                                (sourceQuietSinceNs + sourceSettleNs - nowNs).coerceAtLeast(0L)
                            )
                            .coerceAtLeast(1L)
                    waitMs = minOf(waitMs, remMs)
                }
                if (pendingConfig.isNotEmpty()) {
                    val remMs =
                        TimeUnit.NANOSECONDS.toMillis(
                                (configQuietSinceNs + configSettleNs - nowNs).coerceAtLeast(0L)
                            )
                            .coerceAtLeast(1L)
                    waitMs = minOf(waitMs, remMs)
                }

                // Nullable on purpose: `poll` returns null when no event arrives before the
                // timeout, letting pending settle timers fire cleanly.
                val key: WatchKey? =
                    try {
                        ws.poll(waitMs, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        return
                    }
                val afterPollNs = System.nanoTime()
                if (key != null) {
                    val hitSource = collectKey(ws, key, sourceDirs, configKey, pendingSources, pendingConfig)
                    if (hitSource.first) sourceQuietSinceNs = afterPollNs
                    if (hitSource.second) configQuietSinceNs = afterPollNs
                }

                if (
                    pendingConfig.isNotEmpty() &&
                        afterPollNs - configQuietSinceNs >= configSettleNs
                ) {
                    val batch = pendingConfig.map { canonicalOrAbsolute(it) }.distinct()
                    pendingConfig.clear()
                    if (batch.isNotEmpty()) {
                        onConfigChange(batch)
                        if (stopped()) return
                    }
                }

                if (
                    pendingSources.isNotEmpty() &&
                        pendingConfig.isEmpty() &&
                        afterPollNs - sourceQuietSinceNs >= sourceSettleNs
                ) {
                    val batch = pendingSources.toSet()
                    pendingSources.clear()
                    reportSources(batch, onChange)
                    if (stopped()) return
                }
            }
        }
    }

    private fun collectKey(
        ws: WatchService,
        key: WatchKey,
        sourceDirs: MutableMap<WatchKey, Path>,
        configKey: WatchKey?,
        outSources: MutableSet<File>,
        outConfig: MutableSet<File>,
    ): Pair<Boolean, Boolean> {
        var sawSource = false
        var sawConfig = false
        val isConfigKey = configKey != null && key == configKey
        val sourceDir = sourceDirs[key]
        val cfgDirPath = configDir?.toPath()

        for (event in key.pollEvents()) {
            val rel = event.context() as? Path ?: continue
            if (isConfigKey && cfgDirPath != null) {
                val name = rel.fileName?.toString()
                if (name != null && name in configFileNames) {
                    outConfig += cfgDirPath.resolve(rel).toFile()
                    sawConfig = true
                }
            }
            if (sourceDir != null) {
                val full = sourceDir.resolve(rel)
                if (
                    event.kind() == StandardWatchEventKinds.ENTRY_CREATE &&
                        Files.isDirectory(full) &&
                        !Files.isSymbolicLink(full)
                ) {
                    runCatching { registerRecursive(ws, full, sourceDirs) }
                    val created = walkFilesNoFollow(full.toFile())
                    if (created.isNotEmpty()) {
                        outSources += created
                        sawSource = true
                    }
                } else if (full.toString().endsWith(".$extension")) {
                    outSources += full.toFile()
                    sawSource = true
                }
            }
        }
        key.reset()
        return sawSource to sawConfig
    }

    private fun registerRecursive(
        ws: WatchService,
        root: Path,
        dirs: MutableMap<WatchKey, Path>,
    ) {
        if (!Files.isDirectory(root)) return
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    val key =
                        dir.register(
                            ws,
                            StandardWatchEventKinds.ENTRY_CREATE,
                            StandardWatchEventKinds.ENTRY_MODIFY,
                            StandardWatchEventKinds.ENTRY_DELETE,
                        )
                    dirs[key] = dir
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    /** Each source file under [roots] with its modification time (ns) and size. */
    private fun scanSources(): Map<File, Pair<Long, Long>> {
        val out = HashMap<File, Pair<Long, Long>>()
        for (root in roots) {
            if (!root.isDirectory) continue
            for (f in walkFilesNoFollow(root)) {
                val attrs =
                    runCatching {
                            Files.readAttributes(f.toPath(), BasicFileAttributes::class.java)
                        }
                        .getOrNull() ?: continue
                out[f] = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS) to attrs.size()
            }
        }
        return out
    }

    /** Each watched config file directly under [configDir] with its mtime (ns) and size. */
    private fun scanConfig(): Map<File, Pair<Long, Long>> {
        val dir = configDir ?: return emptyMap()
        if (!dir.isDirectory) return emptyMap()
        val out = HashMap<File, Pair<Long, Long>>(configFileNames.size)
        for (name in configFileNames) {
            val f = File(dir, name)
            if (!f.isFile) continue
            val attrs =
                runCatching { Files.readAttributes(f.toPath(), BasicFileAttributes::class.java) }
                    .getOrNull() ?: continue
            out[f] = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS) to attrs.size()
        }
        return out
    }

    /** Walks [root] without following directory symlinks (immune to symlink cycles). */
    private fun walkFilesNoFollow(root: File): List<File> {
        val files = ArrayList<File>()
        runCatching {
            Files.walkFileTree(
                root.toPath(),
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(
                        path: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        if (attrs.isRegularFile) {
                            val f = path.toFile()
                            if (f.extension == extension) files += f
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(
                        path: Path,
                        exc: java.io.IOException,
                    ): FileVisitResult = FileVisitResult.CONTINUE
                },
            )
        }
        return files
    }

    /** Source files added or modified from [before] to [after]. */
    private fun changedSourcesBetween(
        before: Map<File, Pair<Long, Long>>,
        after: Map<File, Pair<Long, Long>>,
    ): List<File> = after.filter { (file, stamp) -> before[file] != stamp }.keys.toList()

    /** Config files added, modified, or deleted from [before] to [after]. */
    private fun changedConfigBetween(
        before: Map<File, Pair<Long, Long>>,
        after: Map<File, Pair<Long, Long>>,
    ): List<File> {
        val out = ArrayList<File>()
        for ((file, stamp) in after) {
            if (before[file] != stamp) out += file
        }
        for (file in before.keys) {
            if (file !in after) out += file
        }
        return out
    }

    private fun reportSources(changed: Set<File>, onChange: (List<File>) -> Unit) {
        val existing = changed.filter { it.isFile }.map { it.canonicalFile }.distinct()
        if (existing.isNotEmpty()) onChange(existing)
    }

    private fun canonicalOrAbsolute(file: File): File =
        runCatching { file.canonicalFile }.getOrDefault(file.absoluteFile)

    private fun sleep(ms: Long): Boolean =
        try {
            Thread.sleep(ms)
            true
        } catch (_: InterruptedException) {
            false
        }

    companion object {
        val DEFAULT_CONFIG_FILES: Set<String> = setOf("crow.jsonc", "crow.toml", "crow.lock")
        const val DEFAULT_CONFIG_SETTLE_MS: Long = 250L

        /**
         * Whether the JDK's `WatchService` here is its polling fallback (macOS) rather than native
         * events.
         */
        fun jdkWatcherPolls(): Boolean =
            runCatching {
                    FileSystems.getDefault().newWatchService().use {
                        it.javaClass.name.endsWith("PollingWatchService")
                    }
                }
                .getOrDefault(true)
    }
}
