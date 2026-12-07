package crow.agent

import crow.agent.ShellSyntax.Command
import crow.agent.ShellSyntax.Connector
import crow.agent.ShellSyntax.RedirectKind
import crow.agent.ShellSyntax.Word
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Paths
import java.util.regex.PatternSyntaxException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Job

/**
 * What `sh` may do to files: everything goes through the workspace's own rules (`RAVEN-R6.md` §6).
 * [resolve] confines paths, [write] and [delete] check `USER.md` and record trust, and [read] says
 * whether the bytes are trusted.
 */
internal interface ShellFs {
    /** The workspace folder. */
    val root: File

    /** The file [path] names, or [ToolArgumentException] when it leaves the workspace. */
    fun resolve(path: String): File

    /** [file] as the agent names it (relative to the workspace, or `USER.md`). */
    fun relative(file: File): String

    /** `true` for the person's shared `USER.md`. */
    fun isUserFile(file: File): Boolean

    /** [file]'s bytes and whether they're trusted, read once (throws when too large). */
    fun read(file: File): Pair<ByteArray, Boolean>

    /** Whether [file]'s name was chosen by the person or a clean run. */
    fun nameTrusted(file: File): Boolean

    /** Writes [bytes] atomically; [clean] is whether they and the name came from clean sources. */
    fun write(file: File, bytes: ByteArray, clean: Boolean)

    /** Deletes [file] (a file or an empty folder) and forgets its trust. */
    fun delete(file: File)
}

/**
 * The output of one `sh` call.
 *
 * @property text What the model sees (output, errors, then the exit status).
 * @property exitCode The last pipeline's status.
 * @property tainted Whether anything shown came from an untrusted file or name.
 */
internal data class ShellResult(
    val text: String,
    val exitCode: Int,
    val tainted: Boolean,
    val taintSource: String? = null,
)

/**
 * Runs [ShellSyntax] commands in process, over [fs] (`RAVEN-R6.md` §6). No OS process: nothing
 * outside the workspace is reachable, and cancelling the coroutine (Stop, a timeout) stops it at the
 * next step.
 *
 * Every stream carries whether it's tainted: reading an untrusted file, or a name a glob found
 * that isn't trusted, taints what comes out and anything written from it.
 */
internal class WorkspaceShell(private val fs: ShellFs, private val job: Job?) {

    private data class Stream(
        val text: String,
        val tainted: Boolean,
        val taintSource: String? = null,
    ) {
        companion object {
            val Empty = Stream("", false, null)
        }
    }

    private class Expanded(
        val words: List<String>,
        val clean: Boolean,
        val taintSource: String? = null,
    )

    private class Io(val stdin: Stream, val argsTainted: Boolean, val argsTaintSource: String? = null) {
        val out = StringBuilder()
        val err = StringBuilder()
        var outTainted = argsTainted
        var errTainted = argsTainted
        var outTaintSource: String? = if (argsTainted) argsTaintSource else null
        var errTaintSource: String? = if (argsTainted) argsTaintSource else null

        fun print(text: String, tainted: Boolean = false, source: String? = null) {
            out.append(text)
            if (tainted) {
                outTainted = true
                if (outTaintSource == null && source != null) outTaintSource = source
            }
            checkSize(out)
        }

        fun println(text: String, tainted: Boolean = false, source: String? = null) =
            print(text + "\n", tainted, source)

        fun error(text: String, tainted: Boolean = false, source: String? = null) {
            err.append(text).append('\n')
            if (tainted) {
                errTainted = true
                if (errTaintSource == null && source != null) errTaintSource = source
            }
            checkSize(err)
        }

        private fun checkSize(sb: StringBuilder) {
            if (sb.length > MAX_STREAM_CHARS) {
                throw Limit("A command's output passed ${MAX_STREAM_CHARS / 1000} KB: narrow it (head, grep)")
            }
        }
    }

    private fun fileSourceOrNull(file: File): String? {
        val rel = fs.relative(file)
        return if (rel.isEmpty()) null else TaintSources.file(rel)
    }

    /** A limit that ends the whole call, not just one command. */
    private class Limit(message: String) : RuntimeException(message)

    /** Folder-name trust, computed once per call ([nameTrusted] walks the folder). */
    private val dirTrust = HashMap<String, Boolean>()

    private var commandsRun = 0

    fun run(source: String): ShellResult =
        try {
            runSteps(source)
        } catch (e: Limit) {
            throw ToolArgumentException(e.message ?: "sh hit a limit")
        }

    private fun runSteps(source: String): ShellResult {
        val steps = ShellSyntax.parse(source)
        for (step in steps) for (command in step.pipeline) checkKnown(command)

        val shown = StringBuilder()
        var shownTainted = false
        var shownTaintSource: String? = null
        var status = 0
        var skip = false
        for (step in steps) {
            if (!skip) {
                val (out, err, code) = runPipeline(step.pipeline)
                shown.append(out.text).append(err.text)
                // Only text the model sees can carry anything.
                if (out.tainted && out.text.isNotEmpty()) {
                    shownTainted = true
                    if (shownTaintSource == null && out.taintSource != null) shownTaintSource = out.taintSource
                }
                if (err.tainted && err.text.isNotEmpty()) {
                    shownTainted = true
                    if (shownTaintSource == null && err.taintSource != null) shownTaintSource = err.taintSource
                }
                status = code
                if (shown.length > MAX_STREAM_CHARS) {
                    throw Limit("The output passed ${MAX_STREAM_CHARS / 1000} KB: narrow it (head, grep)")
                }
            }
            skip =
                when (step.next) {
                    Connector.Sequence -> false
                    Connector.And -> status != 0
                    Connector.Or -> status == 0
                }
        }
        return ShellResult(shown.toString(), status, shownTainted, if (shownTainted) shownTaintSource else null)
    }

