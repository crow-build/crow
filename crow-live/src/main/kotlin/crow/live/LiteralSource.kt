package crow.live

import org.jetbrains.kotlin.com.intellij.psi.TokenType
import org.jetbrains.kotlin.com.intellij.psi.tree.IElementType
import org.jetbrains.kotlin.lexer.KotlinLexer
import org.jetbrains.kotlin.lexer.KtTokens

/**
 * A Kotlin source file as the literals in it and everything around them, so two versions of a file
 * can be compared for "only literals changed" without compiling either.
 *
 * Offsets are the compiler's: into the text without a byte order mark and with `\n` line ends.
 * [parts] is `null` for text the lexer can't follow, such as an unclosed string.
 */
internal class LiteralSource(text: String) {
    /** One piece of the file. Whitespace and comments are left out, except for line breaks. */
    sealed interface Part {
        /** Whether a line break comes before it, which can end a statement. */
        val newLine: Boolean
    }

    /** Code that has to stay as it is. */
    data class Code(val text: String, override val newLine: Boolean) : Part

    /**
     * A literal, or the text between two `$` entries of a string template.
     *
     * @property offset Where the compiler places it.
     * @property minusOffset Where the compiler places it when it folded a `-` before it into it.
     * @property shape What an edit must keep: the token's type, or a string's quotes.
     */
    class Literal(
        val offset: Int,
        val minusOffset: Int?,
        val shape: String,
        val text: String,
        override val newLine: Boolean,
    ) : Part

    private class Token(val type: IElementType, val text: String, val offset: Int, val newLine: Boolean)

    val parts: List<Part>? = parse(tokens(text.removePrefix("\uFEFF").replace("\r\n", "\n")))

    /**
     * The literals that differ in [edited], each with its new version, or `null` when more than
     * literals changed. Empty when nothing but whitespace or comments did.
     */
    fun changesTo(edited: LiteralSource): List<Pair<Literal, Literal>>? {
        val before = parts ?: return null
        val after = edited.parts ?: return null
        if (before.size != after.size) return null
        val changes = ArrayList<Pair<Literal, Literal>>()
        for (i in before.indices) {
            val a = before[i]
            val b = after[i]
            if (a is Literal && b is Literal) {
                if (a.shape != b.shape || a.newLine != b.newLine) return null
                if (a.text != b.text) changes += a to b
            } else if (a != b) {
                return null
            }
        }
        return changes
    }

    private fun tokens(source: String): List<Token> {
        val out = ArrayList<Token>()
        val lexer = KotlinLexer()
        lexer.start(source)
        var newLine = false
        while (true) {
            val type = lexer.tokenType ?: break
            if (KtTokens.WHITE_SPACE_OR_COMMENT_BIT_SET.contains(type)) {
                if ('\n' in lexer.tokenText && out.isNotEmpty()) newLine = true
            } else {
                out += Token(type, lexer.tokenText, lexer.tokenStart, newLine)
                newLine = false
            }
            lexer.advance()
        }
        return out
    }

    private fun parse(tokens: List<Token>): List<Part>? {
        val out = ArrayList<Part>(tokens.size)
        // The strings being read, innermost last: their text runs are literals of their own only
        // when a template entry splits them.
        val open = ArrayList<OpenString>()
        for ((i, token) in tokens.withIndex()) {
            val string = open.lastOrNull()?.takeIf { !it.inEntry }
            when (token.type) {
                KtTokens.OPEN_QUOTE -> open += OpenString(token)
                KtTokens.REGULAR_STRING_PART,
                KtTokens.ESCAPE_SEQUENCE -> (string ?: return null).run += token
                KtTokens.CLOSING_QUOTE -> {
                    if (string == null) return null
                    if (string.split) {
                        flush(string, out)
                        out += Code(token.text, false)
                    } else {
                        out +=
                            Literal(
                                offset = string.quote.offset,
                                minusOffset = null,
                                shape = string.quote.text,
                                text = string.run.joinToString("") { it.text },
                                newLine = string.quote.newLine,
                            )
                    }
                    open.removeAt(open.lastIndex)
                }
                KtTokens.SHORT_TEMPLATE_ENTRY_START,
                KtTokens.LONG_TEMPLATE_ENTRY_START -> {
                    if (string == null) return null
                    if (!string.split) {
                        string.split = true
                        out += Code(string.quote.text, string.quote.newLine)
                    }
                    flush(string, out)
                    out += Code(token.text, false)
                    string.inEntry = token.type == KtTokens.LONG_TEMPLATE_ENTRY_START
                }
                KtTokens.LONG_TEMPLATE_ENTRY_END -> {
                    (open.lastOrNull() ?: return null).inEntry = false
                    out += Code(token.text, token.newLine)
                }
                KtTokens.INTEGER_LITERAL,
                KtTokens.FLOAT_LITERAL,
                KtTokens.CHARACTER_LITERAL,
                KtTokens.TRUE_KEYWORD,
                KtTokens.FALSE_KEYWORD -> {
                    val boolean =
                        token.type == KtTokens.TRUE_KEYWORD || token.type == KtTokens.FALSE_KEYWORD
                    val before = tokens.getOrNull(i - 1)?.takeIf { it.type == KtTokens.MINUS }
                    out +=
                        Literal(
                            offset = token.offset,
                            minusOffset = before?.offset,
                            shape = if (boolean) "boolean" else token.type.toString(),
                            text = token.text,
                            newLine = token.newLine,
                        )
                }
                KtTokens.DANGLING_NEWLINE,
                TokenType.BAD_CHARACTER -> return null
                else -> out += Code(token.text, token.newLine)
            }
        }
        return out.takeIf { open.isEmpty() }
    }

