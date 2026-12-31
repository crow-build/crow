package crow.raven

import crow.raven.data.MediaItem
import crow.raven.media.mediaSections
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlin.test.assertEquals
import org.junit.Test

class MediaSectionsTest {
    private val zone = ZoneId.of("Europe/Lisbon")
    private val now = LocalDateTime.of(2026, 3, 10, 9, 0)

    private fun ms(time: LocalDateTime) = time.atZone(zone).toInstant().toEpochMilli()

    private fun image(id: String, at: LocalDateTime) =
        MediaItem(id, "t", "m", "a crow", "model", 1, 1, "/none", ms(at))

    @Test
    fun imagesAreGroupedByWhenTheyWereMadeNewestFirst() {
        val items =
            listOf(
                image("now", now),
                image("early", now.withHour(0)),
                image("yesterday", now.minusDays(1).withHour(23)),
                image("six", now.minusDays(6)),
                image("week", now.minusDays(7)),
                image("february", now.minusMonths(1)),
                image("march-before", now.minusYears(1)),
            )
        val sections = mediaSections(items, ms(now), zone, Locale.UK)
        assertEquals(
            listOf(
                "Today" to listOf("now", "early"),
                "Last 7 days" to listOf("yesterday", "six"),
                "March" to listOf("week"),
                "February" to listOf("february"),
                "March 2025" to listOf("march-before"),
            ),
            sections.map { s -> s.title to s.items.map { it.id } },
        )
    }

    @Test
    fun aClockSetBackKeepsNewImagesUnderToday() {
        assertEquals("Today", mediaSections(listOf(image("a", now.plusDays(2))), ms(now), zone).single().title)
    }
}
