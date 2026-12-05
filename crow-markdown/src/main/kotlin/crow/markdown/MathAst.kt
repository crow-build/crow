package crow.markdown

/**
 * Structured LaTeX math AST produced by [MathParser] for inline (`$...$`) and block (`$$...$$`)
 * math expressions.
 */
public data class MathExpression(
    /** Ordered sequence of math nodes in this expression. */
    public val nodes: List<MathNode>,
) {
    /** Converts this math AST to readable Unicode plain text (with Greek letters & operators). */
    public fun toPlainText(): String = buildString { appendMathNodes(nodes, this, unicodeScripts = false) }

    /**
     * Converts this math AST to compact inline display text using Unicode Greek symbols,
     * superscripts/subscripts where available, and clean math operators.
     */
    public fun toInlineDisplayString(): String =
        buildString { appendMathNodes(nodes, this, unicodeScripts = true) }

    public companion object {
        /** Empty math expression singleton. */
        public val Empty: MathExpression = MathExpression(emptyList())
    }
}

/** Single node inside a [MathExpression]. */
public sealed interface MathNode {
    /** Variable, number, or resolved Unicode symbol (e.g. `x`, `2`, `π`, `α`). */
    public data class Symbol(public val text: String) : MathNode

    /** Binary or relational operator (`+`, `-`, `=`, `≤`, `→`). */
    public data class Operator(public val text: String) : MathNode

    /** Braced sequence of math nodes (`{...}`). */
    public data class Group(public val children: List<MathNode>) : MathNode

    /** Base node with optional superscript (`^`) and/or subscript (`_`). */
    public data class Script(
        public val base: MathNode,
        public val superscript: MathNode? = null,
        public val subscript: MathNode? = null,
    ) : MathNode

    /** Stacked fraction (`\frac{numerator}{denominator}`). */
    public data class Fraction(
        public val numerator: MathNode,
        public val denominator: MathNode,
    ) : MathNode

    /** Square or n-th root (`\sqrt[index]{radicand}`). */
    public data class Sqrt(
        public val radicand: MathNode,
        public val index: MathNode? = null,
    ) : MathNode

    /** Large operator (`\sum`, `\int`, `\prod`, `\lim`) with optional stacked limits. */
    public data class BigOperator(
        public val symbol: String,
        public val lower: MathNode? = null,
        public val upper: MathNode? = null,
    ) : MathNode

    /** Matrix, vector, cases, or aligned multi-row layout (`\begin{pmatrix}...\end{pmatrix}`). */
    public data class Matrix(
        public val rows: List<List<MathNode>>,
        public val leftDelimiter: String = "",
        public val rightDelimiter: String = "",
    ) : MathNode

    /** Delimited group (`\left( ... \right)`). */
    public data class Delimited(
        public val left: String,
        public val right: String,
        public val body: MathNode,
    ) : MathNode

    /** Accented symbol (`\hat{x}`, `\vec{v}`, `\bar{y}`, `\overline{AB}`). */
    public data class Accent(
        public val kind: String,
        public val body: MathNode,
    ) : MathNode

    /** Upright text run (`\text{...}`, `\mathrm{...}`, `\mathbf{...}`). */
    public data class Text(
        public val text: String,
        public val bold: Boolean = false,
    ) : MathNode
}

/**
 * Lightweight, fault-tolerant LaTeX math parser producing a [MathExpression] AST.
 *
 * Handles Greek letters, common math symbols/operators, `\frac`, `\sqrt`, `\sum`/`\int`/`\prod`/`\lim`,
 * superscripts/subscripts (`^`/`_`), `\left`/`\right` delimiters, accents, `\text`, and matrix /
 * `aligned` / `cases` environments — never throwing on partial or malformed streaming input.
 */
