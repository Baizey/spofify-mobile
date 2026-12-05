package dev.spofify.mobile.core.http

import java.time.Instant
import okhttp3.Headers.Companion.headersOf
import org.junit.Assert.*
import org.junit.Test

class RetryAfterTest {
    @Test fun deltaSecondsAndHttpDatesAreNotShortenedOrWrapped() {
        fun parse(value: String) = headersOf("Retry-After", value).retryAfterMs()
        assertEquals(1_000L, parse("1"))
        assertEquals(3_600_000L, parse("3600"))
        assertEquals(0L, parse("000"))
        assertEquals(Long.MAX_VALUE, parse("999999999999999999999"))
        assertEquals(Long.MAX_VALUE, parse(Long.MAX_VALUE.toString()))

        val headers = headersOf("Date", "Wed, 21 Oct 2015 07:28:00 GMT",
            "Retry-After", "Wed, 21 Oct 2015 07:28:05 GMT")
        assertEquals(5_000L, headers.retryAfterMs(Instant.parse("2015-10-21T07:28:03Z").toEpochMilli()))
        assertEquals(0L, headersOf("Retry-After", "Wed, 21 Oct 2015 07:28:05 GMT")
            .retryAfterMs(Instant.parse("2015-10-21T07:28:06Z").toEpochMilli()))
    }

    @Test fun missingDiffersFromMalformedOrAmbiguous() {
        assertNull(headersOf().retryAfterMs())
        for (invalid in listOf("", "-1", "+1", "1, 120", "not-a-date")) {
            assertEquals(Long.MAX_VALUE, headersOf("Retry-After", invalid).retryAfterMs())
        }
        assertEquals(Long.MAX_VALUE, headersOf("Retry-After", "1", "Retry-After", "3600").retryAfterMs())
    }
}
