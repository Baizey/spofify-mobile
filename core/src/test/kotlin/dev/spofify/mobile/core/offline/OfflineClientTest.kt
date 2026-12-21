package dev.spofify.mobile.core.offline

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.http.AudioStream
import dev.spofify.mobile.core.http.OkHttpAuthApi
import dev.spofify.mobile.core.http.TransientAudioLoadFailure
import dev.spofify.mobile.core.http.VersionedAudioTimeouts
import dev.spofify.mobile.core.http.loopbackServer
import dev.spofify.mobile.core.origin.ServerOrigin
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

class OfflineClientTest {
    private class Sessions(var value: StoredSession?) : SessionStore {
        override fun read() = value
        override fun write(value: StoredSession?) { this.value = value }
    }

    private suspend fun fixture(protocol: Protocol? = null, block: suspend (MockWebServer, SessionRepository, AccountIdentity) -> Unit) {
        loopbackServer().use { server ->
            if (protocol != null) server.protocols = listOf(protocol)
            server.start()
            val origin = ServerOrigin.parse(server.url("/").toString())
            val summary = SessionSummary("account", "fixture-user", "user", "fixture-csrf")
            val cookie = "spofify_session=fixture-token; Path=/; HttpOnly; Expires=Tue, 01 Jan 2030 00:00:00 GMT"
            val transport = OkHttpAuthApi.defaultClient().newBuilder().apply {
                if (protocol != null) protocols(listOf(protocol))
            }.build()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val sessions = SessionRepository(Sessions(StoredSession(origin.value, cookie, summary)), object : LoginStore {
                override fun read(): RememberedLogin? = null
                override fun write(value: RememberedLogin) = Unit
            }, AuthApiFactory { OkHttpAuthApi(it, transport) }, scope)
            server.enqueue(json("""{"accountId":"account","username":"fixture-user","role":"user","csrfToken":"fixture-csrf"}"""))
            try {
                sessions.start()
                // Grant acquisition talks to a real server even when retry delays use virtual time.
                val grant = withContext(Dispatchers.IO) { withTimeout(3000) { sessions.onlineGrant.first { it != null } } }!!
                server.takeRequest(2, TimeUnit.SECONDS)
                block(server, sessions, grant.identity)
            } finally {
                scope.cancel(); scope.coroutineContext.job.join()
                transport.connectionPool.evictAll(); transport.dispatcher.executorService.shutdownNow()
            }
        }
    }

    private fun json(body: String, status: Int = 200) = MockResponse().setResponseCode(status)
        .setHeader("Content-Type", "application/json; charset=utf-8").setBody(body)
    private suspend fun fails(expected: OfflineFailure, block: suspend () -> Any?) {
        val failure = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected sanitized offline failure, got $failure", failure is OfflineException)
        assertEquals(expected, (failure as OfflineException).failure)
        assertEquals("Offline request failed", failure.message)
        assertNull(failure.cause)
    }

    @Test fun bundleEscapesOneSegmentAndBoundsResponseBeforeLegacyFallback() = runBlocking {
        fixture { server, sessions, identity ->
            val id = "one /?#é"
            val escaped = "one%20%2F%3F%23%C3%A9"
            val media = OfflineTestData.media(id, escaped)
            val client = OfflineClient(sessions, identity)
            server.enqueue(json("""{"media":$media,"content":{}}"""))
            assertEquals(OfflineParser.media(media.toByteArray(), id), client.prepareBundle(id).media)
            val bundlePath = "/api/me/offline/v1/tracks/$escaped/bundle"
            assertEquals(bundlePath, server.takeRequest(2, TimeUnit.SECONDS)?.path)
            server.enqueue(json(" ".repeat(OFFLINE_BUNDLE_BYTES + 1)))
            server.enqueue(json(media))
            assertEquals(OfflineParser.media(media.toByteArray(), id), client.prepareBundle(id))
            assertEquals(bundlePath, server.takeRequest(2, TimeUnit.SECONDS)?.path)
            assertEquals("/api/me/offline/v1/tracks/$escaped/media", server.takeRequest(2, TimeUnit.SECONDS)?.path)
        }
    }

