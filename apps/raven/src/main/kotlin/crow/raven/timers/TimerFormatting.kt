package crow.raven.timers

import crow.agent.AgentTimer
import crow.agent.TimerSchedule
import crow.agent.TimerStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Pure formatting helpers for Raven's timers UI (`RAVEN-R6.md` §4). Kept UI- and Android-free so
 * every formatting rule is fast-tested on the JVM.
 */
internal object TimerFormatting {
    /** Short count label shown on the raven editor's Timers row. */
    fun countSummary(timers: List<AgentTimer>): String {
        if (timers.isEmpty()) return "None"
        val total = if (timers.size == 1) "1 timer" else "${timers.size} timers"
        val paused = timers.count { it.status == TimerStatus.Paused }
        return if (paused > 0) "$total · $paused paused" else total
    }

    /** Formats [nextAtMillis] in the person's local [zone] relative to [nowMillis]. */
    fun formatNextTime(
        nextAtMillis: Long,
        nowMillis: Long,
        zone: ZoneId,
        locale: Locale = Locale.getDefault(),
    ): String {
        val next = Instant.ofEpochMilli(nextAtMillis).atZone(zone)
        val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
        // The locale's own clock (12- or 24-hour), as the rest of the phone shows it.
        val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(next)
        val nextDate = next.toLocalDate()
        val today = now.toLocalDate()
        return when {
            nextDate == today -> "Today, $time"
            nextDate == today.plusDays(1) -> "Tomorrow, $time"
            next.year == now.year -> {
                val date = DateTimeFormatter.ofPattern("MMM d", locale).format(next)
                "$date, $time"
            }
            else -> {
                val date = DateTimeFormatter.ofPattern("MMM d, yyyy", locale).format(next)
                "$date, $time"
            }
        }
    }

    /** Human-readable repeat interval for [schedule]. */
    fun formatSchedule(schedule: TimerSchedule): String =
        when (schedule) {
            is TimerSchedule.OneShot -> "One-time"
            is TimerSchedule.Recurring -> formatIntervalMinutes(schedule.everyMinutes)
        }

    /** Human-readable exactness label (`"Exact"` vs `"Flexible"`). */
    fun formatPrecision(exact: Boolean): String = if (exact) "Exact" else "Flexible"

    /** Combined schedule + precision metadata line for a timer row. */
    fun formatDetailsLine(timer: AgentTimer): String =
        "${formatSchedule(timer.schedule)} · ${formatPrecision(timer.exact)}"

    /** Explanation shown when [timer] was auto-paused after consecutive failures, or `null`. */
    fun formatPauseNotice(timer: AgentTimer): String? {
        if (timer.status != TimerStatus.Paused) return null
        return timer.pauseReason?.takeIf { it.isNotBlank() }
            ?: "Paused after ${timer.consecutiveFailures} failed runs"
    }

    private fun formatIntervalMinutes(minutes: Int): String =
        when {
            minutes == 1440 -> "Every day"
            minutes % 1440 == 0 -> "Every ${minutes / 1440} days"
            minutes == 60 -> "Every hour"
            minutes % 60 == 0 -> "Every ${minutes / 60} hours"
            minutes > 60 -> "Every ${minutes / 60}h ${minutes % 60}m"
            else -> "Every $minutes min"
        }
}
