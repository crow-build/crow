package crow.ui

import android.view.KeyCharacterMap
import android.view.KeyEvent
import java.text.Normalizer
import java.util.Locale

/**
 * Unicode-aware label normalization shared by typeahead matching ([TypeaheadState]) and
 * `crow-agent-bridge`'s target resolution:
 * - NFKC normalization, case folding (`Locale.ROOT`), and combining non-spacing diacritics stripped
 *   (`Région` ↔ `Region`), while preserving Japanese Kana voiced/semi-voiced marks (`U+3099`,
 *   `U+309A`) so `か` and `が` stay distinct, and recomposing with NFC so Korean Hangul syllables
 *   stay distinct (`가` does not prefix-match `각`).
 * - Arabic and Persian folding: harakat/combining marks and tatweel (`U+0640`) stripped,
 *   Arabic/Persian yeh (`ي`/`ى`/`ئ` → `ی`) and kaf (`ك` → `ک`) unified, teh marbuta (`ة` → `ه`),
 *   alef forms (`آ`/`أ`/`إ`/`ٱ` → `ا`), and waw with hamza (`ؤ` → `و`) folded, and ZWNJ/ZWJ
 *   dropped.
 * - Leading and trailing whitespace trimmed.
 */
@CrowSemanticsSpi
public fun normalizeSemanticLabel(input: String): String = foldSemanticLabel(input).trim()

internal fun foldSemanticLabel(input: String): String {
    if (input.isEmpty()) return ""
    val nfkc = Normalizer.normalize(input, Normalizer.Form.NFKC)
    val nfd = Normalizer.normalize(nfkc, Normalizer.Form.NFD)
    val sb = StringBuilder(nfd.length)
    var i = 0
    while (i < nfd.length) {
        val cp = nfd.codePointAt(i)
        i += Character.charCount(cp)
        val type = Character.getType(cp)
        // Drop combining non-spacing marks (Latin accents, Arabic/Persian harakat, etc.), except
        // Japanese Kana voiced/semi-voiced marks (U+3099, U+309A) so か and が stay distinct.
        // Also drop ZWNJ (U+200C), ZWJ (U+200D), and tatweel (U+0640).
        if (
            (type == Character.NON_SPACING_MARK.toInt() && cp != 0x3099 && cp != 0x309A) ||
                cp == 0x200C ||
                cp == 0x200D ||
                cp == 0x0640
        ) {
            continue
        }
        val folded =
            when (cp) {
                0x064A,
                0x0649,
                0x0626 -> 0x06CC // Arabic yeh / alef maksura / yeh+hamza -> Persian yeh
                0x0643 -> 0x06A9 // Arabic kaf -> Persian kaf
                0x0629 -> 0x0647 // Teh marbuta -> heh
                0x0622,
                0x0623,
                0x0625,
                0x0671 -> 0x0627 // Alef variants -> alef
                0x0624 -> 0x0648 // Waw with hamza -> waw
                else -> cp
            }
        sb.appendCodePoint(folded)
    }
    return Normalizer.normalize(sb.toString(), Normalizer.Form.NFC).lowercase(Locale.ROOT)
}

/**
 * Normalizes a label or query for typeahead prefix matching: folds Unicode via [foldSemanticLabel],
 * collapses runs of whitespace to a single ASCII space, trims leading whitespace, and trims
 * trailing whitespace only when [trimTrailing] is `true` (so an in-progress query ending with Space
 * like `"save "` matches `"Save as"` without matching `"Save"`).
 */
internal fun normalizeTypeaheadText(input: String, trimTrailing: Boolean): String {
    val folded = foldSemanticLabel(input)
    if (folded.isEmpty()) return ""
    val sb = StringBuilder(folded.length)
    var sawNonSpace = false
    var pendingSpace = false
    var i = 0
    while (i < folded.length) {
        val cp = folded.codePointAt(i)
        i += Character.charCount(cp)
        if (Character.isWhitespace(cp)) {
            if (sawNonSpace) pendingSpace = true
        } else {
            if (pendingSpace) {
                sb.append(' ')
                pendingSpace = false
            }
            sb.appendCodePoint(cp)
            sawNonSpace = true
        }
    }
    if (!trimTrailing && pendingSpace) sb.append(' ')
    return sb.toString()
}