    private fun checkKnown(command: Command) {
        val name = command.name
        requireArgument(name in COMMANDS) {
            if (name == "cd") "There is no cd: every path starts at your workspace"
            else "'$name' isn't available in sh. It has: ${COMMANDS.sorted().joinToString(" ")}"
        }
    }

    private fun tick() {
        if (job != null && !job.isActive) throw CancellationException("sh was stopped")
    }

    /** Runs one pipeline; returns its stdout (unless redirected), its stderr, and its status. */
    private fun runPipeline(commands: List<Command>): Triple<Stream, Stream, Int> {
        var stdin = Stream.Empty
        val errors = StringBuilder()
        var errorsTainted = false
        var errorsTaintSource: String? = null
        var code = 0
        commands.forEachIndexed { index, command ->
            tick()
            commandsRun++
            if (commandsRun > MAX_COMMANDS) throw Limit("sh runs at most $MAX_COMMANDS commands per call")
            val last = index == commands.lastIndex
            val result = runCommand(command, stdin)
            code = result.code
            errors.append(result.err.text)
            if (result.err.tainted) {
                errorsTainted = true
                if (errorsTaintSource == null && result.err.taintSource != null) {
                    errorsTaintSource = result.err.taintSource
                }
            }
            stdin = result.out
            if (last) return Triple(result.out, Stream(errors.toString(), errorsTainted, errorsTaintSource), code)
        }
        error("empty pipeline")
    }

    private class CommandResult(val out: Stream, val err: Stream, val code: Int)

    private fun runCommand(command: Command, pipedIn: Stream): CommandResult {
        // Expand words; a glob that finds an untrusted name taints everything this command says.
        var argsTainted = false
        var argsTaintSource: String? = null
        val args = ArrayList<String>()
        for (word in command.words.drop(1)) {
            val expanded = expand(word)
            if (!expanded.clean) {
                argsTainted = true
                if (argsTaintSource == null && expanded.taintSource != null) {
                    argsTaintSource = expanded.taintSource
                }
            }
            args += expanded.words
        }
        var stdin = pipedIn
        var outTarget: Pair<File, Boolean>? = null
        var errTarget: Pair<File, Boolean>? = null
        // A target a glob found under an untrusted name keeps that name untrusted.
        var targetsClean = true
        var errToOut = false
        var errDiscard = false
        var outDiscard = false
        for (r in command.redirects) {
            when (r.kind) {
                RedirectKind.ErrToOut -> errToOut = true
                RedirectKind.In -> {
                    val (file, _) = single(r.target!!) ?: return redirectFailure(command, r.target)
                    if (!file.isFile) return redirectFailure(command, r.target)
                    val (bytes, trusted) = fs.read(file)
                    stdin = Stream(bytes.toString(Charsets.UTF_8), !trusted, if (!trusted) fileSourceOrNull(file) else null)
                }
                RedirectKind.Out, RedirectKind.Append -> {
                    if (r.target!!.text == "/dev/null") {
                        outDiscard = true
                    } else {
                        val (file, clean) = single(r.target) ?: return redirectFailure(command, r.target)
                        if (!clean) targetsClean = false
                        outTarget = file to (r.kind == RedirectKind.Append)
                    }
                }
                RedirectKind.Err, RedirectKind.ErrAppend -> {
                    if (r.target!!.text == "/dev/null") {
                        errDiscard = true
                    } else {
                        val (file, clean) = single(r.target) ?: return redirectFailure(command, r.target)
                        if (!clean) targetsClean = false
                        errTarget = file to (r.kind == RedirectKind.ErrAppend)
                    }
                }
            }
        }

        val io = Io(stdin, argsTainted, argsTaintSource)
        val code =
            try {
                execute(command.name, args, io)
            } catch (e: ToolArgumentException) {
                // A command's own mistake (a path outside the workspace, a bad pattern) is its
                // error output, like a real shell's, not the end of the whole call.
                io.error("${command.name}: ${e.message}")
                1
            }

        var out = Stream(io.out.toString(), io.outTainted, io.outTaintSource)
        var err = Stream(io.err.toString(), io.errTainted, io.errTaintSource)
        if (errToOut) {
            out = Stream(out.text + err.text, out.tainted || err.tainted, out.taintSource ?: err.taintSource)
            err = Stream.Empty
        }
        if (errDiscard) err = Stream.Empty
        if (outDiscard) out = Stream.Empty
        errTarget?.let { (file, append) ->
            writeTo(file, err, append, targetsClean)
            err = Stream.Empty
        }
        outTarget?.let { (file, append) ->
            writeTo(file, out, append, targetsClean)
            out = Stream.Empty
        }
        return CommandResult(out, err, code)
    }

    private fun redirectFailure(command: Command, target: Word): CommandResult =
        CommandResult(Stream.Empty, Stream("${command.name}: can't use '${target.text}' as a redirect\n", false), 1)

    private fun writeTo(file: File, stream: Stream, append: Boolean, nameClean: Boolean) {
        requireArgument(!file.isDirectory) { "'${fs.relative(file)}' is a folder" }
        if (append && file.isFile) {
            val (before, trusted) = fs.read(file)
            fs.write(file, before + stream.text.toByteArray(), clean = trusted && !stream.tainted && nameClean)
        } else {
            fs.write(file, stream.text.toByteArray(), clean = !stream.tainted && nameClean)
        }
    }

    /** A redirect's one file (a glob must name exactly one), and whether its name is trusted. */
    private fun single(word: Word): Pair<File, Boolean>? {
        val expanded = expand(word)
        if (expanded.words.size != 1) return null
        return try {
            fs.resolve(expanded.words.single()) to expanded.clean
        } catch (_: ToolArgumentException) {
            null
        }
    }

    // --- words -------------------------------------------------------------------------------

