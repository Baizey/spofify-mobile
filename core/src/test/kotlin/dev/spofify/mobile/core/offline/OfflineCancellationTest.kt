package dev.spofify.mobile.core.offline

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.http.AudioStream
import dev.spofify.mobile.core.http.FeatureResponse
import dev.spofify.mobile.core.http.FeatureTransport
import dev.spofify.mobile.core.http.OkHttpAuthApi
import dev.spofify.mobile.core.origin.ServerOrigin
import dev.spofify.mobile.core.playback.PlaybackConnection
import java.io.IOException
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OfflineCancellationTest {
    @Test fun delayedOldOwnerFailuresRemainCancellationAfterSameAccountReauthentication() = runTest {
        for (failure in failures()) {
            val f = fixture()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val observed = CompletableDeferred<Throwable?>()
            f.transport.exchange = {
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                throw failure
            }
            val pending = launch {
                // Observe the exception AT the client boundary, before a cancelled outer Job can mask it.
                observed.complete(runCatching { f.client.prepareMedia("one") }.exceptionOrNull())
            }
            entered.await()
            f.sessions.useManualLogin()
            f.sessions.signIn(f.transport.origin.value, "fixture-user", "fixture-password")
            runCurrent()
            val successor = (f.sessions.state.value as AuthState.Authenticated).identity
            assertEquals(f.identity.accountId, successor.accountId)
            assertNotEquals(f.identity.incarnation, successor.incarnation)
            release.complete(Unit)
            assertTrue(observed.await() is CancellationException)
            pending.join()
            assertTrue(f.sessions.isCurrent(successor))
            assertEquals(1, f.transport.reads.get())
        }
    }

    @Test fun callerCancelledSameOwnerCannotReceiveSafeFailureFromNoncooperativeWork() = runTest {
        for (failure in failures()) {
            val f = fixture()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val observed = CompletableDeferred<Throwable?>()
            f.transport.exchange = {
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                throw failure
            }
            val pending = launch {
                observed.complete(runCatching { f.client.prepareMedia("one") }.exceptionOrNull())
            }
            entered.await()
            pending.cancel()
            release.complete(Unit)
            assertTrue(observed.await() is CancellationException)
            pending.join()
            assertTrue(f.sessions.isCurrent(f.identity))
            assertEquals(1, f.transport.reads.get())
        }
    }

    @Test fun metadataPreservesTlsRejectionAndRecoverableRouteLossThroughTheHttpClassifier() = runTest {
        for (failure in listOf(SSLHandshakeException("fixture"), UnknownHostException("fixture"))) {
            val f = fixture()
            // Inject at OkHttp's first network boundary. No DNS, sockets or actual credentials.
            val http = OkHttpAuthApi(f.transport.origin, OkHttpAuthApi.defaultClient().newBuilder()
                .proxy(Proxy.NO_PROXY).dns { throw failure }.build())
            f.transport.exchange = {
                http.get(listOf("api", "me", "offline", "v1", "tracks", "one", "media"), emptyList(),
                    "spofify_session=fixture-cookie; Path=/; HttpOnly", false) { _, _ -> }
            }
            val error = runCatching { f.client.prepareMedia("one") }.exceptionOrNull() as OfflineException
            assertEquals(OfflineFailure.UNAVAILABLE, error.failure)
            assertEquals(failure is UnknownHostException, error.isTransientRead)
            assertEquals(1, f.transport.reads.get())
        }
    }

    @Test fun versionedAudioWaitsForServerCooldownThenReopensTheSameVersion() = runTest {
        val f = fixture()
        val media = OfflineParser.media(OfflineTestData.media().toByteArray(), "one")
        f.transport.openAudio = { requested ->
            assertSame(media, requested)
            if (f.transport.audioReads == 1) throw OfflineException(OfflineFailure.BUSY, 429, 7_000)
            AudioStream(byteArrayOf(42).inputStream(), 1, permitted = { true }) {}
        }
        val pending = async { f.sessions.versionedAudio(f.identity, media).use { it.input.read() } }
        runCurrent()
        assertEquals(1, f.transport.audioReads)
        advanceTimeBy(6_999); runCurrent()
        assertEquals(1, f.transport.audioReads)
        advanceTimeBy(1); runCurrent()
        assertEquals(2, f.transport.audioReads)
        assertEquals(42, pending.await())
    }

    @Test fun versionedAudioTimeoutExhaustsOneBoundedRetryBudget() = runTest {
        val f = fixture()
        val media = OfflineParser.media(OfflineTestData.media().toByteArray(), "one")
        val failure = mediaTimeout()
        f.transport.openAudio = { throw failure }
        val started = testScheduler.currentTime

        assertSame(failure, runCatching { f.sessions.versionedAudio(f.identity, media) }.exceptionOrNull())
        assertEquals(3, f.transport.audioReads)
        assertEquals(6_000L, testScheduler.currentTime - started)
        assertNull(failure.retryAfterMs)
        assertTrue(failure.isBackpressure) // Outer playlist workers must not start another budget.
    }

    @Test fun callerCancellationAndGrantRetirementBothStopVersionedAudioBackoff() = runTest {
        val rejections = listOf(OfflineException(OfflineFailure.BUSY, 429, 1_000), mediaTimeout())
        for (failure in rejections) for (retireGrant in listOf(false, true)) {
            val f = fixture()
            f.transport.openAudio = { throw failure }
            val media = OfflineParser.media(OfflineTestData.media().toByteArray(), "one")
            val pending = async { f.sessions.versionedAudio(f.identity, media) }
            runCurrent()
            assertEquals(1, f.transport.audioReads)
            assertTrue(pending.isActive) // Suspended in backoff, not in the transport.
            if (retireGrant) {
                f.sessions.useManualLogin()
                f.sessions.signIn(f.transport.origin.value, "fixture-user", "fixture-password")
            } else pending.cancel()
            advanceTimeBy(10_000); runCurrent()
            assertTrue(runCatching { pending.await() }.exceptionOrNull() is CancellationException)
            assertEquals(1, f.transport.audioReads)
        }
    }

    @Test fun bundleFallbackIsOnlyForUnavailableCapabilityOrUnusableSuccess() = runTest {
        val json = "application/json"
        val media = FeatureResponse(200, OfflineTestData.media().toByteArray(), json)
        for (unavailable in listOf(FeatureResponse(404, byteArrayOf(), null), FeatureResponse(200, byteArrayOf(), json))) {
            val f = fixture()
            f.transport.exchange = { if (f.transport.reads.get() == 1) unavailable else media }
            assertEquals(OfflineParser.media(media.bytes, "one"), f.client.prepareBundle("one"))
            assertEquals(listOf("bundle", "media"), f.transport.routes.toList())
        }
        val errors = listOf(404 to OfflineFailure.NOT_FOUND, 401 to OfflineFailure.UNAUTHORIZED,
            403 to OfflineFailure.FORBIDDEN, 409 to OfflineFailure.SOURCE_UNAVAILABLE, 429 to OfflineFailure.BUSY,
            503 to OfflineFailure.UNAVAILABLE)
        for ((status, failure) in errors) {
            val f = fixture()
            val code = when (status) {
                404 -> "MEDIA_UNAVAILABLE"
                409 -> "SOURCE_UNAVAILABLE"
                else -> "FIXTURE_ERROR"
            }
            f.transport.exchange = { FeatureResponse(status, """{"error":{"code":"$code","message":"text"}}""".toByteArray(), json, 300_001) }
            val result = runCatching { f.client.prepareBundle("one") }.exceptionOrNull()
            if (status == 401) assertTrue(result is CancellationException || (result as? OfflineException)?.failure == failure)
            else assertEquals(failure, (result as? OfflineException)?.failure)
            assertEquals(listOf("bundle"), f.transport.routes.toList())
        }
        val f = fixture()
        f.transport.exchange = { throw CancellationException("Bundle read cancelled") }
        assertTrue(runCatching { f.client.prepareBundle("one") }.exceptionOrNull() is CancellationException)
        assertEquals(listOf("bundle"), f.transport.routes.toList())
    }

    private fun mediaTimeout() = OfflineException(OfflineFailure.TIMEOUT, 503, versionedAudioTimeout = true)

    private fun failures(): List<Exception> = listOf(
        OfflineException(OfflineFailure.LIMIT_EXCEEDED),
        AuthFailure(AuthFailure.Kind.INVALID_RESPONSE),
        IOException("private failure"),
        IllegalArgumentException("private failure"),
    )

    private data class Fixture(val sessions: SessionRepository, val identity: AccountIdentity, val transport: Transport) {
        val client = OfflineClient(sessions, identity)
    }

    private fun TestScope.fixture(): Fixture {
        val transport = Transport()
        val store = object : SessionStore {
            var value: StoredSession? = StoredSession(transport.origin.value, "spofify_session=fixture-cookie; Path=/; HttpOnly", transport.summary)
            override fun read() = value
            override fun write(value: StoredSession?) { this.value = value }
        }
        val logins = object : LoginStore {
            override fun read(): RememberedLogin? = null
            override fun write(value: RememberedLogin) = Unit
        }
        val sessions = SessionRepository(store, logins, AuthApiFactory { transport }, backgroundScope,
            StandardTestDispatcher(testScheduler))
        sessions.start()
        runCurrent()
        return Fixture(sessions, (sessions.state.value as AuthState.Authenticated).identity, transport)
    }

    private class Transport : AuthApi, FeatureTransport {
        override val origin = ServerOrigin.parse("http://offline.test:6030")
        val summary = SessionSummary("account", "fixture-user", "user", "fixture-csrf")
        val reads = AtomicInteger()
        val routes = java.util.concurrent.ConcurrentLinkedQueue<String>()
        var audioReads = 0
        var openAudio: (OfflineMediaDescriptor) -> AudioStream = { throw OfflineException(OfflineFailure.BUSY, 429, 1_000) }
        var exchange: suspend () -> FeatureResponse = { error("Unexpected request") }
        override suspend fun login(username: String, password: String) = AuthReply(summary, "spofify_session=fixture-cookie; Path=/; HttpOnly", null)
        override suspend fun session(cookie: String) = AuthReply(summary, null, null)
        override suspend fun logout(cookie: String, csrfToken: String) = Unit
        override fun validateCookie(cookie: String) = Unit
        override fun cancel() = Unit // Deliberately ignores cancellation to exercise failure-side fences.
        override suspend fun get(segments: List<String>, query: List<Pair<String, String>>, cookie: String,
            artwork: Boolean, preserveUnavailableBody: Boolean, onHeaders: (Int, String?) -> Unit): FeatureResponse {
            check(!preserveUnavailableBody)
            reads.incrementAndGet()
            routes.add(segments.last())
            return exchange().also { onHeaders(it.status, null) }
        }
        override suspend fun mutate(segments: List<String>, method: String, body: String, cookie: String,
            csrfToken: String, onHeaders: (Int, String?) -> Unit): FeatureResponse = error("No mutation expected")
        override suspend fun socket(cookie: String, hello: String, authority: FeatureAuthority,
            onHeaders: (Int, String?) -> Unit): PlaybackConnection = error("No playback expected")
        override suspend fun audio(trackId: String, position: Long, length: Long?, cookie: String,
            authority: FeatureAuthority, onHeaders: (Int, String?) -> Unit): AudioStream = error("No audio expected")
        override suspend fun versionedAudio(media: OfflineMediaDescriptor, cookie: String,
            authority: FeatureAuthority, onHeaders: (Int, String?) -> Unit): AudioStream {
            audioReads++
            return openAudio(media)
        }
    }
}