/**
 * Typeahead search controller for composite widgets (menus, tabs, radio groups, segmented controls,
 * and listboxes), modeled after `ui-sdk`'s `createTypeahead`.
 *
 * Printable characters are accumulated in an internal buffer that resets lazily once more than
 * [timeoutMillis] (default 500 ms) have elapsed on [clock] since the previous character. Matching
 * is case-, accent-, and Unicode-aware (Latin accents, Arabic/Persian variants, CJK, Japanese Kana,
 * and Korean Hangul). Repeated identical characters cycle through all enabled items starting with
 * that character; multi-character queries refine from the current item.
 *
 * Pass a deterministic [clock] in tests (`TypeaheadState(clock = { fakeNowMs })`). No background
 * timers or handlers are scheduled.
 *
 * @param timeoutMillis Maximum gap in milliseconds between consecutive characters before the query
 *   buffer resets (must be `>= 0`).
 * @param clock Monotonic millisecond clock used for lazy buffer expiration; defaults to
 *   [UiClock.uptimeMillis].
 */
public class TypeaheadState(
    public val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val clock: () -> Long = { UiClock.uptimeMillis() },
) {
    init {
        require(timeoutMillis >= 0L) {
            "TypeaheadState timeoutMillis must be >= 0, was $timeoutMillis"
        }
    }

    private var rawBuffer: String = ""
    private var lastInputTimeMs: Long = 0L
    private var hasInput: Boolean = false

    /**
     * Current accumulated query text, or `""` when idle or after [timeoutMillis] have elapsed.
     *
     * This is a plain (non-signal) property because expiration is checked lazily against [clock];
     * reactive bindings will not automatically re-run when the timeout elapses.
     */
    public val query: String
        get() {
            if (isExpired(clock())) return ""
            return rawBuffer
        }

    /**
     * `true` while a non-empty query is within [timeoutMillis] of the last character on [clock].
     *
     * Used by roving focus to decide whether `Space` continues the active query (for example
     * `"save a"` matching `"Save as"`) or falls through to activate the focused item.
     *
     * This is a plain (non-signal) property because expiration is checked lazily against [clock];
     * reactive bindings will not automatically re-run when the timeout elapses.
     */
    public val isActive: Boolean
        get() = rawBuffer.isNotEmpty() && !isExpired(clock())

    /**
     * Appends [text] to the query buffer (resetting first if more than [timeoutMillis] elapsed on
     * [clock]) and returns the index in `0 until count` of the matching enabled item, or `-1` if no
     * enabled item matches.
     *
     * Search rules:
     * - Single-character queries search strictly *after* [currentIndex] (wrapping around, checking
     *   [currentIndex] last) so pressing the current item's initial letter cycles immediately.
     * - Multi-character queries search starting *at* [currentIndex] (inclusive, wrapping around) so
     *   refining `"a"` → `"ap"` stays on `"Apple"` when it still matches.
     * - If a multi-character query matches nothing and every normalized code point in the buffer is
     *   identical (for example `"aa"` or `"بب"`), falls back to cycling on that single character
     *   strictly *after* [currentIndex] with wrap.
     */
    public fun match(
        text: String,
        count: Int,
        currentIndex: Int,
        labelAt: (Int) -> String?,
        isEnabledAt: (Int) -> Boolean = { true },
    ): Int {
        if (text.isEmpty() || count <= 0) return -1
        val now = clock()
        if (isExpired(now)) {
            rawBuffer = ""
            hasInput = false
        }
        val candidateRaw = rawBuffer + text
        val normQuery = normalizeTypeaheadText(candidateRaw, trimTrailing = false)
        if (normQuery.isEmpty()) return -1

        rawBuffer = candidateRaw
        lastInputTimeMs = now
        hasInput = true

        val validCurrent = if (currentIndex in 0 until count) currentIndex else -1
        val codePointCount = normQuery.codePointCount(0, normQuery.length)

        if (codePointCount == 1) {
            val start = if (validCurrent >= 0) (validCurrent + 1) % count else 0
            return findPrefixMatch(normQuery, count, start, labelAt, isEnabledAt)
        }

        val start = if (validCurrent >= 0) validCurrent else 0
        val exact = findPrefixMatch(normQuery, count, start, labelAt, isEnabledAt)
        if (exact >= 0) return exact

        val repeated = singleRepeatedCodePoint(normQuery) ?: return -1
        val cycleStart = if (validCurrent >= 0) (validCurrent + 1) % count else 0
        return findPrefixMatch(repeated, count, cycleStart, labelAt, isEnabledAt)
    }

    /**
     * Clears the active query buffer immediately. Call when navigation moves via arrows, `Home`,
     * `End`, `Escape`, or when focus leaves the composite group.
     */
    public fun reset() {
        rawBuffer = ""
        hasInput = false
    }

    private fun isExpired(now: Long): Boolean {
        if (!hasInput || rawBuffer.isEmpty()) return true
        return (now - lastInputTimeMs) > timeoutMillis
    }

    private fun findPrefixMatch(
        normPrefix: String,
        count: Int,
        startIndex: Int,
        labelAt: (Int) -> String?,
        isEnabledAt: (Int) -> Boolean,
    ): Int {
        for (offset in 0 until count) {
            val idx = (startIndex + offset) % count
            if (!isEnabledAt(idx)) continue
            val rawLabel = labelAt(idx) ?: continue
            val normLabel = normalizeTypeaheadText(rawLabel, trimTrailing = true)
            if (normLabel.isNotEmpty() && normLabel.startsWith(normPrefix)) {
                return idx
            }
        }
        return -1
    }

    private fun singleRepeatedCodePoint(s: String): String? {
        if (s.isEmpty()) return null
        val first = s.codePointAt(0)
        val firstLen = Character.charCount(first)
        if (firstLen >= s.length) return null
        var i = firstLen
        while (i < s.length) {
            val cp = s.codePointAt(i)
            if (cp != first) return null
            i += Character.charCount(cp)
        }
        return s.substring(0, firstLen)
    }

    public companion object {
        /** Default idle timeout before the typeahead buffer resets (500 ms). */
        public const val DEFAULT_TIMEOUT_MILLIS: Long = 500L
    }
}

