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
        around: Boolean = false,
    ): String {
        val next = Instant.ofEpochMilli(nextAtMillis).atZone(zone)
        val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
        // The locale's own clock (12- or 24-hour), as the rest of the phone shows it.
        val clock = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(next)
        val time = if (around) "around $clock" else clock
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

    /**
     * When [timer] runs, in one line: `Tomorrow, 9:05 AM · Every day`. A timer that Android may run a
     * little late says "around". A paused one has no next time, so only how often it ran is left.
     */
    fun formatDetailsLine(
        timer: AgentTimer,
        nowMillis: Long,
        zone: ZoneId,
        locale: Locale = Locale.getDefault(),
    ): String {
        val repeats = timer.schedule.takeIf { it is TimerSchedule.Recurring }?.let(::formatSchedule)
        val next =
            if (timer.status == TimerStatus.Active) {
                formatNextTime(
                    timer.schedule.nextAtMillis,
                    nowMillis,
                    zone,
                    locale,
                    around = !timer.exact,
                )
            } else {
                null
            }
        return listOfNotNull(next, repeats).joinToString(" · ")
    }

    /** Explanation shown when [timer] was auto-paused after consecutive failures, or `null`. */
    fun formatPauseNotice(timer: AgentTimer): String? {
        if (timer.status != TimerStatus.Paused) return null
        val failed = timer.consecutiveFailures
        return if (failed > 0) "Paused: it failed $failed times in a row"
        else timer.pauseReason?.takeIf { it.isNotBlank() } ?: "Paused"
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
