package crow.agent.bridge

import crow.ui.CrowSemanticsSpi

/**
 * Tiered target resolution over the redacted screen view (AGENT-BRIDGE.md §5):
 * 1. Ref (`c12`) — exact live ref, or tombstone lookup with a clear departed-ref message; never
 *    falls through.
 * 2. Kind prefix (`kind:<camelCase>`) — matches exact [AgentKind]; unknown kind, 0 matches, or >1
 *    matches fail immediately without falling through to label tiers.
 * 3. Whole-word (or CJK/Thai substring) match on redacted `label` or `row`.
 * 4. Item offered by a component (`items` of a tab list, radio group, pager, or open menu).
 *
 * Place syntax (`"A > B > C"`) splits on `>` and narrows each segment's candidate pool to
 * components within the previous segment (descendants, same section, or matching row).
 *
 * Ambiguity rule: >1 match in a tier ALWAYS fails, listing each candidate's ref, label, and row,
 * and asking for a ref. An exact match NEVER wins over a partial match in the same tier.
 */
@OptIn(CrowSemanticsSpi::class)
internal object AgentResolver {

    private val REF_REGEX = Regex("""^c(\d+)$""")

    internal sealed class Resolution {
        data class Found(val record: ComponentRecord) : Resolution()

        data class Failed(val message: String) : Resolution()
    }

    fun resolve(
        target: String,
        screen: ResolvedScreen,
        tombstones: Map<String, String>,
    ): Resolution {
        val trimmed = target.trim()
        if (trimmed.isEmpty()) {
            return Resolution.Failed("Target must not be empty")
        }
        val segments = trimmed.split('>').map { it.trim() }.filter { it.isNotEmpty() }
        if (segments.isEmpty()) {
            return Resolution.Failed("Target must not be empty")
        }

        var pool: List<ComponentRecord> = screen.byRef.values.toList()
        var lastResolved: ComponentRecord? = null

        for (i in segments.indices) {
            val seg = segments[i]
            val isLast = i == segments.lastIndex
            if (!isLast) {
                // Intermediate place segment can match either a component (e.g. "kind:dialog",
                // "Settings", a row) or a section heading name!
                val narrowed = narrowByPlaceSegment(seg, pool, screen, tombstones)
                when (narrowed) {
                    is PlaceResult.Pool -> {
                        pool = narrowed.candidates
                        lastResolved = narrowed.container
                    }
                    is PlaceResult.Error -> return Resolution.Failed(narrowed.message)
                }
            } else {
                return resolveSingle(seg, pool, tombstones)
            }
        }
        return lastResolved?.let { Resolution.Found(it) }
            ?: Resolution.Failed("No component matched \"$target\"")
    }

    /**
     * Resolves a clickable/selectable item [itemText] inside [container] (for `press(item)` or
     * `select(item)` on a row, dialog, menu, tab list, or radio group).
     */
    fun resolveChildItem(
        container: ComponentRecord,
        itemText: String,
        screen: ResolvedScreen,
    ): Resolution {
        val descendants =
            screen.byRef.values.filter { it.rawNode.id in container.descendantIds }
        // First match against descendant components' redacted labels.
        val labelMatches =
            descendants.filter { rec ->
                !rec.component.secret && AgentTextMatch.matches(rec.component.label, itemText)
            }
        if (labelMatches.size == 1) return Resolution.Found(labelMatches[0])
        if (labelMatches.size > 1) {
            return Resolution.Failed(formatAmbiguity(itemText, labelMatches))
        }
        // Fallback: if container itself is a row component, search siblings sharing the same row.
        val row = container.component.row
        if (!row.isNullOrBlank()) {
            val rowMatches =
                screen.byRef.values.filter { rec ->
                    rec.component.row == row &&
                        !rec.component.secret &&
                        AgentTextMatch.matches(rec.component.label, itemText)
                }
            if (rowMatches.size == 1) return Resolution.Found(rowMatches[0])
            if (rowMatches.size > 1) {
                return Resolution.Failed(formatAmbiguity(itemText, rowMatches))
            }
        }
        return Resolution.Failed(
            "No item matching \"$itemText\" found inside ${describeRef(container.component)}"
        )
    }

    private sealed class PlaceResult {
        data class Pool(val candidates: List<ComponentRecord>, val container: ComponentRecord?) :
            PlaceResult()

        data class Error(val message: String) : PlaceResult()
    }