/**
 * Extracts printable text for typeahead from an Android [PlatformKeyEvent], or returns `null` if
 * the event is not a typeahead character (modified by Ctrl/Alt/Meta, key-up, dead key, ISO control
 * character, or `Space` when [allowSpace] is `false`).
 */
internal fun extractTypeaheadText(event: PlatformKeyEvent, allowSpace: Boolean): String? {
    if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return null
    return when (event.action) {
        KeyEvent.ACTION_DOWN -> {
            if (event.keyCode == KeyEvent.KEYCODE_SPACE) {
                return if (allowSpace) " " else null
            }
            val cp = event.unicodeChar
            if (cp == 0) return null
            if ((cp and KeyCharacterMap.COMBINING_ACCENT) != 0) return null
            if (Character.isISOControl(cp)) return null
            if (Character.isWhitespace(cp) && !allowSpace) return null
            String(Character.toChars(cp))
        }
        KeyEvent.ACTION_MULTIPLE -> {
            if (event.keyCode != KeyEvent.KEYCODE_UNKNOWN) return null
            @Suppress("DEPRECATION")
            val chars = event.characters
            if (chars.isNullOrEmpty()) return null
            var hasPrintable = false
            var i = 0
            while (i < chars.length) {
                val cp = chars.codePointAt(i)
                i += Character.charCount(cp)
                if (Character.isISOControl(cp)) return null
                if (!Character.isWhitespace(cp)) hasPrintable = true
            }
            if (!hasPrintable && !allowSpace) return null
            chars
        }
        else -> null
    }
}
