package crow.agent

import crow.schema.Schema
import crow.schema.Schemas
import java.io.File
import java.nio.file.FileSystems
import java.util.regex.PatternSyntaxException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * An agent's file tools (`RAVEN.md` §7): `read`, `write`, `edit`, `glob` and `grep`, confined to
 * [root], plus `sh` when [shell] is on. The agent's memory is just files here
 * (`memory/INDEX.md` and the notes it lists), so these tools are also its memory tools.
 *
 * Paths are relative to [root]; one that leaves it (`..`, an absolute path, a symlink pointing out)
 * is refused, and `glob` and `grep` skip files and folders whose links point out. `USER.md`
 * (however the path is spelled) names the person's shared [userFile] instead, which every agent can
 * read and only one with [canWriteUser] (the primary) can change.
 *
 * `sh` is a small bash subset run in process (`RAVEN-R6.md` §6), not the
 * device's shell: every file it touches goes through [resolve], the `USER.md` rule and the trust
 * records, exactly like the other tools, so it can't reach outside [root]. It still always asks,
 * since one command can change or delete many files. It stops at [shellTimeoutMillis] or when the
 * run is cancelled.
 *
 * Trust (`RAVEN-R5C.md` §3.3): with [trust] (for the workspace) and [userTrust] (for `USER.md`),
 * `write` and `edit` record what a clean run wrote, and `read`, `glob` and `grep` return
 * [Provenance.Trusted] when everything they show is recorded clean: so a raven reads its own memory
 * without tainting itself, and a note written while tainted stays untrusted until the person saves
 * it; `sh` follows the same rules for each stream it shows. Without them, results are
 * [Provenance.Untrusted]. `write` and `edit` are
 * [ToolRisk.SideEffect]; `sh` is [ToolRisk.Destructive] and always asks.
 */
