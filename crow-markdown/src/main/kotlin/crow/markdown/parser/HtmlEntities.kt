package crow.markdown.parser

import java.util.Locale

internal object HtmlEntities {
    private val NAMED: Map<String, String> =
        mapOf(
            "amp" to "&",
            "lt" to "<",
            "gt" to ">",
            "quot" to "\"",
            "apos" to "'",
            "nbsp" to "\u00A0",
            "copy" to "©",
            "reg" to "®",
            "trade" to "™",
            "mdash" to "—",
            "ndash" to "–",
            "hellip" to "…",
            "lsquo" to "‘",
            "rsquo" to "’",
            "ldquo" to "“",
            "rdquo" to "”",
            "laquo" to "«",
            "raquo" to "»",
            "bull" to "•",
            "middot" to "·",
            "times" to "×",
            "divide" to "÷",
            "plusmn" to "±",
            "minus" to "−",
            "deg" to "°",
            "sect" to "§",
            "para" to "¶",
            "euro" to "€",
            "pound" to "£",
            "yen" to "¥",
            "cent" to "¢",
            "larr" to "←",
            "rarr" to "→",
            "uarr" to "↑",
            "darr" to "↓",
            "harr" to "↔",
            "lArr" to "⇐",
            "rArr" to "⇒",
            "hArr" to "⇔",
            "le" to "≤",
            "ge" to "≥",
            "ne" to "≠",
            "asymp" to "≈",
            "equiv" to "≡",
            "infin" to "∞",
            "sum" to "∑",
            "prod" to "∏",
            "radic" to "√",
            "int" to "∫",
            "part" to "∂",
            "nabla" to "∇",
            "alpha" to "α",
            "beta" to "β",
            "gamma" to "γ",
            "delta" to "δ",
            "epsilon" to "ε",
            "theta" to "θ",
            "lambda" to "λ",
            "mu" to "μ",
            "pi" to "π",
            "sigma" to "σ",
            "omega" to "ω",
            "Delta" to "Δ",
            "Omega" to "Ω",
            "Sigma" to "Σ",
            "Pi" to "Π",
            "check" to "✓",
            "cross" to "✗",
            "ouml" to "ö",
            "auml" to "ä",
            "uuml" to "ü",
            "eacute" to "é",
            "egrave" to "è",
            "ntilde" to "ñ",
            "ccedil" to "ç",
            "AElig" to "Æ",
            "Dcaron" to "Ď",
            "frac34" to "¾",
            "HilbertSpace" to "ℋ",
            "DifferentialD" to "ⅆ",
            "ClockwiseContourIntegral" to "∲",
            "ngE" to "≧\u0338",
        )

    /** Returns true if [ch] is an ASCII punctuation character escapable by `\` per CommonMark §2.4. */
    fun isAsciiPunctuation(ch: Char): Boolean =
        ch in '!'..'/' || ch in ':'..'@' || ch in '['..'`' || ch in '{'..'~'

    /**
     * Attempts to decode an HTML named or numeric character reference starting at [start] (where
     * `text[start] == '&'`). Returns `(decodedString, endIndexExclusive)` or `null` if invalid.
     */
    fun decodeEntityAt(text: String, start: Int): Pair<String, Int>? {
        if (start >= text.length || text[start] != '&') return null
        val semi = text.indexOf(';', start + 1)
        if (semi < 0 || semi - start > 34) return null
        val body = text.substring(start + 1, semi)
        if (body.isEmpty()) return null

        if (body[0] == '#') {
            if (body.length < 2) return null
            val codePoint =
                if (body[1] == 'x' || body[1] == 'X') {
                    val hex = body.substring(2)
                    if (hex.isEmpty() || hex.length > 6 || !hex.all { it.isHexDigit() }) return null
                    hex.toIntOrNull(16) ?: return null
                } else {
                    val dec = body.substring(1)
                    if (dec.length > 7 || !dec.all { it.isDigit() }) return null
                    dec.toIntOrNull(10) ?: return null
                }
            val decoded =
                if (codePoint == 0 || codePoint > 0x10FFFF || codePoint in 0xD800..0xDFFF) {
                    "\uFFFD"
                } else {
                    String(Character.toChars(codePoint))
                }
            return decoded to (semi + 1)
        }

        if (!body.all { it.isLetterOrDigit() }) return null
        val named = NAMED[body] ?: return null
        return named to (semi + 1)
    }

    /** Unescapes CommonMark backslash escapes and HTML entities in link destinations, titles, and info strings. */
    fun unescapeString(input: String): String {
        if ('\\' !in input && '&' !in input) return input
        val sb = StringBuilder(input.length)
        var i = 0
        val n = input.length
        while (i < n) {
            val c = input[i]
            if (c == '\\' && i + 1 < n && isAsciiPunctuation(input[i + 1])) {
                sb.append(input[i + 1])
                i += 2
            } else if (c == '&') {
                val ent = decodeEntityAt(input, i)
                if (ent != null) {
                    sb.append(ent.first)
                    i = ent.second
                } else {
                    sb.append(c)
                    i++
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    /**
     * Normalizes a CommonMark link reference label: strip leading/trailing whitespace, collapse
     * internal whitespace runs to a single space, and apply Unicode case folding (e.g. `ẞ`/`ß` ->
     * `ss`, Greek final sigma `ς` -> `σ`).
     */
    fun normalizeReferenceLabel(label: String): String {
        val sb = StringBuilder(label.length)
        var inSpace = true
        for (ch in label) {
            if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r') {
                if (!inSpace) {
                    sb.append(' ')
                    inSpace = true
                }
            } else {
                sb.append(ch)
                inSpace = false
            }
        }
        if (sb.isNotEmpty() && sb[sb.length - 1] == ' ') {
            sb.setLength(sb.length - 1)
        }
        if (sb.isEmpty()) return ""
        val collapsed = sb.toString()
        // Fast path for pure ASCII labels
        var allAscii = true
        for (i in collapsed.indices) {
            if (collapsed[i].code >= 128) {
                allAscii = false
                break
            }
        }
        if (allAscii) return collapsed.lowercase(Locale.ROOT)
        // Full Unicode case fold: lowercase -> uppercase -> lowercase folds ẞ/ß -> ss and ς -> σ.
        return collapsed.lowercase(Locale.ROOT).uppercase(Locale.ROOT).lowercase(Locale.ROOT)
    }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