    /** [word]'s arguments, and whether every name a glob added is trusted. */
    private fun expand(word: Word): Expanded {
        if (!word.hasGlob) return Expanded(listOf(word.text), clean = true)
        val pattern =
            word.parts.joinToString("") { part ->
                if (part.quoted) part.text.replace(Regex("""[*?\[\]{}\\,]""")) { "\\" + it.value }
                else part.text.replace(Regex("""[{}\\,]""")) { "\\" + it.value }
            }
        val dotted = pattern.removePrefix("./")
        val prefix = if (pattern.startsWith("./")) "./" else ""
        requireArgument(!dotted.startsWith("/") && ".." !in dotted.split('/')) {
            "'${word.text}' is outside your workspace"
        }
        val matcher =
            try {
                FileSystems.getDefault().getPathMatcher("glob:$dotted")
            } catch (e: PatternSyntaxException) {
                throw ToolArgumentException("'${word.text}' isn't a pattern sh understands: ${e.description}")
            }
        val showHidden = dotted.startsWith(".") || "/." in dotted
        val depth = if ("**" in dotted) Int.MAX_VALUE else dotted.count { it == '/' } + 1
        val matches =
            walk(fs.root, maxDepth = depth, includeDirs = true, hidden = showHidden)
                .filter { matcher.matches(Paths.get(fs.relative(it))) }
        if (matches.isEmpty()) return Expanded(listOf(word.text), clean = true)
        val firstUntrusted = matches.firstOrNull { !nameTrusted(it) }
        return Expanded(
            words = matches.map { prefix + fs.relative(it) },
            clean = firstUntrusted == null,
            taintSource = firstUntrusted?.let(::fileSourceOrNull),
        )
    }

    /** A folder's name is trusted when some trusted file below it is; a file's by its record. */
    private fun nameTrusted(file: File): Boolean =
        if (file.isDirectory) {
            dirTrust.getOrPut(file.canonicalPath) {
                walk(file, Int.MAX_VALUE, includeDirs = false, hidden = true).any(fs::nameTrusted)
            }
        } else {
            fs.nameTrusted(file)
        }

