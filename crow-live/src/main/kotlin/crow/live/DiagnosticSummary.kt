package crow.live

/**
 * A failed compile as a terminal reads it: each distinct error once, where it is, in one line.
 *
 * ```
 * didn't compile (3 errors)
 *   TaskRow.kt:6:20  Conflicting declarations: val Ink: Int
 *   Palette.kt:6:20  Conflicting declarations: val Ink: Int
 *   AddTaskBar.kt:12:9  Overload resolution ambiguity between candidates (2 candidates)
 * ```
 *
 * The errors can come from files other than the edited ones (a reload that can't compile alone
 * falls back to compiling every file), so the location is what tells them apart. Kotlin's candidate
 * lists ("None of the following candidates is applicable", ambiguities) become a count, warnings
 * are left out, and past [maxErrors] the rest is a count too.
 */
internal fun errorSummary(diagnostics: List<CompileDiagnostic>, maxErrors: Int = 10): String {
    val errors =
        diagnostics
            .filter {
                it.severity.equals("error", ignoreCase = true) ||
                    it.severity.equals("exception", ignoreCase = true)
            }
            .distinctBy { Triple(it.file, it.line to it.column, it.message.lineSequence().first()) }
            .sortedWith(compareBy({ it.file == null }, { it.file }, { it.line }, { it.column }))
    if (errors.isEmpty()) return "didn't compile"
    val noun = if (errors.size == 1) "error" else "errors"
    return buildString {
        append("didn't compile (").append(errors.size).append(' ').append(noun).append(')')
        for (d in errors.take(maxErrors)) {
            append("\n  ")
            if (d.file != null) {
                append(d.file)
                if (d.line > 0) append(':').append(d.line).append(':').append(d.column)
                append("  ")
            }
            append(oneLine(d.message))
        }
        if (errors.size > maxErrors)
            append("\n  ...and ").append(errors.size - maxErrors).append(" more")
    }
}

/**
 * A diagnostic's first line. A list of candidates under it becomes their count, plus the reason the
 * first one was rejected when Kotlin gives one ("receiver type mismatch" for `1.5.sp`).
 */
private fun oneLine(message: String): String {
    val lines = message.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val first = lines.firstOrNull() ?: return message.trim()
    val rest = lines.drop(1)
    if (rest.isEmpty()) return first
    if (!first.contains("candidate", ignoreCase = true)) {
        // "Conflicting declarations:" names what conflicts on the next line.
        if (!first.endsWith(":")) return first
        return "$first ${rest.first()}" + if (rest.size > 1) " ..." else ""
    }
    val signatures = rest.count { CANDIDATE.matches(it) }
    val count = if (signatures > 0) signatures else rest.count { it.startsWith("Candidate ") }
    if (count == 0) return first
    val reason = rest.firstNotNullOfOrNull {
        REASON.find(it)?.groupValues?.get(1)?.trim()?.removeSuffix(".")
    }
    val noun = if (count == 1) "candidate" else "candidates"
    return buildString {
        append(first.removeSuffix(":")).append(" (").append(count).append(' ').append(noun)
        if (reason != null) append(", first: ").append(reason)
        append(')')
    }
}

/** A candidate's signature line in Kotlin's lists: `fun ...`, `val ...`, `constructor ...`. */
private val CANDIDATE =
    Regex("""^(public |internal |private |protected )?(fun|val|var|constructor|class|object) .*""")

/** Why Kotlin rejected a candidate: `... is inapplicable because of a receiver type mismatch.` */
private val REASON = Regex("""is inapplicable because (?:of )?(?:an? |the )?(.+)""")