public class WorkspaceTools(
    public val root: File,
    private val userFile: File? = null,
    private val canWriteUser: Boolean = false,
    private val shell: Boolean = false,
    private val shellTimeoutMillis: Long = 30_000,
    private val trust: FileTrust? = null,
    private val userTrust: FileTrust? = null,
) {
    private val rootPath: String by lazy { root.apply { mkdirs() }.canonicalPath }
    private val userPath: String? by lazy { userFile?.canonicalPath }

    /** The tools, in the order models see them. */
    public fun all(): List<AgentTool<*>> = buildList {
        add(ReadTool())
        add(WriteTool())
        add(EditTool())
        add(GlobTool())
        add(GrepTool())
        if (shell) add(ShellTool())
    }

    /**
     * The file [path] names: [userFile] for `USER.md`, else a file inside [root]. Throws
     * [ToolArgumentException] (shown to the model as a tool error) for a path outside [root].
     */
    public fun resolve(path: String): File {
        val clean = path.trim()
        requireArgument(clean.isNotEmpty()) { "Give a path relative to your workspace" }
        requireArgument(clean.none { it.isISOControl() }) { "Paths can't hold control characters" }
        requireArgument(!File(clean).isAbsolute && !clean.startsWith("~")) {
            "'$path' is outside your workspace: use a path relative to it"
        }
        // `USER.md`, `./USER.md` and `a/../USER.md` all name the shared file, never a copy here.
        // Matched as written, before links resolve, so a link can't stand in for it.
        val lexical = File(rootPath, clean).toPath().normalize()
        if (userFile != null && lexical == File(rootPath, USER_FILE).toPath()) return userFile
        val file = File(root, clean).canonicalFile
        val inside = file.path == rootPath || file.path.startsWith(rootPath + File.separator)
        requireArgument(inside) { "'$path' is outside your workspace" }
        return file
    }

    private fun relative(file: File): String =
        file.canonicalPath
            .removePrefix(rootPath)
            .removePrefix(File.separator)
            .replace(File.separatorChar, '/')

    /** The record that covers [file], if any. */
    private fun trustOf(file: File): FileTrust? = if (file == userFile) userTrust else trust

    /** The provenance of [bytes] just read from [file]. */
    private fun provenanceOf(file: File, bytes: ByteArray): Provenance =
        trustOf(file)?.provenanceOf(file, bytes) ?: Provenance.Untrusted

    /** Records what a write left in [file]: trusted only from a clean request and [stillClean]. */
    private fun recordWrite(file: File, bytes: ByteArray, context: ToolCallContext, stillClean: Boolean = true) {
        val record = trustOf(file) ?: return
        if (!context.tainted && stillClean) record.trust(file, bytes) else record.distrust(file)
    }

    private fun checkWritable(file: File) {
        if (isUserFile(file))
            requireArgument(canWriteUser) { "USER.md is kept by the primary agent: ask it to change it" }
    }

    private fun isUserFile(file: File): Boolean =
        userPath != null && file.canonicalPath == userPath

    private inline fun <T> withUserLockIfNeeded(file: File, block: () -> T): T {
        val userDir = if (isUserFile(file)) userFile?.canonicalFile?.parentFile else null
        return if (userDir != null) synchronized(AgentDirectory.lockFor(userDir)) { block() } else block()
    }

    // --- read ---------------------------------------------------------------------------------

    private data class ReadArgs(val path: String, val offset: Int, val limit: Int)

    private inner class ReadTool : AgentTool<ReadArgs> {
        override val name = "read"
        override val description =
            "Reads a text file from your workspace (or USER.md), with line numbers. " +
                "offset is the first line (from 1), limit the number of lines."
        override val requiredCapabilities: Set<Capability> = setOf(Capability.WorkspaceRead)
        override val parameters: Schema<ReadArgs> = Schemas.objectOf {
            field("path", ReadArgs::path, Schemas.string().nonBlank())
            field("offset", ReadArgs::offset, Schemas.int().default(1), required = false)
            field(
                "limit",
                ReadArgs::limit,
                Schemas.int().default(DEFAULT_READ_LINES),
                required = false,
            )
            construct { m -> ReadArgs(m["path"] as String, m["offset"] as Int, m["limit"] as Int) }
        }

        override suspend fun execute(
            args: ReadArgs,
            context: ToolCallContext,
        ): ToolExecutionResult =
            withContext(Dispatchers.IO) {
                val file = resolve(args.path)
                val (bytes, provenance) =
                    withUserLockIfNeeded(file) {
                        requireArgument(file.isFile) { "No file '${args.path}'" }
                        requireArgument(file.length() <= MAX_READ_BYTES) {
                            "'${args.path}' is over 1 MB: too large to read"
                        }
                        // One read: the text shown and its trust come from the same bytes.
                        val raw = file.readBytes()
                        raw to provenanceOf(file, raw)
                    }
                val lines = bytes.toString(Charsets.UTF_8).reader().readLines()
                val from = args.offset.coerceAtLeast(1)
                val shown = lines.drop(from - 1).take(args.limit.coerceIn(1, MAX_READ_LINES))
                val text = buildString {
                    shown.forEachIndexed { i, line ->
                        append(from + i).append(": ").appendLine(line)
                    }
                    val after = lines.size - (from - 1) - shown.size
                    if (after > 0)
                        append("…$after more lines (read on with offset ${from + shown.size})")
                }
                val source =
                    if (provenance == Provenance.Untrusted) {
                        TaintSources.file(if (isUserFile(file)) USER_FILE else relative(file))
                    } else {
                        null
                    }
                ToolExecutionResult(
                    text.capOutput().ifEmpty { "(empty file)" },
                    provenance = provenance,
                    source = source,
                )
            }
    }

    // --- write --------------------------------------------------------------------------------

    private data class WriteArgs(val path: String, val content: String)

    private inner class WriteTool : AgentTool<WriteArgs> {
        override val name = "write"
        override val description =
            "Writes a text file in your workspace, replacing it if it exists (folders are made as " +
                "needed). Keep memory notes in memory/ and list each in memory/INDEX.md."
        override val risk = ToolRisk.SideEffect
        override val requiredCapabilities: Set<Capability> = setOf(Capability.WorkspaceWrite)
        // Full atomic overwrite with identical bytes and provenance is safe to repeat after a crash.
        override val replayPolicy = ToolReplayPolicy.AtLeastOnce
        override val parameters: Schema<WriteArgs> = Schemas.objectOf {
            field("path", WriteArgs::path, Schemas.string().nonBlank())
            field("content", WriteArgs::content, Schemas.string())
            construct { m -> WriteArgs(m["path"] as String, m["content"] as String) }
        }

        override suspend fun execute(
            args: WriteArgs,
            context: ToolCallContext,
        ): ToolExecutionResult =
            withContext(Dispatchers.IO) {
                val file = resolve(args.path)
                checkWritable(file)
                requireArgument(!file.isDirectory) { "'${args.path}' is a folder" }
                val bytes = args.content.toByteArray(Charsets.UTF_8)
                withUserLockIfNeeded(file) {
                    writeAtomically(file, bytes)
                    recordWrite(file, bytes, context)
                }
                ToolExecutionResult(
                    "Wrote ${args.content.length} characters to ${args.path}",
                    provenance = Provenance.Trusted,
                )
            }
    }

    // --- edit ---------------------------------------------------------------------------------

    private data class EditArgs(
        val path: String,
        val old: String,
        val new: String,
        val all: Boolean,
    )

    private inner class EditTool : AgentTool<EditArgs> {
        override val name = "edit"
        override val description =
            "Replaces exact text in a workspace file. old must appear exactly once unless all is " +
                "true; include enough surrounding text to make it unique."
        override val risk = ToolRisk.SideEffect
        override val requiredCapabilities: Set<Capability> = setOf(Capability.WorkspaceWrite)
        override val parameters: Schema<EditArgs> = Schemas.objectOf {
            field("path", EditArgs::path, Schemas.string().nonBlank())
            field("old", EditArgs::old, Schemas.string().nonBlank())
            field("new", EditArgs::new, Schemas.string())
            field("all", EditArgs::all, Schemas.boolean().default(false), required = false)
            construct { m ->
                EditArgs(
                    m["path"] as String,
                    m["old"] as String,
                    m["new"] as String,
                    m["all"] as Boolean,
                )
            }
        }

        override suspend fun execute(
            args: EditArgs,
            context: ToolCallContext,
        ): ToolExecutionResult =
            withContext(Dispatchers.IO) {
                val file = resolve(args.path)
                checkWritable(file)
                val count =
                    withUserLockIfNeeded(file) {
                        requireArgument(file.isFile) { "No file '${args.path}'" }
                        val before = file.readBytes()
                        val text = before.toString(Charsets.UTF_8)
                        val occurrences = text.occurrences(args.old)
                        requireArgument(occurrences > 0) { "The text to replace isn't in ${args.path}" }
                        requireArgument(occurrences == 1 || args.all) {
                            "The text to replace appears $occurrences times in ${args.path}: add surrounding text " +
                                "to pick one, or set all to replace every one"
                        }
                        val after = text.replace(args.old, args.new).toByteArray(Charsets.UTF_8)
                        writeAtomically(file, after)
                        // The rest of the file stays: an edit never makes untrusted text trusted.
                        recordWrite(
                            file,
                            after,
                            context,
                            stillClean = provenanceOf(file, before) == Provenance.Trusted,
                        )
                        occurrences
                    }
                ToolExecutionResult(
                    "Replaced $count place${if (count == 1) "" else "s"} in ${args.path}",
                    provenance = Provenance.Trusted,
                )
            }
    }

    // --- glob ---------------------------------------------------------------------------------

    private data class GlobArgs(val pattern: String)

    private inner class GlobTool : AgentTool<GlobArgs> {
        override val name = "glob"
        override val description =
            "Lists workspace files matching a glob such as **/*.md or memory/*, sorted by path."
        override val requiredCapabilities: Set<Capability> = setOf(Capability.WorkspaceRead)
        override val parameters: Schema<GlobArgs> = Schemas.objectOf {
            field("pattern", GlobArgs::pattern, Schemas.string().nonBlank())
            construct { m -> GlobArgs(m["pattern"] as String) }
        }

        override suspend fun execute(
            args: GlobArgs,
            context: ToolCallContext,
        ): ToolExecutionResult =
            withContext(Dispatchers.IO) {
                val found = files(args.pattern)
                val matches = found.map(::relative)
                val text =
                    if (matches.isEmpty()) "No files match ${args.pattern}"
                    else matches.take(MAX_MATCHES).joinToString("\n") + more(matches.size)
                // Names are content too: trusted only if a clean run or the person made every one,
                // counted ones past the cap included.
                val named = trust
                val firstUntrusted =
                    if (named == null) found.firstOrNull()
                    else found.firstOrNull { !named.nameTrusted(it) }
                val clean = named != null && firstUntrusted == null
                val source = if (clean) null else firstUntrusted?.let { TaintSources.file(relative(it)) }
                ToolExecutionResult(
                    text,
                    provenance = if (clean) Provenance.Trusted else Provenance.Untrusted,
                    source = source,
                )
            }
    }

    // --- grep ---------------------------------------------------------------------------------

    private data class GrepArgs(val pattern: String, val glob: String)

    private inner class GrepTool : AgentTool<GrepArgs> {
        override val name = "grep"
        override val description =
            "Searches workspace text files for a regular expression; prints path:line: text. " +
                "glob narrows the files (default: all)."
        override val requiredCapabilities: Set<Capability> = setOf(Capability.WorkspaceRead)
        override val parameters: Schema<GrepArgs> = Schemas.objectOf {
            field("pattern", GrepArgs::pattern, Schemas.string().nonBlank())
            field(
                "glob",
                GrepArgs::glob,
                Schemas.string().nonBlank().default("**"),
                required = false,
            )
            construct { m -> GrepArgs(m["pattern"] as String, m["glob"] as String) }
        }

        override suspend fun execute(
            args: GrepArgs,
            context: ToolCallContext,
        ): ToolExecutionResult =
            withContext(Dispatchers.IO) {
                val regex =
                    try {
                        Regex(args.pattern)
                    } catch (e: IllegalArgumentException) {
                        throw ToolArgumentException("Not a regular expression: ${e.message}")
                    }
                val hits = ArrayList<String>()
                var total = 0
                // Only files with a hit put text in front of the model.
                var firstUntrusted: File? = null
                for (file in files(args.glob)) {
                    if (file.length() > MAX_GREP_FILE_BYTES) continue
                    val bytes = file.readBytes()
                    var hit = false
                    bytes.toString(Charsets.UTF_8).reader().readLines().forEachIndexed { i, line ->
                        if (regex.containsMatchIn(line)) {
                            hit = true
                            total++
                            if (hits.size < MAX_MATCHES) hits += "${relative(file)}:${i + 1}: ${line.take(300)}"
                        }
                    }
                    if (hit && provenanceOf(file, bytes) == Provenance.Untrusted && firstUntrusted == null) {
                        firstUntrusted = file
                    }
                }
                val clean = firstUntrusted == null
                val text =
                    if (hits.isEmpty()) "No matches for ${args.pattern}"
                    else hits.joinToString("\n") + more(total)
                ToolExecutionResult(
                    text.capOutput(),
                    provenance = if (clean) Provenance.Trusted else Provenance.Untrusted,
                    source = firstUntrusted?.let { TaintSources.file(relative(it)) },
                )
            }
    }

    // --- sh -----------------------------------------------------------------------------------

    private data class ShellArgs(val command: String)

    /** [WorkspaceShell]'s view of the files: this workspace's own rules, for one call. */
    private inner class Files(private val context: ToolCallContext) : ShellFs {
        override val root: File
            get() = File(rootPath)

        override fun resolve(path: String): File = this@WorkspaceTools.resolve(path)

        override fun relative(file: File): String =
            if (isUserFile(file)) USER_FILE else this@WorkspaceTools.relative(file)

        override fun isUserFile(file: File): Boolean = this@WorkspaceTools.isUserFile(file)

        override fun read(file: File): Pair<ByteArray, Boolean> =
            withUserLockIfNeeded(file) {
                requireArgument(file.length() <= MAX_READ_BYTES) {
                    "'${relative(file)}' is over 1 MB: too large to read"
                }
                val bytes = file.readBytes()
                bytes to (provenanceOf(file, bytes) == Provenance.Trusted)
            }

        override fun nameTrusted(file: File): Boolean =
            if (isUserFile(file)) true else trust?.nameTrusted(file) == true

        override fun write(file: File, bytes: ByteArray, clean: Boolean) {
            checkWritable(file)
            withUserLockIfNeeded(file) {
                writeAtomically(file, bytes)
                recordWrite(file, bytes, context, stillClean = clean)
            }
        }

        override fun delete(file: File) {
            requireArgument(!isUserFile(file)) { "USER.md is the person's: it can't be removed" }
            requireArgument(file.canonicalPath != rootPath) { "The workspace itself can't be removed" }
            trustOf(file)?.distrust(file)
            requireArgument(file.delete() || !file.exists()) { "Couldn't remove '${relative(file)}'" }
        }
    }

    private inner class ShellTool : AgentTool<ShellArgs> {
        override val name = "sh"
        override val description =
            "Runs a small bash subset over your workspace, in-process (always asks the person " +
                "first): ${WorkspaceShell.COMMANDS.sorted().joinToString(" ")}; quotes, pipes |, " +
                "&&, ||, ;, > >> < 2> 2>&1 and globs. No variables, \$(…), subshells, cd, & or " +
                "other programs; every path starts at your workspace. Prints output and the exit code."
        override val risk = ToolRisk.Destructive
        override val requiredCapabilities: Set<Capability> = setOf(Capability.WorkspaceShell)
        override val approvalReason =
            "Run a command over this raven's workspace (it can change or delete files there)"
        override val parameters: Schema<ShellArgs> = Schemas.objectOf {
            field("command", ShellArgs::command, Schemas.string().nonBlank())
            construct { m -> ShellArgs(m["command"] as String) }
        }

        override suspend fun execute(
            args: ShellArgs,
            context: ToolCallContext,
        ): ToolExecutionResult =
            withContext(Dispatchers.IO) {
                val result =
                    try {
                        withTimeout(shellTimeoutMillis) {
                            WorkspaceShell(Files(context), coroutineContext[Job]).run(args.command)
                        }
                    } catch (e: TimeoutCancellationException) {
                        throw ToolArgumentException(
                            "sh stopped after ${shellTimeoutMillis / 1000} s: narrow the command"
                        )
                    }
                val text = result.text.capOutput()
                ToolExecutionResult(
                    (if (text.isEmpty()) "" else text.trimEnd() + "\n") + "[exit ${result.exitCode}]",
                    isError = result.exitCode != 0,
                    provenance = if (result.tainted) Provenance.Untrusted else Provenance.Trusted,
                    source = if (result.tainted) result.taintSource else null,
                )
            }
    }

    // --- shared -------------------------------------------------------------------------------

    /** Files under [root] matching [pattern] (a glob relative to it), sorted by path. */
    private fun files(pattern: String): List<File> {
        val clean = pattern.trim().removePrefix("./")
        requireArgument(!File(clean).isAbsolute && ".." !in clean.split('/')) {
            "Globs stay inside your workspace"
        }
        val matchers =
            try {
                listOfNotNull(
                    FileSystems.getDefault().getPathMatcher("glob:$clean"),
                    // `**/*.md` should match top-level files too, as people expect.
                    if (clean.startsWith("**/"))
                        FileSystems.getDefault().getPathMatcher("glob:${clean.removePrefix("**/")}")
                    else null,
                )
            } catch (e: PatternSyntaxException) {
                throw ToolArgumentException("Not a glob: ${e.description}")
            }
        val base = File(rootPath)
        return base
            .walkTopDown()
            .onEnter { dir ->
                dir == base || dir.canonicalPath.startsWith(rootPath + File.separator)
            }
            .filter { it.isFile && !it.name.startsWith(".") }
            // A file whose link points out of the workspace is not the workspace's.
            .filter { it.canonicalPath.startsWith(rootPath + File.separator) }
            .filter { file ->
                val rel = java.nio.file.Paths.get(relative(file))
                matchers.any { it.matches(rel) }
            }
            .sortedBy { relative(it) }
            .toList()
    }

    private fun more(total: Int): String =
        if (total > MAX_MATCHES) "\n…${total - MAX_MATCHES} more (narrow the search)" else ""

    public companion object {
        /** The name that means the person's shared `USER.md`. */
        public const val USER_FILE: String = "USER.md"

        private const val DEFAULT_READ_LINES = 400
        private const val MAX_READ_LINES = 2_000
        private const val MAX_MATCHES = 200
        private const val MAX_OUTPUT_CHARS = 16_000
        private const val MAX_GREP_FILE_BYTES = 1_000_000L
        private const val MAX_READ_BYTES = 1_000_000L

        private fun String.capOutput(): String =
            if (length <= MAX_OUTPUT_CHARS) this
            else take(MAX_OUTPUT_CHARS) + "\n…(output cut at $MAX_OUTPUT_CHARS characters)"

        private fun String.occurrences(part: String): Int {
            var count = 0
            var from = indexOf(part)
            while (from >= 0) {
                count++
                from = indexOf(part, from + part.length)
            }
            return count
        }
    }
}