    @Test fun completeManifestUsesOnlyDocumentedPaginationAndPreservesDuplicateTrackOccurrences() = runBlocking {
        fixture { server, sessions, identity ->
            server.enqueue(json(OfflineTestData.page(ids = listOf("one", "one"), total = 3, next = "of1_next")))
            server.enqueue(json(OfflineTestData.page(start = 2, ids = listOf("two"), total = 3)))
            val result = OfflineClient(sessions, identity, pageSize = 2).manifest(OfflineTestData.playlist)
            assertEquals(listOf("one", "one", "two"), result.items.map { it.track.id })
            assertEquals(listOf(0L, 1L, 2L), result.items.map { it.position })
            assertEquals(3L, result.recordedAudioTotal)
            repeat(2) { index ->
                val request = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("GET", request.method)
                assertEquals("/api/me/offline/v1/playlists/list-one/manifest", request.requestUrl!!.encodedPath)
                assertEquals("2", request.requestUrl!!.queryParameter("limit"))
                assertEquals(if (index == 0) null else "of1_next", request.requestUrl!!.queryParameter("cursor"))
                assertEquals("spofify_session=fixture-token", request.getHeader("Cookie"))
                assertEquals(identity.origin, request.getHeader("Origin"))
                assertEquals("no-store", request.getHeader("Cache-Control"))
            }
        }
    }

    @Test fun eitherPlaylistKindWithMissingAudioRejectsTheWholeSnapshotBeforeFollowingCursors() = runBlocking {
        fixture { server, sessions, identity ->
            val api = OfflineClient(sessions, identity, pageSize = 2)
            for (kind in listOf("manual", "derived")) {
                server.enqueue(json(OfflineTestData.page(ids = listOf("one", "one"), total = 3, next = "of1_next")
                    .replace("\"kind\":\"manual\"", "\"kind\":\"$kind\"")
                    .replace("\"recordedAudioTotal\":3", "\"recordedAudioTotal\":2")))
                fails(OfflineFailure.SOURCE_UNAVAILABLE) { api.manifest(OfflineTestData.playlist) }
                val request = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertNull(request.requestUrl!!.queryParameter("cursor"))
            }
            assertEquals(3, server.requestCount)
            val valid = OfflineTestData.page()
            for (invalid in listOf(valid.replace("\"recordedAudioTotal\":1", "\"recordedAudioTotal\":2"),
                valid.replace("\"hasAudio\":true", "\"hasAudio\":false"))) {
                server.enqueue(json(invalid))
                fails(OfflineFailure.INVALID_RESPONSE) { api.manifest(OfflineTestData.playlist) }
            }
        }
    }

    @Test fun albumArtistAndPreparationEscapeIdsOnceAndNeverFollowDownloadUrls() = runBlocking {
        fixture { server, sessions, identity ->
            val id = "a+日本:%"
            val api = OfflineClient(sessions, identity, pageSize = 2)
            for (kind in listOf(OfflineCollectionKind.ALBUM, OfflineCollectionKind.ARTIST)) {
                val ref = OfflineCollectionRef(kind, id)
                server.enqueue(json(OfflineTestData.page(ref)))
                assertEquals(ref, api.manifest(ref).collection.reference)
                val request = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals(listOf("api", "me", "offline", "v1", kind.path, id, "manifest"), request.requestUrl!!.pathSegments)
            }
            server.enqueue(json(OfflineTestData.media(id, "a+%E6%97%A5%E6%9C%AC:%25")))
            assertEquals(id, api.prepareMedia(id).trackId)
            val request = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals(listOf("api", "me", "offline", "v1", "tracks", id, "media"), request.requestUrl!!.pathSegments)
            assertNull(request.requestUrl!!.query)
            assertEquals(4, server.requestCount) // auth, two manifests, descriptor; NO audio download
        }
    }