    private fun narrowByPlaceSegment(
        segment: String,
        pool: List<ComponentRecord>,
        screen: ResolvedScreen,
        tombstones: Map<String, String>,
    ): PlaceResult {
        // 1. Try matching a component in the current pool (ref, kind:, label, row).
        val direct = resolveSingle(segment, pool, tombstones, allowRowFallback = true)
        if (direct is Resolution.Found) {
            val container = direct.record
            val descendants = pool.filter { it.rawNode.id in container.descendantIds }
            if (descendants.isNotEmpty()) {
                return PlaceResult.Pool(descendants, container)
            }
            // If it's a component inside a row, narrow to siblings sharing that row.
            val row = container.component.row
            if (!row.isNullOrBlank()) {
                val sameRow = pool.filter { it.component.row == row }
                if (sameRow.isNotEmpty()) return PlaceResult.Pool(sameRow, container)
            }
            return PlaceResult.Pool(listOf(container), container)
        }
        // If segment was an explicit ref or kind: and failed, propagate that error immediately.
        if (REF_REGEX.matches(segment) || segment.startsWith("kind:", ignoreCase = true)) {
            return PlaceResult.Error((direct as Resolution.Failed).message)
        }
        // 2. Match section headings (non-interactive headings like "Notifications" in
        //    "Notifications > Weekly digest").
        val bySection =
            pool.filter { !it.component.secret && AgentTextMatch.matches(it.component.section, segment) }
        if (bySection.isNotEmpty()) {
            return PlaceResult.Pool(bySection, null)
        }
        // 3. Match row text (e.g. "Jane Doe > Remove").
        val byRow =
            pool.filter { !it.component.secret && AgentTextMatch.matches(it.component.row, segment) }
        if (byRow.isNotEmpty()) {
            return PlaceResult.Pool(byRow, null)
        }
        return PlaceResult.Error((direct as Resolution.Failed).message)
    }

    private fun resolveSingle(
        segment: String,
        pool: List<ComponentRecord>,
        tombstones: Map<String, String>,
        allowRowFallback: Boolean = true,
    ): Resolution {
        // Tier 1: Ref (`c12`)
        if (REF_REGEX.matches(segment)) {
            val found = pool.firstOrNull { it.component.ref == segment }
            if (found != null) return Resolution.Found(found)
            val departedLabel = tombstones[segment]
            return if (departedLabel != null) {
                Resolution.Failed(
                    "$segment (\"$departedLabel\") is no longer on screen; find it again by label"
                )
            } else {
                Resolution.Failed("$segment is not on screen; find it again by label")
            }
        }

        // Tier 2: Prefixed kind (`kind:slider`) — never falls through to label tiers.
        if (segment.startsWith("kind:", ignoreCase = true)) {
            val rawKind = segment.substring(5).trim()
            val kind =
                AgentKind.fromSerialName(rawKind)
                    ?: return Resolution.Failed(
                        "Unknown component kind \"$rawKind\". Known kinds: " +
                            AgentKind.entries.joinToString(", ") { it.serialName }
                    )
            val matches = pool.filter { it.component.kind == kind }
            return when (matches.size) {
                0 -> Resolution.Failed("No ${kind.serialName} found on screen")
                1 -> Resolution.Found(matches[0])
                else -> Resolution.Failed(formatAmbiguity(segment, matches))
            }
        }

        // Tier 3: Whole words (or CJK/Thai substring) of redacted label or row.
        // IMPORTANT: exact label NEVER wins over a partial match in the same tier!
        val labelOrRowMatches =
            pool.filter { rec ->
                val c = rec.component
                val labelMatch =
                    c.label != null &&
                        c.label != REDACTED_TEXT &&
                        AgentTextMatch.matches(c.label, segment)
                val rowMatch =
                    allowRowFallback &&
                        !c.secret &&
                        c.row != null &&
                        AgentTextMatch.matches(c.row, segment)
                labelMatch || rowMatch
            }
        if (labelOrRowMatches.size == 1) return Resolution.Found(labelOrRowMatches[0])
        if (labelOrRowMatches.size > 1) {
            return Resolution.Failed(formatAmbiguity(segment, labelOrRowMatches))
        }

        // Tier 4: An item a component offers (`items` of tab list, radio group, pager, open menu).
        val itemMatches =
            pool.filter { rec ->
                val c = rec.component
                !c.secret &&
                    c.items.any { item ->
                        AgentTextMatch.matches(item.label, segment) ||
                            AgentTextMatch.matches(item.value, segment)
                    }
            }
        if (itemMatches.size == 1) return Resolution.Found(itemMatches[0])
        if (itemMatches.size > 1) {
            return Resolution.Failed(formatAmbiguity(segment, itemMatches))
        }

        return Resolution.Failed("No component on screen matched \"$segment\"")
    }

    private fun describeRef(c: AgentComponent): String =
        if (!c.label.isNullOrBlank()) "${c.ref} (\"${c.label}\")" else c.ref

    private fun formatAmbiguity(query: String, candidates: List<ComponentRecord>): String {
        val lines =
            candidates.joinToString("; ") { rec ->
                val c = rec.component
                val parts = ArrayList<String>(3)
                parts += c.ref
                parts += c.kind.serialName
                if (!c.label.isNullOrBlank()) parts += "\"${c.label}\""
                if (!c.row.isNullOrBlank()) parts += "in row \"${c.row}\""
                parts.joinToString(" ")
            }
        return "Ambiguous target \"$query\" matched ${candidates.size} components ($lines). Use a ref or place syntax (\"Section > Target\")."
    }
}
