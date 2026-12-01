package crow.codegen.routes

// Reads what the routes generator needs from a page file: its package, imports, and top-level
// functions and vals with their annotations and parameters. Not the Kotlin compiler's parser
// (ROUTING.md §8, "Not taken": a 60 MB dependency tied to Gradle's embedded Kotlin), but a real
// tokenizer, so comments, strings (raw ones and templates) and nested brackets can't confuse it.

/** A token of Kotlin source, with the 1-based line it starts on. */
public data class Token(
    public val kind: Kind,
    public val text: String,
    public val line: Int,
) {
    /** Lexical category of a [Token] produced by [tokenize]. */
    public enum class Kind {
        Identifier,
        Keyword,
        Str,
        Char,
        Number,
        Punct,
    }

    public override fun toString(): String = text
}

private val KEYWORDS =
    setOf(
        "package",
        "import",
        "fun",
        "val",
        "var",
        "class",
        "object",
        "interface",
        "typealias",
        "as",
        "if",
        "else",
        "when",
        "true",
        "false",
        "null",
        "return",
        "this",
        "super",
    )

/**
 * Splits [source] into tokens, dropping whitespace and comments. Throws [ScanException] on
 * unterminated input.
 */
public fun tokenize(source: String): List<Token> = Lexer(source).run()

private class Lexer(private val source: String) {
    private val out = ArrayList<Token>()
    private var i = 0
    private var line = 1
    private val n = source.length

    private fun fail(message: String): Nothing = throw ScanException(line, message)

    fun run(): List<Token> {
        while (i < n) {
            val c = source[i]
            when {
                c == '\n' -> {
                    line++
                    i++
                }
                c.isWhitespace() -> i++
                c == '/' && i + 1 < n && (source[i + 1] == '/' || source[i + 1] == '*') ->
                    skipComment()
                c == '"' -> {
                    val start = i
                    val startLine = line
                    skipString()
                    out += Token(Token.Kind.Str, source.substring(start, i), startLine)
                }
                c == '\'' -> {
                    val start = i
                    i++
                    while (i < n && source[i] != '\'') {
                        if (source[i] == '\\') i++
                        i++
                    }
                    if (i >= n) fail("unterminated character literal")
                    i++
                    out += Token(Token.Kind.Char, source.substring(start, i), line)
                }
                c == '`' -> {
                    val end = source.indexOf('`', i + 1)
                    if (end < 0) fail("unterminated backticked name")
                    out += Token(Token.Kind.Identifier, source.substring(i + 1, end), line)
                    i = end + 1
                }
                c.isLetter() || c == '_' -> {
                    val start = i
                    while (i < n && (source[i].isLetterOrDigit() || source[i] == '_')) i++
                    val text = source.substring(start, i)
                    out +=
                        Token(
                            if (text in KEYWORDS) Token.Kind.Keyword else Token.Kind.Identifier,
                            text,
                            line,
                        )
                }
                c.isDigit() -> {
                    val start = i
                    while (
                        i < n &&
                            (source[i].isLetterOrDigit() ||
                                source[i] == '_' ||
                                (source[i] == '.' && i + 1 < n && source[i + 1].isDigit()))
                    ) i++
                    out += Token(Token.Kind.Number, source.substring(start, i), line)
                }
                else -> {
                    val three = if (i + 3 <= n) source.substring(i, i + 3) else ""
                    val two = if (i + 2 <= n) source.substring(i, i + 2) else ""
                    val text =
                        when {
                            three == "..." -> three
                            two in TWO_CHAR -> two
                            else -> c.toString()
                        }
                    out += Token(Token.Kind.Punct, text, line)
                    i += text.length
                }
            }
        }
        return out
    }

    /** Skips a `${…}` template body starting after `${`, counting nested braces and strings. */
    private fun skipTemplate() {
        var depth = 1
        while (i < n && depth > 0) {
            when (source[i]) {
                '\n' -> {
                    line++
                    i++
                }
                '{' -> {
                    depth++
                    i++
                }
                '}' -> {
                    depth--
                    i++
                }
                '"' -> skipString()
                '/' ->
                    if (i + 1 < n && (source[i + 1] == '/' || source[i + 1] == '*')) skipComment()
                    else i++
                else -> i++
            }
        }
        if (depth > 0) fail("unterminated string template")
    }

