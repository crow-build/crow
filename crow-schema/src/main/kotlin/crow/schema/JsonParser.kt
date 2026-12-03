package crow.schema

import java.math.BigDecimal

/**
 * An immutable, reflection-free representation of an RFC 8259 JSON value.
 *
 * Produced by [JsonParser.parse] from untrusted JSON text, or constructed directly in code and
 * validated against any [Schema] via [Schema.safeParseJson].
 */
public sealed interface JsonValue {
    /** JSON `null`. */
    public data object Null : JsonValue {
        override fun toJsonString(): String = "null"
    }

    /** JSON boolean (`true` or `false`). */
    public data class Bool(public val value: Boolean) : JsonValue {
        override fun toJsonString(): String = if (value) "true" else "false"
    }

    /**
     * JSON number preserving its exact RFC 8259 source lexeme [raw] (for example `"42"`, `"1e5"`,
     * `"-3.14"`).
     *
     * Preserving the raw lexeme avoids IEEE-754 precision loss for 64-bit [Long] values larger than
     * 2^53 and distinguishes exact integers from fractional numbers during schema validation.
     */
    public data class Number(public val raw: String) : JsonValue {
        init {
            require(isValidJsonNumber(raw)) { "Invalid JSON number literal: '$raw'" }
        }

        /**
         * Returns this number as an exact 32-bit [Int], or `null` if it has a non-zero fractional
         * part or falls outside [Int.MIN_VALUE]..[Int.MAX_VALUE].
         */
        public fun asIntOrNull(): Int? {
            val l = asLongOrNull() ?: return null
            return if (l in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) l.toInt() else null
        }

        /**
         * Returns this number as an exact 64-bit [Long], or `null` if it has a non-zero fractional
         * part or falls outside [Long.MIN_VALUE]..[Long.MAX_VALUE].
         */
        public fun asLongOrNull(): Long? {
            if (raw.indexOf('.') < 0 && raw.indexOf('e') < 0 && raw.indexOf('E') < 0) {
                return if (raw == "-0") 0L else raw.toLongOrNull()
            }
            val bd =
                try {
                    BigDecimal(raw)
                } catch (_: NumberFormatException) {
                    return null
                }
            if (bd.signum() == 0) return 0L
            val stripped = bd.stripTrailingZeros()
            if (stripped.scale() > 0) return null
            val integerDigits = stripped.precision().toLong() - stripped.scale().toLong()
            if (integerDigits > 19L) return null
            return try {
                stripped.longValueExact()
            } catch (_: ArithmeticException) {
                null
            }
        }

        /**
         * Returns `true` when this number represents a mathematical integer (even if written in
         * scientific notation like `1e3` or with a zero fraction like `10.0`), regardless of
         * whether it fits in 32- or 64-bit integer ranges.
         */
        internal fun isExactInteger(): Boolean {
            if (raw.indexOf('.') < 0 && raw.indexOf('e') < 0 && raw.indexOf('E') < 0) return true
            val bd =
                try {
                    BigDecimal(raw)
                } catch (_: NumberFormatException) {
                    return false
                }
            if (bd.signum() == 0) return true
            return bd.stripTrailingZeros().scale() <= 0
        }

        /**
         * Returns this number as a finite [Double], or `null` if the value overflows IEEE-754
         * double range to infinity.
         */
        public fun asDoubleOrNull(): Double? {
            val d = raw.toDoubleOrNull() ?: return null
            return if (d.isFinite()) d else null
        }

        override fun toJsonString(): String = raw

        public companion object {
            /** Creates a [Number] from an [Int]. */
            public fun of(value: Int): Number = Number(value.toString())

            /** Creates a [Number] from a [Long]. */
            public fun of(value: Long): Number = Number(value.toString())

            /**
             * Creates a [Number] from a finite [Double].
             *
             * @throws IllegalArgumentException if [value] is `NaN` or infinite.
             */
            public fun of(value: Double): Number {
                require(value.isFinite()) { "JSON numbers must be finite (got $value)" }
                val text = if (value == 0.0) "0" else value.toString()
                return Number(text)
            }
        }
    }