public object MathParser {
    private val GREEK_AND_SYMBOLS: Map<String, String> =
        mapOf(
            // Lowercase Greek
            "alpha" to "α",
            "beta" to "β",
            "gamma" to "γ",
            "delta" to "δ",
            "epsilon" to "ϵ",
            "varepsilon" to "ε",
            "zeta" to "ζ",
            "eta" to "η",
            "theta" to "θ",
            "vartheta" to "ϑ",
            "iota" to "ι",
            "kappa" to "κ",
            "lambda" to "λ",
            "mu" to "μ",
            "nu" to "ν",
            "xi" to "ξ",
            "pi" to "π",
            "varpi" to "ϖ",
            "rho" to "ρ",
            "varrho" to "ϱ",
            "sigma" to "σ",
            "varsigma" to "ς",
            "tau" to "τ",
            "upsilon" to "υ",
            "phi" to "ϕ",
            "varphi" to "φ",
            "chi" to "χ",
            "psi" to "ψ",
            "omega" to "ω",
            // Uppercase Greek
            "Gamma" to "Γ",
            "Delta" to "Δ",
            "Theta" to "Θ",
            "Lambda" to "Λ",
            "Xi" to "Ξ",
            "Pi" to "Π",
            "Sigma" to "Σ",
            "Upsilon" to "Υ",
            "Phi" to "Φ",
            "Psi" to "Ψ",
            "Omega" to "Ω",
            // Common symbols & constants
            "infty" to "∞",
            "partial" to "∂",
            "nabla" to "∇",
            "emptyset" to "∅",
            "varnothing" to "∅",
            "forall" to "∀",
            "exists" to "∃",
            "nexists" to "∄",
            "neg" to "¬",
            "lnot" to "¬",
            "aleph" to "ℵ",
            "hbar" to "ℏ",
            "ell" to "ℓ",
            "Re" to "ℜ",
            "Im" to "ℑ",
            "dots" to "…",
            "ldots" to "…",
            "cdots" to "⋯",
            "vdots" to "⋮",
            "ddots" to "⋱",
            "degree" to "°",
            "angle" to "∠",
            "prime" to "′",
            // Named functions (upright-ish symbols)
            "sin" to "sin",
            "cos" to "cos",
            "tan" to "tan",
            "cot" to "cot",
            "sec" to "sec",
            "csc" to "csc",
            "arcsin" to "arcsin",
            "arccos" to "arccos",
            "arctan" to "arctan",
            "sinh" to "sinh",
            "cosh" to "cosh",
            "tanh" to "tanh",
            "log" to "log",
            "ln" to "ln",
            "exp" to "exp",
            "det" to "det",
            "gcd" to "gcd",
            "max" to "max",
            "min" to "min",
            "sup" to "sup",
            "inf" to "inf",
            "arg" to "arg",
            "mod" to "mod",
            "bmod" to "mod",
            "Pr" to "Pr",
            // Spaces
            "quad" to "  ",
            "qquad" to "    ",
            "enspace" to " ",
        )

    private val OPERATORS: Map<String, String> =
        mapOf(
            "pm" to "±",
            "mp" to "∓",
            "times" to "×",
            "div" to "÷",
            "cdot" to "·",
            "ast" to "∗",
            "star" to "⋆",
            "circ" to "∘",
            "bullet" to "•",
            "oplus" to "⊕",
            "otimes" to "⊗",
            "leq" to "≤",
            "le" to "≤",
            "geq" to "≥",
            "ge" to "≥",
            "neq" to "≠",
            "ne" to "≠",
            "approx" to "≈",
            "equiv" to "≡",
            "cong" to "≅",
            "sim" to "∼",
            "simeq" to "≃",
            "propto" to "∝",
            "ll" to "≪",
            "gg" to "≫",
            "in" to "∈",
            "notin" to "∉",
            "ni" to "∋",
            "subset" to "⊂",
            "supset" to "⊃",
            "subseteq" to "⊆",
            "supseteq" to "⊇",
            "cup" to "∪",
            "cap" to "∩",
            "setminus" to "∖",
            "land" to "∧",
            "wedge" to "∧",
            "lor" to "∨",
            "vee" to "∨",
            "to" to "→",
            "rightarrow" to "→",
            "leftarrow" to "←",
            "leftrightarrow" to "↔",
            "Rightarrow" to "⇒",
            "Leftarrow" to "⇐",
            "Leftrightarrow" to "⇔",
            "iff" to "⟺",
            "implies" to "⟹",
            "mapsto" to "↦",
            "uparrow" to "↑",
            "downarrow" to "↓",
            "perp" to "⊥",
            "parallel" to "∥",
            "mid" to "|",
            "therefore" to "∴",
            "because" to "∵",
        )