    private fun skipString() {
        if (source.startsWith("\"\"\"", i)) {
            i += 3
            while (true) {
                if (i >= n) fail("unterminated raw string")
                if (source.startsWith("\"\"\"", i)) {
                    i += 3
                    while (i < n && source[i] == '"') i++ // """a"""" ends with a quote inside
                    return
                }
                when {
                    source[i] == '\n' -> {
                        line++
                        i++
                    }
                    source.startsWith("\${", i) -> {
                        i += 2
                        skipTemplate()
                    }
                    else -> i++
                }
            }
        }
        i++ // opening quote
        while (true) {
            if (i >= n || source[i] == '\n') fail("unterminated string")
            when {
                source[i] == '\\' -> i += 2
                source[i] == '"' -> {
                    i++
                    return
                }
                source.startsWith("\${", i) -> {
                    i += 2
                    skipTemplate()
                }
                else -> i++
            }
        }
    }

    private fun skipComment() {
        if (source[i + 1] == '/') {
            while (i < n && source[i] != '\n') i++
            return
        }
        // Block comments nest in Kotlin.
        var depth = 0
        while (i < n) {
            when {
                source.startsWith("/*", i) -> {
                    depth++
                    i += 2
                }
                source.startsWith("*/", i) -> {
                    depth--
                    i += 2
                    if (depth == 0) return
                }
                source[i] == '\n' -> {
                    line++
                    i++
                }
                else -> i++
            }
        }
        fail("unterminated comment")
    }
}

private val TWO_CHAR = setOf("->", "::", "?.", "?:", "..", "==", "!=", "<=", ">=", "&&", "||")

/** Thrown by [tokenize] or [scanKotlin] when Kotlin source cannot be scanned at [line]. */
public class ScanException(public val line: Int, message: String) : Exception(message)

/**
 * An annotation as written: its name (last segment) and its arguments' tokens, split at top-level
 * commas.
 */
public data class Annotation(
    public val name: String,
    public val args: List<List<Token>>,
    public val line: Int,
)

/** A parameter of a top-level function. */
public data class Param(
    public val name: String,
    public val annotations: List<Annotation>,
    /** The type's tokens (`List<String>?`). */
    public val type: List<Token>,
    /** The default value's tokens, or null when it has none. */
    public val default: List<Token>?,
    public val line: Int,
) {
    /** Concatenated source tokens of the parameter's declared type. */
    public val typeText: String
        get() = type.joinToString("")
}

/** A top-level function declaration extracted by [scanKotlin]. */
public data class FunDecl(
    public val name: String,
    public val annotations: List<Annotation>,
    public val params: List<Param>,
    public val isPrivate: Boolean,
    public val line: Int,
)

/** A top-level property declaration extracted by [scanKotlin]. */
public data class ValDecl(
    public val name: String,
    public val annotations: List<Annotation>,
    public val initializer: List<Token>,
    public val isPrivate: Boolean,
    public val line: Int,
)

/** What a Kotlin file declares at the top level. */
public data class KotlinFile(
    public val packageName: String,
    /** Imported names by the simple name (or alias) they're used as, to their qualified names. */
    public val imports: Map<String, String>,
    public val starImports: List<String>,
    public val functions: List<FunDecl>,
    public val vals: List<ValDecl>,
)

private val MODIFIERS =
    setOf(
        "public",
        "internal",
        "private",
        "protected",
        "inline",
        "suspend",
        "operator",
        "infix",
        "tailrec",
        "external",
        "expect",
        "actual",
        "const",
        "lateinit",
        "override",
        "open",
        "abstract",
        "final",
        "data",
        "sealed",
        "enum",
        "annotation",
        "value",
        "inner",
        "noinline",
        "crossinline",
        "vararg",
    )

/** Parses the top level of [source]. */
public fun scanKotlin(source: String): KotlinFile = Parser(tokenize(source)).file()

private class Parser(private val t: List<Token>) {
    private var p = 0

    private fun peek(k: Int = 0): Token? = t.getOrNull(p + k)

    private fun at(text: String, k: Int = 0): Boolean = peek(k)?.text == text