    /** Unescaped JSON string. */
    public data class Str(public val value: String) : JsonValue {
        override fun toJsonString(): String = escapeJsonString(value)
    }

    /** Ordered JSON array. */
    public data class Arr(public val elements: List<JsonValue>) : JsonValue {
        override fun toJsonString(): String = buildString {
            append('[')
            for ((i, el) in elements.withIndex()) {
                if (i > 0) append(',')
                append(el.toJsonString())
            }
            append(']')
        }
    }

    /** JSON object preserving member insertion order. */
    public data class Obj(public val fields: Map<String, JsonValue>) : JsonValue {
        /** Returns the member value for [key], or `null` if absent. */
        public operator fun get(key: String): JsonValue? = fields[key]

        override fun toJsonString(): String = buildString {
            append('{')
            var first = true
            for ((k, v) in fields) {
                if (!first) append(',')
                first = false
                append(escapeJsonString(k))
                append(':')
                append(v.toJsonString())
            }
            append('}')
        }
    }

    /** Serializes this JSON value into compact RFC 8259 JSON text. */
    public fun toJsonString(): String
}

/**
 * Configuration for parsing untrusted JSON text and validating it against a [Schema].
 *
 * @property maxDepth Maximum permitted nesting depth for JSON objects and arrays (`>= 1`). Protects
 *   against adversarial deeply nested payloads.
 * @property allowUnknownFields When `false` (default), object schemas reject unrecognized keys with
 *   an actionable error listing allowed fields. When `true`, extra keys are ignored.
 * @property allowDuplicateKeys When `false` (default), duplicate member names in the same JSON
 *   object are rejected to eliminate ambiguity in untrusted payloads. When `true`, later keys
 *   overwrite earlier ones.
 */
public data class JsonParseOptions(
    public val maxDepth: Int = DEFAULT_MAX_DEPTH,
    public val allowUnknownFields: Boolean = false,
    public val allowDuplicateKeys: Boolean = false,
) {
    init {
        require(maxDepth >= 1) { "maxDepth must be >= 1 (got $maxDepth)" }
    }

    public companion object {
        /** Default maximum nesting depth for untrusted JSON payloads. */
        public const val DEFAULT_MAX_DEPTH: Int = 64
    }
}

/**
 * Dependency-free, RFC 8259 compliant JSON parser designed for untrusted input (LLM tool calls,
 * generative UI specs, external payloads).
 *
 * Uses an explicit heap stack so adversarial nesting depth never triggers a `StackOverflowError`,
 * and returns structured [ParseResult.Failure] errors with 1-based line and column numbers instead
 * of throwing exceptions.
 */
public object JsonParser {
    /**
     * Parses [json] text into a [JsonValue].
     *
     * Never throws on malformed or adversarial input; syntax errors, unpaired Unicode surrogates,
     * duplicate keys (unless allowed), and nesting-depth violations return [ParseResult.Failure].
     */
    public fun parse(
        json: String,
        options: JsonParseOptions = JsonParseOptions(),
    ): ParseResult<JsonValue> = IterativeJsonParser(json, options).parse()
}

private sealed class ContainerFrame(val pathSegment: String?) {
    class ArrFrame(
        val elements: ArrayList<JsonValue> = ArrayList(),
        pathSegment: String? = null,
    ) : ContainerFrame(pathSegment)

    class ObjFrame(
        val fields: LinkedHashMap<String, JsonValue> = LinkedHashMap(),
        var pendingKey: String = "",
        var pendingKeyLine: Int = 1,
        var pendingKeyCol: Int = 1,
        pathSegment: String? = null,
    ) : ContainerFrame(pathSegment)
}

