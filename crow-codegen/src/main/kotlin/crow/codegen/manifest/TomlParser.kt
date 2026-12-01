package crow.codegen.manifest

/**
 * Zero-dependency TOML v1.0 subset parser for `crow.toml` manifests (`BUILD.md §3.2`).
 *
 * Supports tables (`[app]`, `[android]`, `[android.media]`, `[crow]`, `[dependencies]`,
 * `[repositories]`), dotted keys, quoted keys, inline tables (`{ ... }`), multi-line arrays,
 * basic/literal/multi-line strings, integers (with `_` and `0x`/`0o`/`0b`), floats, booleans, and
 * `#` comments, emitting the exact same [ConfigNode] AST as [JsoncParser].
 */
public object TomlParser {
    /**
     * Parses [source] into a root [ConfigNode.ObjectNode], throwing [ManifestParseException] on
     * errors.
     */
    public fun parse(source: String, fileName: String = "crow.toml"): ConfigNode.ObjectNode {
        val reader = Reader(source, fileName)
        return reader.parseDocument()
    }

    private class MutableTable(val span: SourceSpan) {
        val entries: LinkedHashMap<String, Any> = LinkedHashMap()
        var explicitHeader: Boolean = false
        var inline: Boolean = false

        fun toConfigNode(): ConfigNode.ObjectNode {
            val out = LinkedHashMap<String, ConfigNode>(entries.size)
            for ((k, v) in entries) {
                out[k] =
                    when (v) {
                        is MutableTable -> v.toConfigNode()
                        is ConfigNode -> v
                        else -> error("Unexpected TOML table entry: $v")
                    }
            }
            return ConfigNode.ObjectNode(out, span)
        }
    }

