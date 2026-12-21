package dev.spofify.mobile.feature.personal

import dev.spofify.mobile.core.personal.PersonalCoverage
import dev.spofify.mobile.core.personal.PersonalHistoryEntry
import dev.spofify.mobile.core.personal.PersonalTrack
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class DaybookDatesTest {
    private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
    private val day = DateTimeFormatter.ofPattern("MMM d", Locale.US)

    @Test fun dayBoundariesUsePlayedAtInTheCurrentZoneNotUploadOrUtcDate() {
        val entries = listOf(event("first", "2026-03-08T08:03:00Z"), event("second", "2026-03-08T07:56:00Z"))
        val today = LocalDate.of(2026, 3, 8)
        val local = recentPlays(entries, ZoneId.of("America/Los_Angeles"), clock)
        assertEquals(listOf("00:03", "23:56"), local.map { it.time })
        assertEquals(DayLabel("Today", "Sun · Mar 8"), local.first().day.dayLabel(today, Locale.US, day))
        assertEquals(DayLabel("Yesterday", "Sat · Mar 7"), local.last().day.dayLabel(today, Locale.US, day))
        assertEquals(DayLabel("Saturday", "Mar 7"), local.last().day.dayLabel(today.plusDays(1), Locale.US, day))
        assertEquals(listOf(today, today), recentPlays(entries, ZoneOffset.UTC, clock).map { it.day })
    }

    @Test fun bannerFitsFullRowsIncludingOnlyActualDayBreaks() {
        val today = LocalDate.of(2026, 12, 21)
        val days = List(12) { today.minusDays(it.toLong() / 4) }
        val recent = fitDaybookHeading(680, 110, 72..144, 63, 44, days)
        assertEquals(680, recent + 8 * 63 + 2 * 44)
        val ranked = fitDaybookHeading(619, 100, 72..144, 63, 44, null)
        assertEquals(619, ranked + 8 * 63)
        assertEquals(110, fitDaybookHeading(680, 110, 72..144, 63, 44, days.take(2)))
    }

    @Test fun clockRollbackAndTiesNeverReorderPlays() {
        val entries = listOf(event("z", "2026-11-01T06:05:00Z"), event("a", "2026-11-01T06:05:00Z"),
            event("b", "2026-11-01T05:55:00Z"))
        val rows = recentPlays(entries, ZoneId.of("America/New_York"), clock)
        assertEquals(listOf("01:05", "01:05", "01:55"), rows.map { it.time })
        assertEquals(entries, rows.map { it.entry })
    }

    private fun event(id: String, playedAt: String) = PersonalHistoryEntry(id, playedAt,
        PersonalTrack("track", id, "Track $id", true, PersonalCoverage(1, 1, 1)), receivedAt = "2026-11-14T00:00:00Z")
}