    private val BIG_OPERATORS: Map<String, String> =
        mapOf(
            "sum" to "∑",
            "prod" to "∏",
            "coprod" to "∐",
            "int" to "∫",
            "iint" to "∬",
            "iiint" to "∭",
            "oint" to "∮",
            "bigcup" to "⋃",
            "bigcap" to "⋂",
            "bigoplus" to "⨁",
            "bigotimes" to "⨂",
            "lim" to "lim",
        )

    private val ACCENTS: Set<String> =
        setOf("hat", "widehat", "bar", "overline", "underline", "vec", "tilde", "widetilde", "dot", "ddot")

    private const val MAX_MATH_DEPTH: Int = 32

    /** Parses [latex] into a structured [MathExpression]. */
    public fun parse(latex: String): MathExpression = parseWithDepth(latex, 0)

    private fun parseWithDepth(latex: String, depth: Int): MathExpression {
        if (latex.isBlank()) return MathExpression.Empty
        if (depth >= MAX_MATH_DEPTH) return MathExpression(listOf(MathNode.Symbol(latex.trim())))
        val cursor = Cursor(latex)
        return MathExpression(parseSequence(cursor, stopAt = null, inBraceGroup = false, depth = depth))
    }

    private class Cursor(val src: String) {
        var pos: Int = 0

        val eof: Boolean
            get() = pos >= src.length

        fun peek(): Char = if (pos < src.length) src[pos] else '\u0000'

        fun next(): Char = if (pos < src.length) src[pos++] else '\u0000'

        fun skipSpaces() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        fun startsWith(prefix: String): Boolean = src.startsWith(prefix, pos)
    }

    private fun parseSequence(
        cursor: Cursor,
        stopAt: Set<String>?,
        inBraceGroup: Boolean,
        depth: Int,
    ): List<MathNode> {
        if (depth >= MAX_MATH_DEPTH) {
            val rest = cursor.src.substring(cursor.pos).trim()
            cursor.pos = cursor.src.length
            return if (rest.isEmpty()) emptyList() else listOf(MathNode.Symbol(rest))
        }
        val out = ArrayList<MathNode>()
        while (!cursor.eof) {
            cursor.skipSpaces()
            if (cursor.eof) break
            if (stopAt != null) {
                var matchedStop = false
                for (s in stopAt) {
                    if (cursor.startsWith(s)) {
                        matchedStop = true
                        break
                    }
                }
                if (matchedStop) break
            }
            val ch = cursor.peek()
            if (ch == '}') {
                if (inBraceGroup) break
                // Top-level stray `}`: emit as literal symbol rather than truncating the expression.
                cursor.next()
                out.add(MathNode.Symbol("}"))
                continue
            }
            val atom = parseAtom(cursor, depth) ?: break
            val withScripts = parseScripts(cursor, atom, depth)
            out.add(withScripts)
        }
        return out
    }

    private fun parseScripts(cursor: Cursor, base: MathNode, depth: Int): MathNode {
        var sup: MathNode? = null
        var sub: MathNode? = null
        while (true) {
            cursor.skipSpaces()
            when (cursor.peek()) {
                '^' -> {
                    cursor.next()
                    sup = parseArg(cursor, depth + 1)
                }
                '_' -> {
                    cursor.next()
                    sub = parseArg(cursor, depth + 1)
                }
                else -> break
            }
        }
        if (sup == null && sub == null) return base
        return if (base is MathNode.BigOperator && base.lower == null && base.upper == null) {
            base.copy(lower = sub, upper = sup)
        } else {
            MathNode.Script(base = base, superscript = sup, subscript = sub)
        }
    }

    private fun parseArg(cursor: Cursor, depth: Int): MathNode {
        cursor.skipSpaces()
        if (cursor.eof) return MathNode.Symbol("")
        if (depth >= MAX_MATH_DEPTH) {
            return if (cursor.peek() == '{') {
                MathNode.Symbol(readRawBraceContent(cursor))
            } else {
                MathNode.Symbol(cursor.next().toString())
            }
        }
        return if (cursor.peek() == '{') {
            parseBraceGroup(cursor, depth)
        } else {
            parseAtom(cursor, depth) ?: MathNode.Symbol("")
        }
    }

