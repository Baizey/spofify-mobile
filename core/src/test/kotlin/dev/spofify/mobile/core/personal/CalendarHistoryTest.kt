package dev.spofify.mobile.core.personal

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class CalendarHistoryTest {
    @Test fun periodsFollowTheAccountAcrossMonthAndYearBoundaries() {
        val boundary = Instant.parse("2026-03-01T08:00:00Z")
        val zone = "America/Los_Angeles"
        assertEquals("2026-03", historyPeriod(boundary.minusNanos(1), "UTC", HistoryUnit.MONTH).wire)
        assertEquals("2026-02", historyPeriod(boundary.minusNanos(1), zone, HistoryUnit.MONTH).wire)
        assertEquals("2026-03", historyPeriod(boundary, zone, HistoryUnit.MONTH).wire)
        assertEquals("2026-03", historyPeriod(boundary.plusNanos(1), zone, HistoryUnit.MONTH).wire)
        assertEquals("2026-01", historyPeriod(boundary, zone, HistoryUnit.MONTH, 2).wire)
        assertEquals("2025-12", historyPeriod(boundary, zone, HistoryUnit.MONTH, 3).wire)
        assertEquals("2024-03", historyPeriod(boundary, zone, HistoryUnit.MONTH, 24).wire)
        val newYear = Instant.parse("2026-01-01T00:01:00Z")
        assertEquals("2026-01", historyPeriod(newYear, "UTC", HistoryUnit.MONTH).wire)
        assertEquals("2025-12", historyPeriod(newYear, zone, HistoryUnit.MONTH).wire)
        assertEquals("2026", historyPeriod(newYear, "UTC", HistoryUnit.YEAR).wire)
        assertEquals("2025", historyPeriod(newYear, zone, HistoryUnit.YEAR).wire)
        assertEquals("2023", historyPeriod(newYear, zone, HistoryUnit.YEAR, 2).wire)
        assertEquals("0001-01", historyPeriod(newYear, zone, HistoryUnit.MONTH, Int.MAX_VALUE).wire)
        assertEquals("2025", historyPeriod(newYear, zone, HistoryUnit.YEAR, -1).wire)
        assertThrows(IllegalArgumentException::class.java) { HistoryPeriod(9999) }
    }

    @Test fun serverOwnsDstBoundsAndTotalBeforeAttribution() {
        val result = decodeHistoryTop(top("genres", "[]", 42), key(HistoryTopKind.GENRES))
        assertEquals(42L, result.totalPlays)
        assertTrue(result.items.isEmpty())
        assertEquals(Instant.parse("2026-03-01T08:00:00Z"), result.startAt)
        assertEquals(Instant.parse("2026-04-01T07:00:00Z"), result.endAt)
    }

    @Test fun keepsExactIdsAndOnlyAcceptsMatchingListenerItems() {
        val song = """{"id":"001","name":"Song","plays":12,"item":{"id":"001","kind":"track","name":"Song","hasAudio":true,"coverage":{"tracks":1,"inLibrary":1}}}"""
        val removed = """{"id":"1","name":"Unavailable track","plays":2,"metadataMissing":true}"""
        val rows = decodeHistoryTop(top("tracks", "[$song,$removed]"), key(HistoryTopKind.TRACKS)).items
        assertEquals(listOf("001", "1"), rows.map { it.id })
        assertNotNull(rows[0].item)
        assertNull(rows[1].item)
        assertTrue(rows[1].metadataMissing)
        for (invalidRows in listOf("[$song,$song]", "[${song.replace("true", "\"true\"")}]",
            "[${removed.replace(":2,", ":\"2\",")}]", "[${removed.replace(":2,", ":21,")}]")) {
            assertTrue(runCatching { decodeHistoryTop(top("tracks", invalidRows), key(HistoryTopKind.TRACKS)) }.isFailure)
        }
        assertThrows(HistoryCalendarZoneChanged::class.java) {
            decodeHistoryTop(top("tracks", "[]"), key(HistoryTopKind.TRACKS).copy(timeZone = "UTC"))
        }
        val overCap = (1..101).joinToString(",", "[", "]") { """{"id":"$it","name":"Genre","plays":1}""" }
        assertThrows(IllegalArgumentException::class.java) { decodeHistoryTop(top("genres", overCap), key(HistoryTopKind.GENRES)) }
    }

    @Test fun validatesIanaZoneAndPositiveNumericRevision() {
        assertEquals(HistoryPreferences("UTC", 1), decodeHistoryPreferences("""{"timeZone":"UTC","revision":1}""".toByteArray()))
        for (invalid in listOf("""{"timeZone":"+08:00","revision":1}""", """{"timeZone":"Local","revision":1}""",
            """{"timeZone":"UTC","revision":"1"}""", """{"timeZone":"UTC","revision":1,"revision":2}""")) {
            assertTrue(runCatching { decodeHistoryPreferences(invalid.toByteArray()) }.isFailure)
        }
    }

    private fun key(kind: HistoryTopKind) = HistoryTopKey(HistoryPeriod(2026, 3), kind, "America/Los_Angeles")
    private fun top(kind: String, items: String, total: Long = 20) = """{
        "period":"2026-03","kind":"$kind","timeZone":"America/Los_Angeles","startAt":"2026-03-01T08:00:00Z",
        "endAt":"2026-04-01T07:00:00Z","asOf":"2026-03-20T14:10:42.123Z","totalPlays":$total,"items":$items
    }""".toByteArray()
}
