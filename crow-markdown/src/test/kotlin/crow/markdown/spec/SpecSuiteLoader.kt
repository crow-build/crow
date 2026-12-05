package crow.markdown.spec

/** Single conformance test case loaded from CommonMark or GFM spec JSON. */
internal data class SpecExample(
    val example: Int,
    val section: String,
    val markdown: String,
    val html: String,
    val startLine: Int,
    val endLine: Int,
    val extensions: List<String> = emptyList(),
)

/**
 * Minimal zero-dependency JSON loader for `commonmark-0.31.2.json` and `gfm-extensions.json` so
 * `CommonMarkSpecTest` runs purely on the JVM without Robolectric or external JSON dependencies.
 */
internal object SpecSuiteLoader {
    fun loadCommonMark(): List<SpecExample> = loadResource("/spec/commonmark-0.31.2.json")

    fun loadGfmExtensions(): List<SpecExample> = loadResource("/spec/gfm-extensions.json")

    private fun loadResource(resourcePath: String): List<SpecExample> {
        val stream =
            SpecSuiteLoader::class.java.getResourceAsStream(resourcePath)
                ?: error("Missing spec test resource: $resourcePath")
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val parsed = MiniJsonParser(text).parseValue()
        @Suppress("UNCHECKED_CAST")
        val array = parsed as List<Map<String, Any?>>
        return array.map { obj ->
            @Suppress("UNCHECKED_CAST")
            val exts = (obj["extensions"] as? List<String>).orEmpty()
            SpecExample(
                example = (obj["example"] as Number).toInt(),
                section = obj["section"] as String,
                markdown = obj["markdown"] as String,
                html = obj["html"] as String,
                startLine = (obj["start_line"] as Number).toInt(),
                endLine = (obj["end_line"] as Number).toInt(),
                extensions = exts,
            )
        }
    }

    private class MiniJsonParser(private val s: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWs()
            if (pos >= s.length) error("Unexpected EOF in JSON")
            return when (val c = s[pos]) {
                '[' -> parseArray()
                '{' -> parseObject()
                '"' -> parseString()
                't' -> {
                    expect("true")
                    true
                }
                'f' -> {
                    expect("false")
                    false
                }
                'n' -> {
                    expect("null")
                    null
                }
                '-', in '0'..'9' -> parseNumber()
                else -> error("Unexpected char '$c' at $pos")
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            skipWs()
            val out = ArrayList<Any?>()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return out
            }
            while (true) {
                out.add(parseValue())
                skipWs()
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return out
                    }
                    else -> error("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            skipWs()
            val out = LinkedHashMap<String, Any?>()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return out
            }
            while (true) {
                skipWs()
                val key = parseString()
                skipWs()
                if (s[pos] != ':') error("Expected ':' at $pos")
                pos++
                out[key] = parseValue()
                skipWs()
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return out
                    }
                    else -> error("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseString(): String {
            if (s[pos] != '"') error("Expected '\"' at $pos")
            pos++
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        val esc = s[pos++]
                        when (esc) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hex = s.substring(pos, pos + 4)
                                pos += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> error("Invalid escape '\\$esc' at $pos")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            error("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (s[pos] == '-') pos++
            while (pos < s.length && s[pos].isDigit()) pos++
            var isFloat = false
            if (pos < s.length && s[pos] == '.') {
                isFloat = true
                pos++
                while (pos < s.length && s[pos].isDigit()) pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                while (pos < s.length && s[pos].isDigit()) pos++
            }
            val raw = s.substring(start, pos)
            return if (isFloat) raw.toDouble() else raw.toLong()
        }

        private fun expect(lit: String) {
            if (!s.regionMatches(pos, lit, 0, lit.length)) error("Expected '$lit' at $pos")
            pos += lit.length
        }

        private fun skipWs() {
            while (pos < s.length && (s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\n' || s[pos] == '\r')) {
                pos++
            }
        }
    }
}