    private class Reader(
        private val src: String,
        private val file: String,
    ) {
        private var pos = 0
        private var line = 1
        private var col = 1

        private fun isEof(): Boolean = pos >= src.length

        private fun peek(offset: Int = 0): Char =
            if (pos + offset < src.length) src[pos + offset] else '\u0000'

        private fun span(): SourceSpan = SourceSpan(file, line, col)

        private fun error(msg: String, at: SourceSpan = span()): ManifestParseException =
            ManifestParseException(msg, at)

        private fun advance(): Char {
            val ch = src[pos++]
            if (ch == '\n') {
                line++
                col = 1
            } else {
                col++
            }
            return ch
        }

        private fun skipHorizontalWs() {
            while (!isEof() && (peek() == ' ' || peek() == '\t')) advance()
        }

        private fun skipComment() {
            if (peek() == '#') {
                while (!isEof() && peek() != '\n') advance()
            }
        }

        private fun skipWsAndNewlines() {
            while (!isEof()) {
                when (peek()) {
                    ' ',
                    '\t',
                    '\r',
                    '\n' -> advance()
                    '#' -> skipComment()
                    else -> return
                }
            }
        }

        private fun expectEndOfLine() {
            skipHorizontalWs()
            skipComment()
            if (isEof()) return
            if (peek() == '\r') advance()
            if (peek() == '\n') {
                advance()
            } else if (!isEof()) {
                throw error("Expected newline or comment, found '${peek()}'")
            }
        }

        fun parseDocument(): ConfigNode.ObjectNode {
            val root = MutableTable(SourceSpan(file, 1, 1))
            var currentTable = root

            while (true) {
                skipWsAndNewlines()
                if (isEof()) break

                if (peek() == '[') {
                    val headerSpan = span()
                    if (peek(1) == '[') {
                        throw error(
                            "Array of tables '[[...]]' is not supported in crow.toml",
                            headerSpan,
                        )
                    }
                    advance() // '['
                    skipHorizontalWs()
                    val keyPath = parseKeyPath()
                    skipHorizontalWs()
                    if (peek() != ']') throw error("Expected ']' to close table header")
                    advance()
                    expectEndOfLine()

                    currentTable = navigateTable(root, keyPath, headerSpan, markExplicit = true)
                } else {
                    val keySpan = span()
                    val keyPath = parseKeyPath()
                    skipHorizontalWs()
                    if (peek() != '=')
                        throw error("Expected '=' after key '${keyPath.joinToString(".")}'")
                    advance()
                    skipHorizontalWs()
                    val value = parseValue()
                    expectEndOfLine()
                    assignValue(currentTable, keyPath, value, keySpan)
                }
            }

            return root.toConfigNode()
        }

        private fun navigateTable(
            root: MutableTable,
            path: List<String>,
            span: SourceSpan,
            markExplicit: Boolean,
        ): MutableTable {
            var cur = root
            for ((idx, seg) in path.withIndex()) {
                val existing = cur.entries[seg]
                if (existing == null) {
                    val next = MutableTable(span)
                    cur.entries[seg] = next
                    cur = next
                } else if (existing is MutableTable) {
                    if (existing.inline) {
                        throw error("Cannot extend inline table '$seg'", span)
                    }
                    if (idx == path.lastIndex && markExplicit && existing.explicitHeader) {
                        throw error("Duplicate table header '[${path.joinToString(".")}]'", span)
                    }
                    cur = existing
                } else {
                    throw error("Key '$seg' is already defined as a scalar value", span)
                }
            }
            if (markExplicit) cur.explicitHeader = true
            return cur
        }

        private fun assignValue(
            table: MutableTable,
            path: List<String>,
            value: ConfigNode,
            span: SourceSpan,
        ) {
            val target =
                if (path.size > 1) {
                    navigateTable(table, path.dropLast(1), span, markExplicit = false)
                } else {
                    table
                }
            val leaf = path.last()
            if (leaf in target.entries) {
                throw error("Duplicate key '${path.joinToString(".")}'", span)
            }
            target.entries[leaf] = value
        }

        private fun parseKeyPath(): List<String> {
            val parts = ArrayList<String>(2)
            while (true) {
                skipHorizontalWs()
                parts.add(parseKeySegment())
                skipHorizontalWs()
                if (peek() == '.') {
                    advance()
                } else {
                    break
                }
            }
            return parts
        }

        private fun parseKeySegment(): String =
            when (peek()) {
                '"' -> parseBasicString()
                '\'' -> parseLiteralString()
                else -> {
                    val start = span()
                    val sb = StringBuilder()
                    while (!isEof() && isBareKeyChar(peek())) sb.append(advance())
                    if (sb.isEmpty()) throw error("Expected key name", start)
                    sb.toString()
                }
            }

        private fun isBareKeyChar(ch: Char): Boolean =
            ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '_' || ch == '-'

        private fun parseValue(): ConfigNode {
            skipHorizontalWs()
            if (isEof()) throw error("Expected value")
            return when (val ch = peek()) {
                '"' -> {
                    val start = span()
                    val value =
                        if (peek(1) == '"' && peek(2) == '"') parseMultiLineBasicString()
                        else parseBasicString()
                    ConfigNode.StringNode(value, start)
                }
                '\'' -> {
                    val start = span()
                    val value =
                        if (peek(1) == '\'' && peek(2) == '\'') parseMultiLineLiteralString()
                        else parseLiteralString()
                    ConfigNode.StringNode(value, start)
                }
                '[' -> parseArray()
                '{' -> parseInlineTable()
                't' -> parseBool("true", true)
                'f' -> parseBool("false", false)
                '+',
                '-',
                in '0'..'9' -> parseNumber()
                else -> throw error("Unexpected value starting with '$ch'")
            }
        }

        private fun parseArray(): ConfigNode.ArrayNode {
            val start = span()
            advance() // '['
            val list = ArrayList<ConfigNode>()
            while (true) {
                skipWsAndNewlines()
                if (peek() == ']') {
                    advance()
                    return ConfigNode.ArrayNode(list, start)
                }
                list.add(parseValue())
                skipWsAndNewlines()
                when (peek()) {
                    ',' -> advance()
                    ']' -> {
                        advance()
                        return ConfigNode.ArrayNode(list, start)
                    }
                    else -> throw error("Expected ',' or ']' in TOML array")
                }
            }
        }

        private fun parseInlineTable(): ConfigNode.ObjectNode {
            val start = span()
            advance() // '{'
            val table = MutableTable(start).apply { inline = true }
            skipHorizontalWs()
            if (peek() == '}') {
                advance()
                return table.toConfigNode()
            }
            while (true) {
                skipHorizontalWs()
                if (peek() == '}') {
                    advance()
                    return table.toConfigNode()
                }
                val keySpan = span()
                val keyPath = parseKeyPath()
                skipHorizontalWs()
                if (peek() != '=') throw error("Expected '=' in inline table")
                advance()
                skipHorizontalWs()
                val value = parseValue()
                assignValue(table, keyPath, value, keySpan)
                skipHorizontalWs()
                when (peek()) {
                    ',' -> advance()
                    '}' -> {
                        advance()
                        return table.toConfigNode()
                    }
                    else -> throw error("Expected ',' or '}' in inline table")
                }
            }
        }

        private fun parseBasicString(): String {
            val start = span()
            advance() // '"'
            val sb = StringBuilder()
            while (!isEof()) {
                val ch = advance()
                when (ch) {
                    '"' -> return sb.toString()
                    '\n',
                    '\r' -> throw error("Unterminated basic string", start)
                    '\\' -> sb.append(parseEscape(start))
                    else -> sb.append(ch)
                }
            }
            throw error("Unterminated basic string", start)
        }

        private fun parseMultiLineBasicString(): String {
            val start = span()
            advance()
            advance()
            advance() // '"""'
            if (peek() == '\r') advance()
            if (peek() == '\n') advance()
            val sb = StringBuilder()
            while (!isEof()) {
                if (peek() == '"' && peek(1) == '"' && peek(2) == '"') {
                    advance()
                    advance()
                    advance()
                    return sb.toString()
                }
                val ch = advance()
                if (ch == '\\') {
                    if (peek() == '\n' || peek() == '\r' || peek() == ' ' || peek() == '\t') {
                        while (
                            !isEof() &&
                                (peek() == ' ' ||
                                    peek() == '\t' ||
                                    peek() == '\r' ||
                                    peek() == '\n')
                        ) advance()
                    } else {
                        sb.append(parseEscape(start))
                    }
                } else {
                    sb.append(ch)
                }
            }
            throw error("Unterminated multi-line basic string", start)
        }

        private fun parseLiteralString(): String {
            val start = span()
            advance() // '\''
            val sb = StringBuilder()
            while (!isEof()) {
                val ch = advance()
                when (ch) {
                    '\'' -> return sb.toString()
                    '\n',
                    '\r' -> throw error("Unterminated literal string", start)
                    else -> sb.append(ch)
                }
            }
            throw error("Unterminated literal string", start)
        }

        private fun parseMultiLineLiteralString(): String {
            val start = span()
            advance()
            advance()
            advance() // '\'\'\''
            if (peek() == '\r') advance()
            if (peek() == '\n') advance()
            val sb = StringBuilder()
            while (!isEof()) {
                if (peek() == '\'' && peek(1) == '\'' && peek(2) == '\'') {
                    advance()
                    advance()
                    advance()
                    return sb.toString()
                }
                sb.append(advance())
            }
            throw error("Unterminated multi-line literal string", start)
        }

        private fun parseEscape(start: SourceSpan): Char {
            if (isEof()) throw error("Unterminated escape sequence", start)
            return when (val esc = advance()) {
                'b' -> '\b'
                't' -> '\t'
                'n' -> '\n'
                'f' -> '\u000C'
                'r' -> '\r'
                '"' -> '"'
                '\\' -> '\\'
                'u' -> readHexUnicode(4, start)
                'U' -> readHexUnicode(8, start)
                else -> throw error("Invalid escape '\\$esc'")
            }
        }

        private fun readHexUnicode(digits: Int, start: SourceSpan): Char {
            val hex = StringBuilder(digits)
            repeat(digits) {
                if (isEof()) throw error("Incomplete unicode escape", start)
                hex.append(advance())
            }
            val cp =
                hex.toString().toIntOrNull(16)
                    ?: throw error("Invalid unicode escape '$hex'", start)
            return cp.toChar()
        }

        private fun parseBool(lit: String, value: Boolean): ConfigNode.BoolNode {
            val start = span()
            for (c in lit) {
                if (isEof() || advance() != c) throw error("Expected '$lit'", start)
            }
            return ConfigNode.BoolNode(value, start)
        }

        private fun parseNumber(): ConfigNode {
            val start = span()
            val sb = StringBuilder()
            while (!isEof()) {
                val ch = peek()
                if (ch.isLetterOrDigit() || ch == '+' || ch == '-' || ch == '.' || ch == '_') {
                    sb.append(advance())
                } else {
                    break
                }
            }
            val raw = sb.toString()
            val clean = raw.replace("_", "")
            if (clean.startsWith("0x") || clean.startsWith("0X")) {
                val v =
                    clean.substring(2).toLongOrNull(16)
                        ?: throw error("Invalid hex int '$raw'", start)
                return ConfigNode.IntNode(v, start)
            }
            if (clean.startsWith("0o") || clean.startsWith("0O")) {
                val v =
                    clean.substring(2).toLongOrNull(8)
                        ?: throw error("Invalid octal int '$raw'", start)
                return ConfigNode.IntNode(v, start)
            }
            if (clean.startsWith("0b") || clean.startsWith("0B")) {
                val v =
                    clean.substring(2).toLongOrNull(2)
                        ?: throw error("Invalid binary int '$raw'", start)
                return ConfigNode.IntNode(v, start)
            }
            val isFloat = '.' in clean || 'e' in clean || 'E' in clean
            return if (isFloat) {
                val d = clean.toDoubleOrNull() ?: throw error("Invalid float '$raw'", start)
                ConfigNode.DoubleNode(d, start)
            } else {
                val l = clean.toLongOrNull() ?: throw error("Invalid integer '$raw'", start)
                ConfigNode.IntNode(l, start)
            }
        }
    }
}
