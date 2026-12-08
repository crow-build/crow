package crow.markdown

import crow.ui.AnnotatedText
import crow.ui.SpanRange
import crow.ui.SpanStyle
import crow.ui.Unspecified

/** Supported syntax-highlighting languages with [Plain] fallback. */
public enum class CodeLanguage(
    /** Human-readable display label for code block headers. */
    public val displayName: String,
) {
    Kotlin("Kotlin"),
    Java("Java"),
    Python("Python"),
    TypeScript("TypeScript"),
    JavaScript("JavaScript"),
    Rust("Rust"),
    Json("JSON"),
    Bash("Bash"),
    Sql("SQL"),
    Xml("XML"),
    Diff("Diff"),
    Plain("Text");

    public companion object {
        /** Resolves a fenced code block info/language tag to a [CodeLanguage]. */
        public fun fromInfoString(info: String?): CodeLanguage {
            val token = info?.trim()?.substringBefore(' ')?.lowercase() ?: return Plain
            return when (token) {
                "kotlin", "kt", "kts" -> Kotlin
                "java" -> Java
                "python", "py", "py3" -> Python
                "typescript", "ts", "tsx" -> TypeScript
                "javascript", "js", "jsx", "mjs", "cjs" -> JavaScript
                "rust", "rs" -> Rust
                "json", "jsonc", "json5" -> Json
                "bash", "sh", "zsh", "shell", "console" -> Bash
                "sql", "sqlite", "postgres", "postgresql", "mysql" -> Sql
                "xml", "html", "htm", "svg", "xhtml" -> Xml
                "diff", "patch" -> Diff
                else -> Plain
            }
        }
    }
}

/** Semantic token category produced by [IncrementalCodeHighlighter]. */
public enum class SyntaxTokenType {
    Plain,
    Keyword,
    String,
    Comment,
    Number,
    Type,
    Function,
    Punctuation,
    Annotation,
    DiffAdded,
    DiffRemoved,
    DiffHeader,
}

/** Token span covering `[start, end)` within a single line or source string. */
public data class SyntaxToken(
    public val type: SyntaxTokenType,
    public val start: Int,
    public val end: Int,
)

/**
 * Themeable ARGB color palette for code block syntax highlighting.
 *
 * Use [Light] or [Dark] as unstyled defaults, or supply custom colors from your design system.
 */
public data class SyntaxColors(
    public val plain: Int,
    public val keyword: Int,
    public val string: Int,
    public val comment: Int,
    public val number: Int,
    public val type: Int,
    public val function: Int,
    public val punctuation: Int,
    public val annotation: Int,
    public val diffAdded: Int,
    public val diffRemoved: Int,
    public val diffHeader: Int,
) {
    /** Maps a [SyntaxTokenType] to its ARGB foreground color. */
    public fun colorFor(token: SyntaxTokenType): Int =
        when (token) {
            SyntaxTokenType.Plain -> plain
            SyntaxTokenType.Keyword -> keyword
            SyntaxTokenType.String -> string
            SyntaxTokenType.Comment -> comment
            SyntaxTokenType.Number -> number
            SyntaxTokenType.Type -> type
            SyntaxTokenType.Function -> function
            SyntaxTokenType.Punctuation -> punctuation
            SyntaxTokenType.Annotation -> annotation
            SyntaxTokenType.DiffAdded -> diffAdded
            SyntaxTokenType.DiffRemoved -> diffRemoved
            SyntaxTokenType.DiffHeader -> diffHeader
        }

    public companion object {
        /** High-contrast light palette for unstyled light surfaces. */
        public val Light: SyntaxColors =
            SyntaxColors(
                plain = 0xFF1F2328.toInt(),
                keyword = 0xFFCF222E.toInt(),
                string = 0xFF0A3069.toInt(),
                comment = 0xFF6E7781.toInt(),
                number = 0xFF0550AE.toInt(),
                type = 0xFF953800.toInt(),
                function = 0xFF8250DF.toInt(),
                punctuation = 0xFF57606A.toInt(),
                annotation = 0xFF9A6700.toInt(),
                diffAdded = 0xFF116329.toInt(),
                diffRemoved = 0xFF82071E.toInt(),
                diffHeader = 0xFF0550AE.toInt(),
            )

        /** High-contrast dark palette for unstyled dark surfaces. */
        public val Dark: SyntaxColors =
            SyntaxColors(
                plain = 0xFFE6EDF3.toInt(),
                keyword = 0xFFFF7B72.toInt(),
                string = 0xFFA5D6FF.toInt(),
                comment = 0xFF8B949E.toInt(),
                number = 0xFF79C0FF.toInt(),
                type = 0xFFFFA657.toInt(),
                function = 0xFFD2A8FF.toInt(),
                punctuation = 0xFFC9D1D9.toInt(),
                annotation = 0xFFE3B341.toInt(),
                diffAdded = 0xFF7EE787.toInt(),
                diffRemoved = 0xFFFFA198.toInt(),
                diffHeader = 0xFF79C0FF.toInt(),
            )
    }
}

