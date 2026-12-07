package crow.agent

/**
 * The bash subset `sh` understands (`RAVEN-R6.md` §6): words with single and double quotes and
 * backslash escapes, pipelines (`|`), `&&`, `||`, `;` and newlines, `>` / `>>` / `<`, `2>`,
 * `2>>` and `2>&1`, and `#` comments. Anything else (variables, `$(…)`, backticks, subshells,
 * braces as groups, background `&`, here-documents) is refused before anything runs, with a
 * message that says what isn't supported.
 */
internal object ShellSyntax {

    /** One piece of a word: [quoted] text is never a glob. */
    data class Part(val text: String, val quoted: Boolean)

    /** A word as written: its pieces, in order. */
    data class Word(val parts: List<Part>) {
        val text: String
            get() = parts.joinToString("") { it.text }

        /** Holds an unquoted `*`, `?` or `[`. */
        val hasGlob: Boolean
            get() = parts.any { !it.quoted && it.text.any { c -> c == '*' || c == '?' || c == '[' } }
    }

    enum class RedirectKind { Out, Append, In, Err, ErrAppend, ErrToOut }

    data class Redirect(val kind: RedirectKind, val target: Word?)

    data class Command(val words: List<Word>, val redirects: List<Redirect>) {
        val name: String
            get() = words.first().text
    }

    enum class Connector { Sequence, And, Or }

    /** [pipeline] runs, then [next] decides whether the following one does. */
    data class Step(val pipeline: List<Command>, val next: Connector)

    private sealed interface Token {
        data class W(val word: Word) : Token

        data class Op(val op: String) : Token
    }

    /** Parses [source] into steps, or throws [ToolArgumentException] saying what's wrong. */
    fun parse(source: String): List<Step> {
        requireArgument(source.length <= MAX_SOURCE_CHARS) {
            "The command is over $MAX_SOURCE_CHARS characters"
        }
        val tokens = lex(source)
        val steps = ArrayList<Step>()
        var pipeline = ArrayList<Command>()
        var words = ArrayList<Word>()
        var redirects = ArrayList<Redirect>()
        var i = 0

        fun endCommand(op: String) {
            requireArgument(words.isNotEmpty()) {
                if (redirects.isEmpty()) "Nothing before '$op'" else "A redirect needs a command"
            }
            pipeline += Command(words, redirects)
            words = ArrayList()
            redirects = ArrayList()
        }

        fun endPipeline(op: String, connector: Connector) {
            endCommand(op)
            steps += Step(pipeline, connector)
            pipeline = ArrayList()
        }

        while (i < tokens.size) {
            when (val t = tokens[i]) {
                is Token.W -> words += t.word
                is Token.Op ->
                    when (t.op) {
                        "|" -> endCommand("|")
                        "&&" -> endPipeline("&&", Connector.And)
                        "||" -> endPipeline("||", Connector.Or)
                        ";" ->
                            if (words.isEmpty() && redirects.isEmpty() && pipeline.isEmpty()) Unit
                            else endPipeline(";", Connector.Sequence)
                        "2>&1" -> redirects += Redirect(RedirectKind.ErrToOut, null)
                        ">", ">>", "<", "2>", "2>>" -> {
                            val target =
                                tokens.getOrNull(i + 1) as? Token.W
                                    ?: throw ToolArgumentException("'${t.op}' needs a file after it")
                            redirects +=
                                Redirect(
                                    when (t.op) {
                                        ">" -> RedirectKind.Out
                                        ">>" -> RedirectKind.Append
                                        "<" -> RedirectKind.In
                                        "2>" -> RedirectKind.Err
                                        else -> RedirectKind.ErrAppend
                                    },
                                    target.word,
                                )
                            i++
                        }
                        else -> error("unknown operator ${t.op}")
                    }
            }
            i++
        }
        if (words.isNotEmpty() || redirects.isNotEmpty()) {
            endPipeline("end", Connector.Sequence)
        } else {
            requireArgument(pipeline.isEmpty()) { "The command ends with '|'" }
            val last = steps.lastOrNull()
            requireArgument(last == null || last.next == Connector.Sequence) {
                "The command ends with '${if (last?.next == Connector.And) "&&" else "||"}'"
            }
        }
        requireArgument(steps.isNotEmpty()) { "Give a command" }
        return steps
    }