private class IterativeJsonParser(
    private val input: String,
    private val options: JsonParseOptions,
) {
    private val len = input.length
    private var pos = 0
    private var line = 1
    private var col = 1

    fun parse(): ParseResult<JsonValue> {
        val stack = ArrayList<ContainerFrame>()
        skipWhitespace()
        if (pos >= len) {
            return syntaxError("Unexpected end of JSON input")
        }

        while (true) {
            val ch = input[pos]
            val value: JsonValue? =
                when (ch) {
                    '{' -> {
                        if (stack.size + 1 > options.maxDepth) {
                            return depthError()
                        }
                        advance()
                        skipWhitespace()
                        if (pos < len && input[pos] == '}') {
                            advance()
                            JsonValue.Obj(emptyMap())
                        } else {
                            val keyLine = line
                            val keyCol = col
                            val key = parseStringOrError(expectingKey = true) ?: return failOrDefault()
                            skipWhitespace()
                            if (pos >= len || input[pos] != ':') {
                                return syntaxError("Expected ':' after object key '$key'")
                            }
                            advance()
                            skipWhitespace()
                            if (pos >= len) {
                                return syntaxError("Unexpected end of JSON input after ':' for key '$key'")
                            }
                            val frame =
                                ContainerFrame.ObjFrame(
                                    pendingKey = key,
                                    pendingKeyLine = keyLine,
                                    pendingKeyCol = keyCol,
                                    pathSegment = currentChildSegment(stack),
                                )
                            stack.add(frame)
                            null
                        }
                    }
                    '[' -> {
                        if (stack.size + 1 > options.maxDepth) {
                            return depthError()
                        }
                        advance()
                        skipWhitespace()
                        if (pos < len && input[pos] == ']') {
                            advance()
                            JsonValue.Arr(emptyList())
                        } else {
                            if (pos >= len) {
                                return syntaxError("Unexpected end of JSON input inside array")
                            }
                            stack.add(ContainerFrame.ArrFrame(pathSegment = currentChildSegment(stack)))
                            null
                        }
                    }
                    '"' -> {
                        val s = parseStringOrError(expectingKey = false) ?: return failOrDefault()
                        JsonValue.Str(s)
                    }
                    't' -> parseLiteral("true", JsonValue.Bool(true)) ?: return failOrDefault()
                    'f' -> parseLiteral("false", JsonValue.Bool(false)) ?: return failOrDefault()
                    'n' -> parseLiteral("null", JsonValue.Null) ?: return failOrDefault()
                    '-',
                    in '0'..'9' -> parseNumber() ?: return failOrDefault()
                    else -> {
                        return syntaxError(
                            "Unexpected character ${describeChar(ch)}, expected a JSON value"
                        )
                    }
                }

            if (value == null) continue

            // Attach completed value to enclosing container(s), popping finished frames.
            var completed: JsonValue = value
            while (stack.isNotEmpty()) {
                when (val top = stack.last()) {
                    is ContainerFrame.ArrFrame -> {
                        top.elements.add(completed)
                        skipWhitespace()
                        if (pos >= len) {
                            return syntaxError("Unterminated JSON array; expected ',' or ']'")
                        }
                        when (input[pos]) {
                            ',' -> {
                                advance()
                                skipWhitespace()
                                if (pos >= len) {
                                    return syntaxError("Unexpected end of JSON input after ',' in array")
                                }
                                if (input[pos] == ']') {
                                    return syntaxError("Trailing comma is not allowed in JSON array")
                                }
                                break
                            }
                            ']' -> {
                                advance()
                                stack.removeAt(stack.lastIndex)
                                completed = JsonValue.Arr(top.elements)
                            }
                            else -> {
                                return syntaxError(
                                    "Expected ',' or ']' in array, got ${describeChar(input[pos])}"
                                )
                            }
                        }
                    }
                    is ContainerFrame.ObjFrame -> {
                        if (!options.allowDuplicateKeys && top.pendingKey in top.fields) {
                            return ParseResult.Failure(
                                listOf(
                                    ValidationIssue(
                                        path = buildPath(stack) + top.pendingKey,
                                        code = "duplicate_key",
                                        message =
                                            "Duplicate object key '${top.pendingKey}' at line ${top.pendingKeyLine}, column ${top.pendingKeyCol}",
                                    )
                                )
                            )
                        }
                        top.fields[top.pendingKey] = completed
                        skipWhitespace()
                        if (pos >= len) {
                            return syntaxError("Unterminated JSON object; expected ',' or '}'")
                        }
                        when (input[pos]) {
                            ',' -> {
                                advance()
                                skipWhitespace()
                                if (pos >= len) {
                                    return syntaxError("Unexpected end of JSON input after ',' in object")
                                }
                                if (input[pos] == '}') {
                                    return syntaxError("Trailing comma is not allowed in JSON object")
                                }
                                top.pendingKeyLine = line
                                top.pendingKeyCol = col
                                val nextKey = parseStringOrError(expectingKey = true) ?: return failOrDefault()
                                top.pendingKey = nextKey
                                skipWhitespace()
                                if (pos >= len || input[pos] != ':') {
                                    return syntaxError("Expected ':' after object key '$nextKey'")
                                }
                                advance()
                                skipWhitespace()
                                if (pos >= len) {
                                    return syntaxError(
                                        "Unexpected end of JSON input after ':' for key '$nextKey'"
                                    )
                                }
                                break
                            }
                            '}' -> {
                                advance()
                                stack.removeAt(stack.lastIndex)
                                completed = JsonValue.Obj(top.fields)
                            }
                            else -> {
                                return syntaxError(
                                    "Expected ',' or '}' in object, got ${describeChar(input[pos])}"
                                )
                            }
                        }
                    }
                }
            }

            if (stack.isEmpty()) {
                skipWhitespace()
                if (pos < len) {
                    return syntaxError("Unexpected trailing token ${describeChar(input[pos])}")
                }
                return ParseResult.Success(completed)
            }
        }
    }

    private var lastError: ParseResult.Failure? = null

    private fun failOrDefault(): ParseResult.Failure = lastError ?: syntaxError("Invalid JSON")

    private fun currentChildSegment(stack: List<ContainerFrame>): String? {
        if (stack.isEmpty()) return null
        return when (val parent = stack.last()) {
            is ContainerFrame.ArrFrame -> "[${parent.elements.size}]"
            is ContainerFrame.ObjFrame -> parent.pendingKey
        }
    }

    private fun buildPath(stack: List<ContainerFrame>): List<String> {
        val out = ArrayList<String>(stack.size)
        for (frame in stack) {
            val seg = frame.pathSegment
            if (seg != null) out.add(seg)
        }
        return out
    }

    private fun parseLiteral(expected: String, result: JsonValue): JsonValue? {
        val startLine = line
        val startCol = col
        for (i in expected.indices) {
            if (pos >= len || input[pos] != expected[i]) {
                lastError =
                    syntaxErrorAt(
                        startLine,
                        startCol,
                        "Invalid literal; expected '$expected'",
                    )
                return null
            }
            advance()
        }
        return result
    }

    private fun parseStringOrError(expectingKey: Boolean): String? {
        if (pos >= len || input[pos] != '"') {
            val what = if (expectingKey) "object key string starting with '\"'" else "string starting with '\"'"
            val got = if (pos >= len) "end of input" else describeChar(input[pos])
            lastError = syntaxError("Expected $what, got $got")
            return null
        }
        val openLine = line
        val openCol = col
        advance() // opening '"'

        val sb = StringBuilder()
        while (pos < len) {
            val c = input[pos]
            when {
                c == '"' -> {
                    advance()
                    return sb.toString()
                }
                c == '\\' -> {
                    val escLine = line
                    val escCol = col
                    advance()
                    if (pos >= len) {
                        lastError =
                            syntaxErrorAt(
                                escLine,
                                escCol,
                                "Unterminated escape sequence in string",
                            )
                        return null
                    }
                    when (val esc = input[pos]) {
                        '"' -> {
                            sb.append('"')
                            advance()
                        }
                        '\\' -> {
                            sb.append('\\')
                            advance()
                        }
                        '/' -> {
                            sb.append('/')
                            advance()
                        }
                        'b' -> {
                            sb.append('\b')
                            advance()
                        }
                        'f' -> {
                            sb.append('\u000C')
                            advance()
                        }
                        'n' -> {
                            sb.append('\n')
                            advance()
                        }
                        'r' -> {
                            sb.append('\r')
                            advance()
                        }
                        't' -> {
                            sb.append('\t')
                            advance()
                        }
                        'u' -> {
                            advance()
                            val unit = parseHex4(escLine, escCol) ?: return null
                            if (unit in 0xD800..0xDBFF) {
                                // High surrogate must be followed by a \uXXXX low surrogate.
                                if (pos + 1 >= len || input[pos] != '\\' || input[pos + 1] != 'u') {
                                    lastError =
                                        syntaxErrorAt(
                                            escLine,
                                            escCol,
                                            "Invalid Unicode escape: unpaired high surrogate",
                                        )
                                    return null
                                }
                                advance() // '\'
                                advance() // 'u'
                                val low = parseHex4(escLine, escCol) ?: return null
                                if (low !in 0xDC00..0xDFFF) {
                                    lastError =
                                        syntaxErrorAt(
                                            escLine,
                                            escCol,
                                            "Invalid Unicode escape: expected low surrogate after high surrogate",
                                        )
                                    return null
                                }
                                sb.append(unit.toChar())
                                sb.append(low.toChar())
                            } else if (unit in 0xDC00..0xDFFF) {
                                lastError =
                                    syntaxErrorAt(
                                        escLine,
                                        escCol,
                                        "Invalid Unicode escape: unpaired low surrogate",
                                    )
                                return null
                            } else {
                                sb.append(unit.toChar())
                            }
                        }
                        else -> {
                            lastError =
                                syntaxErrorAt(
                                    escLine,
                                    escCol,
                                    "Invalid escape sequence '\\$esc'",
                                )
                            return null
                        }
                    }
                }
                c.code < 0x20 -> {
                    lastError =
                        syntaxError(
                            "Unescaped control character (0x${c.code.toString(16).uppercase().padStart(2, '0')}) in string"
                        )
                    return null
                }
                else -> {
                    sb.append(c)
                    advance()
                }
            }
        }
        lastError =
            syntaxErrorAt(openLine, openCol, "Unterminated string literal")
        return null
    }

    private fun parseHex4(escLine: Int, escCol: Int): Int? {
        if (pos + 4 > len) {
            lastError =
                syntaxErrorAt(escLine, escCol, "Incomplete \\uXXXX Unicode escape sequence")
            return null
        }
        var acc = 0
        repeat(4) {
            val ch = input[pos]
            val digit = hexValue(ch)
            if (digit < 0) {
                lastError =
                    syntaxErrorAt(
                        line,
                        col,
                        "Invalid hex digit ${describeChar(ch)} in \\uXXXX Unicode escape",
                    )
                return null
            }
            acc = (acc shl 4) or digit
            advance()
        }
        return acc
    }

    private fun parseNumber(): JsonValue.Number? {
        val start = pos
        val startLine = line
        val startCol = col

        if (pos < len && input[pos] == '-') advance()
        if (pos >= len) {
            lastError = syntaxErrorAt(startLine, startCol, "Invalid number: '-' must be followed by digits")
            return null
        }
        when (val firstDigit = input[pos]) {
            '0' -> {
                advance()
                if (pos < len && input[pos] in '0'..'9') {
                    lastError = syntaxErrorAt(startLine, startCol, "Invalid number: leading zeros are not allowed")
                    return null
                }
            }
            in '1'..'9' -> {
                advance()
                while (pos < len && input[pos] in '0'..'9') advance()
            }
            else -> {
                lastError =
                    syntaxErrorAt(
                        line,
                        col,
                        "Invalid number: expected digit, got ${describeChar(firstDigit)}",
                    )
                return null
            }
        }
        if (pos < len && input[pos] == '.') {
            advance()
            if (pos >= len || input[pos] !in '0'..'9') {
                lastError = syntaxError("Invalid number: decimal point must be followed by digits")
                return null
            }
            while (pos < len && input[pos] in '0'..'9') advance()
        }
        if (pos < len && (input[pos] == 'e' || input[pos] == 'E')) {
            advance()
            if (pos < len && (input[pos] == '+' || input[pos] == '-')) advance()
            if (pos >= len || input[pos] !in '0'..'9') {
                lastError = syntaxError("Invalid number: exponent must contain at least one digit")
                return null
            }
            while (pos < len && input[pos] in '0'..'9') advance()
        }
        return JsonValue.Number(input.substring(start, pos))
    }

    private fun skipWhitespace() {
        while (pos < len) {
            when (input[pos]) {
                ' ',
                '\t',
                '\n',
                '\r' -> advance()
                else -> return
            }
        }
    }

    private fun advance() {
        val c = input[pos++]
        if (c == '\n') {
            line++
            col = 1
        } else if (c == '\r') {
            if (pos < len && input[pos] == '\n') {
                pos++
            }
            line++
            col = 1
        } else {
            col++
        }
    }

    private fun syntaxError(detail: String): ParseResult.Failure =
        syntaxErrorAt(line, col, detail)

    private fun syntaxErrorAt(errLine: Int, errCol: Int, detail: String): ParseResult.Failure =
        ParseResult.Failure(
            listOf(
                ValidationIssue(
                    code = "invalid_json",
                    message = "Invalid JSON at line $errLine, column $errCol: $detail",
                )
            )
        )

    private fun depthError(): ParseResult.Failure =
        ParseResult.Failure(
            listOf(
                ValidationIssue(
                    code = "max_depth_exceeded",
                    message =
                        "JSON nesting depth exceeded maximum of ${options.maxDepth} at line $line, column $col",
                )
            )
        )
}