    /** Files (and folders) under [dir], sorted by path, never following a link out. */
    private fun walk(dir: File, maxDepth: Int, includeDirs: Boolean, hidden: Boolean): List<File> {
        val rootPath = fs.root.canonicalPath
        val found = ArrayList<File>()
        fun visit(d: File, depth: Int) {
            val children = d.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                tick()
                if (!hidden && child.name.startsWith(".")) continue
                val canonical = child.canonicalPath
                if (!canonical.startsWith(rootPath + File.separator)) continue
                if (found.size >= MAX_WALK) throw Limit("Over $MAX_WALK files to look at: narrow the path")
                if (child.isDirectory) {
                    if (includeDirs) found += child
                    if (depth < maxDepth) visit(child, depth + 1)
                } else {
                    found += child
                }
            }
        }
        visit(dir, 1)
        return found.sortedBy { fs.relative(it) }
    }

    // --- commands ----------------------------------------------------------------------------

    private fun execute(name: String, args: List<String>, io: Io): Int =
        when (name) {
            "echo" -> echo(args, io)
            "cat" -> cat(args, io)
            "head" -> headTail(args, io, head = true)
            "tail" -> headTail(args, io, head = false)
            "wc" -> wc(args, io)
            "grep" -> grep(args, io)
            "sed" -> sed(args, io)
            "sort" -> sort(args, io)
            "uniq" -> uniq(args, io)
            "cut" -> cut(args, io)
            "tr" -> tr(args, io)
            "ls" -> ls(args, io)
            "find" -> find(args, io)
            "mkdir" -> mkdir(args, io)
            "cp" -> cp(args, io)
            "mv" -> mv(args, io)
            "rm" -> rm(args, io)
            else -> error("unchecked command $name")
        }

    /** A command's parsed flags, flag values and the words after them. */
    private class Options(val flags: Set<Char>, val values: Map<Char, String>, val operands: List<String>)

    /** Splits `-abc` flags (from [allowed]) off the front; [valued] flags take the next word. */
    private fun options(cmd: String, args: List<String>, allowed: String, valued: String = ""): Options {
        val flags = HashSet<Char>()
        val values = HashMap<Char, String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            if (a == "--") {
                i++
                break
            }
            if (!a.startsWith("-") || a == "-" || a.length < 2) break
            if (a[1].isDigit() && 'N' in valued) {
                values['N'] = a.substring(1)
                i++
                continue
            }
            var j = 1
            while (j < a.length) {
                val c = a[j]
                if (c in valued) {
                    val rest = a.substring(j + 1)
                    val value = rest.ifEmpty { args.getOrNull(++i) }
                    requireArgument(value != null) { "-$c needs a value" }
                    values[c] = value
                    break
                }
                requireArgument(c in allowed) { "unknown option -$c (it takes: ${(allowed + valued).toList().joinToString(" ") { "-$it" }})" }
                flags += c
                j++
            }
            i++
        }
        return Options(flags, values, args.drop(i))
    }

    /** Each operand's text (or stdin when there are none), with its name for messages. */
    private fun inputs(cmd: String, operands: List<String>, io: Io): List<Triple<String, Stream, File?>> {
        if (operands.isEmpty() || operands == listOf("-")) return listOf(Triple("-", io.stdin, null))
        val out = ArrayList<Triple<String, Stream, File?>>()
        for (name in operands) {
            val file = fs.resolve(name)
            when {
                file.isDirectory -> {
                    io.error("$cmd: $name: is a folder")
                }
                !file.isFile -> io.error("$cmd: $name: no such file")
                else -> {
                    val (bytes, trusted) = fs.read(file)
                    out += Triple(name, Stream(bytes.toString(Charsets.UTF_8), !trusted, if (!trusted) fileSourceOrNull(file) else null), file)
                }
            }
        }
        return out
    }

    private fun failedInputs(io: Io): Boolean = io.err.isNotEmpty()

    private fun lines(text: String): List<String> =
        if (text.isEmpty()) emptyList() else text.removeSuffix("\n").split('\n')

    private fun echo(args: List<String>, io: Io): Int {
        val noNewline = args.firstOrNull() == "-n"
        val words = if (noNewline) args.drop(1) else args
        io.print(words.joinToString(" ") + if (noNewline) "" else "\n")
        return 0
    }

    private fun cat(args: List<String>, io: Io): Int {
        val opts = options("cat", args, allowed = "n")
        var n = 0
        for ((_, stream, _) in inputs("cat", opts.operands, io)) {
            if ('n' in opts.flags) {
                for (line in lines(stream.text)) io.println("${++n}\t$line", stream.tainted, stream.taintSource)
            } else {
                io.print(stream.text, stream.tainted, stream.taintSource)
            }
        }
        return if (failedInputs(io)) 1 else 0
    }

    private fun headTail(args: List<String>, io: Io, head: Boolean): Int {
        val cmd = if (head) "head" else "tail"
        val opts = options(cmd, args, allowed = "", valued = "nN")
        val raw = opts.values['n'] ?: opts.values['N'] ?: "10"
        val fromStart = !head && raw.startsWith("+")
        val count = raw.removePrefix("+").toIntOrNull()
        requireArgument(count != null && count >= 0) { "-n wants a number, not '$raw'" }
        val inputs = inputs(cmd, opts.operands, io)
        inputs.forEachIndexed { i, (name, stream, file) ->
            if (inputs.size > 1) {
                val nameTainted = file?.let { !nameTrusted(it) } ?: false
                io.println(
                    (if (i > 0) "\n" else "") + "==> $name <==",
                    nameTainted,
                    if (nameTainted) fileSourceOrNull(file) else null,
                )
            }
            val ls = lines(stream.text)
            val picked =
                when {
                    head -> ls.take(count)
                    fromStart -> ls.drop((count - 1).coerceAtLeast(0))
                    else -> ls.takeLast(count)
                }
            for (line in picked) io.println(line, stream.tainted, stream.taintSource)
        }
        return if (failedInputs(io)) 1 else 0
    }

    private fun wc(args: List<String>, io: Io): Int {
        val opts = options("wc", args, allowed = "lwc")
        val all = opts.flags.isEmpty()
        val totals = LongArray(3)
        val inputs = inputs("wc", opts.operands, io)
        fun row(counts: LongArray, label: String?, tainted: Boolean, source: String?) {
            val shown = listOf('l', 'w', 'c').indices.filter { all || "lwc"[it] in opts.flags }.map { counts[it] }
            io.println((shown.map { it.toString() } + listOfNotNull(label)).joinToString(" "), tainted, source)
        }
        for ((name, stream, file) in inputs) {
            val text = stream.text
            val counts =
                longArrayOf(
                    text.count { it == '\n' }.toLong(),
                    text.split(Regex("\\s+")).count { it.isNotEmpty() }.toLong(),
                    text.toByteArray().size.toLong(),
                )
            for (k in 0..2) totals[k] += counts[k]
            // Counts of untrusted text, or a label that is an untrusted name, are untrusted too:
            // asking too often beats trusting too much.
            val nameTainted = file?.let { !nameTrusted(it) } ?: false
            val lineTainted = stream.tainted || nameTainted
            val lineSource = stream.taintSource ?: if (nameTainted) fileSourceOrNull(file) else null
            row(counts, if (file != null) name else null, lineTainted, lineSource)
        }
        if (inputs.size > 1) {
            val firstTainted = inputs.firstOrNull { it.second.tainted }?.second
            row(totals, "total", firstTainted != null, firstTainted?.taintSource)
        }
        return if (failedInputs(io)) 1 else 0
    }

    private fun grep(args: List<String>, io: Io): Int {
        val opts = options("grep", args, allowed = "ivnclEFrowhHqs", valued = "e")
        val operands = opts.operands.toMutableList()
        val pattern = opts.values['e'] ?: operands.removeFirstOrNull()
        requireArgument(pattern != null) { "grep needs a pattern" }
        val flags = opts.flags
        var source = if ('F' in flags) Regex.escape(pattern) else pattern
        if ('w' in flags) source = "\\b(?:$source)\\b"
        val regex =
            try {
                if ('i' in flags) Regex(source, RegexOption.IGNORE_CASE) else Regex(source)
            } catch (e: IllegalArgumentException) {
                throw ToolArgumentException("'$pattern' isn't a regular expression: ${e.message?.lineSequence()?.first()}")
            }
        val targets: List<Triple<String, Stream, File?>> =
            if ('r' in flags) {
                val roots = operands.ifEmpty { listOf(".") }
                roots.flatMap { name ->
                    val file = fs.resolve(name)
                    val files =
                        if (file.isDirectory) walk(file, Int.MAX_VALUE, includeDirs = false, hidden = false)
                        else if (file.isFile) listOf(file)
                        else {
                            io.error("grep: $name: no such file")
                            emptyList()
                        }
                    files.mapNotNull { f ->
                        if (f.length() > MAX_GREP_FILE_BYTES) return@mapNotNull null
                        val (bytes, trusted) = fs.read(f)
                        Triple(
                            fs.relative(f),
                            Stream(bytes.toString(Charsets.UTF_8), !trusted, if (!trusted) fileSourceOrNull(f) else null),
                            f,
                        )
                    }
                }
            } else {
                inputs("grep", operands, io)
            }
        val showNames = ('H' in flags || targets.size > 1 || 'r' in flags) && 'h' !in flags
        var matched = false
        for ((name, stream, file) in targets) {
            tick()
            val nameTainted = file?.let { !nameTrusted(it) } ?: false
            var count = 0
            lines(stream.text).forEachIndexed { i, line ->
                val hit = regex.containsMatchIn(line) != ('v' in flags)
                if (!hit) return@forEachIndexed
                count++
                matched = true
                if ('q' in flags || 'c' in flags || 'l' in flags) return@forEachIndexed
                val prefix = (if (showNames) "$name:" else "") + (if ('n' in flags) "${i + 1}:" else "")
                val tainted = stream.tainted || (showNames && nameTainted)
                val source = stream.taintSource ?: if (showNames && nameTainted) fileSourceOrNull(file) else null
                if ('o' in flags && 'v' !in flags) {
                    for (m in regex.findAll(line)) io.println(prefix + m.value, tainted, source)
                } else {
                    io.println(prefix + line, tainted, source)
                }
            }
            // Which files match, and how often, depends on their text.
            if ('c' in flags && 'q' !in flags) {
                val tainted = stream.tainted || (showNames && nameTainted)
                val source = stream.taintSource ?: if (showNames && nameTainted) fileSourceOrNull(file) else null
                io.println((if (showNames) "$name:" else "") + count, tainted, source)
            }
            if ('l' in flags && count > 0 && 'q' !in flags) {
                val tainted = stream.tainted || nameTainted
                val source = stream.taintSource ?: if (nameTainted) fileSourceOrNull(file) else null
                io.println(name, tainted, source)
            }
        }
        if ('s' in flags) io.err.setLength(0)
        return when {
            failedInputs(io) && 's' !in flags -> 2
            matched -> 0
            else -> 1
        }
    }

    private fun sed(args: List<String>, io: Io): Int {
        val opts = options("sed", args, allowed = "nE", valued = "ie")
        requireArgument('i' !in opts.values && "-i" !in args) { "sed -i isn't supported: use the edit tool" }
        val operands = opts.operands.toMutableList()
        val script = opts.values['e'] ?: operands.removeFirstOrNull()
        requireArgument(script != null) { "sed needs a script, like -n '2,5p' or 's/old/new/g'" }
        val program = SedProgram.parse(script.trim())
        val quiet = 'n' in opts.flags
        for ((_, stream, _) in inputs("sed", operands, io)) {
            val ls = lines(stream.text)
            ls.forEachIndexed { i, line ->
                var current = line
                var deleted = false
                val selected = program.address.matches(i + 1, ls.size, line, program)
                if (selected) {
                    when (val c = program.command) {
                        SedCommand.Print -> io.println(current, stream.tainted, stream.taintSource)
                        SedCommand.Delete -> deleted = true
                        is SedCommand.Substitute -> {
                            val replaced =
                                if (c.global) c.regex.replace(current, c.replacement)
                                else c.regex.replaceFirst(current, c.replacement)
                            if (replaced != current && c.print) io.println(replaced, stream.tainted, stream.taintSource)
                            current = replaced
                        }
                    }
                }
                if (!quiet && !deleted) io.println(current, stream.tainted, stream.taintSource)
            }
        }
        return if (failedInputs(io)) 1 else 0
    }

    private fun sort(args: List<String>, io: Io): Int {
        val opts = options("sort", args, allowed = "rnuf")
        val all = inputs("sort", opts.operands, io)
        val firstTainted = all.firstOrNull { it.second.tainted }?.second
        val tainted = firstTainted != null
        val source = firstTainted?.taintSource
        var ls = all.flatMap { lines(it.second.text) }
        val numeric = Comparator<String> { a, b ->
            val x = a.trim().takeWhile { it.isDigit() || it == '-' || it == '.' }.toDoubleOrNull() ?: 0.0
            val y = b.trim().takeWhile { it.isDigit() || it == '-' || it == '.' }.toDoubleOrNull() ?: 0.0
            x.compareTo(y)
        }
        val textual: Comparator<String> = if ('f' in opts.flags) String.CASE_INSENSITIVE_ORDER else naturalOrder()
        ls = ls.sortedWith(if ('n' in opts.flags) numeric.thenComparing(textual) else textual)
        if ('r' in opts.flags) ls = ls.reversed()
        if ('u' in opts.flags) ls = ls.distinct()
        for (line in ls) io.println(line, tainted, source)
        return if (failedInputs(io)) 1 else 0
    }

    private fun uniq(args: List<String>, io: Io): Int {
        val opts = options("uniq", args, allowed = "cdu")
        val all = inputs("uniq", opts.operands.take(1), io)
        val firstTainted = all.firstOrNull { it.second.tainted }?.second
        val tainted = firstTainted != null
        val source = firstTainted?.taintSource
        val runs = ArrayList<Pair<String, Int>>()
        for (line in all.flatMap { lines(it.second.text) }) {
            if (runs.isNotEmpty() && runs.last().first == line) runs[runs.lastIndex] = line to runs.last().second + 1
            else runs += line to 1
        }
        for ((line, n) in runs) {
            if ('d' in opts.flags && n < 2) continue
            if ('u' in opts.flags && n > 1) continue
            io.println(if ('c' in opts.flags) "%7d %s".format(n, line) else line, tainted, source)
        }
        return if (failedInputs(io)) 1 else 0
    }

    private fun cut(args: List<String>, io: Io): Int {
        val opts = options("cut", args, allowed = "s", valued = "dfc")
        val fields = opts.values['f']
        val chars = opts.values['c']
        requireArgument((fields == null) != (chars == null)) { "cut needs -f LIST or -c LIST" }
        val delim = opts.values['d'] ?: "\t"
        requireArgument(delim.length == 1) { "-d takes one character" }
        val ranges = ranges(fields ?: chars!!)
        for ((_, stream, _) in inputs("cut", opts.operands, io)) {
            for (line in lines(stream.text)) {
                if (fields != null) {
                    if (delim !in line) {
                        if ('s' !in opts.flags) io.println(line, stream.tainted, stream.taintSource)
                        continue
                    }
                    val parts = line.split(delim)
                    io.println(
                        parts.indices.filter { i -> ranges.any { i + 1 in it } }.joinToString(delim) { parts[it] },
                        stream.tainted,
                        stream.taintSource,
                    )
                } else {
                    io.println(
                        line.indices.filter { i -> ranges.any { i + 1 in it } }.map { line[it] }.joinToString(""),
                        stream.tainted,
                        stream.taintSource,
                    )
                }
            }
        }
        return if (failedInputs(io)) 1 else 0
    }

    private fun ranges(list: String): List<IntRange> =
        list.split(',').map { piece ->
            val m = Regex("""^(\d*)(-?)(\d*)$""").matchEntire(piece.trim())
            requireArgument(m != null && piece.isNotBlank() && piece != "-") { "'$list' isn't a list like 1,3-5" }
            val (from, dash, to) = m.destructured
            val a = from.toIntOrNull() ?: 1
            val b = if (dash.isEmpty()) a else to.toIntOrNull() ?: Int.MAX_VALUE
            requireArgument(a >= 1 && b >= a) { "'$list' isn't a list like 1,3-5" }
            a..b
        }

    private fun tr(args: List<String>, io: Io): Int {
        val opts = options("tr", args, allowed = "ds")
        val sets = opts.operands
        val delete = 'd' in opts.flags
        requireArgument(if (delete) sets.size == 1 else sets.size == 2 || ('s' in opts.flags && sets.size == 1)) {
            "tr takes SET1 SET2, or -d SET1"
        }
        val from = trSet(sets[0])
        val to = sets.getOrNull(1)?.let(::trSet)
        val text = io.stdin.text
        val out = StringBuilder()
        var lastSqueezed: Char? = null
        for (c in text) {
            val at = from.indexOf(c)
            var mapped: Char? = c
            if (at >= 0) {
                mapped = if (delete) null else if (to != null) to[minOf(at, to.length - 1)] else c
            }
            if (mapped == null) continue
            val squeezeSet = to ?: from
            if ('s' in opts.flags && mapped == lastSqueezed && squeezeSet.indexOf(mapped) >= 0) continue
            lastSqueezed = mapped
            out.append(mapped)
        }
        io.print(out.toString(), io.stdin.tainted, io.stdin.taintSource)
        return 0
    }

    private fun trSet(spec: String): String {
        val classes =
            mapOf(
                "[:lower:]" to ('a'..'z').joinToString(""),
                "[:upper:]" to ('A'..'Z').joinToString(""),
                "[:digit:]" to ('0'..'9').joinToString(""),
                "[:space:]" to " \t\n\r\u000B\u000C",
                "[:alpha:]" to ('a'..'z').joinToString("") + ('A'..'Z').joinToString(""),
            )
        val out = StringBuilder()
        var i = 0
        while (i < spec.length) {
            val cls = classes.entries.firstOrNull { spec.startsWith(it.key, i) }
            if (cls != null) {
                out.append(cls.value)
                i += cls.key.length
                continue
            }
            var c = spec[i]
            if (c == '\\' && i + 1 < spec.length) {
                c = when (spec[i + 1]) { 'n' -> '\n'; 't' -> '\t'; 'r' -> '\r'; else -> spec[i + 1] }
                i++
            }
            if (i + 2 < spec.length && spec[i + 1] == '-') {
                val end = spec[i + 2]
                requireArgument(end >= c) { "'$spec' has a backwards range" }
                for (x in c..end) out.append(x)
                i += 3
                continue
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    private fun ls(args: List<String>, io: Io): Int {
        val opts = options("ls", args, allowed = "al1R")
        val targets = opts.operands.ifEmpty { listOf(".") }
        var failed = false
        targets.forEachIndexed { index, name ->
            val file = fs.resolve(name)
            when {
                file.isFile -> {
                    val tainted = !nameTrusted(file)
                    io.println(describe(file, name, 'l' in opts.flags), tainted, if (tainted) fileSourceOrNull(file) else null)
                }
                file.isDirectory -> {
                    val entries =
                        if ('R' in opts.flags) walk(file, Int.MAX_VALUE, includeDirs = true, hidden = 'a' in opts.flags)
                        else walk(file, 1, includeDirs = true, hidden = 'a' in opts.flags)
                    if (targets.size > 1) io.println((if (index > 0) "\n" else "") + "$name:")
                    val base = if (file.canonicalPath == fs.root.canonicalPath) "" else fs.relative(file) + "/"
                    for (entry in entries) {
                        val shown = fs.relative(entry).removePrefix(base) + if (entry.isDirectory) "/" else ""
                        val tainted = !nameTrusted(entry)
                        io.println(describe(entry, shown, 'l' in opts.flags), tainted, if (tainted) fileSourceOrNull(entry) else null)
                    }
                }
                else -> {
                    io.error("ls: $name: no such file or folder")
                    failed = true
                }
            }
        }
        return if (failed) 1 else 0
    }

    private fun describe(file: File, shown: String, long: Boolean): String =
        if (!long) shown
        else "%s %9d %s".format(if (file.isDirectory) "d" else "-", if (file.isDirectory) 0L else file.length(), shown)

    private fun find(args: List<String>, io: Io): Int {
        val roots = args.takeWhile { !it.startsWith("-") }.ifEmpty { listOf(".") }
        val rest = args.drop(args.takeWhile { !it.startsWith("-") }.size)
        var namePattern: Regex? = null
        var type: Char? = null
        var maxDepth = Int.MAX_VALUE
        var i = 0
        while (i < rest.size) {
            val value = rest.getOrNull(i + 1)
            when (rest[i]) {
                "-name", "-iname" -> {
                    requireArgument(value != null) { "${rest[i]} needs a pattern" }
                    namePattern = globToRegex(value, ignoreCase = rest[i] == "-iname")
                }
                "-type" -> {
                    requireArgument(value == "f" || value == "d") { "-type takes f or d" }
                    type = value[0]
                }
                "-maxdepth" -> {
                    requireArgument(value?.toIntOrNull()?.let { it >= 0 } == true) { "-maxdepth takes a number" }
                    maxDepth = value.toInt()
                }
                else -> throw ToolArgumentException("find takes -name, -iname, -type and -maxdepth, not '${rest[i]}'")
            }
            i += 2
        }
        var failed = false
        for (name in roots) {
            val start = fs.resolve(name)
            if (!start.exists()) {
                io.error("find: $name: no such file or folder")
                failed = true
                continue
            }
            val prefix = name.trimEnd('/')
            val candidates =
                listOf(start) +
                    if (start.isDirectory && maxDepth > 0) walk(start, maxDepth, includeDirs = true, hidden = false)
                    else emptyList()
            val base = start.canonicalPath
            for (f in candidates) {
                if (type == 'f' && !f.isFile) continue
                if (type == 'd' && !f.isDirectory) continue
                if (namePattern != null && !namePattern.matches(f.name)) continue
                val rel = f.canonicalPath.removePrefix(base).removePrefix(File.separator).replace(File.separatorChar, '/')
                val tainted = !nameTrusted(f)
                io.println(if (rel.isEmpty()) prefix else "$prefix/$rel", tainted, if (tainted) fileSourceOrNull(f) else null)
            }
        }
        return if (failed) 1 else 0
    }

    private fun globToRegex(glob: String, ignoreCase: Boolean): Regex {
        val sb = StringBuilder()
        for (c in glob) {
            when (c) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                else -> sb.append(Regex.escape(c.toString()))
            }
        }
        return if (ignoreCase) Regex(sb.toString(), RegexOption.IGNORE_CASE) else Regex(sb.toString())
    }

    private fun mkdir(args: List<String>, io: Io): Int {
        val opts = options("mkdir", args, allowed = "p")
        requireArgument(opts.operands.isNotEmpty()) { "mkdir needs a folder name" }
        var failed = false
        for (name in opts.operands) {
            val dir = fs.resolve(name)
            requireArgument(!fs.isUserFile(dir)) { "USER.md is a file" }
            when {
                dir.isDirectory && 'p' in opts.flags -> Unit
                dir.exists() -> {
                    io.error("mkdir: $name: already exists")
                    failed = true
                }
                'p' !in opts.flags && dir.parentFile?.isDirectory != true -> {
                    io.error("mkdir: $name: the folder above doesn't exist (use -p)")
                    failed = true
                }
                else -> dir.mkdirs()
            }
        }
        return if (failed) 1 else 0
    }

    private fun cp(args: List<String>, io: Io): Int = copyOrMove("cp", args, io, move = false)

    private fun mv(args: List<String>, io: Io): Int = copyOrMove("mv", args, io, move = true)

    private fun copyOrMove(cmd: String, args: List<String>, io: Io, move: Boolean): Int {
        val opts = options(cmd, args, allowed = if (move) "f" else "rRf")
        requireArgument(opts.operands.size >= 2) { "$cmd needs a source and a destination" }
        val sources = opts.operands.dropLast(1)
        val destName = opts.operands.last()
        val dest = fs.resolve(destName)
        requireArgument(sources.size == 1 || dest.isDirectory) { "$cmd: copying several things needs a folder to put them in" }
        val recursive = move || 'r' in opts.flags || 'R' in opts.flags
        var failed = false
        for (name in sources) {
            val src = fs.resolve(name)
            requireArgument(!(move && fs.isUserFile(src))) { "mv won't move USER.md: it's the person's" }
            if (!src.exists()) {
                io.error("$cmd: $name: no such file or folder")
                failed = true
                continue
            }
            if (src.isDirectory && !recursive) {
                io.error("$cmd: $name: is a folder (use -r)")
                failed = true
                continue
            }
            val target = if (dest.isDirectory && !fs.isUserFile(dest)) File(dest, src.name) else dest
            requireArgument(target.canonicalPath != src.canonicalPath) { "'$name' and '$destName' are the same" }
            requireArgument(!target.canonicalPath.startsWith(src.canonicalPath + File.separator)) {
                "can't put '$name' inside itself"
            }
            // The target name comes from the command; a tainted glob made it untrusted.
            copyTree(src, target, nameClean = !io.argsTainted)
            if (move) deleteTree(src)
        }
        return if (failed) 1 else 0
    }

    private fun copyTree(src: File, target: File, nameClean: Boolean) {
        tick()
        if (src.isDirectory) {
            if (!target.isDirectory) {
                requireArgument(!target.exists()) { "'${fs.relative(target)}' is a file, not a folder" }
                fs.resolve(fs.relative(target)).mkdirs()
            }
            for (child in walk(src, 1, includeDirs = true, hidden = true)) copyTree(child, File(target, child.name), nameClean)
        } else {
            requireArgument(!target.isDirectory) { "'${fs.relative(target)}' is a folder" }
            val (bytes, trusted) = fs.read(src)
            fs.write(fs.resolve(fs.relative(target)), bytes, clean = trusted && nameClean)
        }
    }

    private fun rm(args: List<String>, io: Io): Int {
        val opts = options("rm", args, allowed = "rRf")
        requireArgument(opts.operands.isNotEmpty()) { "rm needs something to remove" }
        val recursive = 'r' in opts.flags || 'R' in opts.flags
        var failed = false
        for (name in opts.operands) {
            val file = fs.resolve(name)
            requireArgument(file.canonicalPath != fs.root.canonicalPath) { "rm won't remove your whole workspace" }
            requireArgument(!fs.isUserFile(file)) { "rm won't remove USER.md: it's the person's" }
            when {
                !file.exists() -> if ('f' !in opts.flags) {
                    io.error("rm: $name: no such file or folder")
                    failed = true
                }
                file.isDirectory && !recursive -> {
                    io.error("rm: $name: is a folder (use -r)")
                    failed = true
                }
                else -> deleteTree(file)
            }
        }
        return if (failed) 1 else 0
    }

    private fun deleteTree(file: File) {
        tick()
        // Never follow a link out: walk lists only what resolves inside the workspace.
        if (file.isDirectory && file.canonicalPath.startsWith(fs.root.canonicalPath + File.separator)) {
            for (child in walk(file, 1, includeDirs = true, hidden = true)) deleteTree(child)
        }
        fs.delete(file)
    }

    companion object {
        val COMMANDS: Set<String> =
            setOf("echo", "cat", "head", "tail", "wc", "grep", "sed", "sort", "uniq", "cut", "tr", "ls", "find", "mkdir", "cp", "mv", "rm")
        const val MAX_STREAM_CHARS = 1_000_000
        const val MAX_COMMANDS = 64
        const val MAX_WALK = 20_000
        const val MAX_GREP_FILE_BYTES = 1_000_000L
    }
}

/** A `sed` script: one optional address and one command (`p`, `d` or `s///`). */
internal class SedProgram(val address: SedAddress, val command: SedCommand) {
    companion object {
        fun parse(script: String): SedProgram {
            var i = 0
            fun number(): Int? {
                val start = i
                while (i < script.length && script[i].isDigit()) i++
                return script.substring(start, i).toIntOrNull()
            }
            fun part(): SedAddress.Part? =
                when {
                    i < script.length && script[i] == '$' -> {
                        i++
                        SedAddress.Part.Last
                    }
                    i < script.length && script[i] == '/' -> {
                        val end = script.indexOf('/', i + 1)
                        requireArgument(end > i) { "sed: a /pattern/ isn't closed" }
                        val re = sedRegex(script.substring(i + 1, end))
                        i = end + 1
                        SedAddress.Part.Match(re)
                    }
                    else -> number()?.let { SedAddress.Part.Line(it) }
                }
            val first = part()
            var second: SedAddress.Part? = null
            if (first != null && i < script.length && script[i] == ',') {
                i++
                second = part()
                requireArgument(second != null) { "sed: '$script' has a range with no end" }
            }
            val address = SedAddress(first, second)
            requireArgument(i < script.length) { "sed: '$script' has no command (p, d or s)" }
            val command =
                when (script[i]) {
                    'p' -> SedCommand.Print.also { i++ }
                    'd' -> SedCommand.Delete.also { i++ }
                    's' -> {
                        requireArgument(i + 1 < script.length) { "sed: 's' needs /old/new/" }
                        val delim = script[i + 1]
                        val pieces = ArrayList<String>()
                        var j = i + 2
                        val cur = StringBuilder()
                        while (j < script.length && pieces.size < 2) {
                            val c = script[j]
                            if (c == '\\' && j + 1 < script.length && script[j + 1] == delim) {
                                cur.append(delim)
                                j += 2
                                continue
                            }
                            if (c == delim) {
                                pieces += cur.toString()
                                cur.setLength(0)
                            } else {
                                cur.append(c)
                            }
                            j++
                        }
                        requireArgument(pieces.size == 2) { "sed: 's' needs /old/new/" }
                        val flags = script.substring(j)
                        requireArgument(flags.all { it in "gpI" }) { "sed: s takes flags g, p and I, not '$flags'" }
                        i = script.length
                        SedCommand.Substitute(
                            regex = sedRegex(pieces[0], ignoreCase = 'I' in flags),
                            replacement = sedReplacement(pieces[1]),
                            global = 'g' in flags,
                            print = 'p' in flags,
                        )
                    }
                    else -> throw ToolArgumentException("sed here does p, d and s, not '${script[i]}'")
                }
            requireArgument(i == script.length) { "sed: one command per script ('${script.substring(i)}' is extra)" }
            return SedProgram(address, command)
        }

        private fun sedRegex(source: String, ignoreCase: Boolean = false): Regex =
            try {
                if (ignoreCase) Regex(source, RegexOption.IGNORE_CASE) else Regex(source)
            } catch (e: IllegalArgumentException) {
                throw ToolArgumentException("sed: '$source' isn't a regular expression")
            }

        /** `&` is the match and `\1`…`\9` the groups, as in sed; everything else is literal. */
        private fun sedReplacement(source: String): String {
            val sb = StringBuilder()
            var i = 0
            while (i < source.length) {
                val c = source[i]
                when {
                    c == '&' -> sb.append("\$0")
                    c == '\\' && i + 1 < source.length && source[i + 1].isDigit() -> {
                        sb.append('$').append(source[i + 1])
                        i++
                    }
                    c == '\\' && i + 1 < source.length -> {
                        val next = source[i + 1]
                        sb.append(
                            when (next) {
                                'n' -> "\n"
                                't' -> "\t"
                                else -> Regex.escapeReplacement(next.toString())
                            }
                        )
                        i++
                    }
                    else -> sb.append(Regex.escapeReplacement(c.toString()))
                }
                i++
            }
            return sb.toString()
        }
    }
}

internal class SedAddress(val first: Part?, val second: Part?) {
    sealed interface Part {
        data class Line(val n: Int) : Part

        data object Last : Part

        data class Match(val regex: Regex) : Part
    }

    private var inRange = false

    fun matches(line: Int, total: Int, text: String, program: SedProgram): Boolean {
        fun hit(p: Part): Boolean =
            when (p) {
                is Part.Line -> line == p.n
                Part.Last -> line == total
                is Part.Match -> p.regex.containsMatchIn(text)
            }
        if (first == null) return true
        if (second == null) return hit(first)
        if (!inRange) {
            if (!hit(first)) return false
            // A line-number end at or before the start ends the range at once, as in sed.
            inRange = !(second is Part.Line && second.n <= line) && !(second == Part.Last && line == total)
            return true
        }
        val end = when (second) {
            is Part.Line -> line >= second.n
            Part.Last -> line == total
            is Part.Match -> second.regex.containsMatchIn(text)
        }
        if (end) inRange = false
        return true
    }
}

internal sealed interface SedCommand {
    data object Print : SedCommand

    data object Delete : SedCommand

    data class Substitute(val regex: Regex, val replacement: String, val global: Boolean, val print: Boolean) : SedCommand
}