    private fun parseBraceGroup(cursor: Cursor, depth: Int): MathNode {
        if (cursor.peek() != '{') return parseArg(cursor, depth)
        if (depth >= MAX_MATH_DEPTH) {
            return MathNode.Symbol(readRawBraceContent(cursor))
        }
        cursor.next() // '{'
        val children = parseSequence(cursor, stopAt = null, inBraceGroup = true, depth = depth + 1)
        if (cursor.peek() == '}') cursor.next()
        return when (children.size) {
            0 -> MathNode.Symbol("")
            1 -> children[0]
            else -> MathNode.Group(children)
        }
    }

    private fun parseBracketArg(cursor: Cursor, depth: Int): MathNode? {
        cursor.skipSpaces()
        if (cursor.peek() != '[') return null
        cursor.next()
        val start = cursor.pos
        var bracketDepth = 0
        while (!cursor.eof) {
            val c = cursor.peek()
            if (c == '[') bracketDepth++
            else if (c == ']') {
                if (bracketDepth == 0) break
                bracketDepth--
            }
            cursor.next()
        }
        val inner = cursor.src.substring(start, cursor.pos)
        if (cursor.peek() == ']') cursor.next()
        val parsed = parseWithDepth(inner, depth + 1).nodes
        return when (parsed.size) {
            0 -> MathNode.Symbol("")
            1 -> parsed[0]
            else -> MathNode.Group(parsed)
        }
    }

    private fun parseAtom(cursor: Cursor, depth: Int): MathNode? {
        cursor.skipSpaces()
        if (cursor.eof) return null
        val ch = cursor.peek()
        return when (ch) {
            '{' -> parseBraceGroup(cursor, depth)
            '}' -> null
            '\\' -> parseCommand(cursor, depth)
            '+', '=', '<', '>' -> {
                cursor.next()
                MathNode.Operator(ch.toString())
            }
            '-' -> {
                cursor.next()
                MathNode.Operator("−")
            }
            else -> {
                if (ch.isDigit()) {
                    val start = cursor.pos
                    while (!cursor.eof && (cursor.peek().isDigit() || cursor.peek() == '.')) {
                        cursor.next()
                    }
                    MathNode.Symbol(cursor.src.substring(start, cursor.pos))
                } else {
                    cursor.next()
                    MathNode.Symbol(ch.toString())
                }
            }
        }
    }

    private fun parseCommand(cursor: Cursor, depth: Int): MathNode {
        cursor.next() // '\\'
        if (cursor.eof) return MathNode.Symbol("\\")
        val first = cursor.peek()
        if (!first.isLetter()) {
            cursor.next()
            return when (first) {
                ',', ';', ':', ' ' -> MathNode.Symbol(" ")
                '!' -> MathNode.Symbol("")
                '\\' -> MathNode.Symbol("\n")
                '{', '}', '%', '$', '&', '#', '_', '|' -> MathNode.Symbol(first.toString())
                else -> MathNode.Symbol(first.toString())
            }
        }
        val start = cursor.pos
        while (!cursor.eof && cursor.peek().isLetter()) cursor.next()
        val cmd = cursor.src.substring(start, cursor.pos)
        if (depth >= MAX_MATH_DEPTH) {
            return MathNode.Symbol("\\$cmd")
        }

        return when (cmd) {
            "frac", "dfrac", "tfrac" -> {
                val num = parseArg(cursor, depth + 1)
                val den = parseArg(cursor, depth + 1)
                MathNode.Fraction(num, den)
            }
            "sqrt" -> {
                val index = parseBracketArg(cursor, depth + 1)
                val radicand = parseArg(cursor, depth + 1)
                MathNode.Sqrt(radicand, index)
            }
            "left" -> {
                val leftDelim = readDelimiter(cursor)
                val bodyNodes =
                    parseSequence(cursor, stopAt = setOf("\\right"), inBraceGroup = false, depth = depth + 1)
                val rightDelim =
                    if (cursor.startsWith("\\right")) {
                        cursor.pos += "\\right".length
                        readDelimiter(cursor)
                    } else {
                        ""
                    }
                val body =
                    when (bodyNodes.size) {
                        0 -> MathNode.Symbol("")
                        1 -> bodyNodes[0]
                        else -> MathNode.Group(bodyNodes)
                    }
                MathNode.Delimited(leftDelim, rightDelim, body)
            }
            "right" -> MathNode.Symbol(readDelimiter(cursor))
            "begin" -> parseEnvironment(cursor, depth + 1)
            "text", "textrm", "mathrm", "operatorname" -> {
                val raw = readRawBraceContent(cursor)
                MathNode.Text(raw, bold = false)
            }
            "mathbf", "textbf", "boldsymbol" -> {
                val raw = readRawBraceContent(cursor)
                MathNode.Text(raw, bold = true)
            }
            "mathbb" -> {
                val raw = readRawBraceContent(cursor)
                MathNode.Symbol(toBlackboardBold(raw))
            }
            "mathcal", "mathit", "mathsf", "mathtt" -> parseArg(cursor, depth + 1)
            "limits", "nolimits", "displaystyle", "textstyle", "scriptstyle" -> MathNode.Symbol("")
            in ACCENTS -> MathNode.Accent(cmd, parseArg(cursor, depth + 1))
            in BIG_OPERATORS -> MathNode.BigOperator(BIG_OPERATORS[cmd] ?: cmd)
            in OPERATORS -> MathNode.Operator(OPERATORS[cmd] ?: cmd)
            in GREEK_AND_SYMBOLS -> MathNode.Symbol(GREEK_AND_SYMBOLS[cmd] ?: cmd)
            else -> MathNode.Symbol(cmd)
        }
    }

