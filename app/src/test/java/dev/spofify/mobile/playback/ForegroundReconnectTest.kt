package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.origin.ServerOrigin
import dev.spofify.mobile.core.playback.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundReconnectTest {
    private enum class Reply { OK, TRANSIENT, INVALID, WRONG_ACCOUNT, REJECTED }
    private class Fixture(private val test: TestScope) : AutoCloseable {
        val origin = ServerOrigin.parse("http://fixture.test:6030")
        fun summary(id: String = "fixture") = SessionSummary(id, "fixture", "user", "synthetic")
        var saved: StoredSession? = StoredSession(origin.value, "spofify_session=synthetic; Path=/; HttpOnly", summary())
        val store = object : SessionStore {
            override fun read() = saved
            override fun write(value: StoredSession?) { saved = value }
        }
        val logins = object : LoginStore {
            override fun read(): RememberedLogin? = error("must not read remembered credentials")
            override fun write(value: RememberedLogin) = error("must not write remembered credentials")
        }
        var policy = false
        val offline = object : ManualOfflineStore {
            override fun read() = policy
            override fun write(enabled: Boolean) { policy = enabled }
        }
        var reply = Reply.OK
        var retryAfterMs = 0L
        var sessionCalls = 0
        var sessionGate: Deferred<Unit>? = null
        val repository = newRepo()
        fun newRepo() = SessionRepository(store, logins, AuthApiFactory {
            object : AuthApi {
                override val origin = this@Fixture.origin
                override suspend fun login(username: String, password: String): AuthReply = error("no password replay")
                override suspend fun logout(cookie: String, csrfToken: String) = error("unexpected logout")
                override fun validateCookie(cookie: String) = Unit
                override fun cancel() = Unit
                override suspend fun session(cookie: String): AuthReply {
                    sessionCalls++
                    sessionGate?.await()
                    return when (reply) {
                        Reply.OK -> AuthReply(summary(), null, null)
                        Reply.WRONG_ACCOUNT -> AuthReply(summary("wrong-account"), null, null)
                        Reply.INVALID -> throw AuthFailure(AuthFailure.Kind.INVALID_RESPONSE)
                        Reply.REJECTED -> throw AuthFailure(AuthFailure.Kind.UNAUTHORIZED)
                        Reply.TRANSIENT -> throw AuthFailure(AuthFailure.Kind.UNAVAILABLE, transient = true, retryAfterMs = retryAfterMs)
                    }
                }
            }
        }, test.backgroundScope, StandardTestDispatcher(test.testScheduler), offline)
        var socketUp = true
        var attempts = 0
        var socket: Socket? = null
        var elapsedDuringSuspend = 0L
        val clock = object : PlaybackClock {
            override fun monotonicMs() = test.testScheduler.currentTime + elapsedDuringSuspend
            override fun wallTimeMs() = 1_700_000_000_000L + monotonicMs()
        }
        val controller = AccountChannel(PlaybackTransport { _, _, _ ->
            attempts++
            if (!socketUp) throw IOException("fixture socket unavailable")
            Socket().also { socket = it }
        }, object : AudioExecutor {
            override val observations = emptyFlow<AudioObservation>()
            override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double) = AudioResult.OK
            override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double,
                desiredPlaying: Boolean, isAuthorized: () -> Boolean) = AudioResult.REJECTED
            override fun pause() = Unit
            override fun facts() = AudioFacts()
        }, test.backgroundScope, clock)
        val view get() = controller.state.value
        var loop: PlaybackReconnect? = null
        var exact: OnlineGrant? = null
        val watcher = test.backgroundScope.launch {
            repository.onlineGrant.collect { grant ->
                if (exact === grant) return@collect
                loop?.close()
                exact = grant
                loop = grant?.let { g ->
                    PlaybackReconnect(test.backgroundScope, controller.state,
                        { repository.onlineGrant.value === g && !repository.manualOffline.value },
                        { controller.connect("Phone", "phone", g) },
                        { if (it()) repository.confirmServiceAfterSocketFailures(g) }).also { it.start() }
                }
            }
        }
        var renewals = 0
        val maintenance = PlaybackSessionMaintenance(test.backgroundScope, { true },
            { view.connection == PlaybackConnectionState.READY && repository.onlineGrant.value != null },
            { renewals++; repository.renew(requireNotNull(exact).identity) }, {})
        fun start() { repository.start(); maintenance.start(); test.runCurrent(); snapshot() }
        fun snapshot(revision: Long = 1) {
            requireNotNull(socket).frames.trySend(accountSnapshot("c$attempts", false,
                nowMs = clock.wallTimeMs(), revision = revision)).getOrThrow()
            test.runCurrent()
            assertEquals(PlaybackConnectionState.READY, view.connection)
        }
        fun drop() { socketUp = false; requireNotNull(socket).close(); test.runCurrent() }
        fun tick(ms: Long) { test.advanceTimeBy(ms); test.runCurrent() }
        // Same order as PlaybackOwner / NativePlayer, without an Android activity or OS timer.
        fun foreground() {
            repository.foregroundReturned()
            loop?.foregroundReturned()
            maintenance.refreshNow()
            test.runCurrent()
        }
        suspend fun manual(enabled: Boolean) {
            repository.setManualOffline(enabled) { controller.setOffline(true) }
            controller.setOffline(enabled)
            test.runCurrent()
        }
        override fun close() { watcher.cancel(); loop?.close(); maintenance.close(); controller.close() }
    }
    class Socket : PlaybackConnection {
        val frames = Channel<String>(Channel.UNLIMITED)
        override val messages = frames.receiveAsFlow()
        override var isOpen = true
        private val sent = mutableListOf<String>()
        fun commands() = sent.filter { "\"type\":\"command\"" in it }
        override fun send(text: String) = isOpen && sent.add(text)
        override fun close() { isOpen = false; frames.close() }
    }

    @Test fun localPlaybackDuringAdmissionDoesNotAnnounceOfflineUntilThereIsEvidence() = runTest {
        Fixture(this).use { f ->
            assertTrue(f.view.offline)
            assertNull(playbackNotice(f.view))
            f.repository.start()
            runCurrent()
            assertEquals(PlaybackConnectionState.CONNECTING, f.view.connection)
            assertNull(playbackNotice(f.view))
            f.manual(true)
            assertEquals("Offline", playbackNotice(f.view))
            f.manual(false)
            assertNull(playbackNotice(f.view))
            f.snapshot()
            assertNull(playbackNotice(f.view))
            f.drop()
            assertEquals("Offline", playbackNotice(f.view))
        }
        Fixture(this).use { f ->
            f.socketUp = false
            f.repository.start()
            runCurrent()
            assertEquals("Offline", playbackNotice(f.view))
            f.socketUp = true
            f.tick(2_000)
            assertEquals("Offline", playbackNotice(f.view))
            f.snapshot()
            assertNull(playbackNotice(f.view))
        }
    }

    @Test fun withoutHintsTheCappedWaitAndFirstSnapshotStillApply() = runTest {
        Fixture(this).use { f ->
            f.start(); f.drop(); f.tick(260_000) // More than the cap; the next capped wait has just begun.
            assertNotNull(f.repository.onlineGrant.value)
            assertEquals(OnlineValidation.VALIDATED, f.repository.onlineValidation.value)
            assertEquals("Offline", playbackNotice(f.view))
            assertFalse(f.policy)
            val attempts = f.attempts
            f.socketUp = true
            f.tick(127_999); assertEquals(attempts, f.attempts); assertEquals(0, f.renewals)
            f.tick(1); assertEquals(attempts + 1, f.attempts)
            f.tick(9_999); assertEquals("Offline", playbackNotice(f.view))
            f.snapshot(); assertNull(playbackNotice(f.view)); assertFalse(f.policy)
        }
    }

    @Test fun foregroundWakesCappedSocketWaitEvenIfUptimeDidNotAdvanceInSleep() = runTest {
        Fixture(this).use { f ->
            f.start(); f.drop(); f.tick(260_000)
            val attempts = f.attempts
            val grant = f.repository.onlineGrant.value
            // Model elapsedRealtime advancing during sleep without dispatching timers.
            f.elapsedDuringSuspend += 180_000
            f.socketUp = true
            f.foreground()
            assertEquals(attempts + 1, f.attempts)
            repeat(5) { f.foreground() }
            assertEquals(attempts + 1, f.attempts)
            assertEquals(0, f.renewals)
            f.snapshot()
            assertSame(grant, f.repository.onlineGrant.value)
        }
    }

    @Test fun jitterCannotSkipAnotherWaitUntilTheCappedTimerRuns() = runTest {
        Fixture(this).use { f ->
            f.start(); f.drop(); f.tick(260_000)
            val attempts = f.attempts
            val calls = f.sessionCalls
            repeat(5) { f.foreground() }
            assertEquals(attempts + 1, f.attempts)
            f.tick(127_999)
            repeat(5) { f.foreground() }
            assertEquals(attempts + 1, f.attempts)
            assertEquals(calls, f.sessionCalls) // Did not reset the socket failure/probe budget.
            f.tick(1)
            assertEquals(attempts + 2, f.attempts)
            f.foreground()
            assertEquals(attempts + 3, f.attempts)
        }
    }

    @Test fun foregroundWakesLiveValidationWithoutInterruptingOrQueueingDuringAnHttpCall() = runTest {
        Fixture(this).use { f ->
            f.start(); f.reply = Reply.TRANSIENT; f.drop(); f.tick(266_000)
            assertNull(f.repository.onlineGrant.value)
            val calls = f.sessionCalls
            val gate = CompletableDeferred<Unit>(); f.sessionGate = gate
            f.foreground()
            assertEquals(calls + 1, f.sessionCalls)
            repeat(5) { f.foreground() }
            f.tick(256_000)
            assertEquals(calls + 1, f.sessionCalls)
            gate.complete(Unit); runCurrent()
            f.reply = Reply.OK; f.socketUp = true
            f.tick(127_999)
            assertEquals(calls + 1, f.sessionCalls)
            f.tick(1); f.snapshot()
            assertEquals(calls + 2, f.sessionCalls)
            assertNotNull(f.repository.onlineGrant.value)
        }
    }

    @Test fun foregroundOnReadySocketOnlyRunsSingleFlightMaintenance() = runTest {
        Fixture(this).use { f ->
            f.start()
            val socket = f.socket
            val grant = f.repository.onlineGrant.value
            val gate = CompletableDeferred<Unit>(); f.sessionGate = gate
            repeat(5) { f.foreground() }
            assertEquals(1, f.renewals)
            assertEquals(2, f.sessionCalls)
            assertEquals(1, f.attempts)
            assertSame(grant, f.repository.onlineGrant.value)
            gate.complete(Unit); runCurrent()
            assertSame(grant, f.repository.onlineGrant.value)
            assertSame(socket, f.socket)
            assertEquals(PlaybackConnectionState.READY, f.view.connection)
        }
    }

    @Test fun positiveNetworkHintWakesOneCappedPlaybackWaitWithoutRestartingHandshake() = runTest {
        Fixture(this).use { f ->
            f.start(); f.drop(); f.tick(260_000)
            val attempts = f.attempts
            f.socketUp = true
            repeat(3) { f.loop?.networkImproved() }; runCurrent()
            assertEquals(attempts + 1, f.attempts)
            repeat(3) { f.loop?.networkImproved() }; f.tick(9_999)
            assertEquals(attempts + 1, f.attempts)
            f.snapshot(); assertFalse(f.policy)
        }
    }

    @Test fun unansweredPlaybackRepairReconnectsWithoutForegroundHintOrResendingAdd() = runTest {
        Fixture(this).use { f ->
            f.start()
            val grant = f.repository.onlineGrant.value
            val oldSocket = requireNotNull(f.socket)
            assertTrue(f.controller.queueTrack(PlaybackTrackReference("in-flight")))
            oldSocket.frames.trySend("""{"type":"result","id":"c1:1","status":"accepted","revision":1}""").getOrThrow()
            oldSocket.frames.trySend("""{"type":"state","generation":1,"revision":3,"delta":{"repeat":"all"}}""").getOrThrow()
            f.tick(4_999)
            assertFalse(f.controller.queueTrack(PlaybackTrackReference("after"), next = true))
            assertEquals(1, f.attempts)
            f.tick(1)
            assertFalse(oldSocket.isOpen)
            assertEquals(2, f.attempts)
            assertEquals(PlaybackConnectionState.CONNECTING, f.view.connection)
            assertFalse(f.controller.queueTrack(PlaybackTrackReference("after"), next = true))
            f.snapshot(revision = 3)
            val newSocket = requireNotNull(f.socket)
            assertTrue(newSocket.commands().isEmpty())
            assertTrue(f.controller.queueTrack(PlaybackTrackReference("after"), next = true))
            assertTrue("\"id\":\"c2:1\"" in newSocket.commands().single())
            assertTrue("\"id\":\"c1:1\"" in oldSocket.commands().single())
            assertSame(grant, f.repository.onlineGrant.value)
        }
    }

    @Test fun alreadyReadySocketWithNoIncomingFramesIsNotAnOfflineTransitionByItself() = runTest {
        Fixture(this).use { f ->
            f.start(); f.tick(512_000)
            assertTrue(f.renewals > 0) // Independent healthy HTTP is not a socket liveness check.
            f.loop?.networkImproved(); runCurrent()
            assertEquals(1, f.attempts)
            assertEquals(PlaybackConnectionState.READY, f.view.connection)
            assertNull(playbackNotice(f.view))
        }
    }

    @Test fun throttledProbeAndValidationRecoverAutomaticallyWithoutRacingTheCooldown() = runTest {
        Fixture(this).use { f ->
            f.start()
            f.reply = Reply.TRANSIENT
            f.retryAfterMs = 12_000
            f.drop(); f.tick(6_000)
            assertNull(f.repository.onlineGrant.value)
            f.repository.networkImproved(); f.foreground(); f.tick(11_999)
            assertEquals(2, f.sessionCalls)
            f.tick(1)
            assertEquals(3, f.sessionCalls)
            f.reply = Reply.OK
            f.socketUp = true
            f.repository.networkImproved(); f.foreground(); f.tick(11_999)
            assertEquals(3, f.sessionCalls)
            f.tick(1)
            assertEquals(4, f.sessionCalls)
            f.snapshot()
            assertNull(playbackNotice(f.view))
            assertFalse(f.policy)
        }
    }

    @Test fun manualOfflineCancelsScheduledValidationDuringServerCooldown() = runTest {
        Fixture(this).use { f ->
            f.start()
            f.reply = Reply.TRANSIENT
            f.retryAfterMs = 12_000
            f.drop(); f.tick(6_000)
            f.manual(true)
            f.reply = Reply.OK
            f.repository.networkImproved(); f.foreground(); f.tick(60_000)
            assertEquals(2, f.sessionCalls)
            assertNull(f.repository.onlineGrant.value)
            assertTrue(f.policy)
        }
    }

    @Test fun malformedOrWrongAccountAfterConfirmedOutageStopsRecoveryAndToggleRearmsIt() = runTest {
        for (invalid in listOf(Reply.INVALID, Reply.WRONG_ACCOUNT)) Fixture(this).use { f ->
            f.start(); val owner = requireNotNull(f.exact).identity
            f.reply = Reply.TRANSIENT
            f.drop(); f.tick(6_000)
            assertNull(f.repository.onlineGrant.value)
            assertEquals(2, f.sessionCalls)
            f.reply = invalid; f.tick(2_000)
            assertEquals(3, f.sessionCalls)
            assertEquals(OnlineValidation.UNAVAILABLE, f.repository.onlineValidation.value)
            assertEquals(owner, (f.repository.state.value as AuthState.Authenticated).identity)
            assertEquals(owner.accountId, requireNotNull(f.saved).session.accountId)
            f.reply = Reply.OK; f.socketUp = true
            f.foreground(); f.repository.refresh(); f.repository.networkImproved(); f.loop?.networkImproved(); f.tick(512_000)
            assertEquals(3, f.sessionCalls); assertEquals(5, f.attempts)
            assertEquals("Offline", playbackNotice(f.view)); assertFalse(f.policy)
            f.manual(true)
            val restarted = f.newRepo(); restarted.start()
            repeat(5) { f.foreground(); restarted.foregroundReturned() }
            f.tick(256_000)
            assertTrue(restarted.manualOffline.value); assertNull(restarted.onlineGrant.value)
            assertEquals(3, f.sessionCalls); assertEquals(5, f.attempts)
            f.manual(false); f.snapshot()
            assertEquals(owner, requireNotNull(f.repository.onlineGrant.value).identity)
            assertEquals(4, f.sessionCalls); assertEquals(6, f.attempts)
            assertFalse(f.policy); assertNull(playbackNotice(f.view))
        }
    }

    @Test fun wrongAccountDuringLiveRenewalRetiresAuthorityWithoutSchedulingValidation() = runTest {
        Fixture(this).use { f ->
            f.start(); val owner = requireNotNull(f.exact).identity
            f.reply = Reply.WRONG_ACCOUNT; f.foreground()
            assertEquals(1, f.renewals); assertNull(f.repository.onlineGrant.value)
            assertEquals(OnlineValidation.UNAVAILABLE, f.repository.onlineValidation.value)
            assertEquals(owner, (f.repository.state.value as AuthState.Authenticated).identity)
            assertEquals(owner.accountId, requireNotNull(f.saved).session.accountId)
            f.reply = Reply.OK; f.foreground(); f.repository.refresh(); f.repository.networkImproved(); f.tick(512_000)
            assertEquals(2, f.sessionCalls); assertEquals(1, f.attempts)
            assertEquals("Offline", playbackNotice(f.view)); assertFalse(f.policy)
        }
    }

    @Test fun authoritative401SignsOutAndDoesNotRetryOrAllowToggleToResurrectIdentity() = runTest {
        Fixture(this).use { f ->
            f.start(); f.reply = Reply.TRANSIENT; f.drop(); f.tick(6_000)
            f.reply = Reply.REJECTED; f.tick(2_000)
            assertEquals(AuthState.SignedOut(AuthNotice.SESSION_EXPIRED), f.repository.state.value)
            assertNull(f.saved); assertNull(f.repository.onlineGrant.value); assertFalse(f.policy)
            f.reply = Reply.OK; f.socketUp = true
            f.foreground(); f.repository.refresh(); f.repository.networkImproved(); f.tick(512_000)
            f.manual(true); f.manual(false)
            assertEquals(3, f.sessionCalls); assertEquals(5, f.attempts)
            assertEquals(AuthState.SignedOut(AuthNotice.SESSION_EXPIRED), f.repository.state.value)
        }
    }
}
