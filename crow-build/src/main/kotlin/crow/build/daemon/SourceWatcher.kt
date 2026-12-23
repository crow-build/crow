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
 * JDK's `WatchService` only polls (macOS, about every 10 seconds), it looks for changes itself, by
 * modification time and size: at every file each [scanIntervalMs], and at the [RECENT_FILES] files
 * edited last, which the next save is most likely to touch, each [quickLookMs]. The quick looks stop
 * after [QUICK_LOOKS_MS] without a change, so a session left open costs little.
 *
 * A change is reported once nothing changed for a while, so that it's read whole and files saved
 * together are reported together: [singleSettleMs] for one file, [settleMs] for several, or for an
 * empty file, which may be one an editor cleared and hasn't written yet. Config changes settle after
 * [configSettleMs], so multi-file writes such as `crow add` (`crow.jsonc` + `crow.lock`) trigger one
 * rebuild.
 */
internal class SourceWatcher(
    private val roots: List<File>,
    private val extension: String = "kt",
    private val scanIntervalMs: Long = 50,
    private val quickLookMs: Long = 10,
    private val settleMs: Long = 30,
    private val singleSettleMs: Long = 10,
    private val usePolling: Boolean = jdkWatcherPolls(),
    private val configDir: File? = null,
    private val configFileNames: Set<String> = DEFAULT_CONFIG_FILES,
    private val configSettleMs: Long = DEFAULT_CONFIG_SETTLE_MS,
) {
    /** How the watched files looked at one moment ([snapshot]). */
    class Snapshot
    internal constructor(
        internal val sources: Map<File, Stamp>,
        internal val config: Map<File, Stamp>,
    )

    /** How the watched files look now, for a later [run] to report what changed since. */
    fun snapshot(): Snapshot = Snapshot(scanSources(), scanConfig())

    /**
     * Blocks, calling [onChange] with each settled batch of changed source files and
     * [onConfigChange] with each settled batch of changed/deleted config files, until [stopped] is
     * true. Files that changed after [since] are reported first; without it, an edit is only sure to
     * be seen once [onReady] ran (the directories are registered, or the first scan is done).
     */
    fun run(
        stopped: () -> Boolean,
        since: Snapshot? = null,
        onReady: () -> Unit = {},
        onConfigChange: (List<File>) -> Unit = {},
        onChange: (List<File>) -> Unit,
    ) {
        if (usePolling) {
            poll(stopped, since, onReady, onChange, onConfigChange)
        } else {
            watchEvents(stopped, since, onReady, onChange, onConfigChange)
        }
    }

    private fun poll(
        stopped: () -> Boolean,
        since: Snapshot?,
        onReady: () -> Unit,
        onChange: (List<File>) -> Unit,
        onConfigChange: (List<File>) -> Unit,
    ) {
        val start = since ?: snapshot()
        val seenSources = HashMap(start.sources)
        var recent = recentlyEdited(seenSources)
        var seenConfig = start.config
        val pendingSources = LinkedHashSet<File>()
        var sourceQuietSinceNs = 0L
        val pendingConfig = LinkedHashSet<File>()
        var configQuietSinceNs = 0L
        var lastChangeNs = System.nanoTime()
        var lastScanNs = lastChangeNs
        val scanNs = TimeUnit.MILLISECONDS.toNanos(scanIntervalMs)
        val quickLooksNs = TimeUnit.MILLISECONDS.toNanos(QUICK_LOOKS_MS)
        val configSettleNs = TimeUnit.MILLISECONDS.toNanos(configSettleMs)

        /** Notes the files whose stamp in [latest] is new; returns whether there were any. */
        fun note(latest: Map<File, Stamp>): Boolean {
            val changed = changedSourcesBetween(seenSources, latest)
            if (changed.isEmpty()) return false
            for (file in changed) seenSources[file] = latest.getValue(file)
            recent = recentlyEdited(seenSources)
            pendingSources += changed
            sourceQuietSinceNs = System.nanoTime()
            lastChangeNs = sourceQuietSinceNs
            return true
        }

        /** Looks at every source and config file; returns whether any changed. */
        fun scanAll(): Boolean {
            val latest = scanSources()
            // Forgets deleted files, so one that comes back is a change.
            seenSources.keys.retainAll(latest.keys)
            val moreSources = note(latest)
            val latestConfig = scanConfig()
            val moreConfig = changedConfigBetween(seenConfig, latestConfig)
            seenConfig = latestConfig
            lastScanNs = System.nanoTime()
            if (moreConfig.isNotEmpty()) {
                pendingConfig += moreConfig
                configQuietSinceNs = lastScanNs
                lastChangeNs = lastScanNs
            }
            return moreSources || moreConfig.isNotEmpty()
        }

        onReady()
        while (!stopped()) {
            val quick = System.nanoTime() - lastChangeNs < quickLooksNs
            if (!sleep(if (quick) minOf(quickLookMs, scanIntervalMs) else scanIntervalMs)) return
            if (quick) note(stampsOf(recent))
            val nowNs = System.nanoTime()
            if (nowNs - lastScanNs >= scanNs) scanAll()

            if (pendingConfig.isNotEmpty() && nowNs - configQuietSinceNs >= configSettleNs) {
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
                    nowNs - sourceQuietSinceNs >= settleNs(pendingSources) &&
                    // A last look at everything: a file saved together with these belongs with
                    // them, and a config file goes first.
                    !scanAll()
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
        since: Snapshot?,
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
            var sourceQuietSinceNs = System.nanoTime()
            val pendingConfig = LinkedHashSet<File>()
            var configQuietSinceNs = sourceQuietSinceNs
            if (since != null) {
                // Events only tell about changes from here on.
                val now = snapshot()
                pendingSources += changedSourcesBetween(since.sources, now.sources)
                pendingConfig += changedConfigBetween(since.config, now.config)
            }
            val configSettleNs = TimeUnit.MILLISECONDS.toNanos(configSettleMs)

            while (!stopped()) {
                val nowNs = System.nanoTime()
                var waitMs = 250L
                if (pendingSources.isNotEmpty()) {
                    val remMs =
                        TimeUnit.NANOSECONDS.toMillis(
                                (sourceQuietSinceNs + settleNs(pendingSources) - nowNs)
                                    .coerceAtLeast(0L)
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
                    val hitSource =
                        collectKey(ws, key, sourceDirs, configKey, pendingSources, pendingConfig)
                    if (hitSource.first) sourceQuietSinceNs = afterPollNs
                    if (hitSource.second) configQuietSinceNs = afterPollNs
                }

                if (
                    pendingConfig.isNotEmpty() && afterPollNs - configQuietSinceNs >= configSettleNs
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
                        afterPollNs - sourceQuietSinceNs >= settleNs(pendingSources)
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
                    walkFilesNoFollow(full.toFile()) { file, _ ->
                        outSources += file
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

    /** How long [changed] must stay as they are before they're reported. */
    private fun settleNs(changed: Set<File>): Long {
        val single = changed.size == 1 && changed.first().length() > 0L
        return TimeUnit.MILLISECONDS.toNanos(if (single) minOf(singleSettleMs, settleMs) else settleMs)
    }

    /** What a look at a file compares: a save changes at least one of these. */
    internal data class Stamp(val modifiedNs: Long, val size: Long)

    private fun stampOf(attrs: BasicFileAttributes): Stamp =
        Stamp(attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS), attrs.size())

    /** The stamps of [files], without those that don't exist. */
    private fun stampsOf(files: List<File>): Map<File, Stamp> {
        val out = HashMap<File, Stamp>(files.size * 2)
        for (file in files) {
            runCatching { Files.readAttributes(file.toPath(), BasicFileAttributes::class.java) }
                .onSuccess { out[file] = stampOf(it) }
        }
        return out
    }

    private fun recentlyEdited(files: Map<File, Stamp>): List<File> =
        files.entries
            .sortedByDescending { it.value.modifiedNs }
            .take(RECENT_FILES)
            .map { it.key }

    /** Each source file under [roots] with its stamp. */
    private fun scanSources(): Map<File, Stamp> {
        val out = HashMap<File, Stamp>()
        for (root in roots) {
            if (root.isDirectory) walkFilesNoFollow(root) { file, attrs -> out[file] = stampOf(attrs) }
        }
        return out
    }

    /** Each watched config file directly under [configDir] with its stamp. */
    private fun scanConfig(): Map<File, Stamp> {
        val dir = configDir ?: return emptyMap()
        if (!dir.isDirectory) return emptyMap()
        return stampsOf(configFileNames.map { File(dir, it) }.filter { it.isFile })
    }

    /**
     * Calls [visit] with each source file under [root], without following symlinks (immune to
     * symlink cycles).
     */
    private fun walkFilesNoFollow(root: File, visit: (File, BasicFileAttributes) -> Unit) {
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
                            if (f.extension == extension) visit(f, attrs)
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
    }

    /** Source files added or modified from [before] to [after]. */
    private fun changedSourcesBetween(
        before: Map<File, Stamp>,
        after: Map<File, Stamp>,
    ): List<File> = after.filter { (file, stamp) -> before[file] != stamp }.keys.toList()

    /** Config files added, modified, or deleted from [before] to [after]. */
    private fun changedConfigBetween(
        before: Map<File, Stamp>,
        after: Map<File, Stamp>,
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

    private fun canonicalOrAbsolute(file: File): File = runCatching {
        file.canonicalFile
    }
        .getOrDefault(file.absoluteFile)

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

        /** Enough for the files of one feature, few enough to look at in a fraction of a ms. */
        const val RECENT_FILES: Int = 32

        const val QUICK_LOOKS_MS: Long = 5 * 60 * 1000L

        /**
         * Whether the JDK's `WatchService` here is its polling fallback (macOS) rather than native
         * events.
         */
        fun jdkWatcherPolls(): Boolean = runCatching {
            FileSystems.getDefault().newWatchService().use {
                it.javaClass.name.endsWith("PollingWatchService")
            }
        }
            .getOrDefault(true)
    }
}
