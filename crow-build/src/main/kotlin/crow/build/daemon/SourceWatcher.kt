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
 * Watches [roots] for changed source files (`.kt` by default) for `crow dev`, reporting them in
 * settled batches.
 *
 * Uses the platform's file events where the JDK has them (inotify on Linux, Windows). Where the
 * JDK's `WatchService` only polls (macOS, about every 10 seconds, which made every hot reload wait
 * ~1.5 s on average), it scans the roots itself every [scanIntervalMs], comparing each file's
 * modification time and size: cheap for a source tree, with the interval as the latency. Either way
 * a change is reported once it settles (a scan or [settleMs] of events with nothing new), so an
 * editor's save in several steps, such as writing a temporary file and renaming it, compiles once,
 * complete.
 */
internal class SourceWatcher(
    private val roots: List<File>,
    private val extension: String = "kt",
    private val scanIntervalMs: Long = 50,
    private val settleMs: Long = 30,
    private val usePolling: Boolean = jdkWatcherPolls(),
) {
    /**
     * Blocks, calling [onChange] with each settled batch of changed files, until [stopped] is true.
     * [onReady] runs once the watcher can see changes (its directories are registered, or its first
     * scan is done): an edit before then may be missed.
     */
    fun run(stopped: () -> Boolean, onReady: () -> Unit = {}, onChange: (List<File>) -> Unit) {
        if (usePolling) poll(stopped, onReady, onChange) else watchEvents(stopped, onReady, onChange)
    }

    private fun poll(stopped: () -> Boolean, onReady: () -> Unit, onChange: (List<File>) -> Unit) {
        var seen = scan()
        onReady()
        while (!stopped()) {
            if (!sleep(scanIntervalMs)) return
            var latest = scan()
            val changed = LinkedHashSet(changedBetween(seen, latest))
            if (changed.isEmpty()) {
                seen = latest
                continue
            }
            // Settle: keep scanning until a scan shows nothing new.
            while (!stopped()) {
                if (!sleep(settleMs)) return
                val next = scan()
                val more = changedBetween(latest, next)
                latest = next
                if (more.isEmpty()) break
                changed += more
            }
            seen = latest
            report(changed, onChange)
        }
    }

    private fun watchEvents(
        stopped: () -> Boolean,
        onReady: () -> Unit,
        onChange: (List<File>) -> Unit,
    ) {
        FileSystems.getDefault().newWatchService().use { ws ->
            val dirs = HashMap<WatchKey, Path>()
            for (root in roots) register(ws, root.toPath(), dirs)
            onReady()
            while (!stopped()) {
                val changed = LinkedHashSet<File>()
                // Nullable on purpose: the settle loop below stores `poll`'s null ("nothing more"),
                // and an inferred non-null `WatchKey` turned that into an NPE that killed the
                // watcher after the first edit (Linux only: macOS takes the polling path).
                var key: WatchKey? =
                    try {
                        ws.poll(250L, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        return
                    } ?: continue
                // Settle: take events until [settleMs] passes without any.
                while (key != null) {
                    collect(ws, key, dirs, changed)
                    key =
                        try {
                            ws.poll(settleMs, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            return
                        }
                }
                report(changed, onChange)
            }
        }
    }

    private fun collect(
        ws: WatchService,
        key: WatchKey,
        dirs: MutableMap<WatchKey, Path>,
        out: MutableSet<File>,
    ) {
        val dir = dirs[key]
        for (event in key.pollEvents()) {
            val full = (event.context() as? Path)?.let { dir?.resolve(it) } ?: continue
            if (
                event.kind() == StandardWatchEventKinds.ENTRY_CREATE &&
                    Files.isDirectory(full) &&
                    !Files.isSymbolicLink(full)
            ) {
                // A new directory's files were created before it was watched: register and pick
                // them up.
                runCatching { register(ws, full, dirs) }
                walkFilesNoFollow(full.toFile()).forEach { out += it }
            } else if (full.toString().endsWith(".$extension")) {
                out += full.toFile()
            }
        }
        key.reset()
    }

    private fun register(ws: WatchService, root: Path, dirs: MutableMap<WatchKey, Path>) {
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
    private fun scan(): Map<File, Pair<Long, Long>> {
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

    /** Files added or modified from [before] to [after] (a deleted file has nothing to compile). */
    private fun changedBetween(
        before: Map<File, Pair<Long, Long>>,
        after: Map<File, Pair<Long, Long>>,
    ): List<File> = after.filter { (file, stamp) -> before[file] != stamp }.keys.toList()

    private fun report(changed: Set<File>, onChange: (List<File>) -> Unit) {
        val existing = changed.filter { it.isFile }.map { it.canonicalFile }.distinct()
        if (existing.isNotEmpty()) onChange(existing)
    }

    private fun sleep(ms: Long): Boolean =
        try {
            Thread.sleep(ms)
            true
        } catch (_: InterruptedException) {
            false
        }

    companion object {
        /**
         * Whether the JDK's `WatchService` here is its polling fallback (macOS) rather than native
         * events.
         */
        fun jdkWatcherPolls(): Boolean = runCatching {
            FileSystems.getDefault().newWatchService().use {
                it.javaClass.name.endsWith("PollingWatchService")
            }
        }.getOrDefault(true)
    }
}
