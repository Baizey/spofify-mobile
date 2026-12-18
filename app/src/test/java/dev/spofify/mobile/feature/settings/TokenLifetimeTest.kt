package dev.spofify.mobile.feature.settings

import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test

class TokenLifetimeTest {
    @Test fun durationsUseLocalCalendarAndUnixSeconds() {
        val now = ZonedDateTime.of(2028, 2, 29, 15, 20, 1, 0, ZoneId.of("America/New_York"))
        assertEquals(now.plusDays(30).toEpochSecond(), TokenLifetime.MONTH.expiry(now, null))
        assertEquals(now.plusDays(90).toEpochSecond(), TokenLifetime.QUARTER.expiry(now, null))
        assertEquals(now.withYear(2029).toEpochSecond(), TokenLifetime.YEAR.expiry(now, null))
        assertNull(TokenLifetime.NEVER.expiry(now, null))
        assertTrue(runCatching { TokenLifetime.CUSTOM.expiry(now, null) }.isFailure)
    }

    @Test fun pickerRepresentsACalendarDayNotAnInstantInTheUserZone() {
        val day = LocalDate.of(2028, 4, 17)
        val selection = pickerDate(day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
        for (zone in listOf("America/New_York", "Pacific/Auckland")) {
            val midnight = day.atStartOfDay(ZoneId.of(zone))
            assertEquals(midnight.toEpochSecond(), TokenLifetime.CUSTOM.expiry(midnight.minusDays(1), selection))
        }
    }
}