    private fun readDelimiter(cursor: Cursor): String {
        cursor.skipSpaces()
        if (cursor.eof) return ""
        val c = cursor.next()
        if (c == '.') return ""
        if (c != '\\') return c.toString()
        if (cursor.eof) return ""
        val next = cursor.peek()
        if (!next.isLetter()) {
            cursor.next()
            return next.toString()
        }
        val start = cursor.pos
        while (!cursor.eof && cursor.peek().isLetter()) cursor.next()
        return when (val name = cursor.src.substring(start, cursor.pos)) {
            "langle" -> "⟨"
            "rangle" -> "⟩"
            "lfloor" -> "⌊"
            "rfloor" -> "⌋"
            "lceil" -> "⌈"
            "rceil" -> "⌉"
            "lvert", "rvert", "vert" -> "|"
            "lVert", "rVert", "Vert" -> "‖"
            else -> name
        }
    }

    private fun readRawBraceContent(cursor: Cursor): String {
        cursor.skipSpaces()
        if (cursor.peek() != '{') {
            return if (cursor.eof) "" else cursor.next().toString()
        }
        cursor.next()
        val start = cursor.pos
        var depth = 0
        while (!cursor.eof) {
            val c = cursor.peek()
            if (c == '{') depth++
            else if (c == '}') {
                if (depth == 0) break
                depth--
            }
            cursor.next()
        }
        val content = cursor.src.substring(start, cursor.pos)
        if (cursor.peek() == '}') cursor.next()
        return content
    }

    private fun parseEnvironment(cursor: Cursor, depth: Int): MathNode {
        val envName = readRawBraceContent(cursor).trim()
        val endTag = "\\end{$envName}"
        val endIndex = cursor.src.indexOf(endTag, cursor.pos)
        val body =
            if (endIndex >= 0) {
                val slice = cursor.src.substring(cursor.pos, endIndex)
                cursor.pos = endIndex + endTag.length
                slice
            } else {
                val slice = cursor.src.substring(cursor.pos)
                cursor.pos = cursor.src.length
                slice
            }
        val (left, right) =
            when (envName) {
                "pmatrix" -> "(" to ")"
                "bmatrix" -> "[" to "]"
                "Bmatrix" -> "{" to "}"
                "vmatrix" -> "|" to "|"
                "Vmatrix" -> "‖" to "‖"
                "cases" -> "{" to ""
                else -> "" to ""
            }
        val rawRows = splitMatrixRows(body)
        val rows =
            rawRows.mapNotNull { rawRow ->
                val trimmed = rawRow.trim()
                if (trimmed.isEmpty()) null
                else {
                    splitMatrixCells(trimmed).map { cell ->
                        val parsed = parseWithDepth(cell, depth + 1).nodes
                        when (parsed.size) {
                            0 -> MathNode.Symbol("")
                            1 -> parsed[0]
                            else -> MathNode.Group(parsed)
                        }
                    }
                }
            }
        return MathNode.Matrix(rows = rows, leftDelimiter = left, rightDelimiter = right)
    }

