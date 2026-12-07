package crow.agent.android

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import crow.agent.CalendarBackend
import crow.agent.CalendarEventSummary
import crow.agent.CalendarOutcome
import crow.agent.DeviceDataTools
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Android [CalendarBackend] querying [CalendarContract.Instances.CONTENT_URI] on [io] so recurring
 * events expand accurately across the requested window (`RAVEN-R8.md` §6.1).
 *
 * Checks `READ_CALENDAR` before touching `ContentResolver`, defensively caps the query window to
 * [DeviceDataTools.MAX_CALENDAR_WINDOW_DAYS] (90 days), caps result count to
 * [DeviceDataTools.MAX_CALENDAR_LIMIT] (30), truncates descriptions to
 * [DeviceDataTools.MAX_DESCRIPTION_SNIPPET] (500 characters), and never throws on missing
 * permissions or provider errors.
 *
 * @param context Any context; the application context is used.
 * @param io Background dispatcher where `ContentResolver` queries run.
 * @param zone Time zone used to format non-all-day event timestamps as ISO-8601 offset strings.
 */
public class AndroidCalendarBackend(
    context: Context,
    private val io: CoroutineContext = Dispatchers.IO,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) : CalendarBackend {
    private val app: Context = context.applicationContext ?: context

    override suspend fun listEvents(
        fromMillis: Long,
        toMillis: Long,
        limit: Int,
    ): CalendarOutcome {
        if (!hasReadCalendar()) return CalendarOutcome.PermissionDenied
        if (toMillis <= fromMillis) return CalendarOutcome.Found(emptyList())

        val maxEnd = safeAdd(fromMillis, DeviceDataTools.MAX_CALENDAR_WINDOW_MILLIS)
        val effectiveTo = minOf(toMillis, maxEnd)
        val cap = limit.coerceIn(1, DeviceDataTools.MAX_CALENDAR_LIMIT)

        return withContext(io) {
            try {
                queryInstances(fromMillis, effectiveTo, cap)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: SecurityException) {
                CalendarOutcome.PermissionDenied
            } catch (_: Exception) {
                CalendarOutcome.Unavailable
            }
        }
    }

    private fun hasReadCalendar(): Boolean =
        runCatching {
            app.checkSelfPermission(Manifest.permission.READ_CALENDAR) ==
                PackageManager.PERMISSION_GRANTED
        }
            .getOrDefault(false)

    private fun queryInstances(fromMillis: Long, toMillis: Long, cap: Int): CalendarOutcome {
        val uri =
            CalendarContract.Instances.CONTENT_URI.buildUpon()
                .apply {
                    ContentUris.appendId(this, fromMillis)
                    ContentUris.appendId(this, toMillis)
                }
                .build()

        val cursor =
            app.contentResolver.query(uri, PROJECTION, null, null, SORT_ORDER)
                ?: return CalendarOutcome.Unavailable

        val currentZone = zone()
        val events = ArrayList<CalendarEventSummary>()
        cursor.use { c ->
            val eventIdIdx = c.getColumnIndex(CalendarContract.Instances.EVENT_ID)
            val titleIdx = c.getColumnIndex(CalendarContract.Instances.TITLE)
            val beginIdx = c.getColumnIndex(CalendarContract.Instances.BEGIN)
            val endIdx = c.getColumnIndex(CalendarContract.Instances.END)
            val allDayIdx = c.getColumnIndex(CalendarContract.Instances.ALL_DAY)
            val locationIdx = c.getColumnIndex(CalendarContract.Instances.EVENT_LOCATION)
            val calNameIdx = c.getColumnIndex(CalendarContract.Instances.CALENDAR_DISPLAY_NAME)
            val descIdx = c.getColumnIndex(CalendarContract.Instances.DESCRIPTION)
            if (eventIdIdx < 0 || beginIdx < 0 || endIdx < 0) return CalendarOutcome.Unavailable

            while (c.moveToNext() && events.size < cap) {
                val eventId = c.getLong(eventIdIdx)
                val begin = c.getLong(beginIdx)
                val end = c.getLong(endIdx)
                val allDay = allDayIdx >= 0 && c.getInt(allDayIdx) != 0
                val title =
                    (if (titleIdx >= 0) c.getString(titleIdx)?.trim() else null)
                        .orEmpty()
                        .ifEmpty { "(Untitled event)" }
                val location =
                    if (locationIdx >= 0) c.getString(locationIdx)?.trim()?.ifBlank { null } else null
                val calendarName =
                    if (calNameIdx >= 0) c.getString(calNameIdx)?.trim()?.ifBlank { null } else null
                val descriptionSnippet =
                    if (descIdx >= 0) {
                        c.getString(descIdx)?.trim()?.ifBlank { null }?.let {
                            truncateSnippet(it, DeviceDataTools.MAX_DESCRIPTION_SNIPPET)
                        }
                    } else {
                        null
                    }
                events +=
                    CalendarEventSummary(
                        id = "$eventId:$begin",
                        title = title,
                        startIso = formatInstant(begin, allDay, currentZone),
                        endIso = formatInstant(end, allDay, currentZone),
                        allDay = allDay,
                        location = location,
                        calendarName = calendarName,
                        descriptionSnippet = descriptionSnippet,
                    )
            }
        }
        return CalendarOutcome.Found(events)
    }

    private companion object {
        val PROJECTION =
            arrayOf(
                CalendarContract.Instances.EVENT_ID,
                CalendarContract.Instances.TITLE,
                CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END,
                CalendarContract.Instances.ALL_DAY,
                CalendarContract.Instances.EVENT_LOCATION,
                CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
                CalendarContract.Instances.DESCRIPTION,
            )

        const val SORT_ORDER = "${CalendarContract.Instances.BEGIN} ASC"

        fun formatInstant(millis: Long, allDay: Boolean, zone: ZoneId): String =
            if (allDay) {
                Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate().toString()
            } else {
                Instant.ofEpochMilli(millis).atZone(zone).toOffsetDateTime().toString()
            }

        fun truncateSnippet(text: String, maxChars: Int): String =
            if (text.length <= maxChars) text else text.take(maxChars - 1) + "…"

        fun safeAdd(base: Long, delta: Long): Long =
            try {
                Math.addExact(base, delta)
            } catch (_: ArithmeticException) {
                Long.MAX_VALUE
            }
    }
}
