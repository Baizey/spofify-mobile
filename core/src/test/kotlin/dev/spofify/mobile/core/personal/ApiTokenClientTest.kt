package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.http.OkHttpAuthApiFactory
import dev.spofify.mobile.core.http.loopbackServer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class ApiTokenClientTest {
    private val summary = """{"accountId":"fixture","username":"listener","role":"user","csrfToken":"synthetic"}"""
    private val token = """{"id":"A.1-~_","name":"Home 🎵","permissions":["write"],"createdAt":1791000000,"expiresAt":null,"lastUsedAt":null}"""
    private val read = setOf(TokenPermission.READ)
    private fun json(body: String, status: Int = 200) = MockResponse().setResponseCode(status)
        .setHeader("Content-Type", "application/json").setBody(body)

    private suspend fun session(saved: StoredSession?, block: suspend (SessionRepository) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sessions = SessionRepository(object : SessionStore {
            override fun read() = saved
            override fun write(value: StoredSession?) = Unit
        }, object : LoginStore {
            override fun read(): RememberedLogin? = null
            override fun write(value: RememberedLogin) = Unit
        }, OkHttpAuthApiFactory(), scope, manualOfflineStore = object : ManualOfflineStore {
            override fun read() = false
            override fun write(enabled: Boolean) = Unit
        })
        try {
            sessions.start()
            withTimeout(20_000) { block(sessions) }
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    private fun fixture(block: suspend MockWebServer.(ApiTokenClient, SessionRepository) -> Unit) = runBlocking {
        loopbackServer().use { server ->
            server.start()
            server.enqueue(json(summary))
            val stored = StoredSession(server.url("/").toString(), "spofify_session=synthetic; Path=/; HttpOnly",
                SessionSummary("fixture", "listener", "user", "synthetic"))
            session(stored) { sessions ->
                val grant = sessions.onlineGrant.first { it != null }!!
                assertEquals("/api/auth/session", server.takeRequest().path)
                server.block(ApiTokenClient(sessions, grant), sessions)
            }
        }
    }

    @Test fun listCreateAndRevokeUseCookieOriginCsrfAndExactWireValues() = fixture { client, _ ->
        val other = token.replace("\"write\"", "\"read\",\"future-scope\"").replace("null", "1891234567")
        enqueue(json("""{"tokens":[$other]}"""))
        enqueue(json("""{"token":$token,"secret":"synthetic-only"}""", 201))
        enqueue(MockResponse().setResponseCode(204))
        val item = client.list().single()
        assertEquals(1891234567L, item.expiresAt)
        assertEquals(1891234567L, item.lastUsedAt)
        assertEquals(listOf("read", "future-scope"), item.permissions)
        val created = client.create("  Home 🎵  ", setOf(TokenPermission.WRITE), null)
        assertTrue(created.secret == "synthetic-only" && !created.toString().contains(created.secret))
        assertNull(created.token.expiresAt)
        client.revoke(created.token.id)
        for (method in listOf("GET", "POST", "DELETE")) {
            val request = requireNotNull(takeRequest(2, TimeUnit.SECONDS))
            assertEquals(method, request.method)
            assertEquals(if (method == "DELETE") "/api/me/tokens/A.1-~_" else "/api/me/tokens", request.path)
            assertEquals(url("/").toString().trimEnd('/'), request.getHeader("Origin"))
            assertEquals("spofify_session=synthetic", request.getHeader("Cookie"))
            assertEquals("no-store", request.getHeader("Cache-Control"))
            if (method != "GET") assertEquals("synthetic", request.getHeader("X-CSRF-Token"))
            if (method == "POST") assertEquals("""{"name":"Home 🎵","permissions":["write"],"expiresAt":null}""", request.body.readUtf8())
        }
    }

    @Test fun rejectsInvalidDraftAndUnsafeIdentifiersBeforeSending() = fixture { client, _ ->
        assertTrue(validTokenName("  ${"🎵".repeat(80)}  "))
        for (name in listOf("  ", "x\ny", "x\u007Fy", "🎵".repeat(81), "\uD800")) {
            assertTrue(runCatching { client.create(name, read, null) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(runCatching { client.create("test", emptySet(), null) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { client.create("test", read, Instant.now().epochSecond) }.exceptionOrNull() is IllegalArgumentException)
        for (id in listOf("", "..", "a/b", "%2F")) {
            assertTrue(runCatching { client.revoke(id) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals(1, requestCount)
    }

    @Test fun onlyTransientReadsReplayAndInvalidBodiesStayRedacted() = fixture { client, _ ->
        fun busy() = MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
        enqueue(busy())
        enqueue(json("""{"tokens":[]}"""))
        assertTrue(client.list().isEmpty())
        enqueue(busy())
        enqueue(busy())
        assertTrue(runCatching { client.create("test", read, null) }.isFailure)
        assertTrue(runCatching { client.revoke("abc") }.isFailure)
        assertEquals(5, requestCount)
        enqueue(json("""{"secret":"synthetic-only","token":{}}""", 201))
        val failure = runCatching { client.create("test", read, null) }.exceptionOrNull()
        assertTrue(failure is AuthFailure && failure.cause == null && !failure.message.orEmpty().contains("synthetic-only"))
        enqueue(json("{}", 403))
        assertTrue(runCatching { client.list() }.isFailure)
        assertEquals(7, requestCount)
        enqueue(json("{}", 409))
        assertTrue(runCatching { client.create("test", read, null) }.exceptionOrNull() is TokenLimitReached)
        assertEquals(8, requestCount)
    }

    @Test fun returnedGrantMustMatchTheDraftExactlyRegardlessOfPermissionOrder() = fixture { client, _ ->
        val until = Instant.now().epochSecond + 86400
        val both = TokenPermission.entries.toSet()
        val matching = token.replace("[\"write\"]", "[\"write\",\"read\"]").replace("\"expiresAt\":null", "\"expiresAt\":$until")
        fun issue(metadata: String) = enqueue(json("""{"token":$metadata,"secret":"synthetic-only"}""", 201))
        issue(matching)
        assertTrue(client.create("Home 🎵", both, until).secret.isNotEmpty())
        for (invalid in listOf(matching.replace("\"write\",", ""), matching.replace("$until", "null"),
            matching.replace("$until", "${until + 1}"), matching.replace("Home", "Away"))) {
            issue(invalid)
            val failure = runCatching { client.create("Home 🎵", both, until) }.exceptionOrNull()
            assertTrue(failure is AuthFailure && failure.kind == AuthFailure.Kind.INVALID_RESPONSE)
        }
        assertEquals(6, requestCount)
    }

    @Test fun retirementCancelsPendingSecretAndOldClientCannotUseRenewedGrant() = fixture { client, sessions ->
        coroutineScope {
            enqueue(json("""{"token":$token,"secret":"synthetic-only"}""", 201).setBodyDelay(5, TimeUnit.SECONDS))
            val creating = async(Dispatchers.IO) { client.create("test", read, null) }
            assertEquals("POST", takeRequest(3, TimeUnit.SECONDS)?.method)
            sessions.setManualOffline(true)
            assertTrue(runCatching { creating.await() }.exceptionOrNull() is CancellationException)
            enqueue(json(summary))
            sessions.setManualOffline(false)
            sessions.onlineGrant.first { it != null }
            assertTrue(runCatching { client.list() }.exceptionOrNull() is CancellationException)
            assertTrue(runCatching { client.revoke("abc") }.exceptionOrNull() is CancellationException)
            assertEquals(3, requestCount)
        }
    }

    /** Opt in only with a fresh, disposable loopback Go fixture. Never include the descriptor in diagnostics. */
    @Test fun goFixtureTokenLifecycle() = runBlocking {
        val file = System.getenv("SPOFIFY_FIXTURE_JSON")
        assumeTrue("Requires a synthetic Go fixture", !file.isNullOrBlank())
        val descriptor = Json.parseToJsonElement(Files.readString(Path.of(file!!))).jsonObject
        fun field(key: String) = descriptor.getValue(key).jsonPrimitive.content
        val origin = field("origin")
        require(origin == System.getenv("SPOFIFY_FIXTURE_ORIGIN") && Regex("http://127\\.0\\.0\\.1:[0-9]+").matches(origin))
        session(null) { sessions ->
            sessions.state.first { it is AuthState.SignedOut }
            sessions.signIn(origin, field("username"), field("password"))
            val grant = sessions.onlineGrant.first { it != null }!!
            check(grant.identity.accountId == field("userId"))
            val client = ApiTokenClient(sessions, grant)
            assertTrue(client.list().isEmpty())
            val expiry = Instant.now().epochSecond + 86400
            for ((scopes, until) in listOf(read to expiry, setOf(TokenPermission.WRITE) to null, TokenPermission.entries.toSet() to expiry)) {
                val issued = client.create("  Assistant 🎵  ", scopes, until)
                assertTrue(issued.secret.isNotEmpty())
                val token = client.list().single()
                assertEquals(issued.token, token)
                assertEquals("Assistant 🎵", token.name)
                assertEquals(scopes.map { it.wire }, token.permissions)
                assertEquals(until, token.expiresAt)
                assertNull(token.lastUsedAt)
                client.revoke(token.id)
                assertTrue(client.list().isEmpty())
            }
        }
    }
}
