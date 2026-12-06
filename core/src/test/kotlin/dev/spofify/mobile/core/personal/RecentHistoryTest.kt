package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.http.AudioStream
import dev.spofify.mobile.core.http.FeatureResponse
import dev.spofify.mobile.core.http.FeatureTransport
import dev.spofify.mobile.core.origin.ServerOrigin
import dev.spofify.mobile.core.playback.PlaybackConnection
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecentHistoryTest {
    @get:Rule val folder = TemporaryFolder()
    private val at = Instant.parse("2026-02-01T00:00:00Z")
    private fun row(id: String, trackId: String, nanos: Long, origin: String? = null, audio: Boolean = true) =
        PersonalHistoryEntry(id, at.plusNanos(nanos).toString(), PersonalTrack("track", trackId, "Same title", audio,
            PersonalCoverage(1, if (audio) 1 else 0, 0)), origin)

    @Test fun exactIdentityReconcilesBeforeNanosSortTrackDedupAndLimit() {
        val first100 = (100 downTo 1).map { row("feed-$it", "track-$it", it.toLong()) }
        val offlineSameId = row("shared-event", "offline-event-track", 199, "offline")
        // Same event ID with normal online omission is distinct from offline origin.
        val newerServer = row("shared-event", "track-100", 200)
        val metadataMissing = row("gone", "missing", 198).copy(metadataMissing = true)
        val unplayable = row("no-audio", "no-audio", 197, audio = false)
        val projected = recentHistoryRows(RecentHistorySnapshot(listOf(newerServer, metadataMissing, unplayable) + first100.drop(1).take(97)),
            PersonalCacheSnapshot(localPlays = listOf(newerServer.copy(playedAt = at.plusNanos(300).toString()),
                offlineSameId, row("repeat", "track-100", 190))), online = true, verifiedLocalIds = emptySet())!!
        assertEquals(listOf("track-100", "offline-event-track", "missing", "no-audio") + (99 downTo 4).map { "track-$it" },
            projected.map { it.track.id })
        assertEquals(newerServer, projected.first())
        assertEquals(offlineSameId, projected[1])
        assertTrue(projected[2].metadataMissing)
        assertFalse(projected[2].track.hasAudio)
        assertFalse(projected[3].track.hasAudio)
        assertEquals(setOf("Same title"), projected.map { it.track.name }.toSet())
    }

    @Test fun fullSnapshotSupersedesAnOlderRemoteTailIncludingWhenEmpty() {
        val first = row("event-z", "track", 1)
        val second = row("event-a", "second", 1)
        val cached = PersonalCacheSnapshot(recent = listOf(row("old-only", "previously-cleared", 3),
            first.copy(playedAt = at.plusNanos(2).toString())), recentAt = 1)
        val full = RecentHistorySnapshot(listOf(first, second))
        assertEquals(full.items, recentHistoryRows(full, cached, true, emptySet()))
        val empty = RecentHistorySnapshot(emptyList())
        assertEquals(emptyList<PersonalHistoryEntry>(), recentHistoryRows(empty, cached, true, emptySet()))
        val local = row("local-only", "local", 4, "offline")
        assertEquals(listOf(local), recentHistoryRows(empty, cached.copy(localPlays = listOf(local)), true, emptySet()))
        assertEquals(cached.recent, recentHistoryRows(null, cached, true, emptySet()))
        assertEquals(listOf(local), recentHistoryRows(null, cached.copy(recentAt = null, localPlays = listOf(local)), true, emptySet()))
        val staleEmpty = cached.copy(recent = emptyList())
        assertNull(recentHistoryRows(null, staleEmpty, false, emptySet()))
        assertEquals(empty.items, recentHistoryRows(null, staleEmpty, true, emptySet(), legacyCurrent = true))
        assertEquals(empty.items, recentHistoryRows(null, staleEmpty.copy(historyReset = 1), false, emptySet()))
    }

    @Test fun offlineRequiresVerifiedAudio() {
        val old = row("event", "track", 1).copy(metadataMissing = true)
        val full = RecentHistorySnapshot(listOf(old))
        val legacy = PersonalCacheSnapshot()
        assertFalse(recentHistoryRows(full, legacy, false, emptySet())!!.single().track.hasAudio)
        assertEquals(old, recentHistoryRows(full, legacy, false, setOf("track"))!!.single())
        assertNull(recentHistoryRows(null, legacy, false, emptySet()))
    }

    @Test fun diskScopeIsExactOriginAndImmutableAccountAndClearRemovesTheSnapshot() {
        val identity = AccountIdentity("https://example.test:8443", "account-a", "same-name", 1)
        val disk = PersonalCacheFile(folder.root, identity)
        val complete = RecentHistorySnapshot(listOf(row("event", "song", 7)))
        assertNull(disk.read().recentV1)
        disk.write(PersonalCacheSnapshot(recentV1 = complete))
        assertEquals(complete, PersonalCacheFile(folder.root, identity.copy(username = "renamed", incarnation = 2)).read().recentV1)
        assertNull(PersonalCacheFile(folder.root, identity.copy(accountId = "account-b")).read().recentV1)
        assertNull(PersonalCacheFile(folder.root, identity.copy(origin = "https://example.test")).read().recentV1)
        disk.write(PersonalCacheSnapshot()) { /* Refuse a retired commit. */ }
        assertEquals(complete, disk.read().recentV1)
        disk.write(PersonalCacheSnapshot(historyReset = 1))
        assertNull(PersonalCacheFile(folder.root, identity).read().recentV1)
    }

    @Test fun sessionOwnedTransportUsesExactGetAndOnlyAcceptsCompleteListenerRows() = runBlocking {
        val origin = ServerOrigin.parse("https://recent-fixture.test:8443")
        val cookie = "__Host-spofify_session=fixture-token; Path=/; HttpOnly; Secure"
        val account = SessionSummary("account", "fixture-user", "user", "fixture-csrf")
        val saved = StoredSession(origin.value, cookie, account)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var reply = json("{}")
        var requests = 0
        val sessions = SessionRepository(object : SessionStore {
            override fun read() = saved
            override fun write(value: StoredSession?) = Unit
        }, object : LoginStore {
            override fun read(): RememberedLogin? = null
            override fun write(value: RememberedLogin) = Unit
        }, AuthApiFactory { server ->
            assertEquals(origin, server)
            object : AuthApi, FeatureTransport {
                override val origin = server
                override fun validateCookie(cookie: String) = Unit
                override fun cancel() = Unit
                override suspend fun session(cookie: String) = AuthReply(account, null, null)
                override suspend fun login(username: String, password: String): AuthReply = error("Unexpected sign-in")
                override suspend fun logout(cookie: String, csrfToken: String) = Unit
                override suspend fun get(segments: List<String>, query: List<Pair<String, String>>, cookie: String,
                    artwork: Boolean, preserveUnavailableBody: Boolean, onHeaders: (Int, String?) -> Unit): FeatureResponse {
                    requests++
                    assertEquals(listOf("api", "me", "history", "v1", "recent"), segments)
                    assertTrue(query.isEmpty())
                    assertEquals(saved.cookie, cookie)
                    assertFalse(artwork)
                    onHeaders(reply.status, null)
                    return reply
                }
                override suspend fun mutate(segments: List<String>, method: String, body: String, cookie: String,
                    csrfToken: String, onHeaders: (Int, String?) -> Unit): FeatureResponse = error("Unexpected write")
                override suspend fun socket(cookie: String, hello: String, authority: FeatureAuthority,
                    onHeaders: (Int, String?) -> Unit): PlaybackConnection = error("Unexpected socket")
                override suspend fun audio(trackId: String, position: Long, length: Long?, cookie: String,
                    authority: FeatureAuthority, onHeaders: (Int, String?) -> Unit): AudioStream = error("Unexpected audio")
            }
        }, scope)
        try {
            sessions.start()
            val grant = withTimeout(3_000) { sessions.onlineGrant.first { it != null } }!!
            val api = RecentHistoryClient(sessions, grant.identity)
            val retired = RecentHistoryClient(sessions, grant.identity.copy(accountId = "different"))
            assertTrue(runCatching { retired.read(grant) }.exceptionOrNull() is CancellationException)
            assertEquals(0, requests)
            val full = RecentHistorySnapshot((100 downTo 1).map {
                row("event-$it", "track-$it", it.toLong(), if (it == 100) "offline" else null)
            })
            reply = json(Json.encodeToString(full))
            assertEquals(full, api.read(grant))
            assertEquals(1, requests)
            for (body in listOf("{}", "{\"items\":[],\"total\":0}", "{\"items\":null}",
                "{\"items\":${Json.encodeToString(full.items.reversed())}}",
                "{\"items\":${Json.encodeToString(full.items + full.items.last().copy(id = "duplicate"))}}",
                "{\"items\":${Json.encodeToString(listOf(full.items[0], full.items[1].copy(track = full.items[0].track)))}}",
                "{\"items\":${Json.encodeToString(listOf(full.items[0].copy(playedAt = "2026-02-01T01:00:00+01:00")))}}")) {
                reply = json(body)
                assertTrue(runCatching { api.read(grant) }.exceptionOrNull() is IllegalArgumentException)
            }
            reply = json("{}", status = 404)
            assertNull(api.read(grant))
            reply = json("{\"items\":[]}", status = 201)
            assertNull(api.read(grant))
            reply = json("{}", status = 503, retry = 1000)
            val failure = runCatching { api.read(grant) }.exceptionOrNull() as RecentHistoryUnavailable
            assertEquals(1000L, failure.retryAfterMs)
            reply = json("{\"items\":[]}")
            assertEquals(RecentHistorySnapshot(emptyList()), api.read(grant))
        } finally { scope.cancel(); scope.coroutineContext.job.join() }
    }

    private fun json(body: String, status: Int = 200, retry: Long? = null) =
        FeatureResponse(status, body.toByteArray(), "application/json", retry)
}