    private fun lex(src: String): List<Token> {
        val out = ArrayList<Token>()
        val parts = ArrayList<Part>()
        val buf = StringBuilder()
        var inWord = false
        var i = 0

        fun flushPart(quoted: Boolean) {
            if (buf.isNotEmpty()) parts += Part(buf.toString(), quoted)
            buf.setLength(0)
        }

        fun endWord() {
            flushPart(quoted = false)
            if (inWord) out += Token.W(Word(parts.toList()))
            parts.clear()
            inWord = false
        }

        fun refuse(what: String): Nothing =
            throw ToolArgumentException("$what isn't supported in sh (it runs a small, safe subset of bash)")

        while (i < src.length) {
            val c = src[i]
            when {
                c == '\n' || c == ';' -> {
                    endWord()
                    out += Token.Op(";")
                }
                c == ' ' || c == '\t' || c == '\r' -> endWord()
                c == '#' && !inWord -> {
                    while (i < src.length && src[i] != '\n') i++
                    continue
                }
                c == '\'' -> {
                    flushPart(quoted = false)
                    inWord = true
                    val end = src.indexOf('\'', i + 1)
                    requireArgument(end >= 0) { "A ' quote isn't closed" }
                    buf.append(src, i + 1, end)
                    flushPart(quoted = true)
                    i = end
                }
                c == '"' -> {
                    flushPart(quoted = false)
                    inWord = true
                    i++
                    while (true) {
                        requireArgument(i < src.length) { "A \" quote isn't closed" }
                        val d = src[i]
                        if (d == '"') break
                        if (d == '\\' && i + 1 < src.length && src[i + 1] in "\"\\$`\n") {
                            if (src[i + 1] != '\n') buf.append(src[i + 1])
                            i += 2
                            continue
                        }
                        if (d == '$') refuse("'$' (variables and \$(…))")
                        if (d == '`') refuse("A backtick (command substitution)")
                        buf.append(d)
                        i++
                    }
                    flushPart(quoted = true)
                }
                c == '\\' -> {
                    inWord = true
                    requireArgument(i + 1 < src.length) { "The command ends with '\\'" }
                    if (src[i + 1] != '\n') {
                        flushPart(quoted = false)
                        buf.append(src[i + 1])
                        flushPart(quoted = true)
                    }
                    i++
                }
                c == '$' -> refuse("'$' (variables and \$(…))")
                c == '`' -> refuse("A backtick (command substitution)")
                c == '(' || c == ')' -> refuse("'$c' (subshells and groups)")
                c == '<' -> {
                    endWord()
                    if (src.startsWith("<<", i)) refuse("'<<' (here-documents)")
                    out += Token.Op("<")
                }
                c == '>' -> {
                    // `2>` only when the 2 stands alone, as in bash.
                    val errRedirect = buf.toString() == "2" && parts.isEmpty()
                    if (errRedirect) {
                        buf.setLength(0)
                        inWord = false
                    } else {
                        endWord()
                    }
                    val append = src.startsWith(">>", i)
                    if (append) i++
                    if (src.startsWith(">&", i)) {
                        requireArgument(errRedirect && !append && src.startsWith(">&1", i)) {
                            "Only 2>&1 is supported among '>&' redirects"
                        }
                        out += Token.Op("2>&1")
                        i += 2
                    } else {
                        out += Token.Op((if (errRedirect) "2" else "") + if (append) ">>" else ">")
                    }
                }
                c == '|' -> {
                    endWord()
                    if (src.startsWith("||", i)) {
                        out += Token.Op("||")
                        i++
                    } else {
                        out += Token.Op("|")
                    }
                }
                c == '&' -> {
                    endWord()
                    if (!src.startsWith("&&", i)) refuse("'&' (background jobs)")
                    out += Token.Op("&&")
                    i++
                }
                else -> {
                    inWord = true
                    buf.append(c)
                }
            }
            i++
        }
        endWord()
        return out
    }

    private const val MAX_SOURCE_CHARS = 8_000
}