/**
 * Line-based incremental syntax highlighter that caches finalized lines as code streams in.
 *
 * When a code block grows line-by-line during LLM streaming, previously completed lines keep their
 * cached [SyntaxToken] runs and exit lexer state, so only the newly appended or modified tail lines
 * are re-tokenized.
 */
public class IncrementalCodeHighlighter(
    public val language: CodeLanguage,
) {
    internal enum class LexerState {
        Normal,
        BlockComment,
        TripleDoubleQuote,
        TripleSingleQuote,
        XmlComment,
    }

    private data class CachedLine(
        val text: String,
        val startState: LexerState,
        val endState: LexerState,
        val tokens: List<SyntaxToken>,
    )

    private val cachedLines = ArrayList<CachedLine>()

    /**
     * Incrementally tokenizes [code] and builds a highlighted [AnnotatedText] using [colors].
     *
     * Reuses cached token runs for unchanged prefix lines whose entry lexer state matches.
     */
    public fun highlight(code: String, colors: SyntaxColors): AnnotatedText {
        val lines = splitLinesPreservingEmpty(code)
        val spans = ArrayList<SpanRange<SpanStyle>>()
        var state = LexerState.Normal
        var offset = 0

        for (i in lines.indices) {
            val lineText = lines[i]
            val cached = if (i < cachedLines.size) cachedLines[i] else null
            val entry =
                if (cached != null && cached.text == lineText && cached.startState == state) {
                    cached
                } else {
                    val (tokens, nextState) = tokenizeLine(lineText, language, state)
                    CachedLine(lineText, state, nextState, tokens).also {
                        if (i < cachedLines.size) cachedLines[i] = it else cachedLines.add(it)
                    }
                }
            state = entry.endState
            for (tok in entry.tokens) {
                if (tok.type == SyntaxTokenType.Plain || tok.end <= tok.start) continue
                val color = colors.colorFor(tok.type)
                val italic = tok.type == SyntaxTokenType.Comment
                if (color == Unspecified || (color == colors.plain && !italic)) continue
                val spanStart = offset + tok.start
                val spanEnd = offset + tok.end
                val prev = spans.lastOrNull()
                if (
                    prev != null &&
                        prev.item.color == color &&
                        prev.item.italic == italic &&
                        isHorizontalWhitespaceOnly(code, prev.end, spanStart)
                ) {
                    // Coalesce adjacent same-line tokens of the same style across invisible spaces
                    // so StaticLayout and RenderThread emit fewer spans and SkTextBlobs.
                    spans[spans.lastIndex] = prev.copy(end = spanEnd)
                } else {
                    spans.add(
                        SpanRange(
                            item =
                                // Color (and italic comments) only: the code text's base
                                // style is already monospace. A typeface on every token made
                                // each run re-set the paint's typeface on every measure and draw.
                                SpanStyle(
                                    color = color,
                                    italic = italic,
                                ),
                            start = spanStart,
                            end = spanEnd,
                        )
                    )
                }
            }
            offset += lineText.length + 1 // +1 for '\n'
        }
        while (cachedLines.size > lines.size) {
            cachedLines.removeAt(cachedLines.lastIndex)
        }
        return AnnotatedText(text = code, spanStyles = spans)
    }

    private fun isHorizontalWhitespaceOnly(text: String, start: Int, end: Int): Boolean {
        if (start > end || start < 0 || end > text.length) return false
        for (i in start until end) {
            val c = text[i]
            if (c != ' ' && c != '\t') return false
        }
        return true
    }

    /** Tokenizes [code] completely into flat [SyntaxToken] offsets relative to [code]. */
    public fun tokenize(code: String): List<SyntaxToken> {
        val lines = splitLinesPreservingEmpty(code)
        val out = ArrayList<SyntaxToken>()
        var state = LexerState.Normal
        var offset = 0
        for (line in lines) {
            val (tokens, nextState) = tokenizeLine(line, language, state)
            state = nextState
            for (t in tokens) {
                out.add(SyntaxToken(t.type, offset + t.start, offset + t.end))
            }
            offset += line.length + 1
        }
        return out
    }

    public companion object {
        /** Convenience one-shot syntax highlighting helper. */
        public fun highlight(
            code: String,
            language: CodeLanguage,
            colors: SyntaxColors,
        ): AnnotatedText = IncrementalCodeHighlighter(language).highlight(code, colors)

        private val KOTLIN_KEYWORDS =
            setOf(
                "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in",
                "interface", "is", "null", "object", "package", "return", "super", "this", "throw",
                "true", "try", "typealias", "typeof", "val", "var", "when", "while", "by", "catch",
                "constructor", "delegate", "dynamic", "field", "file", "finally", "get", "import",
                "init", "param", "property", "receiver", "set", "setparam", "value", "where",
                "abstract", "actual", "annotation", "companion", "const", "crossinline", "data",
                "enum", "expect", "external", "final", "infix", "inline", "inner", "internal",
                "lateinit", "noinline", "open", "operator", "out", "override", "private", "protected",
                "public", "reified", "sealed", "suspend", "tailrec", "vararg",
            )

        private val JAVA_KEYWORDS =
            setOf(
                "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
                "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
                "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
                "interface", "long", "native", "new", "package", "private", "protected", "public",
                "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
                "throw", "throws", "transient", "try", "void", "volatile", "while", "true", "false",
                "null", "record", "sealed", "permits", "var", "yield",
            )

        private val PYTHON_KEYWORDS =
            setOf(
                "False", "None", "True", "and", "as", "assert", "async", "await", "break", "class",
                "continue", "def", "del", "elif", "else", "except", "finally", "for", "from",
                "global", "if", "import", "in", "is", "lambda", "nonlocal", "not", "or", "pass",
                "raise", "return", "try", "while", "with", "yield", "match", "case", "self",
            )

        private val JS_TS_KEYWORDS =
            setOf(
                "async", "await", "break", "case", "catch", "class", "const", "continue", "debugger",
                "default", "delete", "do", "else", "enum", "export", "extends", "false", "finally",
                "for", "from", "function", "if", "implements", "import", "in", "instanceof",
                "interface", "let", "new", "null", "of", "package", "private", "protected", "public",
                "readonly", "return", "static", "super", "switch", "this", "throw", "true", "try",
                "type", "typeof", "undefined", "var", "void", "while", "with", "yield", "as", "keyof",
                "infer", "never", "unknown", "any", "satisfies",
            )

        private val RUST_KEYWORDS =
            setOf(
                "as", "async", "await", "break", "const", "continue", "crate", "dyn", "else", "enum",
                "extern", "false", "fn", "for", "if", "impl", "in", "let", "loop", "match", "mod",
                "move", "mut", "pub", "ref", "return", "self", "Self", "static", "struct", "super",
                "trait", "true", "type", "unsafe", "use", "where", "while",
            )

        private val BASH_KEYWORDS =
            setOf(
                "if", "then", "else", "elif", "fi", "for", "in", "do", "done", "while", "until",
                "case", "esac", "function", "return", "local", "export", "readonly", "unset",
                "shift", "exit", "break", "continue", "true", "false", "echo", "cd", "pwd", "set",
            )

        private val SQL_KEYWORDS =
            setOf(
                "select", "from", "where", "insert", "into", "values", "update", "set", "delete",
                "create", "table", "drop", "alter", "index", "join", "inner", "left", "right",
                "outer", "full", "on", "as", "and", "or", "not", "in", "is", "null", "like", "order",
                "by", "group", "having", "limit", "offset", "distinct", "union", "all", "case",
                "when", "then", "else", "end", "primary", "key", "foreign", "references", "default",
                "constraint", "unique", "exists", "between", "asc", "desc", "count", "sum", "avg",
                "min", "max", "with", "true", "false",
            )

        private fun splitLinesPreservingEmpty(code: String): List<String> {
            if (code.isEmpty()) return listOf("")
            return code.split('\n')
        }

        internal fun tokenizeLine(
            line: String,
            language: CodeLanguage,
            startState: LexerState,
        ): Pair<List<SyntaxToken>, LexerState> {
            if (line.isEmpty()) return emptyList<SyntaxToken>() to startState
            return when (language) {
                CodeLanguage.Plain -> listOf(SyntaxToken(SyntaxTokenType.Plain, 0, line.length)) to LexerState.Normal
                CodeLanguage.Diff -> tokenizeDiffLine(line) to LexerState.Normal
                CodeLanguage.Xml -> tokenizeXmlLine(line, startState)
                CodeLanguage.Json -> tokenizeJsonLine(line) to LexerState.Normal
                CodeLanguage.Python -> tokenizeHashCommentLang(line, PYTHON_KEYWORDS, startState, isBash = false)
                CodeLanguage.Bash -> tokenizeHashCommentLang(line, BASH_KEYWORDS, startState, isBash = true)
                CodeLanguage.Sql -> tokenizeSqlLine(line, startState)
                CodeLanguage.Kotlin -> tokenizeCLikeLine(line, KOTLIN_KEYWORDS, startState, supportTripleQuote = true)
                CodeLanguage.Java -> tokenizeCLikeLine(line, JAVA_KEYWORDS, startState, supportTripleQuote = true)
                CodeLanguage.TypeScript, CodeLanguage.JavaScript ->
                    tokenizeCLikeLine(line, JS_TS_KEYWORDS, startState, supportTripleQuote = false, supportBacktick = true)
                CodeLanguage.Rust -> tokenizeCLikeLine(line, RUST_KEYWORDS, startState, supportTripleQuote = false)
            }
        }

        private fun tokenizeDiffLine(line: String): List<SyntaxToken> {
            val type =
                when {
                    line.startsWith("+++") || line.startsWith("---") || line.startsWith("@@") || line.startsWith("diff ") ->
                        SyntaxTokenType.DiffHeader
                    line.startsWith("+") -> SyntaxTokenType.DiffAdded
                    line.startsWith("-") -> SyntaxTokenType.DiffRemoved
                    else -> SyntaxTokenType.Plain
                }
            return listOf(SyntaxToken(type, 0, line.length))
        }

        private fun tokenizeXmlLine(line: String, startState: LexerState): Pair<List<SyntaxToken>, LexerState> {
            val tokens = ArrayList<SyntaxToken>()
            var state = startState
            var i = 0
            val n = line.length
            while (i < n) {
                if (state == LexerState.XmlComment) {
                    val close = line.indexOf("-->", i)
                    if (close >= 0) {
                        tokens.add(SyntaxToken(SyntaxTokenType.Comment, i, close + 3))
                        i = close + 3
                        state = LexerState.Normal
                    } else {
                        tokens.add(SyntaxToken(SyntaxTokenType.Comment, i, n))
                        return tokens to LexerState.XmlComment
                    }
                    continue
                }
                if (line.startsWith("<!--", i)) {
                    val close = line.indexOf("-->", i + 4)
                    if (close >= 0) {
                        tokens.add(SyntaxToken(SyntaxTokenType.Comment, i, close + 3))
                        i = close + 3
                    } else {
                        tokens.add(SyntaxToken(SyntaxTokenType.Comment, i, n))
                        return tokens to LexerState.XmlComment
                    }
                    continue
                }
                val ch = line[i]
                if (ch == '<') {
                    val tagEnd = line.indexOf('>', i + 1).let { if (it >= 0) it + 1 else n }
                    tokenizeXmlTag(line, i, tagEnd, tokens)
                    i = tagEnd
                } else {
                    val nextTag = line.indexOf('<', i).let { if (it >= 0) it else n }
                    tokens.add(SyntaxToken(SyntaxTokenType.Plain, i, nextTag))
                    i = nextTag
                }
            }
            return tokens to state
        }

        private fun tokenizeXmlTag(line: String, start: Int, end: Int, out: MutableList<SyntaxToken>) {
            var i = start
            // Leading <, </, <?, <!
            var punctEnd = i + 1
            if (punctEnd < end && (line[punctEnd] == '/' || line[punctEnd] == '?' || line[punctEnd] == '!')) {
                punctEnd++
            }
            out.add(SyntaxToken(SyntaxTokenType.Punctuation, i, punctEnd))
            i = punctEnd
            // Tag name
            val nameStart = i
            while (i < end && (line[i].isLetterOrDigit() || line[i] == ':' || line[i] == '-' || line[i] == '_')) i++
            if (i > nameStart) out.add(SyntaxToken(SyntaxTokenType.Keyword, nameStart, i))

            while (i < end) {
                val c = line[i]
                when {
                    c.isWhitespace() -> i++
                    c == '"' || c == '\'' -> {
                        val sStart = i
                        i++
                        while (i < end && line[i] != c) i++
                        if (i < end) i++
                        out.add(SyntaxToken(SyntaxTokenType.String, sStart, i))
                    }
                    c == '/' || c == '>' || c == '=' || c == '?' -> {
                        out.add(SyntaxToken(SyntaxTokenType.Punctuation, i, i + 1))
                        i++
                    }
                    c.isLetter() || c == '_' -> {
                        val aStart = i
                        while (i < end && (line[i].isLetterOrDigit() || line[i] == '-' || line[i] == ':' || line[i] == '_')) i++
                        out.add(SyntaxToken(SyntaxTokenType.Type, aStart, i))
                    }
                    else -> {
                        out.add(SyntaxToken(SyntaxTokenType.Plain, i, i + 1))
                        i++
                    }
                }
            }
        }

        private fun tokenizeJsonLine(line: String): List<SyntaxToken> {
            val tokens = ArrayList<SyntaxToken>()
            var i = 0
            val n = line.length
            while (i < n) {
                val c = line[i]
                when {
                    c.isWhitespace() -> i++
                    c == '/' && i + 1 < n && line[i + 1] == '/' -> {
                        tokens.add(SyntaxToken(SyntaxTokenType.Comment, i, n))
                        return tokens
                    }
                    c == '"' -> {
                        val start = i
                        i++
                        while (i < n) {
                            if (line[i] == '\\' && i + 1 < n) {
                                i += 2
                            } else if (line[i] == '"') {
                                i++
                                break
                            } else {
                                i++
                            }
                        }
                        var look = i
                        while (look < n && line[look].isWhitespace()) look++
                        val isKey = look < n && line[look] == ':'
                        tokens.add(SyntaxToken(if (isKey) SyntaxTokenType.Type else SyntaxTokenType.String, start, i))
                    }
                    c == '-' && i + 1 < n && line[i + 1].isDigit() || c.isDigit() -> {
                        val start = i
                        if (c == '-') i++
                        while (i < n && (line[i].isDigit() || line[i] == '.' || line[i] == 'e' || line[i] == 'E' || line[i] == '+' || line[i] == '-')) i++
                        tokens.add(SyntaxToken(SyntaxTokenType.Number, start, i))
                    }
                    c.isLetter() -> {
                        val start = i
                        while (i < n && line[i].isLetter()) i++
                        val word = line.substring(start, i)
                        val type = if (word == "true" || word == "false" || word == "null") SyntaxTokenType.Keyword else SyntaxTokenType.Plain
                        tokens.add(SyntaxToken(type, start, i))
                    }
                    c in "{}[],:" -> {
                        tokens.add(SyntaxToken(SyntaxTokenType.Punctuation, i, i + 1))
                        i++
                    }
                    else -> {
                        tokens.add(SyntaxToken(SyntaxTokenType.Plain, i, i + 1))
                        i++
                    }
                }
            }
            return tokens
        }

        private fun tokenizeSqlLine(line: String, startState: LexerState): Pair<List<SyntaxToken>, LexerState> {
            val tokens = ArrayList<SyntaxToken>()
            var state = startState
            var i = 0
            val n = line.length
            while (i < n) {
                if (state == LexerState.BlockComment) {
                    val close = line.indexOf("*/", i)
                    if (close >= 0) {
                        tokens.add(SyntaxToken(SyntaxTokenType.Comment, i, close + 2))
                        i = close + 2
                        state = LexerState.Normal
                    } else {
                        tokens.add(SyntaxToken(SyntaxTokenType.Comment, i, n))
                        return tokens to LexerState.BlockComment
                    }
                    continue
                }
                val c = line[i]
                when {
                    c.isWhitespace() -> i++
                    c == '-' && i + 1 < n && line[i + 1] == '-' -> {
                        tokens.add(SyntaxToken(SyntaxTokenType.Comment, i, n))
                        return tokens to state
                    }
                    c == '/' && i + 1 < n && line[i + 1] == '*' -> {
                        val close = line.indexOf("*/", i + 2)
                        if (close >= 0) {
                            tokens.add(SyntaxToken(SyntaxTokenType.Comment, i, close + 2))
                            i = close + 2
                        } else {
                            tokens.add(SyntaxToken(SyntaxTokenType.Comment, i, n))
                            return tokens to LexerState.BlockComment
                        }
                    }
                    c == '\'' || c == '"' -> {
                        val start = i
                        i++
                        while (i < n) {
                            if (line[i] == '\\' && i + 1 < n) i += 2
                            else if (line[i] == c) {
                                i++
                                break
                            } else i++
                        }
                        tokens.add(SyntaxToken(SyntaxTokenType.String, start, i))
                    }
                    c.isDigit() -> {
                        val start = i
                        while (i < n && (line[i].isDigit() || line[i] == '.')) i++
                        tokens.add(SyntaxToken(SyntaxTokenType.Number, start, i))
                    }
                    c.isLetter() || c == '_' -> {
                        val start = i
                        while (i < n && (line[i].isLetterOrDigit() || line[i] == '_')) i++
                        val word = line.substring(start, i)
                        val type =
                            when {
                                word.lowercase() in SQL_KEYWORDS -> SyntaxTokenType.Keyword
                                i < n && line[i] == '(' -> SyntaxTokenType.Function
                                else -> SyntaxTokenType.Plain
                            }
                        tokens.add(SyntaxToken(type, start, i))
                    }
                    else -> {
                        val type = if (c in "(),;.*=<>+-/") SyntaxTokenType.Punctuation else SyntaxTokenType.Plain
                        tokens.add(SyntaxToken(type, i, i + 1))
                        i++
                    }
                }
            }
            return tokens to state
        }

        private fun tokenizeHashCommentLang(
            line: String,
            keywords: Set<String>,
            startState: LexerState,
            isBash: Boolean,
        ): Pair<List<SyntaxToken>, LexerState> {
            val tokens = ArrayList<SyntaxToken>()
            var state = startState
            var i = 0
            val n = line.length
            while (i < n) {
                if (!isBash && (state == LexerState.TripleDoubleQuote || state == LexerState.TripleSingleQuote)) {
                    val delim = if (state == LexerState.TripleDoubleQuote) "\"\"\"" else "'''"
                    val close = line.indexOf(delim, i)
                    if (close >= 0) {
                        tokens.add(SyntaxToken(SyntaxTokenType.String, i, close + 3))
                        i = close + 3
                        state = LexerState.Normal
                    } else {
                        tokens.add(SyntaxToken(SyntaxTokenType.String, i, n))
                        return tokens to state
                    }
                    continue
                }
                val c = line[i]
                when {
                    c.isWhitespace() -> i++
                    c == '#' -> {
                        tokens.add(SyntaxToken(SyntaxTokenType.Comment, i, n))
                        return tokens to state
                    }
                    !isBash && (line.startsWith("\"\"\"", i) || line.startsWith("'''", i)) -> {
                        val delim = line.substring(i, i + 3)
                        val close = line.indexOf(delim, i + 3)
                        if (close >= 0) {
                            tokens.add(SyntaxToken(SyntaxTokenType.String, i, close + 3))
                            i = close + 3
                        } else {
                            tokens.add(SyntaxToken(SyntaxTokenType.String, i, n))
                            return tokens to (if (delim == "\"\"\"") LexerState.TripleDoubleQuote else LexerState.TripleSingleQuote)
                        }
                    }
                    c == '"' || c == '\'' -> {
                        val start = i
                        i++
                        while (i < n) {
                            if (line[i] == '\\' && i + 1 < n) i += 2
                            else if (line[i] == c) {
                                i++
                                break
                            } else i++
                        }
                        tokens.add(SyntaxToken(SyntaxTokenType.String, start, i))
                    }
                    isBash && c == '$' -> {
                        val start = i
                        i++
                        if (i < n && line[i] == '{') {
                            val close = line.indexOf('}', i)
                            i = if (close >= 0) close + 1 else n
                        } else {
                            while (i < n && (line[i].isLetterOrDigit() || line[i] == '_')) i++
                        }
                        tokens.add(SyntaxToken(SyntaxTokenType.Type, start, i))
                    }
                    !isBash && c == '@' -> {
                        val start = i
                        i++
                        while (i < n && (line[i].isLetterOrDigit() || line[i] == '_' || line[i] == '.')) i++
                        tokens.add(SyntaxToken(SyntaxTokenType.Annotation, start, i))
                    }
                    c.isDigit() -> {
                        val start = i
                        i = consumeNumber(line, i)
                        tokens.add(SyntaxToken(SyntaxTokenType.Number, start, i))
                    }
                    c.isLetter() || c == '_' -> {
                        val start = i
                        while (i < n && (line[i].isLetterOrDigit() || line[i] == '_')) i++
                        val word = line.substring(start, i)
                        val type = classifyIdentifier(word, line, i, keywords)
                        tokens.add(SyntaxToken(type, start, i))
                    }
                    else -> {
                        val type = if (c in "()[]{}:.,;=+-*/%&|^!<>?") SyntaxTokenType.Punctuation else SyntaxTokenType.Plain
                        tokens.add(SyntaxToken(type, i, i + 1))
                        i++
                    }
                }
            }
            return tokens to state
        }

        private fun tokenizeCLikeLine(
            line: String,
            keywords: Set<String>,
            startState: LexerState,
            supportTripleQuote: Boolean,
            supportBacktick: Boolean = false,
        ): Pair<List<SyntaxToken>, LexerState> {
            val tokens = ArrayList<SyntaxToken>()
            var state = startState
            var i = 0
            val n = line.length
            while (i < n) {
                if (state == LexerState.BlockComment) {
                    val close = line.indexOf("*/", i)
                    if (close >= 0) {
                        tokens.add(SyntaxToken(SyntaxTokenType.Comment, i, close + 2))
                        i = close + 2
                        state = LexerState.Normal
                    } else {
                        tokens.add(SyntaxToken(SyntaxTokenType.Comment, i, n))
                        return tokens to LexerState.BlockComment
                    }
                    continue
                }
                if (state == LexerState.TripleDoubleQuote) {
                    val close = line.indexOf("\"\"\"", i)
                    if (close >= 0) {
                        tokens.add(SyntaxToken(SyntaxTokenType.String, i, close + 3))
                        i = close + 3
                        state = LexerState.Normal
                    } else {
                        tokens.add(SyntaxToken(SyntaxTokenType.String, i, n))
                        return tokens to LexerState.TripleDoubleQuote
                    }
                    continue
                }

                val c = line[i]
                when {
                    c.isWhitespace() -> i++
                    c == '/' && i + 1 < n && line[i + 1] == '/' -> {
                        tokens.add(SyntaxToken(SyntaxTokenType.Comment, i, n))
                        return tokens to state
                    }
                    c == '/' && i + 1 < n && line[i + 1] == '*' -> {
                        val close = line.indexOf("*/", i + 2)
                        if (close >= 0) {
                            tokens.add(SyntaxToken(SyntaxTokenType.Comment, i, close + 2))
                            i = close + 2
                        } else {
                            tokens.add(SyntaxToken(SyntaxTokenType.Comment, i, n))
                            return tokens to LexerState.BlockComment
                        }
                    }
                    supportTripleQuote && line.startsWith("\"\"\"", i) -> {
                        val close = line.indexOf("\"\"\"", i + 3)
                        if (close >= 0) {
                            tokens.add(SyntaxToken(SyntaxTokenType.String, i, close + 3))
                            i = close + 3
                        } else {
                            tokens.add(SyntaxToken(SyntaxTokenType.String, i, n))
                            return tokens to LexerState.TripleDoubleQuote
                        }
                    }
                    c == '"' || c == '\'' || (supportBacktick && c == '`') -> {
                        val start = i
                        i++
                        while (i < n) {
                            if (line[i] == '\\' && i + 1 < n) i += 2
                            else if (line[i] == c) {
                                i++
                                break
                            } else i++
                        }
                        tokens.add(SyntaxToken(SyntaxTokenType.String, start, i))
                    }
                    c == '@' -> {
                        val start = i
                        i++
                        while (i < n && (line[i].isLetterOrDigit() || line[i] == '_')) i++
                        tokens.add(SyntaxToken(SyntaxTokenType.Annotation, start, i))
                    }
                    c.isDigit() -> {
                        val start = i
                        i = consumeNumber(line, i)
                        tokens.add(SyntaxToken(SyntaxTokenType.Number, start, i))
                    }
                    c.isLetter() || c == '_' -> {
                        val start = i
                        while (i < n && (line[i].isLetterOrDigit() || line[i] == '_')) i++
                        val word = line.substring(start, i)
                        val type = classifyIdentifier(word, line, i, keywords)
                        tokens.add(SyntaxToken(type, start, i))
                    }
                    else -> {
                        val type = if (c in "()[]{}:.,;=+-*/%&|^!<>?") SyntaxTokenType.Punctuation else SyntaxTokenType.Plain
                        tokens.add(SyntaxToken(type, i, i + 1))
                        i++
                    }
                }
            }
            return tokens to state
        }

        private fun consumeNumber(line: String, start: Int): Int {
            var i = start
            val n = line.length
            if (i + 1 < n && line[i] == '0' && (line[i + 1] == 'x' || line[i + 1] == 'X' || line[i + 1] == 'b' || line[i + 1] == 'B')) {
                i += 2
                while (i < n && (line[i].isLetterOrDigit() || line[i] == '_')) i++
                return i
            }
            while (i < n && (line[i].isDigit() || line[i] == '_' || line[i] == '.')) i++
            if (i < n && (line[i] == 'f' || line[i] == 'F' || line[i] == 'L' || line[i] == 'd' || line[i] == 'D' || line[i] == 'u' || line[i] == 'U')) {
                i++
            }
            return i
        }

        private fun classifyIdentifier(
            word: String,
            line: String,
            afterWord: Int,
            keywords: Set<String>,
        ): SyntaxTokenType =
            when {
                word in keywords -> SyntaxTokenType.Keyword
                afterWord < line.length && line[afterWord] == '(' -> SyntaxTokenType.Function
                word.isNotEmpty() && word[0].isUpperCase() -> SyntaxTokenType.Type
                else -> SyntaxTokenType.Plain
            }
    }
}
