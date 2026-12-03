package crow.codegen.app

import kotlin.math.abs

/**
 * Warning reported when a `symbols.keep` entry in `crow.jsonc` / `crow.toml` does not match any
 * real Material Symbol shipped by `crow-symbols`.
 *
 * @property index 0-based index of the entry inside `symbols.keep`.
 * @property entry Raw entry string written in the manifest (for example `"auto_awesome"` or
 *   `"rounded:setings"`).
 * @property message Human-readable build warning naming [entry] and any closest real names.
 * @property suggestions Closest real Material Symbol names (preserving any valid style prefix).
 */
public data class SymbolKeepWarning(
    public val index: Int,
    public val entry: String,
    public val message: String,
    public val suggestions: List<String>,
)

/**
 * Validates `symbols.keep` entries (`"<style>:<name>"`, the only form the font subsetter reads)
 * against the exact Material Symbols catalog bundled by `crow-symbols` and suggests the closest
 * real names for typos, missing glyphs, or a missing style.
 *
 * Both `crow-build` and the Gradle plugin call [check] during builds so unknown entries surface as
 * actionable warnings instead of being silently dropped during font subsetting.
 */
public object SymbolKeepChecker {
    private const val CATALOG_RESOURCE: String = "crow/codegen/symbols/material-symbols.txt"

    /** Supported Material Symbols style prefixes accepted in `"<style>:<name>"` keep rules. */
    public val VALID_STYLES: List<String> = listOf("rounded", "outlined", "sharp")

    private val CAMEL_BOUNDARY: Regex = Regex("([a-z0-9])([A-Z])")

    private data class Catalog(
        val names: List<String>,
        val nameSet: Set<String>,
        val pascalToSnake: Map<String, String>,
    )

    private val catalog: Catalog by lazy { loadCatalog() }

    /**
     * Checks every entry in [entries] and returns one [SymbolKeepWarning] for each unknown style or
     * symbol name, preserving input order and original indices.
     */
    public fun check(entries: List<String>, maxSuggestions: Int = 3): List<SymbolKeepWarning> {
        if (entries.isEmpty()) return emptyList()
        val warnings = ArrayList<SymbolKeepWarning>()
        entries.forEachIndexed { index, raw ->
            checkEntry(index, raw, maxSuggestions)?.let(warnings::add)
        }
        return warnings
    }

    /**
     * Returns up to [maxSuggestions] closest real Material Symbol names for [input] (either bare
     * `"<name>"` or style-prefixed `"<style>:<name>"`).
     */
    internal fun suggest(input: String, maxSuggestions: Int = 3): List<String> {
        if (maxSuggestions <= 0) return emptyList()
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return emptyList()

        val colonIdx = trimmed.indexOf(':')
        if (colonIdx >= 0) {
            val rawStyle = trimmed.substring(0, colonIdx).trim().lowercase()
            val rawName = trimmed.substring(colonIdx + 1).trim()
            val styleValid = rawStyle in VALID_STYLES
            val matchedStyle = if (styleValid) rawStyle else closestStyle(rawStyle)
            val resolvedName = resolveCanonicalName(rawName)

            if (!styleValid) {
                if (matchedStyle == null) return emptyList()
                return if (resolvedName != null) {
                    listOf("$matchedStyle:$resolvedName")
                } else {
                    suggestNames(rawName, maxSuggestions).map { "$matchedStyle:$it" }
                }
            }
            if (resolvedName != null) return listOf("$rawStyle:$resolvedName")
            return suggestNames(rawName, maxSuggestions).map { "$rawStyle:$it" }
        }

        val resolved = resolveCanonicalName(trimmed)
        if (resolved != null) return listOf(resolved)
        return suggestNames(trimmed, maxSuggestions)
    }

    /**
     * Optimal string alignment (restricted Damerau–Levenshtein) edit distance where substitutions,
     * insertions, deletions, and adjacent character transpositions each cost `1`.
     */
    internal fun damerauLevenshtein(a: String, b: String): Int {
        if (a == b) return 0
        val m = a.length
        val n = b.length
        if (m == 0) return n
        if (n == 0) return m

        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in 0..m) dp[i][0] = i
        for (j in 0..n) dp[0][j] = j