    @Test fun interruptedChunkedMetadataIsRecoverableButMalformedDataAndDenialAreNot() = runBlocking {
        fixture(Protocol.HTTP_1_1) { server, sessions, identity ->
            val client = OfflineClient(sessions, identity)
            val body = OfflineTestData.media()
            server.enqueue(json("").setChunkedBody(body, 4096).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            val interrupted = runCatching { client.prepareMedia("one") }.exceptionOrNull() as OfflineException
            assertEquals(OfflineFailure.UNAVAILABLE, interrupted.failure)
            assertTrue(interrupted.isTransientRead)
            server.enqueue(json(body))
            assertEquals("one", client.prepareMedia("one").trackId)
            for ((response, expected) in listOf(json("{") to OfflineFailure.INVALID_RESPONSE, json("{}", 403) to OfflineFailure.FORBIDDEN)) {
                server.enqueue(response)
                val failure = runCatching { client.prepareMedia("one") }.exceptionOrNull() as OfflineException
                assertEquals(expected, failure.failure)
                assertFalse(failure.isTransientRead)
            }
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun fullyDeliveredMalformedGzipIsNotAnInterruptedMetadataRead() = bothProtocols { protocol ->
        fixture(protocol) { server, sessions, identity ->
            val client = OfflineClient(sessions, identity)
            // A bad gzip magic number and an incomplete gzip header fail in different ways.
            for (body in listOf("not a gzip payload", "x")) {
                server.enqueue(json(body).setHeader("Content-Encoding", "gzip"))
                val error = runCatching { client.prepareMedia("one") }.exceptionOrNull() as OfflineException
                assertEquals(OfflineFailure.INVALID_RESPONSE, error.failure)
                assertFalse("$protocol decoder failure must not trigger reconciliation", error.isTransientRead)
            }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun interruptedGzipOnTheWireRemainsRecoverable() = runBlocking {
        fixture(Protocol.HTTP_1_1) { server, sessions, identity ->
            val client = OfflineClient(sessions, identity)
            fun compressed() = json("").setHeader("Content-Encoding", "gzip").setBody(okio.Buffer().apply {
                java.util.zip.GZIPOutputStream(outputStream()).use { it.write(OfflineTestData.media().toByteArray()) }
            })
            server.enqueue(compressed().setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            val interrupted = runCatching { client.prepareMedia("one") }.exceptionOrNull() as OfflineException
            assertTrue(interrupted.isTransientRead)
            server.enqueue(compressed())
            assertEquals("one", client.prepareMedia("one").trackId)
        }
    }

    @Test fun peerResetOfAnOfflineHttp2StreamIsRecoverable() = runBlocking {
        fixture(Protocol.H2_PRIOR_KNOWLEDGE) { server, sessions, identity ->
            val client = OfflineClient(sessions, identity)
            server.enqueue(json("{"))
            fails(OfflineFailure.INVALID_RESPONSE) { client.prepareMedia("one") }
            server.enqueue(json("{}", 403))
            fails(OfflineFailure.FORBIDDEN) { client.prepareMedia("one") }
            // Also reset any fresh route OkHttp tries after losing the pooled connection.
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun peek() = MockResponse().setSocketPolicy(SocketPolicy.RESET_STREAM_AT_START).setHttp2ErrorCode(8) // CANCEL
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) = peek()
            }
            val interrupted = runCatching { withTimeout(3_000) { client.prepareMedia("one") } }.exceptionOrNull() as OfflineException
            assertEquals(OfflineFailure.UNAVAILABLE, interrupted.failure)
            assertTrue(interrupted.isTransientRead)
        }
    }

    @Test fun versionedAudioPreservesBusyWhenRetryAfterExceedsTheBudget() = runBlocking {
        fixture { server, sessions, identity ->
            val id = "fixture-track"
            server.enqueue(json(OfflineTestData.media(id)))
            val descriptor = OfflineClient(sessions, identity).prepareMedia(id)
            server.takeRequest()
            server.enqueue(busy("MEDIA_BUSY", "301"))
            val failure = runCatching { sessions.versionedAudio(identity, descriptor).close() }.exceptionOrNull() as OfflineException
            assertEquals(OfflineFailure.BUSY, failure.failure)
            assertEquals(429, failure.status)
            assertEquals(301_000L, failure.retryAfterMs)
            val request = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals(listOf("api", "me", "offline", "v1", "tracks", id, "audio"), request.requestUrl!!.pathSegments)
            assertEquals(descriptor.mediaVersion, request.requestUrl!!.queryParameter("version"))
            assertNull(request.getHeader("Range"))
            assertEquals(3, server.requestCount) // Session, descriptor and one versioned audio GET.

            server.enqueue(json("""{"error":{"code":"MEDIA_UNAVAILABLE","message":"Missing"}}""", 404))
            val missing = runCatching { sessions.versionedAudio(identity, descriptor).close() }.exceptionOrNull()
            assertTrue(missing is AuthFailure && missing.kind == AuthFailure.Kind.UNAVAILABLE)
        }
    }

    @Test fun cacheFillUsesOnlyAuthenticatedVersionedWholeBodyWithExactStrongEtagLengthAndMime() = runBlocking {
        fixture { server, sessions, identity ->
            val id = "a+日本:%"
            server.enqueue(json(OfflineTestData.media(id, "a+%E6%97%A5%E6%9C%AC:%25")))
            val descriptor = OfflineClient(sessions, identity).prepareMedia(id)
            server.takeRequest()
            val tag = "\"${descriptor.mediaVersion}\""
            val body = "x".repeat(123)
            val mime = descriptor.contentType
            val valid = MockResponse().setHeader("ETag", tag).setHeader("Content-Type", mime).setBody(body)
            val invalid = listOf(
                valid.clone().setHeader("ETag", "W/$tag"),
                valid.clone().setHeader("ETag", "\"other\""),
                valid.clone().setBody("short"),
                valid.clone().removeHeader("Content-Type"),
                valid.clone().setHeader("Content-Type", "audio/mpeg"),
                valid.clone().setHeader("Content-Type", "$mime; charset=binary"),
                valid.clone().addHeader("Content-Type", mime),
            )
            for (response in listOf(valid) + invalid) {
                server.enqueue(response)
                val result = runCatching { sessions.versionedAudio(identity, descriptor).use { it.input.readBytes().size } }
                if (response === valid) assertEquals(123, result.getOrThrow()) else assertTrue(result.isFailure)
                val request = server.takeRequest()
                assertEquals(listOf("api", "me", "offline", "v1", "tracks", id, "audio"), request.requestUrl!!.pathSegments)
                assertEquals(descriptor.mediaVersion, request.requestUrl!!.queryParameter("version"))
                assertEquals("spofify_session=fixture-token", request.getHeader("Cookie"))
                assertEquals("identity", request.getHeader("Accept-Encoding")); assertNull(request.getHeader("Range"))
            }
        }
    }

    @Test fun busyManifestContinuationRetriesExactlyTheSameCursor() = runBlocking {
        fixture { server, sessions, identity ->
            val first = OfflineTestData.page(ids = listOf("one", "two"), total = 3, next = "of1_next")
            val second = OfflineTestData.page(start = 2, ids = listOf("three"), total = 3)
            server.enqueue(json(first))
            server.enqueue(busy("EVALUATION_BUSY"))
            server.enqueue(json(second))
            val list = OfflineClient(sessions, identity, pageSize = 2).manifest(OfflineTestData.playlist)
            assertEquals(listOf("one", "two", "three"), list.items.map { it.track.id })
            assertEquals(listOf(null, "of1_next", "of1_next"), List(3) {
                val request = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("GET", request.method)
                request.requestUrl!!.queryParameter("cursor")
            })
            assertEquals(4, server.requestCount)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun mediaPreparationAndVersionedAudioEachRecoverFromAdmissionBackpressure() = runTest {
        fixture { server, sessions, identity ->
            server.enqueue(busy("MEDIA_BUSY"))
            server.enqueue(json(OfflineTestData.media("one")))
            val media = OfflineClient(sessions, identity).prepareMedia("one")
            // OkHttp can follow up a 503 with Retry-After: 0 on its own; the interceptor must let our policy own it.
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            server.enqueue(MockResponse().setHeader("ETag", "\"${media.mediaVersion}\"")
                .setHeader("Content-Type", media.contentType).setBody("x".repeat(123)))
            val beforeAudio = currentTime
            assertEquals(123, sessions.versionedAudio(identity, media).use { it.input.readBytes().size })
            assertEquals(2_000L, currentTime - beforeAudio)
            val paths = List(4) {
                val request = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("GET", request.method)
                assertNull(request.getHeader("Range"))
                assertEquals(if (it < 2) null else media.mediaVersion, request.requestUrl!!.queryParameter("version"))
                request.requestUrl!!.pathSegments.last()
            }
            assertEquals(listOf("media", "media", "audio", "audio"), paths)
            assertEquals(5, server.requestCount)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun versionedAudioRecoversFromExactGoMediaTimeoutBeforeDeliveringBytes() = runTest {
        fixture { server, sessions, identity ->
            val media = OfflineParser.media(OfflineTestData.media().toByteArray(), "one")
            val audio = "x".repeat(123)
            server.enqueue(json(goMediaTimeout, 503).setHeader("Cache-Control", "no-store"))
            server.enqueue(MockResponse().setHeader("ETag", "\"${media.mediaVersion}\"")
                .setHeader("Content-Type", media.contentType).setBody(audio))

            val beforeAudio = currentTime
            assertEquals(audio, sessions.versionedAudio(identity, media).use { it.input.readBytes().decodeToString() })
            assertEquals(2_000L, currentTime - beforeAudio)
            val requests = List(2) { server.takeRequest(2, TimeUnit.SECONDS)!! }
            for (request in requests) {
                assertEquals("GET", request.method)
                assertEquals("/api/me/offline/v1/tracks/one/audio", request.requestUrl!!.encodedPath)
                assertEquals(media.mediaVersion, request.requestUrl!!.queryParameter("version"))
                assertNull(request.getHeader("Range"))
            }
            assertEquals(3, server.requestCount)
        }
    }

    private suspend fun versionedAudioFixture(
        protocol: Protocol,
        timeouts: VersionedAudioTimeouts,
        block: suspend (MockWebServer, suspend () -> AudioStream) -> Unit,
    ) {
        MockWebServer().use { server ->
            server.protocols = listOf(protocol)
            server.start()
            val client = OkHttpAuthApi.defaultClient().newBuilder().protocols(listOf(protocol))
                .readTimeout(750, TimeUnit.MILLISECONDS).build()
            val api = OkHttpAuthApi(ServerOrigin.parse(server.url("/").toString()), client, timeouts)
            val media = OfflineParser.media(OfflineTestData.media().toByteArray(), "one")
            try {
                block(server) {
                    api.versionedAudio(media, "spofify_session=fixture-token; Path=/; HttpOnly",
                        FeatureAuthority(Any()) { true }) { _, _ -> }
                }
            } finally {
                api.cancel()
                client.connectionPool.evictAll(); client.dispatcher.executorService.shutdownNow()
            }
        }
    }

    // Overlap real socket waits, never the requests within a protocol's own client/server pair.
    private fun bothProtocols(check: suspend (Protocol) -> Unit) = runBlocking<Unit> {
        listOf(Protocol.HTTP_1_1, Protocol.H2_PRIOR_KNOWLEDGE).map { protocol ->
            async(Dispatchers.IO) { check(protocol) }
        }.awaitAll()
    }

    @Test fun versionedAudioAllowsSlowHeadersButRestoresStreamStallTimeoutOnBothProtocols() =
        bothProtocols { protocol ->
            versionedAudioFixture(protocol, VersionedAudioTimeouts(headersMs = 4_000)) { server, open ->
                val tag = "\"sha256:${OfflineTestData.hash}\""
                val body = "x".repeat(123)
                fun audio() = MockResponse().setHeader("ETag", tag).setHeader("Content-Type", "audio/wav").setBody(body)
                server.enqueue(audio().setHeadersDelay(1_500, TimeUnit.MILLISECONDS))
                assertEquals(body, open().use { it.input.readBytes().decodeToString() })

                server.enqueue(audio().setBodyDelay(1_500, TimeUnit.MILLISECONDS))
                open().use { stream ->
                    assertTrue("$protocol should restore the 750ms stream stall timeout",
                        runCatching { stream.input.read() }.exceptionOrNull() is SocketTimeoutException)
                }
                assertEquals(2, server.requestCount)
            }
        }

    @Test fun versioned503ErrorTrickleCannotOutliveItsAbsoluteDeadlineOnEitherProtocol() =
        bothProtocols { protocol ->
            versionedAudioFixture(protocol, VersionedAudioTimeouts(errorBodyMs = 200)) { server, open ->
                server.enqueue(json(goMediaTimeout, 503).throttleBody(16, 100, TimeUnit.MILLISECONDS))
                // A missing deadline would preserve the entire timeout envelope as an OfflineException.
                val failure = runCatching { open().close() }.exceptionOrNull()
                assertTrue("$protocol should discard the timed-out error body",
                    failure is AuthFailure && failure.kind == AuthFailure.Kind.UNAVAILABLE)
                assertEquals(1, server.requestCount)
            }
        }

    @Test fun genericAndOversize503MissingAndChangedVersionedAudioDoNotReplay() = runBlocking {
        fixture { server, sessions, identity ->
            val media = OfflineParser.media(OfflineTestData.media().toByteArray(), "one")
            val rejections = listOf(
                MockResponse().setResponseCode(503).setBody("Service unavailable"),
                json(goMediaTimeout.replace("MEDIA_TIMEOUT", "EVALUATION_TIMEOUT"), 503),
                json("", 503).setChunkedBody(goMediaTimeout + " ".repeat(8192), 1024),
                json(goMediaTimeout.replace("MEDIA_TIMEOUT", "MEDIA_UNAVAILABLE"), 404),
                json(goMediaTimeout.replace("MEDIA_TIMEOUT", "MEDIA_CHANGED"), 409),
            )
            for ((i, response) in rejections.withIndex()) {
                server.enqueue(response)
                val failure = runCatching { sessions.versionedAudio(identity, media).close() }.exceptionOrNull()
                assertTrue(failure is AuthFailure && failure.kind == AuthFailure.Kind.UNAVAILABLE)
                assertEquals(i + 2, server.requestCount) // Session plus one call per rejection.
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun playlistServerCooldownSurvivesActualManifestAndAudioTransportsWithoutImmediateReplay() = runTest {
        fixture { server, sessions, identity ->
            val client = OfflineClient(sessions, identity)
            val media = OfflineParser.media(OfflineTestData.media().toByteArray(), "one")
            val start = currentTime
            withContext(PlaylistRefresh()) {
                server.enqueue(busy("EVALUATION_BUSY", "90"))
                val manifest = runCatching { client.manifest(OfflineTestData.playlist) }.exceptionOrNull() as OfflineException
                assertEquals(429, manifest.status); assertEquals(90_000L, manifest.retryAfterMs)
                server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "45"))
                val audio = runCatching { sessions.versionedAudio(identity, media).close() }.exceptionOrNull() as OfflineException
                assertEquals(503, audio.status); assertEquals(45_000L, audio.retryAfterMs)
            }
            assertEquals(3, server.requestCount)
            assertEquals(start, currentTime)
        }
    }

    @Test fun versionedAudioDistinguishesTemporaryRejectionsFromMissingOrMalformedAudio() = runBlocking {
        fixture { server, sessions, identity ->
            val media = OfflineParser.media(OfflineTestData.media().toByteArray(), "one")
            val responses = listOf(408, 500, 502, 503, 504, 409, 403, 404, 410, 200)
            for ((i, status) in responses.withIndex()) {
                server.enqueue(MockResponse().setResponseCode(status).apply {
                    if (status == 500 || status == 403) setHeader("Retry-After", "900")
                    if (status == 200) setHeader("Connection", "close") // Fresh socket for the disconnect below.
                })
                val result = runCatching { sessions.versionedAudio(identity, media).close() }.exceptionOrNull()
                assertTrue("status=$status", result is AuthFailure)
                val error = result as AuthFailure
                assertEquals("status=$status", status in setOf(408, 500, 502, 503, 504, 409), error.transient)
                if (status == 500) assertEquals(900_000L, error.retryAfterMs)
                assertEquals(i + 2, server.requestCount)
            }
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            val interrupted = runCatching { sessions.versionedAudio(identity, media).close() }.exceptionOrNull()
            assertTrue(interrupted is AuthFailure && interrupted.transient)
            assertEquals(responses.size + 2, server.requestCount)
        }
    }

    @Test fun ordinaryAudioDoesNotInternallyReplayEvenWithGoMediaTimeoutBody() = runBlocking {
        fixture { server, sessions, identity ->
            server.enqueue(json(goMediaTimeout, 503))
            val failure = runCatching { sessions.audio(identity, "one", 0, null).close() }.exceptionOrNull()
            assertTrue(failure is TransientAudioLoadFailure) // Existing playback policy is unchanged.
            assertEquals(2, server.requestCount)
            assertEquals("/api/library/tracks/one/audio", server.takeRequest(2, TimeUnit.SECONDS)!!.requestUrl!!.encodedPath)
        }
    }

    private val goMediaTimeout = """{"error":{"code":"MEDIA_TIMEOUT","message":"The offline media request could not be completed."}}""" + "\n"

    @Test fun aLongRetryAfterDoesNotReplayMediaAndReceiptsNeverReplay429() = runBlocking {
        fixture { server, sessions, identity ->
            val api = OfflineClient(sessions, identity)
            server.enqueue(busy("MEDIA_BUSY", "301"))
            val failure = runCatching { api.prepareMedia("one") }.exceptionOrNull() as OfflineException
            assertEquals(OfflineFailure.BUSY, failure.failure)
            assertEquals(301_000L, failure.retryAfterMs)
            assertEquals(2, server.requestCount)
            assertEquals("GET", server.takeRequest(2, TimeUnit.SECONDS)!!.method)

            server.enqueue(busy("MEDIA_BUSY"))
            fails(OfflineFailure.BUSY) { api.submitReceipt(OfflineTestData.receipt) }
            assertEquals("POST", server.takeRequest(2, TimeUnit.SECONDS)!!.method)
            assertEquals(3, server.requestCount)
        }
    }

    private fun busy(code: String, retryAfter: String = "1") =
        json("""{"error":{"code":"$code","message":"private diagnostic"}}""", 429).setHeader("Retry-After", retryAfter)

    @Test fun changedFenceCountsOrMetadataDiscardTheEntireStagedSnapshot() = runBlocking {
        for (change in listOf("fence", "count", "revision")) fixture { server, sessions, identity ->
            server.enqueue(json(OfflineTestData.page(ids = listOf("one", "two"), total = 3, next = "of1_next")))
            server.enqueue(json(OfflineTestData.page(start = 2, ids = if (change == "count") emptyList() else listOf("three"),
                total = if (change == "count") 2 else 3,
                fence = if (change == "fence") "replacement" else "fence-a", revision = if (change == "revision") 2 else 1)))
            fails(OfflineFailure.STALE_MANIFEST) { OfflineClient(sessions, identity, pageSize = 2).manifest(OfflineTestData.playlist) }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun repeatedCursorOrOccurrenceCannotLoopOrPublishAPrefix() = runBlocking {
        for (cursorLoop in listOf(true, false)) fixture { server, sessions, identity ->
            server.enqueue(json(OfflineTestData.page(ids = listOf("one", "two"), total = 5, next = "of1_repeat")))
            val second = OfflineTestData.page(start = 2, ids = listOf("three", "four"), total = 5, next = "of1_repeat")
            server.enqueue(json(if (cursorLoop) second else second.replace("occurrence-2", "occurrence-1")))
            fails(OfflineFailure.INVALID_RESPONSE) { OfflineClient(sessions, identity, pageSize = 2).manifest(OfflineTestData.playlist) }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun largePlaylistContinuesToTheNextManifestPage() = runBlocking {
        fixture { server, sessions, identity ->
            server.enqueue(json(OfflineTestData.page(ids = listOf("one", "two"), total = 100_001, next = "of1_next")))
            server.enqueue(json(OfflineTestData.page(start = 2, ids = listOf("three", "four"), total = 100_001,
                next = "of1_other", fence = "changed")))
            fails(OfflineFailure.STALE_MANIFEST) { OfflineClient(sessions, identity, pageSize = 2).manifest(OfflineTestData.playlist) }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun countAndCumulativeByteCeilingsFailExplicitlyRatherThanReturningTruncation() = runBlocking {
        fixture { server, sessions, identity ->
            server.enqueue(json(OfflineTestData.page(ids = listOf("one", "two"), total = 3, next = "of1_next")))
            fails(OfflineFailure.LIMIT_EXCEEDED) {
                OfflineClient(sessions, identity, OfflineReadLimits(maxOccurrences = 2), 2).manifest(OfflineTestData.playlist)
            }
            assertEquals(2, server.requestCount)
        }
        fixture { server, sessions, identity ->
            val first = OfflineTestData.page(ids = listOf("one", "two"), total = 3, next = "of1_next")
            val second = OfflineTestData.page(start = 2, ids = listOf("three"), total = 3)
            server.enqueue(json(first)); server.enqueue(json(second))
            fails(OfflineFailure.LIMIT_EXCEEDED) {
                OfflineClient(sessions, identity, OfflineReadLimits(maxManifestBytes = (first.toByteArray().size + second.toByteArray().size - 1).toLong()), 2)
                    .manifest(OfflineTestData.playlist)
            }
        }
    }

    @Test fun retirementDuringContinuationCancelsAndCannotReturnAStagedManifest() = runBlocking {
        fixture { server, sessions, identity -> coroutineScope {
            server.enqueue(json(OfflineTestData.page(ids = listOf("one", "two"), total = 3, next = "of1_next")))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val read = async(Dispatchers.Default) { OfflineClient(sessions, identity, pageSize = 2).manifest(OfflineTestData.playlist) }
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            sessions.useManualLogin()
            val failure = runCatching { withTimeout(3000) { read.await() } }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertFalse(failure is TimeoutCancellationException)
        } }
    }

    @Test fun semanticStaleAndUnknownConflictsStayDistinctAndLostGet503BodyIsNotInvented() = runBlocking {
        fixture { server, sessions, identity ->
            val api = OfflineClient(sessions, identity, pageSize = 2)
            server.enqueue(json("""{"error":{"code":"STALE_EVALUATION","message":"private diagnostic"}}""", 409))
            fails(OfflineFailure.STALE_MANIFEST) { api.manifest(OfflineTestData.playlist) }
            server.enqueue(json("{}", 409))
            fails(OfflineFailure.CONFLICT_REPREPARE) { api.prepareMedia("one") }
            server.enqueue(json("""{"error":{"code":"MEDIA_TIMEOUT","message":"private diagnostic"}}""", 503))
            fails(OfflineFailure.UNAVAILABLE) { api.prepareMedia("one") } // existing ReadStatus strips this body
            assertEquals(4, server.requestCount) // no status retry
        }
    }

    @Test fun receiptSubmissionSendsExactlySixFieldsAndOnlyTheOutboxCanRepeatAnIdenticalPayload() = runBlocking {
        fixture { server, sessions, identity ->
            val api = OfflineClient(sessions, identity)
            val receipt = OfflineTestData.receipt
            server.enqueue(json("{}", 503))
            fails(OfflineFailure.UNAVAILABLE) { api.submitReceipt(receipt) }
            val first = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals(2, server.requestCount)
            server.enqueue(json(OfflineTestData.ack(duplicate = true)))
            assertTrue(api.submitReceipt(receipt).duplicate) // explicit identical caller retry
            val second = server.takeRequest(2, TimeUnit.SECONDS)!!
            val body = first.body.readUtf8()
            assertEquals(body, second.body.readUtf8())
            assertEquals("POST", first.method)
            assertEquals("/api/me/offline/v1/play-receipts", first.path)
            assertEquals("fixture-csrf", first.getHeader("X-CSRF-Token"))
            val payload = Json.parseToJsonElement(body).jsonObject
            assertEquals(setOf("eventId", "trackId", "origin", "occurredAtMs", "elapsedMs", "progressedMs"), payload.keys)
            assertEquals("offline", payload.getValue("origin").jsonPrimitive.content)
            assertFalse(body.contains("fixture-token"))
            assertFalse(body.contains(identity.origin))
        }
    }

    @Test fun receiptConflictsClockErrorsAndInvalidAcksNeverBecomeAcceptanceOrAutomaticRetries() = runBlocking {
        fixture { server, sessions, identity ->
            val api = OfflineClient(sessions, identity)
            for ((status, failure) in listOf(409 to OfflineFailure.RECEIPT_CONFLICT, 422 to OfflineFailure.CLOCK_ERROR,
                404 to OfflineFailure.UNSUPPORTED, 403 to OfflineFailure.FORBIDDEN)) {
                server.enqueue(json("""{"error":"private diagnostic"}""", status))
                fails(failure) { api.submitReceipt(OfflineTestData.receipt) }
            }
            server.enqueue(json(OfflineTestData.ack("wrong-event")))
            fails(OfflineFailure.INVALID_RESPONSE) { api.submitReceipt(OfflineTestData.receipt) }
            assertEquals(6, server.requestCount)
        }
    }

    @Test fun invalidPathInputsAndRetiredIdentityDoNotDispatch() = runBlocking {
        fixture { server, sessions, identity ->
            val api = OfflineClient(sessions, identity)
            fails(OfflineFailure.INVALID_REQUEST) { api.manifest(OfflineCollectionRef(OfflineCollectionKind.PLAYLIST, "not/allowed")) }
            fails(OfflineFailure.INVALID_REQUEST) { api.prepareMedia("..") }
            fails(OfflineFailure.INVALID_REQUEST) { api.prepareMedia("\uD800") }
            val retired = OfflineClient(sessions, identity.copy(incarnation = identity.incarnation + 1))
            assertTrue(runCatching { retired.submitReceipt(OfflineTestData.receipt) }.exceptionOrNull() is CancellationException)
            assertEquals(1, server.requestCount)
        }
    }
}