    private fun next(): Token =
        t.getOrNull(p++) ?: throw ScanException(t.lastOrNull()?.line ?: 1, "unexpected end of file")

    fun file(): KotlinFile {
        // File annotations (`@file:Suppress(...)`) come before the package line.
        while (at("@") && at("file", 1) && at(":", 2)) {
            p += 3
            annotation(alreadyAt = true)
        }
        var pkg = ""
        if (at("package")) {
            p++
            pkg = qualifiedName()
        }
        val imports = LinkedHashMap<String, String>()
        val stars = ArrayList<String>()
        while (at("import")) {
            p++
            val name = StringBuilder(next().text)
            var star = false
            while (at(".")) {
                p++
                if (at("*")) {
                    p++
                    star = true
                    break
                }
                name.append('.').append(next().text)
            }
            if (star) {
                stars += name.toString()
            } else if (at("as")) {
                p++
                imports[next().text] = name.toString()
            } else {
                imports[name.toString().substringAfterLast('.')] = name.toString()
            }
        }
        val funs = ArrayList<FunDecl>()
        val vals = ArrayList<ValDecl>()
        while (p < t.size) {
            val annotations = ArrayList<Annotation>()
            var private = false
            while (true) {
                when {
                    at("@") -> annotations += annotation(alreadyAt = false)
                    peek()?.text in MODIFIERS && peek(1)?.kind != Token.Kind.Punct -> {
                        if (at("private")) private = true
                        p++
                    }
                    else -> break
                }
            }
            val tok = peek() ?: break
            when (tok.text) {
                "fun" -> funDecl(annotations, private)?.let { funs += it }
                "val",
                "var" -> valDecl(annotations, private)?.let { vals += it }
                else -> skipDeclaration()
            }
        }
        return KotlinFile(pkg, imports, stars, funs, vals)
    }

    private fun qualifiedName(): String {
        val sb = StringBuilder(next().text)
        while (at(".") && peek(1)?.kind == Token.Kind.Identifier) {
            p++
            sb.append('.').append(next().text)
        }
        return sb.toString()
    }

    /** `@Name` or `@a.b.Name(args)`; `@` already consumed when [alreadyAt]. */
    private fun annotation(alreadyAt: Boolean): Annotation {
        if (!alreadyAt) p++ // @
        val line = peek()?.line ?: 0
        val name = qualifiedName().substringAfterLast('.')
        val args = if (at("(")) splitTopLevel(balanced("(", ")")) else emptyList()
        return Annotation(name, args, line)
    }

    /** The tokens between an opening [open] (at the cursor) and its matching [close], exclusive. */
    private fun balanced(open: String, close: String): List<Token> {
        val start = p
        var depth = 0
        while (p < t.size) {
            val s = t[p].text
            if (s == open) depth++
            if (s == close) {
                depth--
                if (depth == 0) {
                    p++
                    return t.subList(start + 1, p - 1)
                }
            }
            p++
        }
        throw ScanException(t[start].line, "unclosed '$open'")
    }

    private fun funDecl(annotations: List<Annotation>, private: Boolean): FunDecl? {
        val line = next().line // fun
        if (at("<")) balanced("<", ">")
        val name = next()
        if (at(".")) { // an extension function: not a page
            skipDeclaration()
            return null
        }
        if (!at("(")) {
            skipDeclaration()
            return null
        }
        val params = splitTopLevel(balanced("(", ")")).filter { it.isNotEmpty() }.map(::param)
        skipBody()
        return FunDecl(name.text, annotations, params, private, line)
    }

    private fun valDecl(annotations: List<Annotation>, private: Boolean): ValDecl? {
        val line = next().line // val
        if (at("<")) balanced("<", ">")
        val name = next()
        if (at(".")) {
            skipDeclaration()
            return null
        } // an extension property
        // Skip a type, then take the initializer up to the next top-level declaration.
        while (p < t.size && !at("=") && !at("by") && !startsDeclaration()) {
            if (at("<")) balanced("<", ">") else p++
        }
        val init =
            if (at("=")) {
                p++
                expression()
            } else {
                skipBody()
                emptyList()
            }
        return ValDecl(name.text, annotations, init, private, line)
    }

