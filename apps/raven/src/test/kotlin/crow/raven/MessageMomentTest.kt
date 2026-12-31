package crow.raven

import crow.raven.ravens.dayTitle
import crow.raven.ravens.messageMoment
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlin.test.assertEquals
import org.junit.Test

class MessageMomentTest {
    private val zone = ZoneId.of("Europe/Lisbon")
    private val now = LocalDateTime.of(2026, 12, 31, 9, 30)

    private fun moment(at: LocalDateTime, use24Hour: Boolean = true): String {
        fun ms(time: LocalDateTime) = time.atZone(zone).toInstant().toEpochMilli()
        return messageMoment(ms(at), ms(now), use24Hour, zone, Locale.UK)
    }

    @Test
    fun theFurtherBackTheLessExact() {
        assertEquals("08:05", moment(now.withHour(8).withMinute(5)))
        assertEquals("Yesterday", moment(now.minusDays(1).withHour(23)), "by the date, not 24 hours")
        assertEquals("Friday", moment(now.minusDays(6)))
        assertEquals("24 Dec", moment(now.minusDays(7)))
        assertEquals("31 Dec 2025", moment(now.minusYears(1)))
    }

    @Test
    fun aDaysHeadingNamesTheDay() {
        fun ms(time: LocalDateTime) = time.atZone(zone).toInstant().toEpochMilli()
        fun title(at: LocalDateTime) = dayTitle(ms(at), ms(now), zone, Locale.UK)
        assertEquals("Today", title(now.withHour(0).withMinute(0)))
        assertEquals("Today", title(now.plusDays(1)))
        assertEquals("Yesterday", title(now.minusDays(1).withHour(23)))
        assertEquals("24 Dec", title(now.minusDays(7)))
    }

    @Test
    fun followsThePhonesClock() {
        assertEquals("8:05", moment(now.withHour(8).withMinute(5), use24Hour = false).take(4))
    }

    @Test
    fun aClockSetBackNeverSaysTomorrow() {
        assertEquals("10:30", moment(now.plusHours(1)))
        assertEquals("09:30", moment(now.plusDays(2)))
    }
}