    private fun splitMatrixRows(body: String): List<String> {
        val rows = ArrayList<String>()
        var start = 0
        var i = 0
        var braceDepth = 0
        while (i < body.length) {
            when (body[i]) {
                '{' -> braceDepth++
                '}' -> if (braceDepth > 0) braceDepth--
                '\\' -> {
                    if (braceDepth == 0 && i + 1 < body.length && body[i + 1] == '\\') {
                        rows.add(body.substring(start, i))
                        i += 2
                        // Optional spacing argument like \\[4pt]
                        if (i < body.length && body[i] == '[') {
                            val close = body.indexOf(']', i)
                            if (close >= 0) i = close + 1
                        }
                        start = i
                        continue
                    }
                }
            }
            i++
        }
        if (start <= body.length) rows.add(body.substring(start))
        return rows
    }

    private fun splitMatrixCells(row: String): List<String> {
        val cells = ArrayList<String>()
        var start = 0
        var i = 0
        var braceDepth = 0
        while (i < row.length) {
            val c = row[i]
            if (c == '\\' && i + 1 < row.length) {
                i += 2
                continue
            }
            if (c == '{') braceDepth++
            else if (c == '}' && braceDepth > 0) braceDepth--
            else if (c == '&' && braceDepth == 0) {
                cells.add(row.substring(start, i))
                start = i + 1
            }
            i++
        }
        cells.add(row.substring(start))
        return cells
    }

    private fun toBlackboardBold(text: String): String =
        buildString {
            for (ch in text) {
                append(
                    when (ch) {
                        'R' -> "ℝ"
                        'N' -> "ℕ"
                        'Z' -> "ℤ"
                        'Q' -> "ℚ"
                        'C' -> "ℂ"
                        'P' -> "ℙ"
                        'E' -> "𝔼"
                        else -> ch.toString()
                    }
                )
            }
        }
}

private val SUPERSCRIPT_MAP: Map<Char, Char> =
    mapOf(
        '0' to '⁰',
        '1' to '¹',
        '2' to '²',
        '3' to '³',
        '4' to '⁴',
        '5' to '⁵',
        '6' to '⁶',
        '7' to '⁷',
        '8' to '⁸',
        '9' to '⁹',
        '+' to '⁺',
        '-' to '⁻',
        '−' to '⁻',
        '=' to '⁼',
        '(' to '⁽',
        ')' to '⁾',
        'n' to 'ⁿ',
        'i' to 'ⁱ',
    )

private val SUBSCRIPT_MAP: Map<Char, Char> =
    mapOf(
        '0' to '₀',
        '1' to '₁',
        '2' to '₂',
        '3' to '₃',
        '4' to '₄',
        '5' to '₅',
        '6' to '₆',
        '7' to '₇',
        '8' to '₈',
        '9' to '₉',
        '+' to '₊',
        '-' to '₋',
        '−' to '₋',
        '=' to '₌',
        '(' to '₍',
        ')' to '₎',
        'a' to 'ₐ',
        'e' to 'ₑ',
        'i' to 'ᵢ',
        'j' to 'ⱼ',
        'k' to 'ₖ',
        'n' to 'ₙ',
        'o' to 'ₒ',
        'r' to 'ᵣ',
        't' to 'ₜ',
        'u' to 'ᵤ',
        'v' to 'ᵥ',
        'x' to 'ₓ',
    )

private fun toUnicodeScriptOrNull(text: String, table: Map<Char, Char>): String? {
    if (text.isEmpty()) return ""
    val sb = StringBuilder(text.length)
    for (ch in text) {
        if (ch == ' ') continue
        val mapped = table[ch] ?: return null
        sb.append(mapped)
    }
    return sb.toString()
}

internal fun appendMathNodes(nodes: List<MathNode>, out: StringBuilder, unicodeScripts: Boolean) {
    for (node in nodes) {
        appendMathNode(node, out, unicodeScripts)
    }
}

