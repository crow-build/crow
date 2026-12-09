package crow.agent.bridge

import crow.ui.CrowSemanticsSpi
import crow.ui.normalizeSemanticLabel

/**
 * Unicode-aware text normalization and matching for agent target resolution and queries
 * (AGENT-BRIDGE.md §5), delegating label folding to `crow-ui`'s shared [normalizeSemanticLabel]:
 * - NFKC normalization, case folding (`Locale.ROOT`), and combining diacritics stripped (`Région` ↔
 *   `Region`), preserving Japanese Kana voiced/semi-voiced marks (`か` ≠ `が`) and recomposing
 *   Korean Hangul syllables via NFC.
 * - Arabic and Persian folding: harakat/combining marks and tatweel stripped, Arabic/Persian yeh
 *   (`ي`/`ى`/`ئ` → `ی`) and kaf (`ك` → `ک`) unified, teh marbuta (`ة` → `ه`), alef forms
 *   (`أ`/`إ`/`آ`/`ٱ` → `ا`), and waw with hamza (`ؤ` → `و`) normalized, ZWNJ/ZWJ dropped.
 * - Scripts written without word spaces (CJK Han/Hiragana/Katakana/Hangul, Thai) match by
 *   normalized substring; all other scripts match by whole-word sequence so `"Save"` matches
 *   `"Save draft"` as a candidate (never letting exact override partial!) without matching
 *   `"Unsaved"`.
 */
@OptIn(CrowSemanticsSpi::class)
internal object AgentTextMatch {

    fun normalize(input: String): String = normalizeSemanticLabel(input)

    /** True if [text] contains any CJK or Thai character (scripts written without spaces). */
    fun usesUnspacedScript(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            val script = Character.UnicodeScript.of(cp)
            if (
                script == Character.UnicodeScript.HAN ||
                    script == Character.UnicodeScript.HIRAGANA ||
                    script == Character.UnicodeScript.KATAKANA ||
                    script == Character.UnicodeScript.HANGUL ||
                    script == Character.UnicodeScript.THAI
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Splits a normalized string into alphanumeric/letter word tokens.
     * Punctuation and whitespace separate tokens.
     */
    fun tokenizeWords(normalized: String): List<String> {
        if (normalized.isEmpty()) return emptyList()
        val tokens = ArrayList<String>(4)
        val current = StringBuilder()
        var i = 0
        while (i < normalized.length) {
            val cp = normalized.codePointAt(i)
            i += Character.charCount(cp)
            if (Character.isLetterOrDigit(cp)) {
                current.appendCodePoint(cp)
            } else if (current.isNotEmpty()) {
                tokens += current.toString()
                current.setLength(0)
            }
        }
        if (current.isNotEmpty()) tokens += current.toString()
        return tokens
    }

    /**
     * Returns `true` when [candidate] matches [query] under AGENT-BRIDGE.md §5 rules.
     *
     * Never matches [REDACTED_TEXT] or blank strings.
     */
    fun matches(candidate: String?, query: String): Boolean {
        if (candidate.isNullOrBlank() || candidate == REDACTED_TEXT) return false
        val normQuery = normalize(query)
        if (normQuery.isEmpty()) return false
        val normCandidate = normalize(candidate)
        if (normCandidate.isEmpty() || normCandidate == normalize(REDACTED_TEXT)) return false

        if (usesUnspacedScript(normQuery) || usesUnspacedScript(normCandidate)) {
            val compactQuery = stripWhitespace(normQuery)
            val compactCand = stripWhitespace(normCandidate)
            return compactQuery.isNotEmpty() && compactCand.contains(compactQuery)
        }

        val queryWords = tokenizeWords(normQuery)
        if (queryWords.isEmpty()) {
            // Pure-symbol query (e.g. "+", "-")
            return normCandidate.contains(normQuery)
        }
        val candWords = tokenizeWords(normCandidate)
        if (candWords.size < queryWords.size) return false
        for (start in 0..(candWords.size - queryWords.size)) {
            var allMatch = true
            for (j in queryWords.indices) {
                if (candWords[start + j] != queryWords[j]) {
                    allMatch = false
                    break
                }
            }
            if (allMatch) return true
        }
        return false
    }

    private fun stripWhitespace(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            if (!ch.isWhitespace()) sb.append(ch)
        }
        return sb.toString()
    }
}
