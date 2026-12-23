package dev.spofify.mobile.core.playback

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.http.MissingTrackAudio
import dev.spofify.mobile.core.http.OkHttpAuthApi
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in literal-wire check against an isolated Go fixture. Native decoder/FGS are not exercised. */
class AccountChannelGoFixtureTest {
    @Test fun kotlinPlaybackUsesRealGoV3AdmissionAndOwnership() = runBlocking {
        val ready = System.getenv("CROSS_NATIVE_READY")?.let {
            playbackJson.parseToJsonElement(Files.readString(Path.of(it))).jsonObject
        }
        val origin = System.getenv("SPOFIFY_V3_FIXTURE_URL") ?: ready?.string("origin")
        val username = System.getenv("SPOFIFY_V3_FIXTURE_USER") ?: ready?.string("username")
        val password = System.getenv("SPOFIFY_V3_FIXTURE_PASSWORD") ?: ready?.string("password")
        val track = System.getenv("SPOFIFY_V3_FIXTURE_TRACK") ?: ready?.getValue("trackIds")?.jsonArray?.first()?.jsonPrimitive?.content
        val device = System.getenv("SPOFIFY_V3_FIXTURE_DEVICE")
        val externalPeer = System.getenv("SPOFIFY_V3_FIXTURE_PEER")
        val expiryCheck = System.getenv("SPOFIFY_V3_FIXTURE_LEASE_EXPIRY") == "1"
        require((device == null) == (externalPeer == null))
        assumeTrue("Requires an isolated Go server and local fixture account/track", listOf(origin, username, password, track).all { !it.isNullOrBlank() })
        val url = URI(requireNotNull(origin))
        require(url.scheme in setOf("http", "https") && url.host in setOf("localhost", "127.0.0.1", "[::1]") &&
            url.userInfo == null && url.query == null && url.fragment == null && url.path in setOf("", "/"))
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
        val http = OkHttpAuthApi.defaultClient()
        val sessions = SessionRepository(object : SessionStore {
            override fun read(): StoredSession? = null
            override fun write(value: StoredSession?) = Unit
        }, object : LoginStore {
            override fun read(): RememberedLogin? = null
            override fun write(value: RememberedLogin) = Unit
        }, AuthApiFactory { OkHttpAuthApi(it, http) }, scope)
        val channels = ArrayList<AccountChannel>()
        try {
            sessions.start()
            withTimeout(10_000) { sessions.state.first { it is AuthState.SignedOut } }
            sessions.signIn(origin, requireNotNull(username), requireNotNull(password))
            val identity = withTimeout(10_000) { sessions.onlineGrant.first { it != null } }!!.identity
            val instance = "android-v3-${UUID.randomUUID()}"
            val first = "$instance-a"
            val second = "$instance-b"
            fun phone(name: String, id: String, afterConnect: (PlaybackConnection) -> PlaybackConnection = { it }): Pair<AccountChannel, FixtureAudio> {
                val audio = FixtureAudio()
                val transport = sessions.playbackTransport(identity)
                val channel = AccountChannel(PlaybackTransport { n, d, offer -> afterConnect(transport.connect(n, d, offer)) }, audio, scope)
                channels += channel
                channel.connect(name, id)
                return channel to audio
            }
            val reference = PlaybackTrackReference(requireNotNull(track))
            if (device != null) {
                // The handoff checkpoint depends on how much PCM Rust rendered. Capture
                // the grant itself: the first observed local view can already include Seek.
                var handoff: AccountCursor? = null
                val (mobile, audio) = phone("Fixture Android", device) { socket ->
                    object : PlaybackConnection by socket {
                        override val messages = socket.messages.onEach { text ->
                            if (handoff == null) {
                                val frame = playbackJson.parseToJsonElement(text).jsonObject
                                if (frame.kind == "snapshot" && frame.getValue("owner").jsonObject["deviceId"]?.jsonPrimitive?.content == device)
                                    handoff = playbackJson.decodeFromJsonElement<AccountCursor>(frame.getValue("player").jsonObject.getValue("cursor"))
                            }
                        }
                    }
                }
                val following = mobile.await { !it.localOutput && it.snapshot?.selectedDeviceId == externalPeer }
                assertTrue(mobile.playTrack(reference))
                val remote = mobile.await { it.isPlaying && it.current?.id == track && it.current?.key?.let(::isPublishedQueueKey) == true }
                assertEquals(0, audio.starts)
                assertEquals(externalPeer, remote.snapshot?.selectedDeviceId)
                assertTrue(mobile.selectDevice(device))
                val local = mobile.await { it.snapshot?.selectedDeviceId == device && it.localOutput && it.isPlaying }
                assertEquals(following.snapshot!!.outputVersion + 1, local.snapshot?.outputVersion)
                assertEquals(remote.snapshot?.state?.occurrence?.eventId, local.snapshot?.state?.occurrence?.eventId)
                // Rust may issue its reciprocal Seek before this coroutine resumes.
                // Its marker follows demotion, silent PCM and the committed 5s Seek.
                val control = Path.of(requireNotNull(System.getenv("CROSS_NATIVE_CONTROL")))
                withTimeout(8_000) {
                    while (!Files.isRegularFile(control.resolve("cross-rust-asserted"))) delay(25)
                }
                val grant = requireNotNull(handoff)
                val visit = requireNotNull(remote.snapshot?.state?.occurrence)
                assertEquals(visit.key, grant.key)
                assertEquals(visit.eventId, grant.occurrence)
                assertTrue(grant.desiredPlaying)
                val generation = requireNotNull(local.snapshot).outputVersion
                assertEquals(listOf(
                    Start(visit.eventId, generation, grant.positionMs.seconds()),
                    Start(visit.eventId, generation, 5.0),
                ), audio.executions)
                return@runBlocking
            }
            if (expiryCheck) {
                val absent = runCatching { sessions.audio(identity, "missing-${UUID.randomUUID()}", 0, null).close() }.exceptionOrNull()
                assertTrue("Only an authoritative missing-audio response gives positive media evidence", absent is MissingTrackAudio)
            }
            val (owner, ownerAudio) = phone("Fixture phone A", first)
            val initial = owner.await { it.localOutput && it.snapshot?.selectedDeviceId == first }
            assertTrue("Use a fresh fixture account without a saved queue", initial.queue.isEmpty())
            val (controller, controllerAudio) = phone("Fixture phone B", second)
            controller.await { !it.localOutput && it.snapshot?.selectedDeviceId == first }
            assertTrue(controller.playTrack(reference))
            val playing = owner.await { it.current?.id == track && it.isPlaying }
            var visit = requireNotNull(playing.snapshot?.state?.occurrence).eventId
            controller.await { it.snapshot?.state?.occurrence?.eventId == visit && it.isPlaying }
            val oldBinding = requireNotNull(ownerAudio.facts().binding)
            val duration = requireNotNull(playing.current).duration.also { assertTrue(it > 0.0) }
            val seek = playbackPositionMs(duration * 0.4) / 1000.0
            assertTrue(controller.seek(seek))
            owner.await("owner applied Seek") { it.isPlaying && it.playback?.let { p -> p.elapsed >= seek && p.eventId == visit } == true }
            controller.await("follower observed Seek") { it.isPlaying && it.playback?.let { p -> p.elapsed >= seek && p.eventId == visit } == true }
            assertEquals(2, ownerAudio.starts)
            ownerAudio.lateEof(oldBinding) // A callback from the invalidated pre-Seek binding.
            yield()
            assertEquals(2, ownerAudio.starts)

            System.getenv("CROSS_NATIVE_CONTROL")?.let { control ->
                assertTrue(controller.setRepeat("one"))
                owner.await { it.snapshot?.state?.repeat == "one" }
                val hold = Path.of(control, "hold.out.$first.execute")
                val entered = Path.of(control, "entered.out.$first.execute")
                Files.createFile(hold)
                try {
                    val heldSeek = duration * 0.7
                    assertTrue(controller.seek(heldSeek))
                    withTimeout(4_000) { while (!Files.exists(entered)) delay(5) }
                    ownerAudio.finish() // Repeat the same row before its original visit can receive execute.
                    owner.await("owner naturally repeated before held Seek") { it.isPlaying && it.snapshot?.state?.occurrence?.eventId != visit }
                    val repeated = controller.await("follower saw authoritative repeat before held Seek") {
                        it.snapshot?.state?.occurrence?.eventId != visit && it.current?.key?.let(::isPublishedQueueKey) == true
                    }
                    val newVisit = requireNotNull(repeated.snapshot?.state?.occurrence).eventId
                    assertEquals(3, ownerAudio.starts)
                    assertTrue(requireNotNull(repeated.playback).elapsed < heldSeek)
                    Files.delete(entered)
                    owner.await("owner kept repeated visit after late Seek") { it.isPlaying && it.snapshot?.state?.occurrence?.eventId == newVisit }
                    visit = newVisit
                } finally {
                    Files.deleteIfExists(entered)
                    Files.deleteIfExists(hold)
                }
                assertTrue(controller.setRepeat("off"))
                owner.await { it.snapshot?.state?.repeat == "off" }
                assertEquals(3, ownerAudio.starts)
            }
            val startsBeforeNext = ownerAudio.starts
            assertTrue(controller.queueTrack(reference))
            controller.await { it.queue.size == 2 && it.queue.all { row -> isPublishedQueueKey(row.key) } }
            assertTrue(controller.next())
            val next = owner.await { it.snapshot?.state?.position == 1 && it.isPlaying }
            val nextVisit = requireNotNull(next.snapshot?.state?.occurrence).eventId
            assertNotEquals(visit, nextVisit)
            controller.await { it.snapshot?.state?.occurrence?.eventId == nextVisit && it.isPlaying }
            assertEquals(startsBeforeNext + 1, ownerAudio.starts)
            assertEquals(0, controllerAudio.starts)
            assertTrue(controller.selectDevice(second))
            val selected = controller.await { it.snapshot?.selectedDeviceId == second && it.localOutput && it.isPlaying }
            owner.await { it.snapshot?.selectedDeviceId == second && !it.localOutput }
            assertFalse(ownerAudio.facts().isPlaying)
            assertEquals(nextVisit, selected.snapshot?.state?.occurrence?.eventId)
            var ownerSockets = 0
            var droppedRefreshes = 0
            var reconcileAttempts = 0
            val (replacement, replacementAudio) = phone("Fixture phone B", second) { current ->
                val binding = ++ownerSockets
                object : PlaybackConnection by current {
                    override fun send(text: String): Boolean {
                        val kind = playbackJson.parseToJsonElement(text).jsonObject.kind
                        if (expiryCheck && binding == 1 && kind == "refresh") {
                            droppedRefreshes++ // Simulate a missed lease pulse, not a closed transport.
                            return true
                        }
                        if (kind == "reconcileClaim") reconcileAttempts++
                        return current.send(text)
                    }
                }
            }
            val rebound = replacement.await { it.snapshot?.selectedDeviceId == second && it.localOutput && it.isPlaying }
            controller.await { it.superseded && !it.localOutput }
            assertFalse(controllerAudio.facts().isPlaying)
            assertEquals(selected.snapshot?.outputVersion, rebound.snapshot?.outputVersion)
            assertEquals(nextVisit, rebound.snapshot?.state?.occurrence?.eventId)
            assertEquals(1, replacementAudio.starts)
            if (expiryCheck) {
                val original = replacementAudio.facts().binding
                withTimeout(15_000) { replacement.state.first { it.connection == PlaybackConnectionState.DISCONNECTED } }
                val oldGeneration = requireNotNull(rebound.snapshot).outputVersion
                val checkpoint = owner.await("Go published the paused ownerless checkpoint") {
                    it.snapshot?.outputVersion == oldGeneration + 1 && it.snapshot.selectedDeviceId.isEmpty()
                }
                assertFalse(checkpoint.desiredPlaying)
                assertTrue(replacementAudio.facts().isPlaying)
                // A new idle socket is automatically selected. No one asked to play there.
                val idleId = "$instance-idle"
                val (idle, idleAudio) = phone("Idle phone", idleId)
                idle.await { it.snapshot?.selectedDeviceId == idleId && !it.desiredPlaying }
                replacement.connect("Fixture phone B", second)
                val recovered = replacement.await("Go accepted the exact continuing cursor") {
                    it.snapshot?.outputVersion == oldGeneration + 3 && it.localOutput && !it.isolatedOutput && it.isPlaying
                }
                owner.await { it.snapshot?.outputVersion == oldGeneration + 3 && it.isPlaying }
                assertEquals(next.current?.key, recovered.current?.key)
                assertEquals(nextVisit, recovered.snapshot?.state?.occurrence?.eventId)
                assertTrue(droppedRefreshes > 0)
                assertEquals(0, reconcileAttempts) // The opening snapshot already confirmed the cursor.
                idle.await { it.snapshot?.selectedDeviceId == second && !it.localOutput }
                assertEquals(0, idleAudio.starts)
                assertEquals(2, ownerSockets)
                assertEquals(original, replacementAudio.facts().binding)
                assertEquals(1, replacementAudio.starts)
                assertFalse(ownerAudio.facts().isPlaying)
            }
            replacementAudio.finish()
            val stopped = owner.await { !it.desiredPlaying && it.snapshot?.state?.occurrence?.eventId == nextVisit }
            assertFalse(stopped.isPlaying)
            assertEquals(0.0, stopped.playback?.elapsed ?: -1.0, 0.0)
        } finally {
            channels.asReversed().forEach(AccountChannel::close)
            scope.coroutineContext.job.cancelAndJoin()
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdownNow()
        }
    }

