package crow.raven.ravens

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * When something was last said, as short as it can be and still be clear: the time today, then
 * "Yesterday", the weekday within a week, and the date before that (with its year once that's not
 * this one).
 */
internal fun messageMoment(
    atMs: Long,
    nowMs: Long,
    use24Hour: Boolean,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String {
    val at = Instant.ofEpochMilli(atMs).atZone(zone)
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val days = ChronoUnit.DAYS.between(at.toLocalDate(), today)
    val pattern =
        when {
            days <= 0L -> if (use24Hour) "HH:mm" else "h:mm a"
            days == 1L -> return "Yesterday"
            days < 7L -> "EEEE"
            at.year == today.year -> "d MMM"
            else -> "d MMM yyyy"
        }
    return DateTimeFormatter.ofPattern(pattern, locale).format(at)
}
