package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.http.OkHttpAuthApi
import dev.spofify.mobile.core.http.loopbackServer
import dev.spofify.mobile.core.origin.ServerOrigin
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test

class RulePlaylistClientTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun changingDraftKeepsTheCooldownButCancelsObsoletePreviewRetries() = runTest {
        val grant = OnlineGrant(AccountIdentity("https://example.test", "id", "listener", 1), 1)
        val recovery = PersonalReadRecovery { testScheduler.currentTime }
        var old = 0
        val obsolete = launch {
            recovery.read(grant) {
                old++
                throw RulePlaylistFailure("EVALUATION_BUSY", 429, 10_000)
            }
        }
        runCurrent()
        obsolete.cancelAndJoin()
        var calls = 0
        val latest = async {
            recovery.read(grant) {
                if (++calls < 4) throw RulePlaylistFailure("UNAVAILABLE", 503)
                "current"
            }
        }
        advanceTimeBy(9_999)
        assertEquals(0, calls)
        advanceTimeBy(14_002)
        assertTrue(latest.isCompleted)
        assertEquals("current", latest.await())
        assertEquals(4, calls)
        assertEquals(1, old)
    }

    private fun json(body: String, status: Int = 200) = MockResponse().setResponseCode(status)
        .setHeader("Content-Type", "application/json").setBody(body)

    @Test fun authenticatedSourcesAndReadOnlyPreviewsHandlePagingAndBusyAdmission() = runBlocking {
        loopbackServer().use { server ->
            server.start()
            val origin = ServerOrigin.parse(server.url("/").toString())
            val session = SessionSummary("account", "fixture", "user", "fixture-csrf")
            val cookie = "spofify_session=fixture-token; Path=/; HttpOnly; Expires=Tue, 01 Jan 2030 00:00:00 GMT"
            val transport = OkHttpAuthApi.defaultClient()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val sessions = SessionRepository(object : SessionStore {
                override fun read() = StoredSession(origin.value, cookie, session)
                override fun write(value: StoredSession?) = Unit
            }, object : LoginStore {
                override fun read(): RememberedLogin? = null
                override fun write(value: RememberedLogin) = Unit
            }, AuthApiFactory { OkHttpAuthApi(it, transport) }, scope)
            fun next() = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            try {
                server.enqueue(json("""{"accountId":"account","username":"fixture","role":"user","csrfToken":"fixture-csrf"}"""))
                sessions.start()
                val grant = withTimeout(3000) { sessions.onlineGrant.first { it != null } }!!
                assertEquals("/api/auth/session", next().path)
                val client = RulePlaylistClient(sessions, grant.identity)
                val skipped = (1..100).joinToString(",") {
                    """{"id":"p$it","name":"Waiting","state":"not-ready","trackCount":null,"savedAt":null}"""
                }
                server.enqueue(json("""{"limit":100,"offset":0,"total":101,"items":[$skipped]}"""))
                server.enqueue(json("""{"limit":100,"offset":100,"total":101,"items":[
                    {"id":"last","name":"Night bus","state":"ready","trackCount":12,"savedAt":"2026-03-20T14:10:42Z"}]}"""))
                assertEquals(listOf(TrackedRuleSource("last", "Night bus", 12)), client.sources())
                for (offset in listOf(0, 100)) {
                    val request = next()
                    assertEquals("GET", request.method)
                    assertEquals("/api/me/playlists/sources?limit=100&offset=$offset", request.path)
                    assertEquals("spofify_session=fixture-token", request.getHeader("Cookie"))
                }
                val draft = RuleDefinition()
                server.enqueue(json("""{"error":{"code":"EVALUATION_BUSY"}}""", 429).setHeader("Retry-After", "0"))
                server.enqueue(json("""{"complete":true,"items":[],"total":0,"availableTotal":0,"limit":40,
                    "revision":null,"fence":"current","nextCursor":null}"""))
                assertEquals(0L, client.preview(draft).total)
                repeat(2) {
                    val request = next()
                    assertEquals("POST", request.method)
                    assertEquals("/api/me/playlists/preview", request.path)
                    assertEquals("fixture-csrf", request.getHeader("X-CSRF-Token"))
                    assertEquals(previewRequest(draft, null, null, null), request.body.readUtf8())
                }
                server.enqueue(json("""{"error":{"code":"REVISION_CONFLICT"}}""", 409))
                val error = runCatching { client.preview(draft, "target", 2L) }.exceptionOrNull()
                assertEquals("REVISION_CONFLICT", (error as RulePlaylistFailure).code)
                assertEquals(6, server.requestCount)
            } finally {
                scope.cancel()
                scope.coroutineContext.job.join()
                transport.connectionPool.evictAll()
                transport.dispatcher.executorService.shutdownNow()
            }
        }
    }
}