        for (i in 1..m) {
            val ca = a[i - 1]
            for (j in 1..n) {
                val cb = b[j - 1]
                val cost = if (ca == cb) 0 else 1
                var best = minOf(dp[i - 1][j] + 1, dp[i][j - 1] + 1, dp[i - 1][j - 1] + cost)
                if (i > 1 && j > 1 && ca == b[j - 2] && a[i - 2] == cb) {
                    best = minOf(best, dp[i - 2][j - 2] + 1)
                }
                dp[i][j] = best
            }
        }
        return dp[m][n]
    }

    private fun checkEntry(index: Int, raw: String, maxSuggestions: Int): SymbolKeepWarning? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return SymbolKeepWarning(
                index = index,
                entry = raw,
                message =
                    "Empty entry in symbols.keep; write '<style>:<name>' (e.g. 'rounded:home').",
                suggestions = emptyList(),
            )
        }

        val colonIdx = trimmed.indexOf(':')
        if (colonIdx >= 0) {
            val rawStyle = trimmed.substring(0, colonIdx).trim()
            val style = rawStyle.lowercase()
            val rawName = trimmed.substring(colonIdx + 1).trim()
            val styleValid = style in VALID_STYLES
            val nameValid = resolveCanonicalName(rawName) != null
            if (styleValid && nameValid) return null

            val suggestions = suggest(trimmed, maxSuggestions)
            val message =
                if (!styleValid) {
                    if (suggestions.isNotEmpty()) {
                        "Unknown symbol style '$rawStyle' in symbols.keep entry '$raw'. Did you mean ${formatQuotedList(suggestions)}? (Valid styles: rounded, outlined, sharp.)"
                    } else {
                        "Unknown symbol style '$rawStyle' in symbols.keep entry '$raw'. Valid styles are rounded, outlined, and sharp."
                    }
                } else {
                    formatUnknownSymbolMessage(raw, suggestions)
                }
            return SymbolKeepWarning(
                index = index,
                entry = raw,
                message = message,
                suggestions = suggestions,
            )
        }

        // The font subsetter reads keep entries as "<style>:<name>" and drops anything else, so a
        // bare name, even a real one, keeps nothing.
        val bareName = resolveCanonicalName(trimmed)
        if (bareName != null) {
            val suggestions = VALID_STYLES.map { "$it:$bareName" }
            return SymbolKeepWarning(
                index = index,
                entry = raw,
                message =
                    "symbols.keep entry '$raw' has no style, so it keeps nothing. Write ${formatQuotedList(suggestions)}.",
                suggestions = suggestions,
            )
        }
        val suggestions = suggestNames(trimmed, maxSuggestions).map { "rounded:$it" }
        return SymbolKeepWarning(
            index = index,
            entry = raw,
            message = formatUnknownSymbolMessage(raw, suggestions),
            suggestions = suggestions,
        )
    }

    private fun resolveCanonicalName(rawName: String): String? {
        if (rawName.isEmpty()) return null
        val lower = rawName.lowercase()
        if (lower in catalog.nameSet) return lower
        return catalog.pascalToSnake[rawName]
    }

    private fun closestStyle(rawStyle: String): String? {
        if (rawStyle.isEmpty()) return null
        VALID_STYLES.firstOrNull { it.startsWith(rawStyle) || rawStyle.startsWith(it) }
            ?.let {
                return it
            }
        return VALID_STYLES.map { it to damerauLevenshtein(rawStyle, it) }
            .filter { (_, d) -> d <= 2 }
            .minByOrNull { (_, d) -> d }
            ?.first
    }

    private fun suggestNames(rawName: String, maxSuggestions: Int): List<String> {
        val needle = normalizeToSnake(rawName)
        if (needle.isEmpty()) return emptyList()

        val result = LinkedHashSet<String>()

        // 1. Prefix matches (e.g. "auto_awesome" -> "auto_awesome_mosaic", "auto_awesome_motion").
        if (needle.length >= 3) {
            val prefixMatches =
                catalog.names
                    .filter { cand ->
                        cand.startsWith(needle) || (cand.length >= 3 && needle.startsWith(cand))
                    }
                    .sortedWith(
                        compareBy<String>(
                            {
                                if (it.startsWith("${needle}_")) 0
                                else if (it.startsWith(needle)) 1 else 2
                            },
                            { abs(it.length - needle.length) },
                            { it },
                        )
                    )
            for (cand in prefixMatches) {
                if (result.size >= maxSuggestions) break
                result += cand
            }
        }

        // 2. Edit-distance matches (handles typos & adjacent transpositions like "favroite" ->
        // "favorite").
        if (result.size < maxSuggestions) {
            val maxDist =
                when {
                    needle.length <= 3 -> 1
                    needle.length <= 8 -> 2
                    else -> 3
                }
            val editMatches =
                catalog.names
                    .asSequence()
                    .filter { it !in result && abs(it.length - needle.length) <= maxDist }
                    .mapNotNull { cand ->
                        val d = damerauLevenshtein(needle, cand)
                        if (d <= maxDist) cand to d else null
                    }
                    .sortedWith(
                        compareBy<Pair<String, Int>>(
                            { it.second },
                            { abs(it.first.length - needle.length) },
                            { it.first },
                        )
                    )
                    .toList()
            for ((cand, _) in editMatches) {
                if (result.size >= maxSuggestions) break
                result += cand
            }
        }

        // 3. Multi-token overlap fallback (e.g. reordered words like "note_music" -> "music_note").
        if (result.size < maxSuggestions) {
            val needleTokens = needle.split('_').filter { it.length >= 3 }.toSet()
            if (needleTokens.size >= 2) {
                val tokenMatches =
                    catalog.names
                        .asSequence()
                        .filter { it !in result }
                        .mapNotNull { cand ->
                            val shared = cand.split('_').count { it in needleTokens }
                            if (shared >= 2) cand to shared else null
                        }
                        .sortedWith(
                            compareBy<Pair<String, Int>>(
                                { -it.second },
                                { damerauLevenshtein(needle, it.first) },
                                { it.first },
                            )
                        )
                        .toList()
                for ((cand, _) in tokenMatches) {
                    if (result.size >= maxSuggestions) break
                    result += cand
                }
            }
        }

        return result.toList()
    }

    private fun normalizeToSnake(raw: String): String {
        val stripped =
            if (raw.length >= 2 && raw[0] == '_' && raw[1].isDigit()) {
                raw.substring(1)
            } else {
                raw
            }
        return CAMEL_BOUNDARY.replace(stripped, "$1_$2")
            .lowercase()
            .replace('-', '_')
            .replace(' ', '_')
            .trim('_')
    }

    private fun formatUnknownSymbolMessage(entry: String, suggestions: List<String>): String =
        if (suggestions.isNotEmpty()) {
            "Unknown Material Symbol '$entry' in symbols.keep. Did you mean ${formatQuotedList(suggestions)}?"
        } else {
            "Unknown Material Symbol '$entry' in symbols.keep; no matching glyph exists in crow-symbols."
        }

    private fun formatQuotedList(items: List<String>): String =
        when (items.size) {
            0 -> ""
            1 -> "'${items[0]}'"
            2 -> "'${items[0]}' or '${items[1]}'"
            else -> items.dropLast(1).joinToString(", ") { "'$it'" } + ", or '${items.last()}'"
        }

    private fun toPascalPropertyName(snake: String): String {
        val id =
            snake.split('_').joinToString("") { part ->
                part.replaceFirstChar { it.uppercaseChar() }
            }
        return if (id.isNotEmpty() && id[0].isDigit()) "_$id" else id
    }

    private fun loadCatalog(): Catalog {
        val stream =
            SymbolKeepChecker::class.java.classLoader?.getResourceAsStream(CATALOG_RESOURCE)
                ?: error(
                    "Missing Material Symbols catalog resource '$CATALOG_RESOURCE' in crow-codegen."
                )
        val names =
            stream.bufferedReader().useLines { lines ->
                lines.map { it.trim() }.filter { it.isNotEmpty() }.toList()
            }
        val nameSet = names.toHashSet()
        val pascalToSnake = HashMap<String, String>(names.size * 2)
        for (name in names) {
            pascalToSnake.putIfAbsent(toPascalPropertyName(name), name)
        }
        return Catalog(names = names, nameSet = nameSet, pascalToSnake = pascalToSnake)
    }
}
