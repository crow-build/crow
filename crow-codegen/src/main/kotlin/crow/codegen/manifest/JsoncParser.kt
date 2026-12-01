package crow.codegen.manifest

/**
 * Zero-dependency strict JSONC parser supporting RFC-8259 JSON plus `//` line comments, `/* ... */`
 * block comments, trailing commas in objects/arrays, and exact `file:line:column` diagnostics
 * (`BUILD.md §3.2`).
 */
public object JsoncParser {
    /** Parses [source] into a [ConfigNode], throwing [ManifestParseException] on syntax errors. */
    public fun parse(source: String, fileName: String = "crow.jsonc"): ConfigNode {
        val reader = Reader(source, fileName)
        val node = reader.parseValue()
        reader.skipTrivia()
        if (!reader.isEof()) {
            throw reader.error("Unexpected trailing content '${reader.peek()}'")
        }
        return node
    }

    /** Parses [source] requiring a root JSON object. */
    public fun parseObject(source: String, fileName: String = "crow.jsonc"): ConfigNode.ObjectNode {
        val node = parse(source, fileName)
        return node as? ConfigNode.ObjectNode
            ?: throw ManifestParseException("Expected top-level JSON object", node.span)
    }

    /** Deepest object/array nesting accepted; real manifests and RPC messages use under 10. */
    private const val MAX_DEPTH = 256

    private class Reader(
        private val src: String,
        private val file: String,
    ) {
        private var pos = 0
        private var line = 1
        private var col = 1

        fun isEof(): Boolean = pos >= src.length

        fun peek(offset: Int = 0): Char =
            if (pos + offset < src.length) src[pos + offset] else '\u0000'

        fun span(): SourceSpan = SourceSpan(file, line, col)

        fun error(msg: String, at: SourceSpan = span()): ManifestParseException =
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

        fun skipTrivia() {
            while (!isEof()) {
                val ch = peek()
                when {
                    ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' -> advance()
                    ch == '/' && peek(1) == '/' -> {
                        advance()
                        advance()
                        while (!isEof() && peek() != '\n') advance()
                    }
                    ch == '/' && peek(1) == '*' -> {
                        val start = span()
                        advance()
                        advance()
                        var closed = false
                        while (!isEof()) {
                            if (peek() == '*' && peek(1) == '/') {
                                advance()
                                advance()
                                closed = true
                                break
                            }
                            advance()
                        }
                        if (!closed) throw error("Unterminated block comment", start)
                    }
                    else -> return
                }
            }
        }

        private var depth = 0

        /**
         * Runs [parse] one container deeper. The parser recurses per object or array, so without a
         * bound a few KB of `[[[[` from an editor or agent message overflows the stack.
         */
        private inline fun <T> nested(parse: () -> T): T {
            if (++depth > MAX_DEPTH) throw error("Nesting deeper than $MAX_DEPTH levels")
            try {
                return parse()
            } finally {
                depth--
            }
        }

        fun parseValue(): ConfigNode {
            skipTrivia()
            if (isEof()) throw error("Unexpected end of input")
            return when (val ch = peek()) {
                '{' -> nested { parseObject() }
                '[' -> nested { parseArray() }
                '"' -> parseStringNode()
                't' -> parseKeyword("true", ConfigNode.BoolNode(true, span()))
                'f' -> parseKeyword("false", ConfigNode.BoolNode(false, span()))
                'n' -> parseKeyword("null", ConfigNode.NullNode(span()))
                '-',
                in '0'..'9' -> parseNumber()
                else -> throw error("Unexpected character '$ch'")
            }
        }

        private fun parseObject(): ConfigNode.ObjectNode {
            val start = span()
            advance() // '{'
            val map = LinkedHashMap<String, ConfigNode>()
            skipTrivia()
            if (peek() == '}') {
                advance()
                return ConfigNode.ObjectNode(map, start)
            }
            while (true) {
                skipTrivia()
                if (peek() == '}') {
                    // Trailing comma allowed in JSONC.
                    advance()
                    return ConfigNode.ObjectNode(map, start)
                }
                if (peek() != '"') throw error("Expected string property name in object")
                val keySpan = span()
                val key = parseStringRaw()
                if (key in map) throw error("Duplicate key '$key'", keySpan)
                skipTrivia()
                if (peek() != ':') throw error("Expected ':' after property '$key'")
                advance()
                val value = parseValue()
                map[key] = value
                skipTrivia()
                when (peek()) {
                    ',' -> advance()
                    '}' -> {
                        advance()
                        return ConfigNode.ObjectNode(map, start)
                    }
                    else -> throw error("Expected ',' or '}' after property '$key'")
                }
            }
        }

        private fun parseArray(): ConfigNode.ArrayNode {
            val start = span()
            advance() // '['
            val list = ArrayList<ConfigNode>()
            skipTrivia()
            if (peek() == ']') {
                advance()
                return ConfigNode.ArrayNode(list, start)
            }
            while (true) {
                skipTrivia()
                if (peek() == ']') {
                    // Trailing comma allowed in JSONC.
                    advance()
                    return ConfigNode.ArrayNode(list, start)
                }
                list.add(parseValue())
                skipTrivia()
                when (peek()) {
                    ',' -> advance()
                    ']' -> {
                        advance()
                        return ConfigNode.ArrayNode(list, start)
                    }
                    else -> throw error("Expected ',' or ']' in array")
                }
            }
        }

        private fun parseStringNode(): ConfigNode.StringNode {
            val start = span()
            return ConfigNode.StringNode(parseStringRaw(), start)
        }

        private fun parseStringRaw(): String {
            val start = span()
            advance() // '"'
            val sb = StringBuilder()
            while (!isEof()) {
                val ch = advance()
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (isEof()) throw error("Unterminated escape sequence", start)
                        when (val esc = advance()) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hexStart = span()
                                val hex = StringBuilder(4)
                                repeat(4) {
                                    if (isEof()) throw error("Incomplete unicode escape", hexStart)
                                    hex.append(advance())
                                }
                                val code =
                                    hex.toString().toIntOrNull(16)
                                        ?: throw error("Invalid unicode escape '\\u$hex'", hexStart)
                                sb.append(code.toChar())
                            }
                            else -> throw error("Invalid escape sequence '\\$esc'")
                        }
                    }
                    else -> {
                        if (ch.code < 0x20) throw error("Unescaped control character in string")
                        sb.append(ch)
                    }
                }
            }
            throw error("Unterminated string literal", start)
        }

        private fun parseNumber(): ConfigNode {
            val start = span()
            val startPos = pos
            if (peek() == '-') advance()
            if (isEof() || !peek().isDigit()) throw error("Invalid number literal", start)
            if (peek() == '0') {
                advance()
            } else {
                while (!isEof() && peek().isDigit()) advance()
            }
            var isFloat = false
            if (peek() == '.') {
                isFloat = true
                advance()
                if (isEof() || !peek().isDigit())
                    throw error("Expected digit after decimal point", start)
                while (!isEof() && peek().isDigit()) advance()
            }
            if (peek() == 'e' || peek() == 'E') {
                isFloat = true
                advance()
                if (peek() == '+' || peek() == '-') advance()
                if (isEof() || !peek().isDigit()) throw error("Expected digit in exponent", start)
                while (!isEof() && peek().isDigit()) advance()
            }
            val raw = src.substring(startPos, pos)
            return if (isFloat) {
                // `1e400` parses to Infinity, which JSON can't represent when written back out.
                val d =
                    raw.toDoubleOrNull()?.takeIf { it.isFinite() }
                        ?: throw error("Invalid floating-point number '$raw'", start)
                ConfigNode.DoubleNode(d, start)
            } else {
                val l = raw.toLongOrNull() ?: throw error("Invalid integer '$raw'", start)
                ConfigNode.IntNode(l, start)
            }
        }

        private fun parseKeyword(lit: String, node: ConfigNode): ConfigNode {
            val start = span()
            for (expected in lit) {
                if (isEof() || advance() != expected) {
                    throw error("Expected '$lit'", start)
                }
            }
            return node
        }
    }
}
