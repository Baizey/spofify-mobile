package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.http.AudioStream
import dev.spofify.mobile.core.http.FeatureResponse
import dev.spofify.mobile.core.http.FeatureTransport
import dev.spofify.mobile.core.origin.ServerOrigin
import dev.spofify.mobile.core.playback.PlaybackConnection
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HistoryCalendarClientTest {
    @Test fun v1TopUsesOnlyExactAuthenticatedGetsEvenWhenUnsupported() = runTest {
        val origin = ServerOrigin.parse("https://history.example")
        val identity = SessionSummary("one", "Listener", "user", "csrf-fixture")
        val cookie = "__Host-spofify_session=fixture; Path=/; Secure; HttpOnly"
        val transport = Transport(origin, identity, cookie)
        val sessions = SessionRepository(object : SessionStore {
            override fun read() = StoredSession(origin.value, cookie, identity, null)
            override fun write(value: StoredSession?) = Unit
        }, object : LoginStore {
            override fun read(): RememberedLogin? = null
            override fun write(value: RememberedLogin) = Unit
        }, AuthApiFactory { transport }, backgroundScope, StandardTestDispatcher(testScheduler))
        sessions.start()
        runCurrent()
        val grant = requireNotNull(sessions.onlineGrant.value)
        val client = HistoryCalendarClient(sessions, grant.identity)
        val key = HistoryTopKey(null, HistoryTopKind.TRACKS, "+05:30")
        val result = client.top(grant, key)
        assertEquals(key, result.key)
        assertNull(result.startAt)
        transport.status = 404
        val error = runCatching { client.top(grant, key) }.exceptionOrNull() as HistoryCalendarHttpFailure
        assertEquals(404, error.status)
        assertFalse(error.temporary)
        assertEquals(grant, sessions.onlineGrant.value)
        assertEquals(2, transport.reads)
        transport.status = 200
        val week = client.week(grant, key.timeZone)
        assertEquals("2024-02-29", week.today.toString())
        assertEquals(listOf(0L, 1L, 2L, 1L, 3L, 4L, 50L), week.counts)
        assertTrue(runCatching { client.week(grant, "+15:00") }.isFailure)
        assertEquals(3, transport.reads)
        sessions.refresh()
        runCurrent()
        assertTrue(runCatching { client.week(grant, "UTC") }.isFailure)
        assertEquals(3, transport.reads)
    }

    @Test fun weekRequiresExactlySevenNonnegativeIntegersAndServerCalendarDate() {
        val valid = """{"today":"2024-02-29","counts":[0,1,2,1,3,4,50]}"""
        for (bad in listOf(valid.replace("2024", "2023"), valid.replace(",50", ""), valid.replace("50", "50,0"),
            valid.replace("50", "-1"), valid.replace("50", "1.0"), valid.replace("50", "\"50\""),
            valid.replace("{", "{\"extra\":true,"), valid.replace("{", "{\"today\":null,"))) {
            assertTrue(bad, runCatching { decodeHistoryWeek(bad.encodeToByteArray()) }.isFailure)
        }
    }

    private class Transport(override val origin: ServerOrigin, private val identity: SessionSummary,
        private val expectedCookie: String) : AuthApi, FeatureTransport {
        var reads = 0
        var status = 200
        override fun cancel() = Unit
        override fun validateCookie(cookie: String) = Unit
        override suspend fun login(username: String, password: String): AuthReply = error("no login needed")
        override suspend fun session(cookie: String) = AuthReply(identity, null, null)
        override suspend fun logout(cookie: String, csrfToken: String) = error("no logout needed")
        override suspend fun get(segments: List<String>, query: List<Pair<String, String>>, cookie: String, artwork: Boolean,
            preserveUnavailableBody: Boolean, onHeaders: (Int, String?) -> Unit): FeatureResponse {
            assertEquals(expectedCookie, cookie)
            assertFalse(artwork)
            reads++
            onHeaders(status, null)
            val json = if (segments == listOf("api", "me", "history", "v1", "week")) {
                assertEquals(listOf("timeZone" to "+05:30"), query)
                """{"today":"2024-02-29","counts":[0,1,2,1,3,4,50]}"""
            } else {
                assertEquals(listOf("api", "me", "history", "v1", "top"), segments)
                assertEquals(listOf("period" to "all", "kind" to "tracks", "timeZone" to "+05:30"), query)
                """{"period":"all","kind":"tracks","timeZone":"+05:30","asOf":"2026-03-20T14:10:42Z","totalPlays":0,"items":[]}"""
            }
            return FeatureResponse(status, json.toByteArray(), "application/json")
        }
        override suspend fun mutate(segments: List<String>, method: String, body: String, cookie: String,
            csrfToken: String, onHeaders: (Int, String?) -> Unit): FeatureResponse = error("History Top is read-only")
        override suspend fun socket(cookie: String, hello: String, authority: FeatureAuthority,
            onHeaders: (Int, String?) -> Unit): PlaybackConnection = error("no socket")
        override suspend fun audio(trackId: String, position: Long, length: Long?, cookie: String, authority: FeatureAuthority,
            onHeaders: (Int, String?) -> Unit): AudioStream = error("no audio")
    }
}
