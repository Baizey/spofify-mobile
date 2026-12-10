package dev.spofify.mobile.core.personal

import java.time.Instant
import java.time.ZoneId
import okhttp3.HttpUrl
import org.junit.Assert.*
import org.junit.Test

class CalendarHistoryTest {
    @Test fun periodsFollowDeviceZoneAcrossMonthAndYearBoundaries() {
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
        assertThrows(IllegalArgumentException::class.java) {
            decodeHistoryTop(top("tracks", "[]"), key(HistoryTopKind.TRACKS).copy(timeZone = "UTC"))
        }
        val overCap = (1..101).joinToString(",", "[", "]") { """{"id":"$it","name":"Genre","plays":1}""" }
        assertThrows(IllegalArgumentException::class.java) { decodeHistoryTop(top("genres", overCap), key(HistoryTopKind.GENRES)) }
    }

    @Test fun validatesExactZoneAndEncodedPositiveOffset() {
        assertEquals("America/New_York", historyRequestZone(ZoneId.of("America/New_York")))
        assertEquals("Etc/GMT+5", historyRequestZone(ZoneId.of("Etc/GMT+5")))
        assertEquals("UTC", historyRequestZone(ZoneId.of("UTC")))
        assertEquals("+05:30", historyRequestZone(ZoneId.of("GMT+05:30")))
        assertEquals("-14:00", historyRequestZone(ZoneId.of("-14:00")))
        assertNull(historyRequestZone(ZoneId.of("+14:01")))
        assertNull(historyRequestZone(ZoneId.of("+05:30:01")))
        val all = HistoryTopKey(null, HistoryTopKind.TRACKS, "+05:30")
        val url = HttpUrl.Builder().scheme("https").host("fixture.example").apply {
            all.query.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()
        assertEquals("period=all&kind=tracks&timeZone=%2B05%3A30", url.encodedQuery)
        assertEquals("+05:30", url.queryParameter("timeZone"))
        assertThrows(IllegalArgumentException::class.java) { all.copy(timeZone = "-14:01") }
    }

    @Test fun allTimeRequiresAsOfButProhibitsCalendarBounds() {
        val all = HistoryTopKey(null, HistoryTopKind.TRACKS, "+05:30")
        val body = """{"period":"all","kind":"tracks","timeZone":"+05:30","asOf":"2026-03-20T14:10:42.123Z","totalPlays":0,"items":[]}"""
        val result = decodeHistoryTop(body.toByteArray(), all)
        val artist = all.copy(artistId = "artist:a & b")
        assertEquals("artistId" to artist.artistId, artist.query.last())
        val scoped = body.replaceFirst("{", """{"artistId":"artist:a & b",""").toByteArray()
        assertTrue(decodeHistoryTop(scoped, artist).items.isEmpty())
        assertTrue(runCatching { decodeHistoryTop(body.toByteArray(), artist) }.isFailure)
        assertTrue(runCatching { decodeHistoryTop(scoped, all) }.isFailure)
        assertNull(result.startAt)
        assertNull(result.endAt)
        assertEquals(Instant.parse("2026-03-20T14:10:42.123Z"), result.asOf)
        assertThrows(IllegalArgumentException::class.java) {
            decodeHistoryTop(body.replace("\"items\"", "\"startAt\":null,\"items\"").toByteArray(), all)
        }
        assertThrows(IllegalArgumentException::class.java) {
            decodeHistoryTop(body.toByteArray(), all.copy(timeZone = "Asia/Kolkata"))
        }
        assertTrue(runCatching { decodeHistoryTop(body.replace("\"asOf\":\"2026-03-20T14:10:42.123Z\",", "").toByteArray(), all) }.isFailure)
    }

    private fun key(kind: HistoryTopKind) = HistoryTopKey(HistoryPeriod(2026, 3), kind, "America/Los_Angeles")
    private fun top(kind: String, items: String, total: Long = 20) = """{
        "period":"2026-03","kind":"$kind","timeZone":"America/Los_Angeles","startAt":"2026-03-01T08:00:00Z",
        "endAt":"2026-04-01T07:00:00Z","asOf":"2026-03-20T14:10:42.123Z","totalPlays":$total,"items":$items
    }""".toByteArray()
}
