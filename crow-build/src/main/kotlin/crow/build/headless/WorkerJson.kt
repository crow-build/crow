package crow.build.headless

/**
 * Minimal, zero-dependency JSON reader/writer shared by [HeadlessWorker] and [WorkerMain] /
 * [PreviewWorkerSuite].
 *
 * Kept dependency-free (plain JDK + Kotlin stdlib only) so the forked headless worker JVM never
 * needs `crow-codegen` or compiler jars on its classpath.
 */
internal object WorkerJson {
    fun encode(value: Any?): String = buildString { writeValue(value, this) }

    fun parseObject(text: String): Map<String, Any?> {
        val parsed = Parser(text).parseRoot()
        // Parser.parseRoot() returns Map<String, Any?> for JSON objects; verified by `as?` check.
        @Suppress("UNCHECKED_CAST")
        return parsed as? Map<String, Any?>
            ?: throw IllegalArgumentException("Expected JSON object at root")
    }

    private fun writeValue(v: Any?, sb: StringBuilder) {
        when (v) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (v) "true" else "false")
            is Int,
            is Long,
            is Short,
            is Byte -> sb.append(v.toString())
            is Double -> {
                require(v.isFinite()) { "Non-finite JSON number: $v" }
                sb.append(v.toString())
            }
            is Float -> {
                require(v.isFinite()) { "Non-finite JSON number: $v" }
                sb.append(v.toString())
            }
            is String -> writeString(v, sb)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, item) in v) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(k.toString(), sb)
                    sb.append(':')
                    writeValue(item, sb)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in v) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(item, sb)
                }
                sb.append(']')
            }
            else -> writeString(v.toString(), sb)
        }
    }

    private fun writeString(s: String, sb: StringBuilder) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else ->
                    if (ch.code < 0x20) {
                        sb.append("\\u")
                        sb.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
            }
        }
        sb.append('"')
    }

    private class Parser(private val src: String) {
        private var pos: Int = 0

        fun parseRoot(): Any? {
            skipWs()
            val v = parseValue()
            skipWs()
            if (pos != src.length) {
                throw IllegalArgumentException("Trailing content in JSON at offset $pos")
            }
            return v
        }

        private fun parseValue(): Any? {
            skipWs()
            if (pos >= src.length) throw IllegalArgumentException("Unexpected end of JSON")
            return when (val c = src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> expectLiteral("true", true)
                'f' -> expectLiteral("false", false)
                'n' -> expectLiteral("null", null)
                '-',
                in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected character '$c' at offset $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWs()
                if (peek() != '"') {
                    throw IllegalArgumentException("Expected object key string at offset $pos")
                }
                val key = parseString()
                skipWs()
                if (peek() != ':') {
                    throw IllegalArgumentException("Expected ':' after key '$key' at offset $pos")
                }
                pos++
                map[key] = parseValue()
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at offset $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list += parseValue()
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at offset $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) {
                            throw IllegalArgumentException("Unterminated escape in JSON string")
                        }
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) {
                                    throw IllegalArgumentException("Short unicode escape at $pos")
                                }
                                val hex = src.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else ->
                                throw IllegalArgumentException("Invalid escape '\\$esc' at $pos")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (peek() == '-') pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
            var isFloat = false
            if (peek() == '.') {
                isFloat = true
                pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (peek() == 'e' || peek() == 'E') {
                isFloat = true
                pos++
                if (peek() == '+' || peek() == '-') pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val raw = src.substring(start, pos)
            return if (isFloat) raw.toDouble() else raw.toLong()
        }

        private fun <T> expectLiteral(lit: String, value: T): T {
            if (!src.startsWith(lit, pos)) {
                throw IllegalArgumentException("Expected '$lit' at offset $pos")
            }
            pos += lit.length
            return value
        }

        private fun skipWs() {
            while (pos < src.length && src[pos] in " \t\r\n") pos++
        }

        private fun peek(): Char? = if (pos < src.length) src[pos] else null
    }
}