internal fun appendMathNode(node: MathNode, out: StringBuilder, unicodeScripts: Boolean) {
    when (node) {
        is MathNode.Symbol -> out.append(node.text)
        is MathNode.Operator -> out.append(' ').append(node.text).append(' ')
        is MathNode.Group -> appendMathNodes(node.children, out, unicodeScripts)
        is MathNode.Text -> out.append(node.text)
        is MathNode.Script -> {
            appendMathNode(node.base, out, unicodeScripts)
            if (node.subscript != null) {
                val subText = buildString { appendMathNode(node.subscript, this, unicodeScripts) }
                val mapped = if (unicodeScripts) toUnicodeScriptOrNull(subText, SUBSCRIPT_MAP) else null
                if (mapped != null) out.append(mapped) else out.append("_(").append(subText).append(')')
            }
            if (node.superscript != null) {
                val supText = buildString { appendMathNode(node.superscript, this, unicodeScripts) }
                val mapped = if (unicodeScripts) toUnicodeScriptOrNull(supText, SUPERSCRIPT_MAP) else null
                if (mapped != null) out.append(mapped) else out.append("^(").append(supText).append(')')
            }
        }
        is MathNode.Fraction -> {
            val num = buildString { appendMathNode(node.numerator, this, unicodeScripts) }
            val den = buildString { appendMathNode(node.denominator, this, unicodeScripts) }
            val wrapNum = num.length > 1 && !num.all { it.isLetterOrDigit() }
            val wrapDen = den.length > 1 && !den.all { it.isLetterOrDigit() }
            if (wrapNum) out.append('(').append(num).append(')') else out.append(num)
            out.append('/')
            if (wrapDen) out.append('(').append(den).append(')') else out.append(den)
        }
        is MathNode.Sqrt -> {
            if (node.index != null) {
                val idx = buildString { appendMathNode(node.index, this, unicodeScripts) }
                val sup = if (unicodeScripts) toUnicodeScriptOrNull(idx, SUPERSCRIPT_MAP) else null
                if (sup != null) out.append(sup) else out.append(idx)
            }
            out.append("√(")
            appendMathNode(node.radicand, out, unicodeScripts)
            out.append(')')
        }
        is MathNode.BigOperator -> {
            out.append(node.symbol)
            if (node.lower != null) {
                val lower = buildString { appendMathNode(node.lower, this, unicodeScripts) }
                val mapped = if (unicodeScripts) toUnicodeScriptOrNull(lower, SUBSCRIPT_MAP) else null
                if (mapped != null) out.append(mapped) else out.append('_').append(lower)
            }
            if (node.upper != null) {
                val upper = buildString { appendMathNode(node.upper, this, unicodeScripts) }
                val mapped = if (unicodeScripts) toUnicodeScriptOrNull(upper, SUPERSCRIPT_MAP) else null
                if (mapped != null) out.append(mapped) else out.append('^').append(upper)
            }
        }
        is MathNode.Matrix -> {
            out.append(node.leftDelimiter.ifEmpty { "[" })
            node.rows.forEachIndexed { rIdx, row ->
                if (rIdx > 0) out.append("; ")
                row.forEachIndexed { cIdx, cell ->
                    if (cIdx > 0) out.append(", ")
                    appendMathNode(cell, out, unicodeScripts)
                }
            }
            out.append(node.rightDelimiter.ifEmpty { "]" })
        }
        is MathNode.Delimited -> {
            out.append(node.left)
            appendMathNode(node.body, out, unicodeScripts)
            out.append(node.right)
        }
        is MathNode.Accent -> {
            appendMathNode(node.body, out, unicodeScripts)
            out.append(accentMark(node.kind))
        }
    }
}

/** The combining mark an [MathNode.Accent] of [kind] puts over its body, or `""` if none. */
internal fun accentMark(kind: String): String =
    when (kind) {
        "hat", "widehat" -> "\u0302"
        "bar", "overline" -> "\u0304"
        "vec" -> "\u20D7"
        "tilde", "widetilde" -> "\u0303"
        "dot" -> "\u0307"
        "ddot" -> "\u0308"
        else -> ""
    }