    /**
     * Tokens until the next top-level declaration (depth 0): an initializer or an expression body.
     */
    private fun expression(): List<Token> {
        val start = p
        var depth = 0
        while (p < t.size) {
            val s = t[p].text
            if (depth == 0 && p > start && startsDeclaration()) break
            when (s) {
                "(",
                "[",
                "{" -> depth++
                ")",
                "]",
                "}" -> depth--
            }
            p++
        }
        return t.subList(start, p)
    }

    /**
     * Whether the cursor starts a new top-level declaration (annotations or modifiers included).
     */
    private fun startsDeclaration(): Boolean {
        var k = 0
        while (true) {
            val tok = peek(k) ?: return false
            when {
                tok.text == "@" -> return true
                tok.text in MODIFIERS && peek(k + 1)?.kind == Token.Kind.Keyword -> k++
                tok.text in MODIFIERS &&
                    peek(k + 1)?.kind == Token.Kind.Identifier &&
                    peek(k + 1)?.text in MODIFIERS -> k++
                else ->
                    return tok.text in
                        setOf("fun", "val", "var", "class", "object", "interface", "typealias")
            }
        }
    }

    private fun skipBody() {
        // A return type, then a block body or an expression body.
        while (p < t.size && !at("{") && !at("=") && !startsDeclaration()) {
            if (at("<")) balanced("<", ">") else if (at("(")) balanced("(", ")") else p++
        }
        when {
            at("{") -> balanced("{", "}")
            at("=") -> {
                p++
                expression()
            }
        }
    }

    private fun skipDeclaration() {
        p++
        while (p < t.size && !startsDeclaration()) {
            when {
                at("{") -> balanced("{", "}")
                at("(") -> balanced("(", ")")
                else -> p++
            }
        }
    }

    private fun param(tokens: List<Token>): Param {
        var k = 0
        val annotations = ArrayList<Annotation>()
        while (
            k < tokens.size &&
                (tokens[k].text == "@" ||
                    tokens[k].text in MODIFIERS &&
                        tokens.getOrNull(k + 1)?.kind == Token.Kind.Identifier)
        ) {
            if (tokens[k].text == "@") {
                val sub = Parser(tokens.subList(k, tokens.size))
                annotations += sub.annotation(alreadyAt = false)
                k += sub.p
            } else {
                k++
            }
        }
        val name =
            tokens.getOrNull(k)
                ?: throw ScanException(tokens.first().line, "a parameter without a name")
        k++
        if (tokens.getOrNull(k)?.text != ":")
            throw ScanException(name.line, "parameter ${name.text} has no type")
        k++
        // The type runs to a top-level `=` (angle brackets count only here, where they're
        // generics).
        val typeStart = k
        var depth = 0
        while (k < tokens.size) {
            val s = tokens[k].text
            if (depth == 0 && s == "=") break
            when (s) {
                "(",
                "<",
                "[",
                "{" -> depth++
                ")",
                ">",
                "]",
                "}" -> depth--
            }
            k++
        }
        val type = tokens.subList(typeStart, k)
        val default = if (k < tokens.size) tokens.subList(k + 1, tokens.size) else null
        return Param(name.text, annotations, type, default, name.line)
    }
}

/**
 * Splits [tokens] at commas outside brackets (and outside generics, which only types contain here).
 */
public fun splitTopLevel(tokens: List<Token>): List<List<Token>> {
    if (tokens.isEmpty()) return emptyList()
    val out = ArrayList<List<Token>>()
    var depth = 0
    var start = 0
    for ((i, tok) in tokens.withIndex()) {
        when (tok.text) {
            "(",
            "[",
            "{" -> depth++
            ")",
            "]",
            "}" -> depth--
            // In a parameter list `<` after a name opens generics (`List<String>`); a default
            // can't hold a comparison (the generator accepts literals, constants and enum entries).
            "<" -> if (tokens.getOrNull(i - 1)?.kind == Token.Kind.Identifier) depth++
            ">" -> if (depth > 0) depth--
            "," ->
                if (depth == 0) {
                    out += tokens.subList(start, i)
                    start = i + 1
                }
        }
    }
    out += tokens.subList(start, tokens.size)
    // A trailing comma leaves an empty last part.
    return out.filter { it.isNotEmpty() }
}