private fun hexValue(ch: Char): Int =
    when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

private fun describeChar(ch: Char): String =
    when {
        ch == '\n' -> "'\\n'"
        ch == '\r' -> "'\\r'"
        ch == '\t' -> "'\\t'"
        ch.code < 0x20 -> "0x${ch.code.toString(16).uppercase().padStart(2, '0')}"
        else -> "'$ch'"
    }

internal fun escapeJsonString(value: String): String =
    buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        append("\\u")
                        append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
        }
        append('"')
    }

internal fun isValidJsonNumber(raw: String): Boolean {
    if (raw.isEmpty()) return false
    var i = 0
    val n = raw.length
    if (raw[i] == '-') {
        i++
        if (i >= n) return false
    }
    when (raw[i]) {
        '0' -> {
            i++
            if (i < n && raw[i] in '0'..'9') return false
        }
        in '1'..'9' -> {
            i++
            while (i < n && raw[i] in '0'..'9') i++
        }
        else -> return false
    }
    if (i < n && raw[i] == '.') {
        i++
        if (i >= n || raw[i] !in '0'..'9') return false
        while (i < n && raw[i] in '0'..'9') i++
    }
    if (i < n && (raw[i] == 'e' || raw[i] == 'E')) {
        i++
        if (i < n && (raw[i] == '+' || raw[i] == '-')) i++
        if (i >= n || raw[i] !in '0'..'9') return false
        while (i < n && raw[i] in '0'..'9') i++
    }
    return i == n
}

internal fun describeJsonValue(value: JsonValue): String =
    when (value) {
        JsonValue.Null -> "null"
        is JsonValue.Bool -> "boolean (${value.value})"
        is JsonValue.Number -> {
            val preview = if (value.raw.length > 32) value.raw.take(32) + "..." else value.raw
            if (value.isExactInteger()) "integer ($preview)" else "number ($preview)"
        }
        is JsonValue.Str -> {
            val escaped = escapeJsonString(value.value)
            val preview = if (escaped.length > 36) escaped.take(33) + "...\"" else escaped
            "string ($preview)"
        }
        is JsonValue.Arr -> "array (length ${value.elements.size})"
        is JsonValue.Obj -> "object"
    }
