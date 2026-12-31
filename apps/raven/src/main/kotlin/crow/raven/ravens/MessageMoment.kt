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
            days <= 0L -> return clockTime(atMs, use24Hour, zone, locale)
            days == 1L -> return "Yesterday"
            days < 7L -> "EEEE"
            at.year == today.year -> "d MMM"
            else -> "d MMM yyyy"
        }
    return DateTimeFormatter.ofPattern(pattern, locale).format(at)
}

/** The time of day something happened. */
internal fun clockTime(
    atMs: Long,
    use24Hour: Boolean,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String =
    DateTimeFormatter.ofPattern(if (use24Hour) "HH:mm" else "h:mm a", locale)
        .format(Instant.ofEpochMilli(atMs).atZone(zone))

/** The day something happened, as a heading over that day: "Today", then as [messageMoment]. */
internal fun dayTitle(
    atMs: Long,
    nowMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String {
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    return if (Instant.ofEpochMilli(atMs).atZone(zone).toLocalDate() < today) {
        messageMoment(atMs, nowMs, use24Hour = false, zone, locale)
    } else {
        "Today"
    }
}