    /** A string being read: [run] is its text since the opening quote or the last entry. */
    private class OpenString(val quote: Token) {
        val run = ArrayList<Token>()
        var split = false
        var inEntry = false
    }

    private fun flush(string: OpenString, out: MutableList<Part>) {
        val first = string.run.firstOrNull() ?: return
        out +=
            Literal(
                offset = first.offset,
                minusOffset = null,
                shape = "text in ${string.quote.text}",
                text = string.run.joinToString("") { it.text },
                newLine = false,
            )
        string.run.clear()
    }

    internal companion object {
        /**
         * The value [text] has as a literal of [kind] (`HotLiteralTable`'s codes), or `null` if it
         * isn't one, or the compiler would reject it.
         */
        fun valueOf(text: String, shape: String, kind: Char, negate: Boolean = false): Any? =
            when (kind) {
                'i' -> integer(text)?.takeIf { it <= Int.MAX_VALUE }?.let { sign(it, negate).toInt() }
                'l' -> integer(text.removeSuffix("L"))?.let { sign(it, negate) }
                'f' ->
                    text
                        .takeIf { it.endsWith('f') || it.endsWith('F') }
                        ?.let { finite(it.dropLast(1)) { digits -> digits.toFloatOrNull() } }
                'd' -> finite(text) { it.toDoubleOrNull() }
                'b' -> text.toBooleanStrictOrNull()
                'c' -> unescape(text.removeSurrounding("'"))?.singleOrNull()
                's' -> if (shape.endsWith("\"\"\"")) text else unescape(text)
                else -> null
            }

        /**
         * Whether [before] and [after], two texts of a number, get the same type wherever they are:
         * the same suffix, and both or neither too big for an Int (which makes a literal a Long).
         */
        fun sameNumberType(before: String, after: String): Boolean {
            if (before.endsWith('L') != after.endsWith('L')) return false
            if (before.endsWith('L')) return true
            val a = integer(before) ?: return false
            val b = integer(after) ?: return false
            return (a <= Int.MAX_VALUE) == (b <= Int.MAX_VALUE)
        }

        private fun sign(value: Long, negate: Boolean): Long = if (negate) -value else value

        /** A non-negative Kotlin integer without suffix, or `null` (also past Long's range). */
        private fun integer(text: String): Long? {
            if (text.isEmpty() || text.first() == '_' || text.last() == '_') return null
            val digits = text.replace("_", "").lowercase()
            return when {
                digits.startsWith("0x") -> digits.drop(2).toLongOrNull(16)
                digits.startsWith("0b") -> digits.drop(2).toLongOrNull(2)
                digits.length > 1 && digits.startsWith('0') -> null
                digits.any { !it.isDigit() } -> null
                else -> digits.toLongOrNull()
            }
        }

        /** [parse] of [text], unless it overflows or rounds to zero (compile errors both). */
        private fun <T : Number> finite(text: String, parse: (String) -> T?): T? {
            if (text.last() !in '0'..'9' || "_." in text || "._" in text) return null
            val value = parse(text.replace("_", "")) ?: return null
            val asDouble = value.toDouble()
            if (asDouble.isInfinite() || asDouble.isNaN()) return null
            val nonZero = text.lowercase().substringBefore('e').any { it in '1'..'9' }
            return value.takeIf { (asDouble != 0.0) == nonZero }
        }

        private fun unescape(text: String): String? {
            if ('\\' !in text) return text
            val out = StringBuilder(text.length)
            var i = 0
            while (i < text.length) {
                val c = text[i++]
                if (c != '\\') {
                    out.append(c)
                    continue
                }
                when (text.getOrNull(i++)) {
                    't' -> out.append('\t')
                    'b' -> out.append('\b')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    '\'' -> out.append('\'')
                    '"' -> out.append('"')
                    '\\' -> out.append('\\')
                    '$' -> out.append('$')
                    'u' -> {
                        if (i + 4 > text.length) return null
                        out.append(text.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: return null)
                        i += 4
                    }
                    else -> return null
                }
            }
            return out.toString()
        }
    }
}
