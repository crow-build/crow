package crow.guide

/** Why a [Tip] was retired from future display. */
public enum class InvalidationReason {
    /** The user completed the action the tip teaches. */
    ActionPerformed,

    /** The user explicitly dismissed the tip. */
    Dismissed,

    /** The tip reached its display limit or time window. */
    Expired,

    /** Application code retired the tip directly. */
    Programmatic,
}

/**
 * Persisted display and invalidation history for a single [Tip].
 *
 * @param displayCount Total number of times the tip has been shown across sessions.
 * @param lastDisplayedAtMs Wall-clock epoch milliseconds when the tip was last shown (`0L` if
 *   never).
 * @param invalidatedReason Non-null once the tip has been permanently retired.
 */
public data class TipRecord(
    val displayCount: Int = 0,
    val lastDisplayedAtMs: Long = 0L,
    val invalidatedReason: InvalidationReason? = null,
)

/**
 * Persisted progress for a single [Tour], enabling resume after process death and preventing
 * completed tours from re-running via [TourController.startIfNeeded].
 *
 * @param completed `true` once the user finished the tour.
 * @param lastStepIndex Zero-based index of the last step reached (`0` before start).
 * @param skipped `true` if the user skipped or dismissed the tour before finishing.
 */
public data class TourRecord(
    val completed: Boolean = false,
    val lastStepIndex: Int = 0,
    val skipped: Boolean = false,
)

/**
 * Full persisted state managed by [TipCenter] and preloaded synchronously at startup so
 * [TipCenter.shouldShow] never flashes `false -> true` asynchronously on the first frame.
 *
 * @param installTimeMs First-seen wall-clock timestamp in epoch milliseconds.
 * @param events Event id to list of recorded epoch-millisecond timestamps.
 * @param tips Tip id to display/invalidation record.
 * @param tours Tour id to progress/completion record.
 */
public data class TipSnapshot(
    val installTimeMs: Long = 0L,
    val events: Map<String, List<Long>> = emptyMap(),
    val tips: Map<String, TipRecord> = emptyMap(),
    val tours: Map<String, TourRecord> = emptyMap(),
)

/**
 * Synchronous persistence backend for [TipCenter].
 *
 * Implementations preload state in [load] during [TipCenter] construction so tip eligibility is
 * ready on the very first frame without async pop-in (GUIDES.md §8).
 */
public interface TipStore {
    /** Loads the persisted [TipSnapshot], or returns an empty snapshot when none exists yet. */
    public fun load(): TipSnapshot

    /** Persists [snapshot] durably (replacing any previous snapshot). */
    public fun save(snapshot: TipSnapshot)
}

/**
 * In-memory [TipStore] for tests, previews, and ephemeral sessions.
 *
 * @param initial Initial snapshot seeded into memory.
 */
public class InMemoryTipStore(initial: TipSnapshot = TipSnapshot()) : TipStore {
    private var snapshot: TipSnapshot = initial

    override fun load(): TipSnapshot = snapshot

    override fun save(snapshot: TipSnapshot) {
        this.snapshot = snapshot
    }
}

private const val FORMAT_VERSION = "CROW-GUIDE-1"

internal fun encodeTipSnapshot(snapshot: TipSnapshot): String = buildString {
    append(FORMAT_VERSION).append('\n')
    append("I\t").append(snapshot.installTimeMs).append('\n')
    for ((id, times) in snapshot.events) {
        append("E\t").append(escapeField(id)).append('\t')
        append(times.joinToString(",")).append('\n')
    }
    for ((id, rec) in snapshot.tips) {
        append("P\t").append(escapeField(id)).append('\t')
        append(rec.displayCount).append('\t')
        append(rec.lastDisplayedAtMs).append('\t')
        append(rec.invalidatedReason?.name ?: "").append('\n')
    }
    for ((id, rec) in snapshot.tours) {
        append("T\t").append(escapeField(id)).append('\t')
        append(if (rec.completed) "1" else "0").append('\t')
        append(rec.lastStepIndex).append('\t')
        append(if (rec.skipped) "1" else "0").append('\n')
    }
}

internal fun decodeTipSnapshot(raw: String): TipSnapshot {
    val lines = raw.lineSequence().filter { it.isNotEmpty() }.toList()
    if (lines.isEmpty() || lines.first() != FORMAT_VERSION) return TipSnapshot()
    var installTime = 0L
    val events = LinkedHashMap<String, List<Long>>()
    val tips = LinkedHashMap<String, TipRecord>()
    val tours = LinkedHashMap<String, TourRecord>()
    for (i in 1 until lines.size) {
        val parts = lines[i].split('\t')
        when (parts[0]) {
            "I" -> if (parts.size >= 2) installTime = parts[1].toLongOrNull() ?: 0L
            "E" ->
                if (parts.size >= 3) {
                    val id = unescapeField(parts[1])
                    val times =
                        if (parts[2].isEmpty()) emptyList()
                        else parts[2].split(',').mapNotNull { it.toLongOrNull() }
                    events[id] = times
                }
            "P" ->
                if (parts.size >= 5) {
                    val id = unescapeField(parts[1])
                    val count = parts[2].toIntOrNull() ?: 0
                    val last = parts[3].toLongOrNull() ?: 0L
                    val reason =
                        parts[4]
                            .takeIf { it.isNotEmpty() }
                            ?.let { runCatching { InvalidationReason.valueOf(it) }.getOrNull() }
                    tips[id] = TipRecord(count, last, reason)
                }
            "T" ->
                if (parts.size >= 5) {
                    val id = unescapeField(parts[1])
                    val completed = parts[2] == "1"
                    val step = parts[3].toIntOrNull() ?: 0
                    val skipped = parts[4] == "1"
                    tours[id] = TourRecord(completed, step, skipped)
                }
        }
    }
    return TipSnapshot(installTime, events, tips, tours)
}

private fun escapeField(s: String): String =
    s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

private fun unescapeField(s: String): String =
    buildString(s.length) {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    't' -> append('\t')
                    'n' -> append('\n')
                    '\\' -> append('\\')
                    else -> append(s[i + 1])
                }
                i += 2
            } else {
                append(c)
                i++
            }
        }
    }