    @Test fun activeAndroidStartsVerifiedManualTrackBeforeGoHydratesTheQueue() = runBlocking {
        val descriptor = System.getenv("SPOFIFY_FAST_START_FIXTURE")
        assumeTrue("Requires a private Go --fast-play-start fixture descriptor", !descriptor.isNullOrBlank())
        val path = Path.of(requireNotNull(descriptor))
        require(path.isAbsolute)
        val ready = playbackJson.parseToJsonElement(Files.readString(path)).jsonObject
        require(ready.string("event") == "ready")
        val origin = ready.string("origin")
        val url = URI(origin)
        require(url.scheme == "http" && url.host in setOf("127.0.0.1", "[::1]") && url.port > 0 &&
            url.userInfo == null && url.query == null && url.fragment == null && url.path in setOf("", "/"))
        val fixture = ready.getValue("fastPlayStart").jsonObject
        val release = Path.of(fixture.string("releaseFile"))
        val root = Path.of(ready.string("stateRoot")).toRealPath()
        require(release.isAbsolute && release.parent.toRealPath().startsWith(root) && !Files.exists(release))
        val playlistId = fixture.string("playlistId")
        val entryId = fixture.string("entryId")
        val trackId = fixture.string("trackId")
        val total = ready.getValue("targets").jsonArray.map { it.jsonObject }.single { it.string("id") == playlistId }
            .getValue("total").jsonPrimitive.int
        require(total > 3 && trackId == ready.string("duplicateTrackId"))
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
        val http = OkHttpAuthApi.defaultClient()
        val sessions = SessionRepository(object : SessionStore {
            override fun read(): StoredSession? = null
            override fun write(value: StoredSession?) = Unit
        }, object : LoginStore {
            override fun read(): RememberedLogin? = null
            override fun write(value: RememberedLogin) = Unit
        }, AuthApiFactory { OkHttpAuthApi(it, http) }, scope)
        val channels = ArrayList<AccountChannel>()
        try {
            sessions.start()
            withTimeout(10_000) { sessions.state.first { it is AuthState.SignedOut } }
            sessions.signIn(origin, ready.string("username"), ready.string("password"))
            val identity = withTimeout(10_000) { sessions.onlineGrant.first { it != null } }!!.identity
            fun phone(id: String): Pair<AccountChannel, FixtureAudio> {
                val audio = FixtureAudio()
                return AccountChannel(sessions.playbackTransport(identity), audio, scope).also {
                    channels += it
                    it.connect(id, id)
                } to audio
            }
            val (owner, ownerAudio) = phone("fast-android-active-${UUID.randomUUID()}")
            val initial = owner.await { it.localOutput && it.connection == PlaybackConnectionState.READY }
            assertTrue(initial.queue.isEmpty())
            val (follower, followerAudio) = phone("fast-android-follower-${UUID.randomUUID()}")
            follower.await { !it.localOutput && it.snapshot?.selectedDeviceId == initial.deviceId }

            assertTrue(follower.playTrack(PlaybackTrackReference(trackId, entryId), PlaybackContext("playlist", playlistId, "Fixture playlist")))
            val early = withTimeout(5_000) { ownerAudio.firstStart.await() }
            assertEquals(trackId, early.trackId)
            assertTrue(ownerAudio.facts().isPlaying)
            assertFalse(Files.exists(release))
            assertEquals(initial.snapshot?.stateVersion, owner.state.value.snapshot?.stateVersion)
            assertTrue(owner.state.value.queue.isEmpty())
            assertFalse(owner.state.value.isPlaying)
            assertEquals(0, followerAudio.starts)

            Files.createFile(release)
            val playing = owner.await { it.isPlaying && it.current?.entryId == entryId && it.queue.size == total }
            val followed = follower.await { it.isPlaying && it.snapshot?.state?.occurrence == playing.snapshot?.state?.occurrence }
            assertEquals(trackId, playing.current?.id)
            assertEquals(1, playing.snapshot!!.state.position)
            assertEquals(1, followed.snapshot!!.state.position)
            assertEquals(trackId, playing.queue.first().id)
            assertNotEquals(entryId, playing.queue.first().entryId)
            assertEquals(entryId, playing.queue[1].entryId)
            assertEquals(3, playing.queue.count { it.id == trackId })
            assertTrue(playing.queue.all { isPublishedQueueKey(it.key) })
            assertEquals(playing.queue, followed.queue)
            assertEquals(1, ownerAudio.starts)
            assertEquals(early, ownerAudio.facts().binding)
            assertEquals(0, followerAudio.starts)
        } finally {
            channels.asReversed().forEach(AccountChannel::close)
            scope.coroutineContext.job.cancelAndJoin()
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdownNow()
        }
    }

    private suspend fun AccountChannel.await(label: String = "expected playback state", predicate: (PlaybackView) -> Boolean): PlaybackView =
        withTimeoutOrNull(10_000) { state.first(predicate) } ?: error("Timed out: $label (${state.value.connection})")

    private data class Start(val visit: String, val generation: Long, val elapsed: Double)

    private class FixtureAudio : AudioExecutor {
        override val observations = MutableSharedFlow<AudioObservation>(extraBufferCapacity = 16)
        private var latest = AudioFacts()
        val executions = mutableListOf<Start>()
        val starts get() = executions.size
        val firstStart = CompletableDeferred<AudioBinding>()
        override fun facts() = latest
        override fun pause() { latest = latest.copy(isPlaying = false) }
        override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double) = error("Use fenced execution")
        override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double,
            desiredPlaying: Boolean, isAuthorized: () -> Boolean): AudioResult {
            if (!isAuthorized()) return AudioResult.REJECTED
            if (desiredPlaying) executions += Start(binding.eventId, binding.outputVersion, elapsed)
            latest = AudioFacts(binding, elapsed, duration = track?.duration ?: 0.0, isPlaying = desiredPlaying)
            if (desiredPlaying) firstStart.complete(binding)
            return AudioResult.OK
        }
        fun lateEof(binding: AudioBinding) {
            check(observations.tryEmit(AudioObservation(binding, AudioFacts(binding, latest.duration, ended = true))))
        }
        fun finish() {
            val binding = requireNotNull(latest.binding)
            latest = latest.copy(isPlaying = false, ended = true, elapsed = latest.duration)
            check(observations.tryEmit(AudioObservation(binding, latest)))
        }
    }
}
