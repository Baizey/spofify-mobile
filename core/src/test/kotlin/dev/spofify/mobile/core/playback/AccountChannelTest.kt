package dev.spofify.mobile.core.playback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.cache.MusicRecording
import dev.spofify.mobile.core.personal.PersonalUpdate
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AccountChannelTest {
    private class Socket : PlaybackConnection {
        var open = true
        var replaced = false
        override val isOpen get() = open
        override val superseded get() = replaced
        private val frames = Channel<String>(Channel.UNLIMITED)
        override val messages = frames.receiveAsFlow()
        val sent = mutableListOf<JsonObject>()
        override fun send(text: String): Boolean {
            if (!open) return false
            sent += playbackJson.parseToJsonElement(text).jsonObject
            return true
        }
        fun frame(vararg values: Pair<String, Any?>) { check(frames.trySend(fields(*values).toString()).isSuccess) }
        fun report() = sent.last { it.kind == "report" }
        fun commands() = sent.filter { it.kind == "command" }.map { playbackJson.decodeFromJsonElement<AccountCommand>(JsonObject(it - "type")) }
        override fun close() { open = false; frames.close() }
    }

    private class Audio : AudioExecutor {
        override val observations = MutableSharedFlow<AudioObservation>(extraBufferCapacity = 16)
        var facts = AudioFacts()
        var refusal = false
        var readyGate: CompletableDeferred<Unit>? = null
        var pauses = 0
        val starts = mutableListOf<AudioBinding>()
        val seeks = mutableListOf<Double>()
        val guards = mutableListOf<() -> Boolean>()
        override fun facts() = facts
        override fun pause() { pauses++; facts = facts.copy(isPlaying = false) }
        override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double) = error("unused")
        override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double,
            desiredPlaying: Boolean, isAuthorized: () -> Boolean): AudioResult {
            if (!isAuthorized()) return AudioResult.REJECTED
            starts += binding
            seeks += elapsed
            guards += isAuthorized
            facts = AudioFacts(binding, elapsed, duration = 48.0, isPlaying = desiredPlaying && !refusal)
            readyGate?.await()
            return if (refusal) AudioResult.BLOCKED else AudioResult.OK
        }
        fun eof(elapsed: Double, signal: Boolean = true) {
            val b = requireNotNull(facts.binding)
            facts = facts.copy(elapsed = elapsed, ended = true, isPlaying = false)
            if (signal) check(observations.tryEmit(AudioObservation(b, facts)))
        }
    }

    private class Fixture(val test: TestScope, confirmedPlaylist: (String) -> Boolean = { true },
        revalidate: (String, String?, String) -> Boolean = { _, _, _ -> false },
        localRows: (PlaybackTrackReference?, PlaybackContext?) -> LocalPlaybackRows? = { _, _ -> LocalPlaybackRows(rows) },
        checkAudio: suspend (PlaybackTrack, () -> Boolean) -> Boolean = { _, allowed -> allowed() }) {
        val audio = Audio()
        var socket = Socket()
        var opens = 0
        var session = "room"
        var wallShift = 0L
        var upgradeDelay = 0L
        val clock = object : PlaybackClock {
            override fun monotonicMs() = test.testScheduler.currentTime
            override fun wallTimeMs() = WALL + monotonicMs() + wallShift
        }
        var offer: PlaybackReturn? = null
        val plays = mutableListOf<QualifiedPlay>()
        val channel = AccountChannel(PlaybackTransport { _, _, returning ->
            offer = returning
            opens++
            delay(upgradeDelay)
            socket
        }, audio, test.backgroundScope, clock, library = object : LocalPlaybackLibrary {
            override suspend fun hasAudio(track: PlaybackTrack, isAuthorized: () -> Boolean) = checkAudio(track, isAuthorized)
            override fun resolve(track: PlaybackTrackReference?, context: PlaybackContext?) = localRows(track, context)
        }, recordPlay = plays::add, canPlaySharedPlaylist = confirmedPlaylist, canRevalidateManualOccurrence = revalidate)
        private val defaultRoster = listOf(AccountDevice("self", "Phone", true), AccountDevice("other", "Other", true))
        val view get() = channel.state.value
        fun connect() { channel.connect("Phone", "self"); test.runCurrent() }
        fun snapshot(owner: String? = "self", generation: Long = 1, revision: Long = 1,
            cursor: AccountCursor = first, observation: AccountObservation? = null, connection: String = "socket-1",
            orderedTrackPlay: JsonElement? = null, roster: List<AccountDevice> = defaultRoster) {
            snapshot(AccountState(rows, cursor, "off", false), owner, generation, revision, observation, connection, orderedTrackPlay, roster)
        }
        fun snapshot(player: AccountState, owner: String? = "self", generation: Long = 1, revision: Long = 1,
            observation: AccountObservation? = null, connection: String = "socket-1", orderedTrackPlay: JsonElement? = null,
            roster: List<AccountDevice> = defaultRoster) {
            val optional = buildList {
                observation?.let { add("observation" to encode(it)) }
                orderedTrackPlay?.let { add("orderedTrackPlay" to it) }
            }.toTypedArray()
            socket.frame("type" to "snapshot", "sessionId" to session, "connectionId" to connection,
                "revision" to revision, "owner" to encode(AccountOwner(generation, owner)),
                "devices" to encode(roster),
                "player" to encode(player), "serverTimeMs" to WALL + clock.monotonicMs(), *optional)
            test.runCurrent()
        }
        fun delta(revision: Long, delta: AccountDelta, command: AccountCommand? = null, generation: Long = 1) {
            val optional = command?.let { arrayOf("command" to commandWire(it)) } ?: emptyArray()
            socket.frame("type" to "state", "generation" to generation, "revision" to revision, "delta" to encode(delta), *optional)
            test.runCurrent()
        }
        fun execute(command: AccountCommand, revision: Long = 1, generation: Long = 1) {
            socket.frame("type" to "execute", "generation" to generation, "revision" to revision, "command" to commandWire(command))
            test.runCurrent()
        }
        fun result(command: AccountCommand, status: String, revision: Long) {
            socket.frame("type" to "result", "id" to command.id, "status" to status, "revision" to revision)
            test.runCurrent()
        }
        fun disconnect() { socket.close(); test.runCurrent(); socket = Socket() }
    }

    @Test fun attachedQualificationFallsBackAtDisconnectWithItsOriginalEvidenceEvenWithoutAnotherSample() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        repeat(130) { n ->
            f.audio.facts = f.audio.facts.copy(elapsed = (n + 1) * 0.25)
            advanceTimeBy(250); runCurrent()
        }
        assertTrue(f.plays.isEmpty())
        f.disconnect()
        val receipt = f.plays.single().receipt
        assertEquals("v3:5cf544a336b6821ada1384f222d7d4b91ef6bd98342f07cd95bed254e73290e5", receipt.eventId)
        assertEquals(WALL + 30_250, receipt.occurredAtMs)
        assertEquals(30_250L, receipt.progressedMs)
        f.channel.setOffline(true)
        advanceTimeBy(1_000)
        assertEquals(1, f.plays.size)
    }

    @Test fun retainedManualAudioKeepsProgressAndSharedEventAcrossAChangedRoom() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        repeat(200) { n ->
            if (n == 40) f.channel.setOffline(true)
            if (n == 80) {
                f.channel.setOffline(false)
                f.session = "other-room"
                f.socket = Socket(); f.connect(); f.snapshot(connection = "next")
                assertTrue(f.view.isolatedOutput)
            }
            f.audio.facts = f.audio.facts.copy(elapsed = (n + 1) * 0.25)
            advanceTimeBy(250); runCurrent()
        }
        val receipt = f.plays.single().receipt
        assertEquals("v3:5cf544a336b6821ada1384f222d7d4b91ef6bd98342f07cd95bed254e73290e5", receipt.eventId)
        assertEquals(WALL + 30_250, receipt.occurredAtMs)
    }

    @Test fun disconnectedOwnerKeepsSharedVisitIdentityAndNewManualPlaysStayPrivate() = runTest {
        val f = Fixture(this)
        f.connect()
        f.snapshot()
        f.disconnect()
        fun listen() {
            repeat(121) { n ->
                f.audio.facts = f.audio.facts.copy(elapsed = (n + 1) * 0.25)
                advanceTimeBy(250)
                runCurrent()
            }
        }
        listen()
        val shared = f.plays.single().receipt
        assertTrue(shared.eventId.matches(Regex("v3:[0-9a-f]{64}")))
        assertEquals("online", shared.origin)
        assertEquals(30_250L, shared.progressedMs)
        assertEquals(WALL + 30_250, shared.occurredAtMs)
        f.channel.setOffline(true)
        assertTrue(f.channel.playTrack(PlaybackTrackReference(rows.first().id)))
        runCurrent()
        listen()
        assertEquals(listOf("online", "offline"), f.plays.map { it.receipt.origin })
        assertTrue(f.plays.last().receipt.eventId.startsWith("mobile:"))
        f.channel.close()
    }

    @Test fun previousUsesTheMeasuredPositionNotTheCommandCursorOrExtrapolatedDisplayClock() = runTest {
        for (reported in listOf(3_000L, 3_001L, 12_000L)) {
            val f = Fixture(this)
            f.connect()
            val cursor = first.copy(positionMs = if (reported == 3_000L) 12_000 else 3_000)
            f.snapshot(AccountState(rows, cursor, "all", false), owner = "other",
                observation = AccountObservation(first.key, first.occurrence, reported, f.clock.wallTimeMs(), "playing"))
            advanceTimeBy(500); runCurrent()
            assertTrue(f.view.snapshot!!.state.elapsed > 3.0)
            val preview = f.view.previousTarget()
            assertEquals(if (reported == 3_000L) rows.last() else rows.first(), preview)
            assertTrue(f.channel.previous())
            assertEquals("previous", f.socket.commands().single().action.kind)
            assertEquals(preview, f.view.current)
            assertNotEquals(first.occurrence, f.view.snapshot!!.state.occurrence?.eventId)
            // An observation for the outgoing visit can arrive before the state echo.
            f.socket.frame("type" to "observation", "generation" to 1L, "revision" to 1L,
                "observation" to encode(AccountObservation(1, "first", cursor.positionMs, f.clock.wallTimeMs(), "playing")))
            runCurrent()
            assertEquals(preview, f.view.current)
            f.channel.close()
        }
    }

    @Test fun previousKeepsOnlyCompatibleMeasurementsUntilTheNextTransportIntent() = runTest {
        val f = Fixture(this)
        f.connect()
        val state = AccountState(rows, first, "all", false)
        f.snapshot(state, owner = "other", observation = AccountObservation(1, "first", 8_000, WALL, "loading"))
        fun report(position: Long, status: String, time: Long, visit: String = "first", revision: Long = 1) {
            f.socket.frame("type" to "observation", "generation" to 1L, "revision" to revision,
                "observation" to encode(AccountObservation(1, visit, position, WALL + time, status)))
            runCurrent()
        }
        assertEquals(rows.last(), f.view.previousTarget())
        report(3_000, "playing", 10)
        assertEquals(rows.last(), f.view.previousTarget())
        report(3_001, "buffering", 20)
        assertEquals(rows.first(), f.view.previousTarget())
        report(0, "paused", 15)
        report(0, "stopped", 21, visit = "old")
        report(0, "loading", 22)
        report(0, "failed", 23)
        assertEquals(rows.first(), f.view.previousTarget())
        // Seeking to the very same cursor must still retire the old measurement.
        assertTrue(f.channel.seek(0.0))
        assertEquals(rows.last(), f.view.previousTarget())
        f.delta(2, AccountDelta(cursor = first), f.socket.commands().single())
        report(12_000, "playing", 24, revision = 1)
        assertEquals(rows.last(), f.view.previousTarget())
        report(12_000, "paused", 25, revision = 2)
        assertEquals(rows.first(), f.view.previousTarget())
        f.snapshot(state, owner = "other", generation = 2, revision = 2)
        assertEquals(rows.last(), f.view.previousTarget())
    }

    @Test fun ownerPreviousPreviewFollowsTheSentDecoderMeasurementAcrossThreeSeconds() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(cursor = AccountCursor(2, "second", 0, true))
        for (position in listOf(3.0, 3.001)) {
            f.audio.facts = f.audio.facts.copy(elapsed = position)
            assertTrue(f.audio.observations.tryEmit(AudioObservation(f.audio.starts.single(), f.audio.facts)))
            runCurrent()
            assertEquals(if (position == 3.0) rows.first() else rows.last(), f.view.previousTarget())
        }
        assertTrue(f.channel.previous())
        assertEquals(rows.last(), f.view.current)
        assertNotEquals("second", f.view.snapshot!!.state.occurrence?.eventId)
    }

    @Test fun deviceProjectionKeepsKindIndependentOfRenamesAndAcceptsLegacyRoster() = runTest {
        val f = Fixture(this)
        f.connect()
        val phone = AccountDevice("self", "Pixel", true, "mobile")
        val pc = AccountDevice("other", "study-pc", true, "desktop")
        val legacy = AccountDevice("legacy", "Phone", false)
        val unknown = AccountDevice("unknown", "Desktop", false, "television")
        f.snapshot(roster = listOf(phone, pc, legacy, unknown))
        assertEquals(listOf(PlaybackDeviceKind.MOBILE, PlaybackDeviceKind.DESKTOP,
            PlaybackDeviceKind.NEUTRAL, PlaybackDeviceKind.NEUTRAL), f.view.devices.map { it.kind })
        assertTrue(f.channel.renameDevice("Phone", pc.deviceId))
        assertEquals(fields("type" to "rename", "name" to "Phone", "deviceId" to "other"), f.socket.sent.last())
        val renamed = listOf(phone.copy(name = "Desktop"), pc.copy(name = "Phone"))
        f.socket.frame("type" to "ownership", "owner" to encode(AccountOwner(1, "self")), "devices" to encode(renamed))
        runCurrent()
        val projection = f.view.devices
        assertEquals(listOf("Desktop", "Phone"), projection.map { it.name })
        assertEquals(listOf(PlaybackDeviceKind.MOBILE, PlaybackDeviceKind.DESKTOP), projection.map { it.kind })
        assertEquals("self", f.view.snapshot!!.selectedDeviceId)
        f.disconnect(); f.connect(); f.snapshot(connection = "socket-2", roster = renamed)
        assertEquals(projection, f.view.devices)
    }

    @Test fun toggleResumesDetachedRemoteOutputWithoutChangingTheVisitOrReplayingPause() = runTest {
        val f = Fixture(this)
        f.connect()
        f.snapshot(owner = "other", cursor = first.copy(positionMs = 6_500),
            observation = AccountObservation(1, "first", 6_500, WALL, "loading"))
        assertTrue(f.view.wantsPause) // Reachable loading output still offers Pause.
        f.socket.frame("type" to "ownership", "owner" to encode(AccountOwner(1, "other")),
            "devices" to encode(listOf(AccountDevice("self", "Phone", true))))
        runCurrent()
        assertEquals("", f.view.snapshot!!.selectedDeviceId)
        assertFalse(f.view.playback!!.isLoading)
        assertFalse(f.view.playback!!.hasReportedPlayback)
        assertEquals(6.5, f.view.playback!!.elapsed, 0.0)
        assertTrue(f.view.desiredPlaying) // Retained server intent is not reachability.
        assertFalse(f.view.wantsPause)
        f.socket.frame("type" to "ownership", "owner" to encode(AccountOwner(1, "other")),
            "devices" to encode(listOf(AccountDevice("self", "Phone", true), AccountDevice("other", "Other", false))))
        runCurrent()
        assertTrue(f.view.devices.single { it.deviceId == "other" }.available)
        assertFalse(f.view.wantsPause) // The same reserved ID may return as a controller only.
        assertTrue(f.channel.toggle())
        val resume = f.socket.commands().single()
        assertEquals("resume", resume.action.kind)
        assertEquals(AccountBasis("room", 1, 1, "first", 1), resume.basis)
        assertTrue(f.audio.starts.isEmpty())
    }

    @Test fun reservedOutputLosesAllEvidenceUntilTheReboundOwnerReportsAgain() = runTest {
        val f = Fixture(this)
        f.connect()
        val self = AccountDevice("self", "Phone", true)
        val pc = AccountDevice("other", "PC", true)
        val sample = AccountObservation(1, "first", 8_000, WALL, "playing")
        fun roster(vararg remote: AccountDevice) {
            f.socket.frame("type" to "ownership", "owner" to encode(AccountOwner(1, "other")),
                "devices" to encode(listOf(self, *remote)))
            runCurrent()
        }
        fun report() {
            f.socket.frame("type" to "observation", "generation" to 1, "revision" to 1,
                "observation" to encode(sample.copy(sampledAtMs = WALL + testScheduler.currentTime)))
            runCurrent()
        }
        f.snapshot(owner = "other", observation = sample)
        assertTrue(f.view.isPlaying)
        roster()
        assertFalse(f.view.isPlaying)
        assertEquals("", f.view.snapshot!!.selectedDeviceId)
        assertFalse(f.channel.selectDevice("other"))
        advanceTimeBy(2_500); runCurrent()
        assertEquals(8.0, f.view.playback!!.elapsed, 0.0)
        roster(pc.copy(canPlay = false))
        assertFalse(f.channel.selectDevice("other"))
        report()
        assertFalse(f.view.playback!!.hasReportedPlayback)
        assertFalse(f.view.wantsPause)
        roster(pc)
        assertEquals("other", f.view.snapshot!!.selectedDeviceId)
        assertFalse(f.view.isPlaying)
        report()
        assertTrue(f.view.isPlaying)
        assertTrue(f.socket.commands().isEmpty())
        assertTrue(f.audio.starts.isEmpty())
    }

    @Test fun explicitStartsRecoverOnlyOnTheServerGrantWithOrWithoutAReservedLease() = runTest {
        for (reserved in listOf(true, false)) for (action in listOf("resume", "jump", "play")) {
            val f = Fixture(this)
            f.connect()
            val cursor = first.copy(positionMs = 8_000, desiredPlaying = reserved)
            f.snapshot(owner = if (reserved) "other" else null, cursor = cursor,
                observation = AccountObservation(1, "first", 8_000, WALL, "playing"),
                roster = listOf(AccountDevice("self", "Phone", true)))
            assertFalse(f.view.isPlaying)
            assertFalse(f.view.wantsPause)
            assertTrue(when (action) {
                "resume" -> f.channel.toggle()
                "jump" -> f.channel.jump(rows[1].key)
                else -> f.channel.playTrack(PlaybackTrackReference("new"))
            })
            val start = f.socket.commands().single()
            assertEquals(action, start.action.kind)
            assertEquals(AccountBasis("room", 1, 1, "first", 1), start.basis)
            if (action == "jump") assertEquals(rows[1].key, start.action.long("key"))
            f.result(start, "accepted", 1)
            if (action != "resume") f.delta(2, AccountDelta(repeat = "off"), start)
            assertTrue(f.audio.starts.isEmpty())
            assertFalse(f.view.isPlaying)
            val active = when (action) {
                "resume" -> cursor.copy(desiredPlaying = true)
                "jump" -> AccountCursor(rows[1].key, "new-visit", 0, true)
                else -> AccountCursor(3, "new-visit", 0, true)
            }
            val queue = if (action == "play") listOf(rows.first().copy(key = 3, id = "new")) else rows
            val grant = AccountState(queue, active, "off", false)
            f.snapshot(grant, generation = 2, revision = 3)
            assertEquals(active.key, f.view.current?.key)
            assertEquals(active.occurrence, f.view.snapshot?.state?.occurrence?.eventId)
            assertEquals(active.positionMs.seconds(), f.audio.seeks.single(), 0.0)
            assertTrue(f.view.isPlaying)
            assertTrue(f.channel.pause())
            assertEquals(active.occurrence, f.socket.commands().last().basis.occurrence)
            f.result(start, "applied", 3)
            f.snapshot(grant, generation = 2, revision = 3)
            assertEquals(1, f.audio.starts.size)
            assertEquals(listOf(action, "pause"), f.socket.commands().map { it.action.kind })
            f.channel.close()
        }
    }

    @Test fun interruptedSharedStreamWithNoReturnSampleYieldsToTheActualWinner() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        val native = f.audio.starts.single()
        f.audio.facts = f.audio.facts.copy(elapsed = 7.0, isPlaying = false, error = "connection")
        assertTrue(f.audio.observations.tryEmit(AudioObservation(native, f.audio.facts)))
        runCurrent()
        f.disconnect(); f.connect()
        assertNull(f.offer)
        f.snapshot(owner = "other", generation = 2, revision = 2, connection = "rebound",
            cursor = first.copy(desiredPlaying = false))
        assertFalse(f.view.localOutput || f.view.isolatedOutput)
        assertTrue(f.channel.toggle())
        assertEquals("resume", f.socket.commands().single().action.kind)
        assertEquals(listOf(native), f.audio.starts)
    }

    @Test fun acceptedManualGrantActuallyReplacesPrivateAudioButAnOfferDoesNot() = runTest {
        val f = Fixture(this)
        assertTrue(f.channel.playTrack(PlaybackTrackReference(rows.first().id))); runCurrent()
        f.connect(); f.snapshot(owner = "other")
        assertTrue(f.view.isolatedOutput)
        f.socket.frame("type" to "offer", "id" to "transfer", "generation" to 1L); runCurrent()
        assertEquals("transfer", f.socket.sent.last { it.kind == "accept" }.string("id"))
        assertTrue(f.view.isolatedOutput && f.audio.facts.isPlaying)
        f.snapshot(generation = 2, cursor = first.copy(positionMs = 6_000))
        assertFalse(f.view.isolatedOutput)
        assertEquals(listOf(0.0, 6.0), f.audio.seeks)
        assertEquals("first", f.audio.facts.binding?.eventId)
        assertEquals(2L, f.socket.report().long("generation"))
    }

    @Test fun privateRebindDoesNotReplaySharedIntentButCanExecuteAFreshStart() = runTest {
        val f = Fixture(this)
        assertTrue(f.channel.playTrack(PlaybackTrackReference(rows.first().id))); runCurrent()
        val privateRun = f.audio.starts.single()
        f.connect(); f.snapshot(cursor = first.copy(desiredPlaying = false))
        assertTrue(f.view.isolatedOutput)
        assertEquals(listOf(privateRun), f.audio.starts)
        assertTrue(f.socket.sent.none { it.kind in setOf("refresh", "report", "command") })
        val resume = AccountCommand("other:1", WALL, AccountBasis("room", 1, 1, "first", 1), fields("type" to "resume"))
        f.delta(2, AccountDelta(cursor = first.copy(positionMs = 7_000)), resume)
        assertFalse(f.view.isolatedOutput)
        assertEquals(listOf(0.0, 7.0), f.audio.seeks)
        assertEquals("first", f.audio.facts.binding?.eventId)
        assertEquals("playing", f.socket.report()["observation"]!!.jsonObject.string("status"))
    }

    @Test fun ineligibleSelfCannotRefreshExecuteOrAcceptAnOfferOnAReservedId() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(roster = listOf(AccountDevice("self", "Phone", false)))
        f.socket.frame("type" to "offer", "id" to "transfer", "generation" to 1L)
        advanceTimeBy(2_001); runCurrent()
        assertEquals("", f.view.snapshot?.selectedDeviceId)
        assertFalse(f.view.localOutput || f.view.wantsPause || f.view.isPlaying)
        assertTrue(f.audio.starts.isEmpty())
        assertTrue(f.socket.sent.none { it.kind in setOf("report", "accept", "refresh") })
    }

    @Test fun toggleCanStillPauseLocalPlaybackDuringWorkOfflineAndPrivateRecovery() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        assertTrue(f.view.localOutput)
        assertTrue(f.view.wantsPause)
        f.channel.setOffline(true)
        runCurrent()
        assertTrue(f.view.offline)
        assertTrue(f.view.wantsPause)
        f.channel.setOffline(false)
        f.socket = Socket()
        f.connect(); f.snapshot(owner = "other", connection = "recovered")
        assertNull(f.offer?.basis)
        assertTrue(f.view.isolatedOutput)
        assertTrue(f.view.wantsPause)
        assertTrue(f.channel.toggle())
        runCurrent()
        assertFalse(f.view.wantsPause)
        assertTrue(f.socket.commands().isEmpty())
    }

    @Test fun orderedTrackPlayNegotiatesExactWireAndNeverLeaksIntoOrdinaryCommands() = runTest {
        val f = Fixture(this)
        val ids = listOf("A", " b ", "B") // Exact strings; no case-folding or trimming.
        val selected = fields("kind" to "track", "track" to fields("id" to " b "))
        fun latest() = f.socket.commands().last().action.getValue("selection").jsonObject
        f.connect(); f.snapshot(owner = "other", orderedTrackPlay = JsonPrimitive("true"))
        assertTrue(f.channel.playOrderedTrack(" b ", ids))
        assertEquals(selected, latest())
        f.snapshot(owner = "other", orderedTrackPlay = JsonPrimitive(true))
        assertTrue(f.channel.playOrderedTrack(" b ", ids))
        assertEquals(JsonObject(selected + fields("orderedTrackIds" to encode(ids))), latest())
        assertEquals(setOf("type", "selection"), f.socket.commands().last().action.keys)
        assertTrue(f.channel.playTrack(PlaybackTrackReference(" b ")))
        assertEquals(selected, latest())
        for (next in listOf(false, true)) {
            assertTrue(f.channel.queueTrack(PlaybackTrackReference(" b "), next = next))
            assertEquals(selected, latest())
            assertEquals(if (next) "next" else "low", f.socket.commands().last().action.string("placement"))
        }
        assertTrue(f.channel.playCollection(PlaybackContext("playlist", "P", "Playlist")))
        assertFalse("orderedTrackIds" in latest())
        for (invalid in listOf(emptyList(), listOf("A", "B"), listOf(" b ", " b "), listOf(" b ", ""),
            listOf(" b ") + List(100) { "id-$it" })) {
            val sent = f.socket.commands().size
            assertFalse(f.channel.playOrderedTrack(" b ", invalid))
            assertEquals(sent, f.socket.commands().size)
        }
        assertTrue(f.channel.syncPersonal())
        f.snapshot(owner = "other") // Routine snapshot without the flag revokes it on this binding.
        assertTrue(f.channel.playOrderedTrack(" b ", ids))
        assertEquals(selected, latest())
        f.snapshot(owner = "other", orderedTrackPlay = JsonPrimitive(true))
        f.socket.replaced = true
        f.disconnect()
        assertFalse(f.channel.playOrderedTrack(" b ", ids))
        f.channel.setOffline(false)
        f.connect(); f.snapshot(owner = "other", connection = "socket-2")
        assertTrue(f.channel.playOrderedTrack(" b ", ids))
        assertEquals(selected, latest())
    }

    @Test fun canonicalTrackEchoReflectsOrderedPlayByIdAndLateNextCannotAdvanceItsNewVisit() = runTest {
        val owner = Fixture(this)
        val controller = Fixture(this)
        owner.connect(); owner.snapshot()
        controller.connect(); controller.snapshot(owner = "remote-output", connection = "controller", orderedTrackPlay = JsonPrimitive(true))
        assertTrue(controller.channel.next())
        val lateNext = controller.socket.commands().last()
        assertTrue(controller.channel.playOrderedTrack("B", listOf("A", "B", "C")))
        val submitted = controller.socket.commands().last()
        assertEquals(AccountBasis("room", 1, 1, "first", 1), submitted.basis)
        assertEquals("B", controller.view.current?.id)
        assertFalse(controller.channel.next()) // The speculative visit cannot address the outgoing row.

        // The server echoed the exact track choice and ID, not its inbound-only ordered input.
        val echo = submitted.copy(action = fields("type" to "play", "selection" to
            fields("kind" to "track", "track" to fields("id" to "B"))))
        val playable = listOf(rows.first().copy(id = "B", key = 21), rows.last().copy(id = "A", key = 22))
        val replacement = AccountDelta(AccountQueueEdit("replace", playable), AccountCursor(21, "B-visit", 0, true))
        for (reader in listOf(owner, controller)) {
            reader.delta(2, replacement, echo)
            assertEquals(listOf("B", "A"), reader.view.queue.map { it.id })
            assertEquals(21L, reader.view.current?.key)
            assertNull(reader.view.snapshot?.state?.context)
            assertTrue(reader.socket.open)
        }
        owner.execute(lateNext, revision = 2)
        assertEquals(listOf("duplicate", "B"), owner.audio.starts.map { it.trackId })
        assertTrue(controller.audio.starts.isEmpty())
        assertEquals("stale", owner.socket.report().getValue("settlements").jsonArray.single().jsonObject.string("status"))
        assertEquals("B", owner.view.current?.id)
        assertTrue(controller.channel.next())
        assertEquals(AccountBasis("room", 1, 2, "B-visit", 21, 22), controller.socket.commands().last().basis)
    }

    @Test fun rejectedOrderedPlayRestoresTheUnchangedConfirmedQueue() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(orderedTrackPlay = JsonPrimitive(true))
        val old = f.view.queue
        assertTrue(f.channel.playOrderedTrack("B", listOf("A", "B", "C")))
        f.result(f.socket.commands().last(), "unavailable", 1)
        assertEquals(old, f.view.queue)
        assertEquals(1L, f.view.current?.key)
        assertEquals(listOf("duplicate"), f.audio.starts.map { it.trackId })
    }

    @Test fun manualOfflineOrderedPlayUsesPlaylistRotationAndKeepsQueueWhenSelectedIsMissing() = runTest {
        val ids = listOf("A", "B", "C")
        val indexed = ids.toMutableSet()
        val available = indexed.toMutableSet()
        fun row(id: String) = rows.first().copy(id = id, key = 0, order = 0)
        val scans = mutableListOf<String>()
        val f = Fixture(this, localRows = { track, context ->
            when {
                context?.id == "playlist" -> LocalPlaybackRows(ids.map(::row), 1)
                track?.id in indexed -> LocalPlaybackRows(listOf(row(requireNotNull(track).id)))
                else -> null
            }
        }, checkAudio = { track, allowed -> scans += track.id; allowed() && track.id in available })
        f.channel.setOffline(true)
        f.channel.setRepeat("all")
        val playlist = PlaybackContext("playlist", "playlist", "Synthetic playlist")
        assertTrue(f.channel.playTrack(PlaybackTrackReference("B"), playlist)); runCurrent()
        val playlistOrder = f.view.queue.map { it.id }
        assertTrue(f.channel.setShuffle(true))
        assertTrue(f.channel.playOrderedTrack("B", ids)); runCurrent()
        fun order() = f.view.queue.map { it.id }
        assertEquals(listOf("B", "C", "A"), order())
        assertEquals(playlistOrder, order())
        assertFalse(f.view.snapshot!!.state.shuffle)
        assertEquals("all", f.view.snapshot!!.state.repeat)
        assertTrue(f.view.queue.all { it.playbackContext == null })
        available.remove("C") // Indexed, but the file is absent before admission.
        assertTrue(f.channel.playOrderedTrack("B", ids)); runCurrent()
        assertEquals(listOf("B", "A"), order())
        available.add("C")
        indexed.remove("C")
        assertTrue(f.channel.playOrderedTrack("B", ids)); runCurrent()
        assertEquals(listOf("B", "A"), order())
        val prior = f.view.snapshot?.state
        val starts = f.audio.starts.toList()
        assertFalse(f.channel.playOrderedTrack("C", ids))
        available.remove("B") // Still indexed: the per-file rescan, not the index, catches this.
        assertTrue(f.channel.playOrderedTrack("B", ids)); runCurrent()
        assertEquals(prior, f.view.snapshot?.state)
        assertEquals(starts, f.audio.starts)
        assertEquals("B", scans.last())

        indexed.add("C")
        available.add("B")
        assertTrue(f.channel.playOrderedTrack("B", ids)); runCurrent()
        available.remove("C") // A file can disappear after the queue is admitted.
        f.audio.eof(48.0); runCurrent()
        assertEquals(listOf("C", "A"), scans.takeLast(2))
        assertEquals(listOf("B", "A"), f.audio.starts.takeLast(2).map { it.trackId })
        assertEquals(0, f.opens)
        assertTrue(f.socket.sent.isEmpty())
    }

    @Test fun selectedDownloadThatDisappearsDuringNeighborScanKeepsThePlayingQueue() = runTest {
        val available = mutableSetOf("old", "A", "B", "C")
        val neighborStarted = CompletableDeferred<Unit>()
        val scanNeighbor = CompletableDeferred<Unit>()
        val f = Fixture(this, localRows = { ref, _ ->
            ref?.let { LocalPlaybackRows(listOf(rows.first().copy(id = it.id))) }
        }, checkAudio = { track, allowed ->
            if (track.id == "C") {
                neighborStarted.complete(Unit)
                scanNeighbor.await()
            }
            allowed() && track.id in available
        })
        f.channel.setOffline(true)
        assertTrue(f.channel.playTrack(PlaybackTrackReference("old"))); runCurrent()
        val prior = f.view.snapshot?.state
        assertTrue(f.channel.playOrderedTrack("B", listOf("A", "B", "C"))); runCurrent()
        assertTrue(neighborStarted.isCompleted)
        available.remove("B")
        scanNeighbor.complete(Unit); runCurrent()
        assertEquals(prior, f.view.snapshot?.state)
        assertEquals(listOf("old"), f.audio.starts.map { it.trackId })
        assertEquals(0, f.opens)
    }

    @Test fun bothOfflineEnqueuePlacementsRefuseWhileOrderedAdmissionIsPending() = runTest {
        val neighborStarted = CompletableDeferred<Unit>()
        val scanNeighbor = CompletableDeferred<Unit>()
        val f = Fixture(this, localRows = { ref, _ ->
            ref?.let { LocalPlaybackRows(listOf(rows.first().copy(id = it.id))) }
        }, checkAudio = { track, allowed ->
            if (track.id == "C") { neighborStarted.complete(Unit); scanNeighbor.await() }
            allowed()
        })
        f.channel.setOffline(true)
        assertTrue(f.channel.playTrack(PlaybackTrackReference("old"))); runCurrent()
        assertTrue(f.channel.playOrderedTrack("B", listOf("A", "B", "C"))); runCurrent()
        assertTrue(neighborStarted.isCompleted)
        assertFalse(f.channel.queueTrack(PlaybackTrackReference("append")))
        assertFalse(f.channel.queueTrack(PlaybackTrackReference("next"), next = true))
        assertEquals(listOf("old"), f.view.queue.map { it.id })
        assertTrue(f.channel.setRepeat("all")) // A later repeat change follows the replacement.
        scanNeighbor.complete(Unit); runCurrent()
        assertEquals(listOf("B", "C", "A"), f.view.queue.map { it.id })
        assertEquals("all", f.view.snapshot?.state?.repeat)
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("append")))
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("next"), next = true))
        runCurrent()
        assertEquals(listOf("B", "next", "C", "A", "append"), f.view.queue.map { it.id })
        assertEquals(0, f.opens)
    }

    @Test fun explicitEditsToVisibleOfflineQueueSupersedePendingOrderedPlay() = runTest {
        for (command in listOf("remove", "move", "clear", "shuffle")) {
            val neighborStarted = CompletableDeferred<Unit>()
            val scanNeighbor = CompletableDeferred<Unit>()
            val f = Fixture(this, localRows = { ref, _ ->
                ref?.let { LocalPlaybackRows(listOf(rows.first().copy(id = it.id))) }
            }, checkAudio = { track, allowed ->
                if (track.id == "C") { neighborStarted.complete(Unit); scanNeighbor.await() }
                allowed()
            })
            f.channel.setOffline(true)
            assertTrue(f.channel.playTrack(PlaybackTrackReference("old"))); runCurrent()
            assertTrue(f.channel.queueTrack(PlaybackTrackReference("first")))
            assertTrue(f.channel.queueTrack(PlaybackTrackReference("second"))); runCurrent()
            val queue = f.view.queue
            assertTrue(f.channel.playOrderedTrack("B", listOf("A", "B", "C"))); runCurrent()
            assertTrue(neighborStarted.isCompleted)
            assertTrue(when (command) {
                "remove" -> f.channel.remove(queue[1].key)
                "move" -> f.channel.moveUpcoming(queue[2].key, after = null)
                "clear" -> f.channel.clearUpcoming()
                else -> f.channel.setShuffle(true)
            })
            runCurrent()
            val edited = f.view.snapshot?.state
            val expected = when (command) {
                "remove" -> listOf("old", "second")
                "move" -> listOf("old", "second", "first")
                "clear" -> listOf("old")
                else -> null
            }
            if (expected != null) assertEquals(expected, f.view.queue.map { it.id })
            else assertTrue(edited?.shuffle == true)
            scanNeighbor.complete(Unit); runCurrent()
            assertEquals(command, edited, f.view.snapshot?.state)
            assertEquals(listOf("old"), f.audio.starts.map { it.trackId })
            assertEquals(0, f.opens)
            f.channel.close()
        }
    }

    @Test fun suspendedOfflineAdmissionCannotReplaceAnOnlineOrNewerVisit() = runTest {
        val scan = CompletableDeferred<Unit>()
        val f = Fixture(this, localRows = { ref, _ -> ref?.let { LocalPlaybackRows(listOf(rows.first().copy(id = it.id))) } },
            checkAudio = { track, allowed -> if (track.id == "B") scan.await(); allowed() })
        assertTrue(f.channel.playOrderedTrack("B", listOf("A", "B", "C"))); runCurrent()
        assertTrue(f.channel.playTrack(PlaybackTrackReference("newer"))); runCurrent()
        assertTrue(f.channel.playOrderedTrack("B", listOf("A", "B", "C"))); runCurrent()
        f.connect(); f.snapshot()
        scan.complete(Unit); runCurrent()
        assertEquals(listOf("newer"), f.audio.starts.map { it.trackId })
        assertEquals("newer", f.view.current?.id) // Recovered socket preserves only the existing local visit.
        assertTrue(f.view.isolatedOutput)
    }

    @Test fun personalReadStartsOncePerValidatedBindingEvenWithoutAPersonalFrame() = runTest {
        val f = Fixture(this)
        val grant = OnlineGrant(AccountIdentity("https://example.test", "id", "listener", 1), 1)
        val ready = mutableListOf<OnlineGrant>()
        val listener = f.channel.onPersonal(onReady = { ready += it }) { _, _ -> }
        f.channel.connect("Phone", "self", grant)
        runCurrent()
        assertTrue(ready.isEmpty())
        f.snapshot()
        assertEquals(listOf(grant), ready)
        val late = mutableListOf<OnlineGrant>()
        f.channel.onPersonal(onReady = { late += it }) { _, _ -> }
        assertEquals(listOf(grant), late)
        f.channel.syncPersonal()
        f.snapshot()
        assertEquals(listOf(grant), ready)
        listener.close()
        f.disconnect()
        assertFalse(f.channel.syncPersonal(afterTimeout = true))
        f.channel.connect("Phone", "self", grant)
        runCurrent()
        f.snapshot(connection = "socket-2")
        assertEquals(listOf(grant), ready)
        assertEquals(listOf(grant, grant), late)
    }

    @Test fun personalUnavailableDoesNotDisconnectOrStopCatalogCommands() = runTest {
        var unavailable = false
        val f = Fixture(this, confirmedPlaylist = { !unavailable })
        f.channel.onPersonal { value, _ ->
            value?.let { unavailable = playbackJson.decodeFromJsonElement<PersonalUpdate>(it).unavailable != null }
        }
        f.connect(); f.snapshot(owner = "other")
        val update = playbackJson.parseToJsonElement("""{"unavailable":{"code":"PERSONAL_UNAVAILABLE"}}""")
        f.socket.frame("type" to "personal", "update" to update)
        runCurrent()
        assertTrue(unavailable)
        assertTrue(f.socket.open)
        assertEquals(1, f.opens)
        assertFalse(f.channel.playCollection(PlaybackContext("playlist", "cached", "Cached")))
        assertTrue(f.channel.playTrack(PlaybackTrackReference("catalog-track")))
        assertEquals("play", f.socket.commands().single().action.kind)
        assertEquals(1, f.opens)
    }

    @Test fun onlyExactManualRowsCanBeSubmittedWhilePersonalConfirmationLags() = runTest {
        var checks = 0
        val f = Fixture(this, confirmedPlaylist = { false }, revalidate = { id, entry, track ->
            checks++
            id == "cached" && entry == "second" && track == "duplicate"
        })
        val context = PlaybackContext("playlist", "cached", "Cached")
        val choice = PlaybackTrackReference("duplicate", entryId = "second")
        f.connect(); f.snapshot(owner = "other")
        assertFalse(f.channel.playCollection(context, shuffle = true))
        assertFalse(f.channel.queueCollection(context))
        assertFalse(f.channel.playTrack(choice.copy(entryId = "first"), context))
        assertTrue(f.channel.playTrack(choice, context))
        assertTrue(f.channel.queueTrack(choice, context))
        assertEquals(3, checks)
        val commands = f.socket.commands()
        assertEquals(listOf("play", "add"), commands.map { it.action.kind })
        for (command in commands) {
            val selection = command.action.getValue("selection").jsonObject
            assertEquals(choice, playbackJson.decodeFromJsonElement<PlaybackTrackReference>(selection.getValue("track")))
            assertEquals(context, playbackJson.decodeFromJsonElement<PlaybackContext>(selection.getValue("context")))
        }
        f.channel.setOffline(true)
        f.channel.playTrack(choice, context)
        f.channel.queueTrack(choice, context)
        runCurrent()
        assertEquals(3, checks) // Manual Offline never consults the shared selection gate.
        assertEquals(commands, f.socket.commands())
    }

    @Test fun followerProjectsRapidRepeatAcrossWatermarkedResultsWithoutNativeCommands() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(owner = "other")
        f.channel.cycleRepeat(); f.channel.cycleRepeat()
        val (first, second) = f.socket.commands()
        assertEquals(listOf("socket-1:1", "socket-1:2"), listOf(first.id, second.id))
        assertEquals(listOf("all", "one"), listOf(first.action.string("repeat"), second.action.string("repeat")))
        assertEquals("one", f.view.snapshot?.state?.repeat)
        f.result(second, "accepted", 2)
        f.result(second, "applied", 3)
        f.delta(2, AccountDelta(repeat = "all"), first)
        f.result(first, "applied", 2)
        assertEquals("one", f.view.snapshot?.state?.repeat)
        f.delta(3, AccountDelta(repeat = "one"), second)
        assertEquals("one", f.view.snapshot?.state?.repeat)
        assertTrue(f.audio.starts.isEmpty())
        assertFalse(f.view.isPlaying)
    }

    @Test fun followerKeepsConfirmedSharedQueuePausedOnLossOrExplicitOffline() = runTest {
        for (manual in listOf(false, true)) {
            val f = Fixture(this)
            f.channel.playTrack(PlaybackTrackReference("duplicate")); runCurrent()
            val isolated = f.audio.starts.single()
            f.channel.pause(); runCurrent()
            f.connect()
            val b = rows.first().copy(id = "shared-b", key = 71)
            val c = rows.last().copy(id = "shared-c", key = 72)
            val cursor = AccountCursor(71, "shared-visit", 4_000, true)
            f.snapshot(AccountState(listOf(b, c), cursor, "one", true), owner = "other",
                observation = AccountObservation(71, "shared-visit", 6_500, f.clock.wallTimeMs(), "playing"))
            assertFalse(f.audio.facts.isPlaying)
            assertEquals(isolated, f.audio.starts.single())
            f.channel.jump(72)
            assertEquals("shared-c", f.view.current?.id)
            if (manual) { f.channel.setOffline(true); runCurrent() } else f.disconnect()
            assertEquals("shared-b", f.view.current?.id)
            assertEquals(listOf(b, c), f.view.queue)
            assertEquals("one", f.view.snapshot?.state?.repeat)
            assertTrue(f.view.snapshot?.state?.shuffle == true)
            assertEquals(6.5, f.view.playback?.elapsed ?: -1.0, 0.0001)
            assertFalse(f.view.desiredPlaying)
            assertFalse(f.view.isPlaying)
            assertEquals(1, f.audio.starts.size)
            assertTrue(f.channel.resume()); runCurrent()
            assertEquals(listOf(0.0, 6.5), f.audio.seeks)
            assertEquals("shared-b", f.audio.starts.last().trackId)
            assertTrue(f.view.isPlaying)
            f.channel.close()
        }
    }

    @Test fun sameDeviceReconnectReattachesThePlayingVisitAndRefreshesItsLease() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        val b = f.audio.starts.single()
        f.audio.facts = f.audio.facts.copy(elapsed = 7.0)
        advanceTimeBy(251)
        f.channel.defaultNetworkLost()
        runCurrent()
        assertFalse(f.socket.isOpen)
        f.socket = Socket()
        assertTrue(f.view.offline)
        advanceTimeBy(2_000)
        assertTrue(f.audio.facts.isPlaying)
        assertEquals(0, f.audio.pauses)
        f.connect(); f.snapshot(revision = 2, cursor = first.copy(positionMs = 7_000), connection = "socket-2")
        assertEquals(listOf(b), f.audio.starts)
        assertEquals(0, f.audio.pauses)
        assertFalse(f.view.isolatedOutput)
        assertTrue(f.view.localOutput)
        assertTrue(f.socket.sent.any { it.kind == "refresh" })
        assertTrue(f.socket.sent.any { it.kind == "report" })
        assertTrue(f.socket.commands().isEmpty())
    }

    @Test fun preparingSuccessorBeforeHelloCannotReplayTheOutgoingVisit() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(); f.disconnect()
        val gate = CompletableDeferred<Unit>()
        f.audio.readyGate = gate
        f.audio.eof(48.0); runCurrent()
        val preparing = f.audio.starts.last()
        assertEquals(2L, f.view.current?.key)
        f.connect()
        assertNull(f.offer)
        f.snapshot(connection = "rebound")
        assertEquals(2L, f.view.current?.key)
        assertTrue(f.view.isolatedOutput)
        gate.complete(Unit); runCurrent()
        assertTrue(f.view.isPlaying)
        assertEquals(preparing, f.audio.facts.binding)
        assertEquals(2, f.audio.starts.size)
        assertTrue(f.socket.sent.none { it.kind in setOf("command", "reconcileClaim", "report", "refresh") })
        assertFalse(f.socket.open) // Re-enter via the normal measured hello, not a local grant.
        f.socket = Socket(); f.connect()
        val cursor = requireNotNull(f.offer).cursor
        assertEquals(preparing.eventId, cursor.occurrence)
        f.snapshot(cursor = cursor, revision = 2, connection = "measured")
        assertEquals(preparing, f.audio.facts.binding)
        assertEquals(2, f.audio.starts.size)
        assertFalse(f.view.isolatedOutput)
        assertEquals(cursor.occurrence, f.socket.report().getValue("observation").jsonObject.string("occurrence"))
    }

    @Test fun pausingAnUnmeasuredSuccessorDuringRebindCannotRestartTheOutgoingVisit() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(); f.disconnect()
        val gate = CompletableDeferred<Unit>()
        f.audio.readyGate = gate
        f.channel.next(); runCurrent()
        val successor = f.audio.starts.last()
        f.connect()
        assertNull(f.offer)
        f.channel.pause(); runCurrent()
        f.snapshot(connection = "unmeasured")
        gate.complete(Unit); runCurrent()
        assertEquals(2, f.audio.starts.size)
        assertFalse(f.audio.facts.isPlaying || f.view.isPlaying || f.view.wantsPause)
        assertEquals(successor.eventId, f.view.snapshot?.state?.occurrence?.eventId)
        assertTrue(f.socket.sent.none { it.kind in setOf("command", "reconcileClaim", "report", "refresh") })
        assertTrue(f.channel.resume()); runCurrent()
        assertEquals(successor.eventId, f.audio.starts.last().eventId)
        assertFalse(f.socket.open)
        f.socket = Socket(); f.connect()
        assertEquals(successor.eventId, f.offer?.cursor?.occurrence)
    }

    @Test fun aCommittedHandoffWhileWaitingForASampleFencesThePendingBinding() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(); f.disconnect()
        val gate = CompletableDeferred<Unit>()
        f.audio.readyGate = gate
        f.channel.next(); runCurrent()
        f.connect(); f.snapshot(connection = "unmeasured")
        assertTrue(f.view.isolatedOutput)
        f.snapshot(owner = "other", generation = 2, connection = "unmeasured")
        gate.complete(Unit); runCurrent()
        assertFalse(f.view.localOutput || f.view.isolatedOutput || f.audio.facts.isPlaying)
        assertEquals("other", f.view.snapshot?.selectedDeviceId)
        assertTrue(f.socket.sent.none { it.kind in setOf("command", "reconcileClaim", "report", "refresh") })
    }

    @Test fun newerPauseOrNextDuringAcceptedReturnReconcilesOnlyItsCursorOnce() = runTest {
        for (pause in listOf(true, false)) {
            val f = Fixture(this)
            f.connect(); f.snapshot(); f.disconnect(); f.connect()
            val offer = requireNotNull(f.offer)
            if (pause) f.channel.pause() else f.channel.next()
            runCurrent()
            val newer = AccountState.from(requireNotNull(f.view.snapshot).state).cursor
            val starts = f.audio.starts.toList()
            val pauses = f.audio.pauses
            f.snapshot(cursor = offer.cursor, connection = "rebound")
            assertEquals(starts, f.audio.starts)
            assertEquals(!pause, f.view.wantsPause)
            assertEquals(newer.occurrence, f.view.snapshot?.state?.occurrence?.eventId)
            val claim = f.socket.sent.single { it.kind == "reconcileClaim" }
            assertEquals(setOf("type", "id", "basis", "cursor"), claim.keys)
            assertEquals("rebound:1", claim.string("id"))
            assertEquals(encode(AccountBasis("room", 1, 1, first.occurrence)), claim["basis"])
            assertEquals(encode(newer), claim["cursor"])
            assertTrue(f.socket.sent.none { it.kind in setOf("command", "report") })
            f.snapshot(cursor = newer, revision = 2, connection = "rebound")
            f.socket.frame("type" to "result", "id" to "rebound:1", "status" to "applied", "revision" to 2)
            runCurrent()
            assertEquals(starts, f.audio.starts)
            assertEquals(pauses, f.audio.pauses)
            assertEquals(!pause, f.view.isPlaying)
            assertEquals(!pause, f.view.wantsPause)
            assertEquals(newer.occurrence, f.socket.report()["observation"]!!.jsonObject.string("occurrence"))
            assertEquals(1, f.socket.sent.count { it.kind == "reconcileClaim" })
            assertTrue(f.channel.setRepeat("one"))
            assertEquals("rebound:2", f.socket.commands().single().id)
            f.channel.close()
        }
    }

    @Test fun claimConfirmationReleasesBufferedEofWithoutReplayingTheClaimedVisit() = runTest {
        for (tail in listOf(false, true)) {
            val f = Fixture(this)
            val queue = if (tail) rows else rows + rows.last().copy(key = 3, order = 3)
            val player = AccountState(queue, first, "off", false)
            f.connect(); f.snapshot(player); f.disconnect(); f.connect()
            f.channel.next(); runCurrent()
            f.snapshot(player, connection = "return")
            val claim = f.socket.sent.single { it.kind == "reconcileClaim" }
            val second = playbackJson.decodeFromJsonElement<AccountCursor>(claim.getValue("cursor"))
            f.audio.eof(48.0); runCurrent()
            val starts = f.audio.starts.toList()
            val latest = AccountState.from(requireNotNull(f.view.snapshot).state).cursor
            assertEquals(if (tail) second.copy(desiredPlaying = false) else AccountCursor(3, starts.last().eventId, 0, true), latest)
            assertTrue(f.socket.sent.none { it.kind == "report" })
            f.snapshot(player.copy(cursor = second), revision = 2, connection = "return")
            assertEquals(starts, f.audio.starts)
            assertEquals(!tail, f.audio.facts.isPlaying)
            assertEquals(latest.occurrence, f.view.snapshot?.state?.occurrence?.eventId)
            val report = f.socket.sent.single { it.containsKey("advance") }
            assertEquals(2L, report.long("revision"))
            val advance = report.getValue("advance").jsonObject
            assertEquals(second.occurrence, advance.string("fromOccurrence"))
            assertEquals(if (tail) 0L else 3L, advance.long("toKey"))
            f.delta(3, AccountDelta(cursor = latest))
            assertEquals(starts, f.audio.starts)
            assertEquals(!tail, f.view.isPlaying)
            assertEquals(1, f.socket.sent.count { it.containsKey("advance") })
            f.channel.close()
        }
    }

    @Test fun handshakeClaimUsesAcceptedSnapshotBasisAndDoesNotRetryRejectedOrMissingReplies() = runTest {
        for (answered in listOf(false, true)) {
            val f = Fixture(this)
            f.connect(); f.snapshot(); f.disconnect()
            f.audio.facts = f.audio.facts.copy(elapsed = 7.0)
            f.connect()
            val offered = requireNotNull(f.offer).cursor
            f.channel.next(); runCurrent()
            f.snapshot(cursor = offered, generation = 3, revision = 3, connection = "return")
            val claim = f.socket.sent.single { it.kind == "reconcileClaim" }
            assertEquals(encode(AccountBasis("room", 3, 3, offered.occurrence)), claim["basis"])
            if (!answered) {
                advanceTimeBy(5_001); runCurrent()
                assertEquals(1, f.socket.sent.count { it.kind == "sync" })
            }
            f.snapshot(owner = "other", cursor = offered.copy(desiredPlaying = false), generation = 4, revision = 4, connection = "return")
            f.socket.frame("type" to "result", "id" to "return:1", "status" to "stale", "revision" to 4)
            runCurrent()
            assertFalse(f.view.localOutput || f.audio.facts.isPlaying)
            assertEquals(1, f.socket.sent.count { it.kind == "reconcileClaim" })
            assertTrue(f.socket.sent.none { it.kind in setOf("command", "report") })
            f.channel.close()
        }
    }

    @Test fun handshakeNextCannotOverwriteANewerRemotePauseOrACompetingOwner() = runTest {
        for (winner in listOf("other", "self")) {
            val f = Fixture(this)
            f.connect(); f.snapshot(); f.disconnect(); f.connect()
            f.channel.next(); runCurrent()
            f.snapshot(owner = winner, cursor = first.copy(desiredPlaying = false), revision = 2,
                generation = if (winner == "other") 2 else 1, connection = "winner")
            assertEquals(first.occurrence, f.view.snapshot?.state?.occurrence?.eventId)
            assertFalse(f.view.wantsPause || f.audio.facts.isPlaying)
            assertTrue(f.socket.sent.none { it.kind in setOf("command", "reconcileClaim") })
            assertEquals(2, f.audio.starts.size)
            f.channel.close()
        }
    }

    @Test fun interruptedStreamRestartsAtItsMeasuredPositionWhenTheSameOutputReconnects() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        val native = f.audio.starts.single()
        f.audio.facts = f.audio.facts.copy(elapsed = 7.0, isPlaying = false, error = "connection")
        assertTrue(f.audio.observations.tryEmit(AudioObservation(native, f.audio.facts)))
        runCurrent()
        f.disconnect()
        f.connect(); f.snapshot(connection = "new-socket")
        assertFalse(f.view.isolatedOutput)
        assertTrue(f.view.isPlaying)
        assertEquals(listOf(0.0, 7.0), f.audio.seeks)
    }

    @Test fun unknownPendingTrackDoesNotDisplayItsIdentifier() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(owner = "other")
        assertTrue(f.channel.playTrack(PlaybackTrackReference("opaque-id")))
        assertEquals("opaque-id", f.view.current?.id)
        assertEquals("", f.view.current?.name)
    }

    @Test fun continuingPhoneReturnsAfterIdleAssignmentsIncludingAnOfflineAdvance() = runTest {
        for (generation in listOf(1L, 4L, 8L)) {
            val f = Fixture(this)
            f.connect(); f.snapshot()
            f.disconnect()
            f.audio.eof(48.0)
            runCurrent()
            val visit = requireNotNull(f.view.snapshot?.state?.occurrence)
            assertEquals(2L, visit.key)
            val playing = f.audio.starts.last()
            val pauses = f.audio.pauses
            f.audio.facts = f.audio.facts.copy(elapsed = 15.75)
            f.connect()
            assertEquals(AccountBasis("room", 1, 1, "first"), f.offer?.basis)
            val revision = if (generation == 1L) 1L else 2L
            val cursor = requireNotNull(f.offer).cursor
            assertEquals(AccountCursor(2, visit.eventId, 15_750, true), cursor)
            assertTrue(f.socket.sent.none { it.kind in setOf("command", "report", "reconcileClaim") })
            f.snapshot(generation = generation, revision = revision + 1, cursor = cursor, connection = "socket-2")
            assertTrue(f.view.localOutput && f.view.isPlaying && !f.view.isolatedOutput)
            assertEquals(playing, f.audio.starts.last())
            assertEquals(pauses, f.audio.pauses)
            assertTrue(f.socket.sent.any { it.kind == "report" && it.long("generation") == generation })
            f.channel.close()
        }
    }

    @Test fun continuingPhoneYieldsToChosenOutputEvenAfterSeveralFailedDials() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        f.disconnect()
        repeat(2) {
            f.connect()
            assertEquals(AccountBasis("room", 1, 1, "first"), f.offer?.basis)
            f.disconnect()
            assertTrue(f.audio.facts.isPlaying)
        }
        f.connect()
        f.snapshot(owner = "other", generation = 3, revision = 2,
            cursor = first.copy(desiredPlaying = false), connection = "chosen")
        assertFalse(f.audio.facts.isPlaying)
        assertFalse(f.view.isolatedOutput || f.view.localOutput)
        assertEquals("other", f.view.snapshot?.selectedDeviceId)
        assertTrue(f.socket.sent.none { it.kind in setOf("command", "reconcileClaim", "report", "refresh") })
    }

    @Test fun expiredLeaseRejoinsOnlyAfterTheServerConfirmsTheContinuingCursor() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        val native = f.audio.starts.single()
        f.audio.facts = f.audio.facts.copy(elapsed = 7.0)
        advanceTimeBy(251)
        f.disconnect()
        f.connect()
        val cursor = requireNotNull(f.offer).cursor
        assertTrue(f.view.offline)
        assertEquals(first.copy(positionMs = 7_000), cursor)
        f.snapshot(generation = 3, revision = 3, cursor = cursor, connection = "socket-2")
        assertFalse(f.view.isolatedOutput)
        assertTrue(f.view.localOutput)
        assertEquals(listOf(native), f.audio.starts)
        assertEquals(0, f.audio.pauses)
    }

    @Test fun survivingSocketReopensAfterActiveLeaseExpiryWithoutReloadingTheDuplicateRow() = runTest {
        val f = Fixture(this)
        val playing = AccountCursor(rows[1].key, "second-visit", 0, true)
        f.connect(); f.snapshot(cursor = playing)
        val native = f.audio.starts.single()
        val recording = MusicRecording("same-digest", "pinned-instance")
        // The decoder may be ahead of the paused app looper's last ticker sample.
        f.audio.facts = f.audio.facts.copy(elapsed = 7.25, localRecording = recording)
        val oldSocket = f.socket
        assertTrue(f.channel.jump(rows.first().key)) // Enqueued but not known to have committed.
        val oldJump = oldSocket.commands().single()
        val checkpoint = playing.copy(positionMs = 6_000, desiredPlaying = false)
        f.snapshot(owner = null, generation = 2, revision = 2, cursor = checkpoint)
        assertFalse(oldSocket.isOpen)
        assertEquals(PlaybackConnectionState.DISCONNECTED, f.view.connection)
        assertTrue(f.view.isPlaying)
        assertFalse(oldSocket.sent.any { (it.kind == "report" || it.kind == "refresh") && it.long("generation") == 2L })

        f.socket = Socket(); f.connect()
        val cursor = requireNotNull(f.offer).cursor
        assertEquals(playing.copy(positionMs = 7_250), cursor)
        assertTrue(f.view.offline)
        f.snapshot(generation = 3, revision = 3, cursor = cursor, connection = "socket-2")
        assertFalse(f.view.isolatedOutput)
        assertTrue(f.view.isPlaying)
        assertEquals(rows[1].key, f.view.current?.key)
        assertEquals(recording, f.view.localRecording)
        assertEquals(48.0, f.channel.liveLocalDurationFor(recording)!!, 0.0)
        assertEquals(listOf(native), f.audio.starts)
        assertEquals(0, f.audio.pauses)
        assertEquals(listOf(oldJump), oldSocket.commands())
        assertTrue(f.socket.commands().isEmpty())
    }

    @Test fun leaseRecoveryYieldsToCommittedHandoffAndDoesNotInterruptPendingSelect() = runTest {
        val checkpoint = first.copy(positionMs = 5_000, desiredPlaying = false)
        val recovering = Fixture(this)
        recovering.connect(); recovering.snapshot()
        val native = recovering.audio.guards.single()
        recovering.snapshot(owner = null, generation = 2, revision = 2, cursor = checkpoint)
        assertFalse(recovering.socket.isOpen)
        assertTrue(native()) // Offline playback remains authorized until the new snapshot.
        recovering.socket = Socket(); recovering.connect()
        recovering.snapshot(owner = "other", generation = 3, revision = 2, cursor = checkpoint, connection = "socket-2")
        assertFalse(native())
        assertFalse(recovering.audio.facts.isPlaying)
        assertFalse(recovering.view.localOutput)
        assertEquals("other", recovering.view.snapshot?.selectedDeviceId)
        assertTrue(recovering.socket.sent.none { it.kind in setOf("command", "reconcileClaim", "report", "refresh") })

        val selecting = Fixture(this)
        selecting.connect(); selecting.snapshot()
        assertTrue(selecting.channel.selectDevice("other"))
        selecting.result(selecting.socket.commands().single(), "accepted", 1)
        selecting.snapshot(owner = null, generation = 2, revision = 2, cursor = checkpoint)
        assertTrue(selecting.socket.isOpen)
        assertFalse(selecting.audio.facts.isPlaying)
        assertEquals(1, selecting.socket.commands().size)
    }

    @Test fun aPendingStopOrHandoffIsNotReversedOnReconnectionAfterExpiry() = runTest {
        for (command in listOf<(AccountChannel) -> Boolean>({ it.pause() }, { it.stop() }, { it.selectDevice("other") })) {
            val f = Fixture(this)
            f.connect(); f.snapshot()
            assertTrue(command(f.channel))
            val oldSocket = f.socket
            val sent = oldSocket.commands().single()
            f.disconnect()
            f.connect(); f.snapshot(generation = 3, revision = 2, cursor = first.copy(desiredPlaying = false), connection = "socket-2")
            assertNull(f.offer?.basis)
            assertFalse(f.view.isolatedOutput)
            assertFalse(f.view.desiredPlaying)
            assertFalse(f.audio.facts.isPlaying)
            assertEquals(1, f.audio.starts.size)
            assertTrue(f.socket.sent.none { it.kind in setOf("command", "reconcileClaim") })
            assertEquals(listOf(sent), oldSocket.commands())
            f.channel.close()
        }
    }

    @Test fun rejectedOrUnansweredOpeningClaimDoesNotLeaveASelectedPrivateOutputForever() = runTest {
        for (answered in listOf(true, false)) {
            val f = Fixture(this)
            f.connect(); f.snapshot()
            val checkpoint = first.copy(desiredPlaying = false)
            f.snapshot(owner = null, generation = 2, revision = 2, cursor = checkpoint)
            f.socket = Socket(); f.connect()
            assertNotNull(f.offer)
            if (!answered) {
                advanceTimeBy(10_001); runCurrent()
                assertFalse(f.socket.isOpen)
                assertTrue(f.view.offline)
                f.socket = Socket(); f.connect()
            }
            f.snapshot(generation = 4, revision = 2, cursor = checkpoint, connection = "socket-2")
            assertFalse(f.view.isolatedOutput)
            assertFalse(f.audio.facts.isPlaying)
            assertTrue(f.socket.isOpen)
            assertTrue(f.socket.sent.none { it.kind == "reconcileClaim" })
            assertTrue(f.socket.commands().isEmpty())
            assertEquals(1, f.audio.starts.size)
            f.channel.close()
        }
    }

    @Test fun foregroundImmediatelyRefreshesOnlyABoundOwner() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        val sent = f.socket.sent.size
        f.channel.foregroundReturned()
        assertEquals(listOf("refresh", "ping"), f.socket.sent.drop(sent).map { it.kind })
        f.snapshot(owner = "other", generation = 2)
        val following = f.socket.sent.size
        f.channel.foregroundReturned()
        assertEquals(listOf("ping"), f.socket.sent.drop(following).map { it.kind })
        f.channel.setOffline(true)
        val offline = f.socket.sent.size
        f.channel.foregroundReturned()
        assertEquals(offline, f.socket.sent.size)
    }

    @Test fun remoteFailureAndSelectionRejectionNeverAssertAMediaFailure() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(owner = "other")
        assertTrue(f.channel.selectDevice("self"))
        f.result(f.socket.commands().single(), "unavailable", 1)
        assertEquals("unavailable", f.view.error)
        assertEquals("", f.view.playback?.error)
        assertFalse(f.view.transferPending)
        f.snapshot(owner = "other", observation = AccountObservation(first.key, first.occurrence, 0, WALL, "failed"))
        assertEquals("output", f.view.playback?.error)
        assertTrue(f.view.desiredPlaying)
        assertFalse(f.view.isPlaying)
        assertTrue(f.audio.starts.isEmpty())
    }

    @Test fun naturalAdvanceThroughDuplicateStartsImmediatelyAndEchoDoesNotRestart() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        f.audio.eof(42.0); runCurrent()
        val advance = playbackJson.decodeFromJsonElement<AccountAdvance>(f.socket.report().getValue("advance"))
        assertEquals(1L, advance.fromKey)
        assertEquals(2L, advance.toKey)
        assertEquals(42_000L, advance.endedPositionMs)
        val successorFact = f.socket.report().getValue("observation").jsonObject
        assertEquals(advance.toOccurrence, successorFact.string("occurrence"))
        assertEquals("loading", successorFact.string("status"))
        assertEquals(2, f.audio.starts.size)
        val successor = AccountCursor(2, advance.toOccurrence, 0, true)
        f.delta(2, AccountDelta(cursor = successor))
        assertEquals(2, f.audio.starts.size)
        assertEquals(2L, f.view.current?.key)
        assertEquals(advance.toOccurrence, f.view.snapshot?.state?.occurrence?.eventId)
        f.audio.eof(42.0); runCurrent()
        val tail = f.socket.report().getValue("advance").jsonObject
        assertEquals(0L, tail.long("toKey"))
        f.delta(3, AccountDelta(cursor = successor.copy(desiredPlaying = false)))
        assertFalse(f.view.desiredPlaying)
        assertEquals(0.0, f.view.playback?.elapsed)
        assertEquals(2, f.audio.starts.size)
    }

    @Test fun eofFirstSettlesNextStaleAndLateSeekCannotTouchNewVisit() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        f.channel.seek(12.5); f.channel.next()
        val (seek, next) = f.socket.commands()
        assertEquals("first", seek.basis.occurrence)
        assertEquals(12_500L, seek.action.long("positionMs"))
        assertEquals(2L, next.basis.successorKey)
        f.audio.eof(44.0); runCurrent()
        val advance = f.socket.report().getValue("advance").jsonObject
        f.execute(next)
        val staleNext = f.socket.report().getValue("settlements").jsonArray.single().jsonObject
        assertEquals("stale", staleNext.string("status")); assertFalse(staleNext.containsKey("cursor"))
        f.delta(2, AccountDelta(cursor = AccountCursor(2, advance.string("toOccurrence"), 0, true)))
        f.result(next, "stale", 2)
        f.execute(seek)
        assertEquals(2, f.audio.starts.size)
        assertEquals(listOf(0.0, 0.0), f.audio.seeks)
        assertEquals("stale", f.socket.report().getValue("settlements").jsonArray.single().jsonObject.string("status"))
        val settlements = f.socket.sent.flatMap { it["settlements"]?.jsonArray.orEmpty() }.map { it.jsonObject }
        assertTrue(settlements.any { it.string("id") == next.id && it.string("status") == "stale" })
    }

    @Test fun executeFirstAppliesNextOnceAndFencesNativeEofFromOutgoingBinding() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        val outgoing = f.audio.facts
        f.channel.next()
        val next = f.socket.commands().single()
        f.execute(next)
        val settlement = f.socket.sent.flatMap { it["settlements"]?.jsonArray.orEmpty() }.map { it.jsonObject }.single()
        assertEquals("applied", settlement.string("status"))
        val newCursor = playbackJson.decodeFromJsonElement<AccountCursor>(settlement.getValue("cursor"))
        assertEquals(2L, newCursor.key)
        assertNotEquals(first.occurrence, newCursor.occurrence)
        val facts = outgoing.copy(ended = true, isPlaying = false, elapsed = 42.0)
        f.audio.observations.tryEmit(AudioObservation(requireNotNull(facts.binding), facts)); runCurrent()
        f.execute(next) // Duplicate delivery must not apply or settle again.
        assertTrue(f.socket.sent.none { it.containsKey("advance") })
        f.delta(2, AccountDelta(cursor = newCursor), next)
        f.result(next, "applied", 2)
        assertEquals(listOf(0.0, 0.0), f.audio.seeks)
        assertEquals(newCursor.occurrence, f.view.snapshot?.state?.occurrence?.eventId)
    }

    @Test fun nativeEofSeenDuringSuspendedExecuteWinsBeforeNextWithoutFlowCallback() = runTest {
        val f = Fixture(this)
        f.audio.readyGate = CompletableDeferred()
        f.connect(); f.snapshot(AccountState(rows, first, "one", false))
        f.channel.next()
        val next = f.socket.commands().single()
        f.audio.eof(43.0, signal = false) // Native callback happened, its shared-flow work has not run.
        f.audio.readyGate = null
        f.execute(next)
        val packets = f.socket.sent.filter { it.kind == "report" }
        val eof = packets.indexOfFirst { it.containsKey("advance") }
        val stale = packets.indexOfFirst { it["settlements"]?.jsonArray?.any { item -> item.jsonObject.string("id") == next.id } == true }
        assertTrue(eof >= 0 && stale > eof)
        val advance = packets[eof].getValue("advance").jsonObject
        assertEquals(first.key, advance.long("toKey"))
        assertNotEquals(first.occurrence, advance.string("toOccurrence"))
        assertEquals("stale", packets[stale].getValue("settlements").jsonArray.single().jsonObject.string("status"))
    }

    @Test fun timedOutTailNextRestoresSoundBeforeHeldRepeat() = runTest {
        val f = Fixture(this)
        val tail = AccountCursor(2, "tail", 0, true)
        f.connect(); f.snapshot(cursor = tail)
        f.audio.facts = f.audio.facts.copy(elapsed = 7.5)
        f.channel.next(); val next = f.socket.commands().single()
        f.execute(next)
        val paused = f.socket.report().getValue("settlements").jsonArray.single().jsonObject.getValue("cursor").jsonObject
        assertEquals(7_500L, paused.long("positionMs"))
        assertFalse(f.audio.facts.isPlaying)
        f.snapshot(cursor = tail) // Exact owner/session/revision, but rejected execution did pause audio.
        assertTrue(f.audio.facts.isPlaying)
        assertEquals(2, f.audio.starts.size)
        f.result(next, "failed", 1)
        f.delta(2, AccountDelta(repeat = "all"), AccountCommand("other:1", WALL, next.basis, fields("type" to "repeat", "repeat" to "all")))
        assertEquals("all", f.view.snapshot?.state?.repeat)
        assertTrue(f.socket.sent.last { it.kind == "report" }.getValue("observation").jsonObject.string("status") == "playing")
    }

    @Test fun successorEofWaitsForNextCommitAndRejectedAdvanceReconcilesAfterTraversalEdit() = runTest {
        val f = Fixture(this)
        val three = rows + rows.last().copy(key = 3, order = 3)
        val original = AccountState(three, first, "off", false)
        f.connect(); f.snapshot(original)
        f.channel.next(); val next = f.socket.commands().single()
        f.execute(next)
        val second = playbackJson.decodeFromJsonElement<AccountCursor>(
            f.socket.report().getValue("settlements").jsonArray.single().jsonObject.getValue("cursor"))
        f.audio.eof(42.0); runCurrent()
        assertEquals(3, f.audio.starts.size)
        assertTrue(f.socket.sent.none { it.containsKey("advance") })
        f.delta(2, AccountDelta(cursor = second), next)
        val eof = f.socket.sent.single { it.containsKey("advance") }
        assertEquals(2L, eof.long("revision"))
        assertEquals(second.occurrence, eof.getValue("advance").jsonObject.string("fromOccurrence"))
        f.delta(3, AccountDelta(queue = AccountQueueEdit("remove", keys = listOf(3))))
        assertEquals(PlaybackConnectionState.READY, f.view.connection)
        f.snapshot(original.copy(queue = rows, cursor = second), revision = 3)
        assertEquals(4, f.audio.starts.size)
        assertEquals(second.occurrence, f.view.snapshot?.state?.occurrence?.eventId)
    }

    @Test fun reorderedSuccessorSilentlyDropsOptimisticNextWhileSourceVisitStillMatches() = runTest {
        val f = Fixture(this)
        val third = rows.last().copy(key = 3, order = 3)
        f.connect(); f.snapshot(AccountState(rows + third, first, "off", false), owner = "other")
        f.channel.next()
        val next = f.socket.commands().single()
        assertEquals(2L, next.basis.successorKey)
        assertEquals(2L, f.view.current?.key)
        f.delta(2, AccountDelta(queue = AccountQueueEdit("order", keys = listOf(1, 3, 2))))
        assertEquals(1L, f.view.current?.key)
        f.result(next, "stale", 2)
        assertNull(f.view.error)
        assertTrue(f.audio.starts.isEmpty())
    }

    @Test fun ownerRefusesNextWhenQueueEditChangedSuccessorButNotOccurrence() = runTest {
        val f = Fixture(this)
        val third = rows.last().copy(key = 3, order = 3)
        f.connect(); f.snapshot(AccountState(rows + third, first, "off", false))
        f.channel.next()
        val next = f.socket.commands().single()
        f.delta(2, AccountDelta(queue = AccountQueueEdit("order", keys = listOf(1, 3, 2))))
        f.execute(next, revision = 2)
        val settlement = f.socket.report().getValue("settlements").jsonArray.single().jsonObject
        assertEquals("stale", settlement.string("status"))
        assertFalse(settlement.containsKey("cursor"))
        assertEquals(1, f.audio.starts.size)
        assertEquals("first", f.view.snapshot?.state?.occurrence?.eventId)
    }

    @Test fun repeatOneMakesNewVisitAndOldNextAndSeekNeverApplyToIt() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(AccountState(rows, first, "one", false))
        f.channel.seek(13.0); f.channel.next()
        val (seek, next) = f.socket.commands()
        f.audio.eof(44.0); runCurrent()
        val advance = f.socket.report().getValue("advance").jsonObject
        assertEquals(first.key, advance.long("toKey"))
        val sameRowNewVisit = first.copy(occurrence = advance.string("toOccurrence"))
        assertNotEquals(first.occurrence, sameRowNewVisit.occurrence)
        f.execute(next)
        assertEquals("stale", f.socket.report().getValue("settlements").jsonArray.single().jsonObject.string("status"))
        f.execute(seek)
        assertEquals("stale", f.socket.report().getValue("settlements").jsonArray.single().jsonObject.string("status"))
        f.delta(2, AccountDelta(cursor = sameRowNewVisit))
        f.result(next, "stale", 2)
        f.result(seek, "stale", 2)
        assertEquals(listOf(0.0, 0.0), f.audio.seeks)
        assertEquals(sameRowNewVisit.occurrence, f.view.snapshot?.state?.occurrence?.eventId)
    }

    @Test fun onlineRepeatVisitsRemainOrderedThroughDelayedEchoesAndDuplicateNext() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(AccountState(rows, first, "one", false))
        val outgoing = f.audio.facts
        f.audio.eof(48.0); runCurrent()
        val firstAdvance = playbackJson.decodeFromJsonElement<AccountAdvance>(f.socket.report().getValue("advance"))
        f.audio.eof(48.0); runCurrent() // Second traversal finishes before Go echoes the first.
        assertEquals(1, f.socket.sent.count { "advance" in it })
        assertEquals(3, f.audio.starts.size)
        assertEquals(3, f.audio.starts.map { it.eventId }.distinct().size)
        val staleBinding = requireNotNull(outgoing.binding)
        check(f.audio.observations.tryEmit(AudioObservation(staleBinding, outgoing.copy(ended = true))))
        check(f.audio.observations.tryEmit(AudioObservation(staleBinding, outgoing.copy(error = "media"))))
        runCurrent()
        assertTrue(f.view.isPlaying)

        f.delta(2, AccountDelta(cursor = first.copy(occurrence = firstAdvance.toOccurrence)))
        val secondAdvance = playbackJson.decodeFromJsonElement<AccountAdvance>(f.socket.report().getValue("advance"))
        assertEquals(firstAdvance.toOccurrence, secondAdvance.fromOccurrence)
        assertEquals(f.audio.starts.last().eventId, secondAdvance.toOccurrence)
        assertEquals(first.key, secondAdvance.toKey)
        f.delta(3, AccountDelta(cursor = first.copy(occurrence = secondAdvance.toOccurrence)))
        assertEquals(3, f.audio.starts.size)
        assertTrue(f.view.isPlaying)
        assertNull(f.view.error)

        assertTrue(f.channel.next()) // Manual Next ignores Repeat One.
        val next = f.socket.commands().single()
        assertEquals(2L, next.basis.successorKey)
        assertEquals(3, f.audio.starts.size) // Wait for owner's authorized execute frame.
        f.execute(next, revision = 3)
        val settlement = f.socket.report().getValue("settlements").jsonArray.single().jsonObject
        val duplicate = playbackJson.decodeFromJsonElement<AccountCursor>(settlement.getValue("cursor"))
        assertEquals(2L, duplicate.key)
        assertEquals(f.audio.starts.first().trackId, f.audio.starts.last().trackId)
        assertNotEquals(secondAdvance.toOccurrence, duplicate.occurrence)
        f.delta(4, AccountDelta(cursor = duplicate), next)
        f.delta(5, AccountDelta(repeat = "all"))
        f.audio.eof(48.0); runCurrent()
        val wrap = playbackJson.decodeFromJsonElement<AccountAdvance>(f.socket.report().getValue("advance"))
        assertEquals(2L, wrap.fromKey)
        assertEquals(1L, wrap.toKey)
        assertEquals(5, f.audio.starts.size)
        assertTrue(f.view.isPlaying)
    }

    @Test fun workOfflineTailNextAtRepeatedEofRestartsFromZeroWithoutOpeningTransport() = runTest {
        val f = Fixture(this)
        f.channel.setOffline(true)
        f.connect() // Even an attempted reconnect cannot open a socket in Work offline.
        assertTrue(f.channel.playCollection(PlaybackContext("playlist", "cached", "Cached")))
        runCurrent()
        assertTrue(f.channel.jump(requireNotNull(f.view.snapshot).state.queue.last().key))
        assertTrue(f.channel.setRepeat("one"))
        runCurrent()
        val tail = f.audio.starts.last()
        f.audio.eof(48.0); runCurrent()
        assertNotEquals(tail.eventId, f.audio.starts.last().eventId)
        assertEquals(tail.trackId, f.audio.starts.last().trackId)
        f.audio.eof(48.0)
        assertTrue(f.channel.next())
        runCurrent()
        assertFalse(f.view.desiredPlaying)
        assertEquals(3, f.audio.starts.size)
        assertTrue(f.channel.resume()); runCurrent()
        assertEquals(0.0, f.audio.seeks.last(), 0.0)
        assertTrue(f.view.isPlaying)
        assertEquals(0, f.opens)
        assertTrue(f.socket.sent.isEmpty())
    }

    @Test fun seekExecuteKeepsVisitAndBoundsPositionWhileFencingOldEofAndDuplicateEcho() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        val outgoing = f.audio.facts
        f.channel.seek(52.0); val seek = f.socket.commands().single()
        f.execute(seek)
        val applied = f.socket.sent.flatMap { it["settlements"]?.jsonArray.orEmpty() }.single().jsonObject
        val sought = playbackJson.decodeFromJsonElement<AccountCursor>(applied.getValue("cursor"))
        assertEquals(first.copy(positionMs = 48_000), sought)
        val facts = outgoing.copy(ended = true, isPlaying = false, elapsed = 48.0)
        f.audio.observations.tryEmit(AudioObservation(requireNotNull(facts.binding), facts)); runCurrent()
        f.execute(seek)
        f.delta(2, AccountDelta(cursor = sought), seek)
        assertEquals(listOf(0.0, 48.0), f.audio.seeks)
        assertTrue(f.socket.sent.none { it.containsKey("advance") })
        assertEquals(first.occurrence, f.view.snapshot?.state?.occurrence?.eventId)
    }

    @Test fun seekBeyondFractionalDurationRoundsToServerMillisecondAndExecutesOnce() = runTest {
        val f = Fixture(this)
        val short = rows.first().copy(duration = 1.001)
        f.connect(); f.snapshot(AccountState(listOf(short), first, "off", false))
        f.channel.seek(5.0); val seek = f.socket.commands().single()
        f.execute(seek)
        val applied = f.socket.sent.flatMap { it["settlements"]?.jsonArray.orEmpty() }.single().jsonObject
        val sought = playbackJson.decodeFromJsonElement<AccountCursor>(applied.getValue("cursor"))
        assertEquals(1_001L, sought.positionMs)
        assertEquals(1_001L, playbackPositionMs(f.audio.seeks.last())) // Also used by Media3.
        f.delta(2, AccountDelta(cursor = sought), seek)
        f.result(seek, "applied", 2)
        assertEquals(listOf(0.0, 1.001), f.audio.seeks)
    }

    @Test fun eofSeenBeforeSeekDispatchIsReportedBeforeStaleWithoutReloadingEndedRecording() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        f.channel.seek(8.0); val seek = f.socket.commands().single()
        f.audio.eof(42.0, signal = false)
        f.execute(seek)
        val packets = f.socket.sent.filter { it.kind == "report" }
        val ended = packets.indexOfFirst { it.containsKey("advance") }
        val stale = packets.indexOfFirst { it["settlements"]?.jsonArray?.any { row -> row.jsonObject.string("id") == seek.id } == true }
        assertTrue(ended >= 0 && ended < stale)
        val advance = packets[ended].getValue("advance").jsonObject
        val actual = first.copy(key = 2, occurrence = advance.string("toOccurrence"))
        f.delta(2, AccountDelta(cursor = actual))
        f.result(seek, "stale", 2)
        assertEquals(listOf(0.0, 0.0), f.audio.seeks)
        assertEquals(2L, f.view.current?.key)
        assertNull(f.view.error)
    }

    @Test fun handoffPreservesAcceptedSelectionProjectionAndRoutesLateResolutionToNewOwner() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(owner = "other")
        f.channel.playTrack(PlaybackTrackReference("new"))
        val play = f.socket.commands().single()
        f.result(play, "accepted", 1)
        f.snapshot(generation = 2)
        assertEquals("new", f.view.current?.id)
        assertEquals(1, f.audio.starts.size) // Handoff begins with the latest confirmed state.
        val catalog = rows.first().copy(id = "new", key = 3)
        f.delta(2, AccountDelta(queue = AccountQueueEdit("replace", rows = listOf(catalog)),
            cursor = AccountCursor(3, "new-visit", 0, true)), play, generation = 2)
        assertEquals(2, f.audio.starts.size)
        assertEquals("new", f.audio.starts.last().trackId)
        assertEquals(1, f.socket.commands().size) // No replay on the new owner.
        f.result(play, "applied", 2)
        assertEquals(3L, f.view.current?.key)
    }

    @Test fun pauseDuringReconnectNeverReachesLiveOwner() = runTest {
        val f = Fixture(this)
        f.channel.playTrack(PlaybackTrackReference("duplicate")); runCurrent()
        f.connect()
        f.channel.pause(); runCurrent()
        f.snapshot(owner = "other", observation = AccountObservation(1, "first", 15_000, WALL, "playing"))
        assertFalse(f.view.localOutput)
        assertTrue(f.view.desiredPlaying)
        assertTrue(f.view.isPlaying)
        assertFalse(f.audio.facts.isPlaying)
        assertEquals(1, f.audio.starts.size)
        assertTrue(f.socket.sent.none { it.kind in setOf("command", "report") })
    }

    @Test fun transportAndPersonalRecoverDuringRepeatingLocalPlaybackWithoutClaimOrReplacement() = runTest {
        val f = Fixture(this)
        assertTrue(f.channel.playTrack(PlaybackTrackReference(rows.first().id)))
        assertTrue(f.channel.setRepeat("one"))
        runCurrent()
        val installed = f.audio.starts.single()
        val pauses = f.audio.pauses
        f.connect()
        f.snapshot(owner = "other", cursor = first.copy(key = rows[1].key))
        assertEquals(PlaybackConnectionState.READY, f.view.connection)
        assertFalse(f.view.offline)
        assertTrue(f.view.isolatedOutput)
        assertTrue(f.view.isPlaying)
        assertEquals(rows.first().id, f.view.current?.id)
        assertEquals(listOf(installed), f.audio.starts)
        assertEquals(pauses, f.audio.pauses)
        assertEquals("one", f.view.snapshot?.state?.repeat)
        assertTrue(f.channel.sendPersonal(fields("type" to "renamePlaylist", "playlistId" to "p", "name" to "Updated")))
        assertTrue(f.socket.sent.any { it.kind == "personal" })
        assertTrue(f.socket.commands().isEmpty())
    }

    @Test fun rememberedTraversalSkipsCachedProjectionAndKeepsExactOccurrences() = runTest {
        val playlist = PlaybackContext("playlist", "remembered", "Playlist", revision = 1)
        val other = PlaybackContext("playlist", "other", "Other")
        val a = rows[0].copy(entryId = "a", playbackContext = playlist, intent = "high")
        val b = rows[1].copy(entryId = "b", playbackContext = playlist, intent = "next")
        val c = a.copy(id = "third", entryId = "c", key = 3, order = 3)
        val cacheReads = mutableListOf<String?>()
        val f = Fixture(this, localRows = { _, ctx ->
            cacheReads += ctx?.id
            LocalPlaybackRows(listOf(a.copy(id = "cached", entryId = "cached", playbackContext = ctx)))
        })
        f.connect()
        f.snapshot(AccountState(listOf(a, c, b), first, "off", true, collectionFirst = b.key), owner = "other")
        assertEquals(listOf(c.key, b.key), f.view.snapshot?.state?.highKeys)

        val latestPlaylist = playlist.copy(revision = 2)
        assertTrue(f.channel.playCollection(latestPlaylist))
        assertEquals(listOf("b", "c", "a"), f.view.queue.map { it.entryId })
        f.result(f.socket.commands().last(), "unavailable", 1)
        assertTrue(f.channel.playTrack(PlaybackTrackReference(a.id, entryId = a.entryId), latestPlaylist))
        assertEquals(listOf("a", "b", "c"), f.view.queue.map { it.entryId })
        assertEquals(emptyList<String?>(), cacheReads)

        assertTrue(f.channel.playCollection(other))
        assertEquals(listOf("cached"), f.view.queue.map { it.entryId })
        assertEquals(listOf(other.id), cacheReads)
        assertTrue(f.audio.starts.isEmpty())
    }

    @Test fun onlinePlaylistSelectionRequiresCurrentMembershipButLocalSelectionDoesNot() = runTest {
        var confirmed = false
        val f = Fixture(this, confirmedPlaylist = { it == "p" && confirmed })
        val context = PlaybackContext("playlist", "p", "Cached")
        val track = PlaybackTrackReference(rows.first().id)
        f.connect(); f.snapshot()
        assertFalse(f.channel.playTrack(track, context))
        assertFalse(f.channel.queueCollection(context))
        assertTrue(f.socket.commands().isEmpty())
        confirmed = true
        assertTrue(f.channel.queueCollection(context))
        assertEquals(1, f.socket.commands().size)
        confirmed = false
        f.disconnect()
        assertTrue(f.channel.playCollection(context))
        runCurrent()
        assertTrue(f.view.offline)
    }

    @Test fun accountSyncEchoDoesNotUndoAnUnconfirmedNativeAdvance() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        assertTrue(f.channel.syncPersonal())
        assertTrue(f.channel.syncPersonal())
        assertEquals(1, f.socket.sent.count { it.kind == "sync" })
        f.audio.eof(42.0); runCurrent()
        val successor = playbackJson.decodeFromJsonElement<AccountAdvance>(f.socket.report().getValue("advance"))
        f.snapshot() // Playback snapshot returned by top-level sync before Go observed EOF.
        assertEquals(2L, f.view.current?.key)
        assertEquals(2, f.audio.starts.size)
        f.delta(2, AccountDelta(cursor = AccountCursor(2, successor.toOccurrence, 0, true)))
        assertEquals(2, f.audio.starts.size)
        assertEquals(successor.toOccurrence, f.view.snapshot?.state?.occurrence?.eventId)
    }

    @Test fun timedOutPersonalReadSendsOnlySyncAndLateEchoesKeepTheNativeAdvance() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        assertTrue(f.channel.syncPersonal())
        advanceTimeBy(20_000); runCurrent()
        assertTrue(f.channel.syncPersonal(afterTimeout = true))
        assertTrue(f.channel.syncPersonal())
        assertEquals(2, f.socket.sent.count { it.kind == "sync" })
        assertFalse(f.socket.sent.any { it.kind == "personal" || it.kind == "command" })
        f.audio.eof(42.0); runCurrent()
        f.snapshot()
        // A's reply releases coalescing. A new read C must not forget the pending echo B.
        assertTrue(f.channel.syncPersonal())
        assertEquals(3, f.socket.sent.count { it.kind == "sync" })
        f.snapshot()
        f.snapshot()
        assertEquals(2L, f.view.current?.key)
        assertEquals(2, f.audio.starts.size)
        assertEquals(1, f.opens)
        assertTrue(f.channel.syncPersonal())
        assertEquals(4, f.socket.sent.count { it.kind == "sync" })
    }

    @Test fun changedFirstSyncReplyStillProtectsALaterEchoDuringNativeAdvance() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        assertTrue(f.channel.syncPersonal())
        assertTrue(f.channel.syncPersonal(afterTimeout = true))
        f.snapshot(revision = 2)
        f.audio.eof(42.0); runCurrent()
        assertEquals(2L, f.view.current?.key)
        val starts = f.audio.starts.size
        f.snapshot(revision = 2)
        assertEquals(2L, f.view.current?.key)
        assertEquals(starts, f.audio.starts.size)
        assertEquals(1, f.opens)
    }

    @Test fun personalAndPlaybackRepairEchoesCannotRollBackANativeAdvance() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        assertTrue(f.channel.syncPersonal())
        f.delta(3, AccountDelta(repeat = "all"))
        assertEquals(2, f.socket.sent.count { it.kind == "sync" })
        f.snapshot(revision = 3)
        f.audio.eof(42.0); runCurrent()
        assertEquals(2L, f.view.current?.key)
        val starts = f.audio.starts.size
        f.snapshot(revision = 3)
        assertEquals(2L, f.view.current?.key)
        assertEquals(starts, f.audio.starts.size)
        assertEquals(1, f.opens)
    }

    @Test fun offerCannotStartAudioAndRefusedStartLeavesTargetSelected() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(owner = "other")
        f.socket.frame("type" to "offer", "id" to "transfer", "generation" to 1L); runCurrent()
        assertEquals("transfer", f.socket.sent.last { it.kind == "accept" }.string("id"))
        assertTrue(f.audio.starts.isEmpty())
        f.audio.refusal = true
        f.snapshot(generation = 2, revision = 2, cursor = first.copy(positionMs = 3_000))
        assertEquals("self", f.view.snapshot?.selectedDeviceId)
        assertTrue(f.view.localOutput)
        assertFalse(f.view.isPlaying)
        assertEquals("failed", f.socket.report().getValue("observation").jsonObject.string("status"))
        assertEquals(1, f.audio.starts.size)
    }

    @Test fun playPauseKeepsObservedPositionThroughTheEchoButActionsAndNewVisitsStillMoveIt() = runTest {
        val f = Fixture(this)
        f.connect()
        f.snapshot(owner = "other", observation = AccountObservation(1, "first", 14_500, WALL, "playing"))
        assertTrue(f.channel.pause())
        val pause = f.socket.commands().single()
        assertEquals(14.5, f.view.playback?.elapsed)
        assertFalse(f.view.isPlaying)
        assertFalse(requireNotNull(f.view.playback).hasReportedPlayback)
        f.delta(2, AccountDelta(cursor = first.copy(desiredPlaying = false)), pause)
        f.result(pause, "applied", 2)
        assertEquals(14.5, f.view.playback?.elapsed)
        assertTrue(f.channel.resume())
        assertEquals(14.5, f.view.playback?.elapsed)
        assertTrue(f.channel.seek(0.0))
        assertEquals(0.0, f.view.playback?.elapsed)
        assertTrue(f.channel.seek(17.0))
        assertTrue(f.channel.pause())
        assertEquals(17.0, f.view.playback?.elapsed)
        f.snapshot(owner = "other", generation = 2, revision = 3, cursor = first.copy(occurrence = "second"))
        assertEquals(0.0, f.view.playback?.elapsed)
    }

    @Test fun anotherDeviceCanSeekBackToTheOriginalPositionBeforeItsNextSample() = runTest {
        val f = Fixture(this)
        f.connect()
        f.snapshot(owner = "other", observation = AccountObservation(1, "first", 14_500, WALL, "playing"))
        assertEquals(14.5, f.view.playback?.elapsed)
        val seek = AccountCommand("other:1", WALL, AccountBasis("room", 1, 1, "first", 1),
            fields("type" to "seek", "positionMs" to 0L))
        f.delta(2, AccountDelta(cursor = first), seek)
        assertEquals(0.0, f.view.playback?.elapsed)
        assertFalse(requireNotNull(f.view.playback).hasReportedPlayback)
    }

    @Test fun seekingKeepsTheSameRecordingForDisplayButCannotAuthorizeItsOldDecoder() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        val recording = MusicRecording("sha", "instance")
        f.audio.facts = f.audio.facts.copy(localRecording = recording, elapsed = 7.5, isLoading = true)
        advanceTimeBy(300); runCurrent()
        assertEquals(recording, f.view.localRecording)
        assertEquals(48.0, f.channel.liveLocalDurationFor(recording))
        f.audio.facts = f.audio.facts.copy(isBuffering = true)
        assertNull(f.channel.liveLocalDurationFor(recording))
        f.audio.facts = f.audio.facts.copy(isBuffering = false)
        f.audio.readyGate = CompletableDeferred()
        assertTrue(f.channel.seek(12.5))
        val seek = f.socket.commands().single()
        assertEquals(LocalMediaDisplay(recording, 48.0, 12.5), f.view.localDisplay)
        f.execute(seek)
        assertNull(f.view.localRecording)
        assertNull(f.channel.liveLocalDurationFor(recording))
        assertEquals(LocalMediaDisplay(recording, 48.0, 12.5), f.view.localDisplay)
        f.delta(2, AccountDelta(cursor = first.copy(positionMs = 12_500)), seek)
        assertEquals(recording, f.view.localDisplay?.recording)
        assertFalse(f.channel.matchesLiveLocalRecording(recording))
        val replacement = recording.copy(instance = "replacement")
        f.audio.facts = f.audio.facts.copy(localRecording = replacement)
        f.audio.readyGate!!.complete(Unit); runCurrent()
        assertEquals(replacement, f.view.localDisplay?.recording)
        assertFalse(f.channel.matchesLiveLocalRecording(recording))
        f.result(seek, "applied", 2)
        // Now let a different file finish preparing before the echo.
        assertTrue(f.channel.seek(3.0))
        val secondSeek = f.socket.commands().last()
        f.execute(secondSeek, revision = 2)
        assertNull(f.view.localDisplay) // The new decoder is streaming.
        f.delta(3, AccountDelta(cursor = first.copy(positionMs = 3_000)), secondSeek)
        assertNotNull(f.view.localDisplay)
        assertNull(f.view.localDisplay?.recording)
        f.snapshot(owner = "other", generation = 2, revision = 4)
        assertNull(f.view.localDisplay)
    }

    @Test fun offlinePauseAndResumeKeepThePreparedCoverEvenWhileTheNewPinIsPending() = runTest {
        val f = Fixture(this)
        f.channel.setOffline(true)
        assertTrue(f.channel.playTrack(PlaybackTrackReference("duplicate"))); runCurrent()
        val saved = MusicRecording("sha", "saved")
        f.audio.facts = f.audio.facts.copy(elapsed = 8.5, localRecording = saved)
        advanceTimeBy(300); runCurrent()
        repeat(2) {
            f.channel.pause(); runCurrent()
            assertFalse(f.view.isPlaying)
            assertEquals(saved, f.view.localRecording)
            assertEquals(LocalMediaDisplay(saved, 48.0, 8.5), f.view.localDisplay)
        }
        f.audio.readyGate = CompletableDeferred()
        f.channel.resume(); runCurrent()
        assertNull(f.view.localRecording)
        assertEquals(saved, f.view.localDisplay?.recording)
        assertFalse(f.view.preparingDownload)
        f.channel.next(); runCurrent() // Same track ID on a different row.
        assertTrue(f.view.preparingDownload)
        assertNull(f.view.localDisplay)
        f.channel.stop(); runCurrent()
        assertFalse(f.view.preparingDownload)
        assertNull(f.view.localDisplay)
    }

    @Test fun observationUsesClockOffsetBoundAndCannotOverrideSeekOrStaleGeneration() = runTest {
        val f = Fixture(this)
        f.wallShift = 60_000
        f.connect(); f.snapshot(owner = "other")
        val ping = f.socket.sent.last { it.kind == "ping" }
        advanceTimeBy(100)
        f.socket.frame("type" to "pong", "clientTimeMs" to ping.long("clientTimeMs"), "serverTimeMs" to WALL + 50); runCurrent()
        fun sample(revision: Long, generation: Long = 1) {
            f.socket.frame("type" to "observation", "generation" to generation, "revision" to revision,
                "observation" to encode(AccountObservation(1, "first", 47_000, WALL, "playing"))); runCurrent()
        }
        sample(1)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(48.0, f.view.playback?.elapsed)
        assertTrue(f.view.isPlaying)
        advanceTimeBy(9_000); runCurrent()
        assertFalse(f.view.isPlaying)
        f.channel.seek(12.0)
        assertFalse(f.view.isPlaying)
        f.delta(2, AccountDelta(cursor = first.copy(positionMs = 12_000)), f.socket.commands().last())
        sample(1)
        sample(2, generation = 0)
        assertEquals(12.0, f.view.playback?.elapsed)
        assertFalse(f.view.isPlaying)
    }

    @Test fun malformedFirstSnapshotIsNotCountedAsSuccessfulBinding() = runTest {
        val f = Fixture(this)
        f.connect()
        f.socket.frame("type" to "snapshot", "sessionId" to "room", "connectionId" to "socket-1", "revision" to 1L,
            "owner" to encode(AccountOwner(1, "self")), "devices" to encode(emptyList<AccountDevice>()),
            "player" to encode(AccountState(rows, first, "off", false))) // No required serverTimeMs.
        runCurrent()
        assertEquals(0L, f.view.established)
        assertEquals(PlaybackConnectionState.DISCONNECTED, f.view.connection)
        assertTrue(f.audio.starts.isEmpty())
    }

    @Test fun snapshotWithInvalidQueueKeysCannotEstablishPlaybackBinding() = runTest {
        val current = rows.first()
        for (invalid in listOf(listOf(current, rows.last().copy(key = current.key)),
            listOf(current, rows.last().copy(key = FIRST_PREVIEW_KEY)), listOf(rows.last()))) {
            val f = Fixture(this)
            f.connect()
            f.snapshot(AccountState(invalid, first, "off", false))
            assertFalse(f.socket.isOpen)
            assertEquals(0L, f.view.established)
            assertTrue(f.audio.starts.isEmpty())
        }
    }

    @Test fun snapshotWithLegacyCursorCannotEstablishPlaybackBinding() = runTest {
        val f = Fixture(this)
        f.connect()
        val legacyCursor = fields("key" to 1L, "chain" to "old", "visit" to 1L, "run" to 1L,
            "elapsed" to 0.0, "desired" to true, "playing" to true)
        val player = JsonObject(encode(AccountState(rows, first, "off", false)).jsonObject + ("cursor" to legacyCursor))
        f.socket.frame("type" to "snapshot", "sessionId" to "room", "connectionId" to "socket-1", "revision" to 1L,
            "owner" to encode(AccountOwner(1, "self")), "devices" to encode(emptyList<AccountDevice>()),
            "player" to player, "serverTimeMs" to WALL)
        runCurrent()
        assertFalse(f.socket.isOpen)
        assertEquals(0L, f.view.established)
        assertEquals(PlaybackConnectionState.DISCONNECTED, f.view.connection)
        assertTrue(f.socket.sent.isEmpty())
        assertTrue(f.audio.starts.isEmpty())
    }

    @Test fun losingTheRouteDuringAdmissionDoesNotWaitForTheOldSocketTimeout() = runTest {
        val f = Fixture(this)
        f.upgradeDelay = 7_500
        f.connect()
        f.channel.defaultNetworkLost()
        runCurrent()
        assertEquals(PlaybackConnectionState.DISCONNECTED, f.view.connection)
        f.upgradeDelay = 0
        f.connect(); f.snapshot()
        advanceTimeBy(10_001); runCurrent()
        assertEquals(2, f.opens)
        assertTrue(f.socket.isOpen)
        assertEquals(1L, f.view.established)
    }

    @Test fun socketAndFirstSnapshotShareOneAttemptDeadline() = runTest {
        val f = Fixture(this)
        f.upgradeDelay = 7_500
        f.connect()
        advanceTimeBy(9_999); runCurrent()
        assertEquals(PlaybackConnectionState.CONNECTING, f.view.connection)
        assertTrue(f.socket.isOpen)
        advanceTimeBy(1); runCurrent()
        assertFalse(f.socket.isOpen)
        assertEquals(PlaybackConnectionState.DISCONNECTED, f.view.connection)
        assertEquals(0L, f.view.established)
        assertTrue(f.view.offline)
    }

    @Test fun supersededOwnerStopsAndDoesNotReopenOrStartLocalAudio() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        f.socket.replaced = true
        f.disconnect()
        assertTrue(f.view.superseded)
        assertFalse(f.view.localOutput)
        assertFalse(f.audio.facts.isPlaying)
        f.connect()
        assertEquals(1, f.opens)
        assertFalse(f.channel.playTrack(PlaybackTrackReference("duplicate")))
    }

    @Test fun queueRepairSnapshotBeforeDeadlineSettlesHeldAddExactlyOnce() = runTest {
        val saved = rows.first().copy(id = "saved")
        val f = Fixture(this, localRows = { ref, _ ->
            if (ref?.id == saved.id) LocalPlaybackRows(listOf(saved)) else null
        })
        f.connect(); f.snapshot()
        assertTrue(f.audio.facts.isPlaying)
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("pre-gap")))
        val held = f.socket.commands().single()
        f.result(held, "accepted", 1)
        f.delta(3, AccountDelta(repeat = "all")) // Revision 2, the state echo for the add, did not arrive.
        f.result(held, "applied", 2)
        assertEquals(1, f.socket.sent.count { it.kind == "sync" })
        assertFalse(f.channel.queueTrack(PlaybackTrackReference("saved")))
        assertFalse(f.channel.queueTrack(PlaybackTrackReference("not-saved"), next = true))
        assertEquals(listOf(held), f.socket.commands())
        assertTrue(f.audio.facts.isPlaying)
        assertFalse(f.view.isPlaying) // Invalid measurements during desync, not a local audio stop.
        advanceTimeBy(4_999); runCurrent()
        val applied = rows.first().copy(id = "pre-gap", key = 3, order = 3)
        f.snapshot(AccountState(rows + applied, first, "all", false), revision = 3)
        advanceTimeBy(2); runCurrent()
        assertTrue(f.socket.isOpen)
        assertEquals(listOf(applied), f.view.queue.filter { it.id == "pre-gap" })
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("saved")))
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("not-saved"), next = true))
        assertEquals(listOf(1L, 3L, 3L), f.socket.commands().map { it.basis.revision })
        assertEquals(1, f.socket.commands().count { it.id == held.id })
    }

    @Test fun queueRepairWithoutPendingClosesStuckBindingAndFreshSnapshotRestoresBothPlacements() = runTest {
        val f = Fixture(this, localRows = { _, _ -> null })
        f.connect(); f.snapshot(owner = "other")
        val oldSocket = f.socket
        f.delta(3, AccountDelta(repeat = "all"))
        advanceTimeBy(4_000); runCurrent()
        assertTrue(f.channel.syncPersonal(afterTimeout = true))
        f.delta(4, AccountDelta(repeat = "one")) // Repeat gaps do not renew the repair deadline.
        f.snapshot(owner = "other", revision = 3) // Valid wire snapshot, but below the known watermark.
        assertEquals(1, oldSocket.sent.count { it.kind == "sync" })
        assertFalse(f.channel.queueTrack(PlaybackTrackReference("saved")))
        assertFalse(f.channel.queueTrack(PlaybackTrackReference("not-saved"), next = true))
        assertTrue(oldSocket.commands().isEmpty())
        advanceTimeBy(999); runCurrent()
        assertTrue(oldSocket.isOpen)
        advanceTimeBy(1); runCurrent()
        assertFalse(oldSocket.isOpen)
        assertEquals(PlaybackConnectionState.DISCONNECTED, f.view.connection)
        assertFalse(f.channel.queueTrack(PlaybackTrackReference("not-saved"))) // No shared or verified local target.
        f.socket = Socket()
        f.connect()
        assertFalse(f.channel.queueTrack(PlaybackTrackReference("saved")))
        f.snapshot(owner = "other", revision = 4, connection = "socket-2")
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("saved")))
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("not-saved"), next = true))
        assertEquals(listOf("socket-2:1", "socket-2:2"), f.socket.commands().map { it.id })
    }

    @Test fun newerGenerationDuringQueueRepairFencesOldSharedOwnerBeforeReconnect() = runTest {
        for (ownershipFrame in listOf(false, true)) {
            val f = Fixture(this)
            f.connect(); f.snapshot()
            val oldSocket = f.socket
            val oldGuard = f.audio.guards.single()
            assertTrue(oldGuard())
            assertTrue(f.audio.facts.isPlaying)
            val refreshes = oldSocket.sent.count { it.kind == "refresh" }
            val reports = oldSocket.sent.count { it.kind == "report" }
            if (ownershipFrame) {
                f.delta(3, AccountDelta(repeat = "all")) // Start a same-generation repair first.
                assertTrue(oldGuard())
                f.socket.frame("type" to "ownership", "owner" to encode(AccountOwner(2, "other")),
                    "devices" to encode(listOf(AccountDevice("other", "Other", true))))
                runCurrent()
            } else {
                f.delta(3, AccountDelta(repeat = "all"), generation = 2)
            }
            assertFalse(oldGuard())
            assertFalse(f.audio.facts.isPlaying)
            assertFalse(f.view.localOutput)
            assertEquals(1L, f.view.snapshot?.outputVersion) // The new generation is not yet a confirmed basis.
            assertFalse(f.channel.queueTrack(PlaybackTrackReference("new-choice")))
            assertEquals(1, oldSocket.sent.count { it.kind == "sync" })
            advanceTimeBy(5_000); runCurrent() // No repair snapshot arrives.
            assertFalse(oldSocket.isOpen)
            assertEquals(PlaybackConnectionState.DISCONNECTED, f.view.connection)
            assertFalse(f.view.desiredPlaying)
            assertFalse(f.audio.facts.isPlaying)
            assertEquals(refreshes, oldSocket.sent.count { it.kind == "refresh" })
            assertEquals(reports, oldSocket.sent.count { it.kind == "report" })
            assertTrue(oldSocket.commands().isEmpty())

            f.socket = Socket()
            f.connect()
            f.snapshot(owner = "other", generation = 2, revision = 3, connection = "socket-2")
            assertFalse(f.view.isolatedOutput)
            assertFalse(f.view.localOutput)
            assertEquals("other", f.view.snapshot?.selectedDeviceId)
            assertEquals(1, f.audio.starts.size)
            assertTrue(f.channel.queueTrack(PlaybackTrackReference("new-choice")))
            val add = f.socket.commands().single()
            assertEquals("socket-2:1", add.id)
            assertEquals(2L, add.basis.generation)
            assertEquals(3L, add.basis.revision)
            val added = rows.first().copy(id = "new-choice", key = 3, order = 3)
            f.delta(4, AccountDelta(queue = AccountQueueEdit("replace", rows = rows + added)), add, generation = 2)
            f.result(add, "applied", 4)
            assertEquals(listOf(added), f.view.queue.filter { it.id == added.id })
            assertEquals(listOf(add), f.socket.commands())
            f.channel.close()
        }
    }

    @Test fun lateRepairSnapshotFencesOnlyAnOldSharedOwnerBeforeTheNextTick() = runTest {
        for ((newerGeneration, privateVisit) in listOf(true to false, false to false, true to true)) {
            val f = Fixture(this)
            if (privateVisit) {
                assertTrue(f.channel.playTrack(PlaybackTrackReference("duplicate")))
                runCurrent()
            }
            f.connect(); f.snapshot(owner = if (privateVisit) "other" else "self")
            val oldSocket = f.socket
            val guard = f.audio.guards.single()
            assertEquals(privateVisit, f.view.isolatedOutput)
            assertTrue(guard())
            assertTrue(f.audio.facts.isPlaying)
            advanceTimeBy(1); runCurrent()
            f.delta(3, AccountDelta(repeat = "all")) // Repair starts at +1 ms, not on the 250 ms ticker.
            advanceTimeBy(5_001); runCurrent() // Past the +5,001 ms deadline; the next tick is at +5,250 ms.
            assertTrue(oldSocket.isOpen)
            assertTrue(f.audio.facts.isPlaying)
            assertEquals(PlaybackConnectionState.READY, f.view.connection)
            f.snapshot(owner = if (newerGeneration) "other" else "self", generation = if (newerGeneration) 2 else 1,
                revision = 3) // The first evidence of handoff arrives on the expired binding.
            assertFalse(oldSocket.isOpen)
            assertEquals(PlaybackConnectionState.DISCONNECTED, f.view.connection)
            assertEquals(1L, f.view.snapshot?.outputVersion)
            assertEquals(1L, f.view.snapshot?.stateVersion) // The late snapshot never became the confirmed basis.
            val expectLocalAudio = !newerGeneration || privateVisit
            assertEquals(expectLocalAudio, guard())
            assertEquals(expectLocalAudio, f.audio.facts.isPlaying)
            assertTrue(oldSocket.commands().isEmpty())
            if (!expectLocalAudio) {
                f.socket = Socket()
                f.connect(); f.snapshot(owner = "other", generation = 2, revision = 3, connection = "socket-2")
                assertFalse(f.view.isolatedOutput)
                assertFalse(f.view.localOutput)
                assertTrue(f.channel.queueTrack(PlaybackTrackReference("new-choice")))
                assertEquals("socket-2:1", f.socket.commands().single().id)
                assertEquals(1, f.audio.starts.size)
            }
            f.channel.close()
        }
    }

    @Test fun queueRepairKeepsAudioUntilTheServerConfirmsAChangeOfOwner() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        val installed = f.audio.starts.single()
        f.delta(3, AccountDelta(repeat = "all"))
        advanceTimeBy(5_000); runCurrent()
        assertEquals(PlaybackConnectionState.DISCONNECTED, f.view.connection)
        assertTrue(f.audio.facts.isPlaying)
        f.socket = Socket()
        f.connect()
        assertEquals(AccountBasis("room", 1, 1, "first"), f.offer?.basis)
        f.snapshot(owner = "other", generation = 2, revision = 3, connection = "socket-2")
        assertFalse(f.audio.facts.isPlaying)
        assertFalse(f.view.isolatedOutput || f.view.localOutput)
        assertEquals(listOf(installed), f.audio.starts)
    }

    @Test fun queueRepairDoesNotFencePrivateAudio() = runTest {
        val f = Fixture(this)
        f.channel.setOffline(true)
        assertTrue(f.channel.playTrack(PlaybackTrackReference("duplicate")))
        runCurrent()
        val installed = f.audio.starts.single()
        f.channel.setOffline(false)
        f.connect(); f.snapshot(owner = "other", generation = 2, revision = 3)
        assertNull(f.offer)
        assertTrue(f.view.isolatedOutput)
        f.delta(4, AccountDelta(repeat = "one"), generation = 3)
        assertTrue(f.view.localOutput)
        assertTrue(f.audio.facts.isPlaying)
        advanceTimeBy(5_000); runCurrent()
        assertEquals(PlaybackConnectionState.DISCONNECTED, f.view.connection)
        assertTrue(f.audio.facts.isPlaying)
        assertEquals(listOf(installed), f.audio.starts)
    }

    @Test fun queueRepairDeadlineCannotRetireReplacementAfterWorkOffline() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(owner = "other")
        f.delta(3, AccountDelta(repeat = "all"))
        advanceTimeBy(2_000); runCurrent()
        val oldSocket = f.socket
        f.channel.setOffline(true)
        assertFalse(oldSocket.isOpen)
        assertTrue(f.view.offline)
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("duplicate")))
        f.connect()
        assertEquals(1, f.opens)
        assertTrue(oldSocket.commands().isEmpty())
        f.channel.setOffline(false)
        f.socket = Socket()
        f.connect(); f.snapshot(owner = "other", revision = 3, connection = "socket-2")
        advanceTimeBy(3_001); runCurrent()
        assertTrue(f.socket.isOpen)
        assertFalse(f.view.isolatedOutput)
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("new-choice")))
        assertEquals("socket-2:1", f.socket.commands().single().id)
    }

    @Test fun supersededQueueRepairDoesNotReconnectOrAdmitLocally() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot()
        f.delta(3, AccountDelta(repeat = "all"))
        f.socket.replaced = true
        f.disconnect()
        advanceTimeBy(5_001); runCurrent()
        assertTrue(f.view.superseded)
        assertFalse(f.view.localOutput)
        assertFalse(f.audio.facts.isPlaying)
        f.connect()
        assertEquals(1, f.opens)
        assertFalse(f.channel.queueTrack(PlaybackTrackReference("duplicate")))
        assertTrue(f.socket.commands().isEmpty())
    }

    @Test fun queueRepairRejectsSnapshotForWrongBinding() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(owner = "other")
        f.delta(3, AccountDelta(repeat = "all"))
        f.snapshot(owner = "other", revision = 3, connection = "not-this-binding")
        assertFalse(f.socket.isOpen)
        assertEquals(PlaybackConnectionState.DISCONNECTED, f.view.connection)
        assertEquals(1L, f.view.established)
        assertTrue(f.socket.commands().isEmpty())
    }

    @Test fun terminalAddWithMissingStateUsesSameBoundedRepair() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(owner = "other")
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("in-flight")))
        val held = f.socket.commands().single()
        f.result(held, "applied", 2)
        advanceTimeBy(15_000); runCurrent()
        assertEquals(1, f.socket.sent.count { it.kind == "sync" })
        assertFalse(f.channel.queueTrack(PlaybackTrackReference("different")))
        f.snapshot(owner = "other", revision = 1)
        advanceTimeBy(5_000); runCurrent()
        assertFalse(f.socket.isOpen)
        assertEquals(listOf(held), f.socket.commands())
    }

    @Test fun queueCapacityNeedsResultAndItsRevisionThenAcceptsFreshChoice() = runTest {
        val f = Fixture(this)
        f.connect(); f.snapshot(owner = null)
        repeat(64) { assertTrue(f.channel.queueTrack(PlaybackTrackReference("choice-$it"))) }
        val commands = f.socket.commands()
        val held = commands.first()
        f.result(held, "accepted", 1)
        f.result(held, "applied", 2)
        for (next in listOf(false, true)) for (id in listOf("saved", "not-saved")) {
            assertFalse(f.channel.queueTrack(PlaybackTrackReference(id), next = next))
        }
        val row = rows.first().copy(id = "choice-0", key = 3, order = 3)
        f.delta(2, AccountDelta(queue = AccountQueueEdit("replace", rows = rows + row)), held)
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("after"), next = true))
        assertEquals(2L, f.socket.commands().last().basis.revision)
        assertEquals(commands, f.socket.commands().dropLast(1))
    }

    @Test fun queueRemainsPrivateDuringRetainedLocalVisit() = runTest {
        val saved = rows.first().copy(id = "saved")
        var mediaChecks = 0
        val f = Fixture(this, localRows = { ref, _ ->
            if (ref?.id == saved.id) LocalPlaybackRows(listOf(saved)) else null
        }, checkAudio = { track, allowed -> mediaChecks++; track.id == saved.id && allowed() })
        f.connect(); f.snapshot()
        // Online ignores the local index for admission; zero media checks for either push.
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("saved")))
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("not-saved"), next = true))
        val firstSocket = f.socket
        val lost = firstSocket.commands()
        f.result(lost.first(), "accepted", 1)
        f.disconnect()
        assertTrue(f.view.offline)
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("saved")))
        assertFalse(f.channel.queueTrack(PlaybackTrackReference("not-saved"), next = true))
        val visit = f.view.snapshot?.state?.occurrence
        val applied = saved.copy(key = 3, order = 3)
        f.connect(); f.snapshot(AccountState(rows + applied, first, "off", false), owner = "other", generation = 2,
            revision = 2, connection = "socket-2")
        assertTrue(f.view.isolatedOutput)
        assertFalse(f.view.offline)
        assertEquals(PlaybackConnectionState.READY, f.view.connection)
        assertEquals(visit, f.view.snapshot?.state?.occurrence)
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("saved"), next = true))
        assertFalse(f.channel.queueTrack(PlaybackTrackReference("not-saved")))
        assertEquals(0, mediaChecks) // Existing visit can be edited; resolving is not opening/verifying bytes.
        assertTrue(f.socket.commands().isEmpty())
        assertEquals(lost, firstSocket.commands()) // No replay of either potentially admitted add.
        assertTrue(f.channel.playTrack(PlaybackTrackReference("not-saved")))
        assertFalse(f.view.isolatedOutput)
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("not-saved")))
        assertEquals(listOf("play", "add"), f.socket.commands().map { it.action.kind })
    }

    @Test fun followerHandoffAndReconnectDoNotReplayAcceptedAdd() = runTest {
        val f = Fixture(this, localRows = { _, _ -> null })
        val ref = PlaybackTrackReference("recording")
        val context = PlaybackContext("album", "album-id", "Album", revision = 91)
        f.connect() // Transport upgraded, but shared admission is not ready yet.
        assertFalse(f.channel.queueTrack(ref, context))
        assertTrue(f.socket.commands().isEmpty())
        f.snapshot(owner = "other")
        assertTrue(f.channel.queueTrack(ref, context, next = true))
        val oldSocket = f.socket
        val held = oldSocket.commands().single()
        assertEquals("next", held.action.string("placement"))
        val choice = held.action.getValue("selection").jsonObject
        assertEquals(encode(ref), choice["track"])
        assertEquals(encode(context.copy(revision = null)), choice["context"])
        f.result(held, "accepted", 1)
        f.snapshot(owner = null, generation = 2)
        assertTrue(f.view.queue.any { it.id == ref.id && !isPublishedQueueKey(it.key) })
        assertEquals(listOf(held), oldSocket.commands())
        f.disconnect()
        f.connect()
        assertFalse(f.channel.queueTrack(ref, context))
        val row = rows.first().copy(id = ref.id, key = 3, order = 3, playbackContext = context)
        f.snapshot(AccountState(rows + row, first, "off", false), owner = "other", generation = 3,
            revision = 2, connection = "socket-2")
        assertFalse(f.view.isolatedOutput)
        assertEquals(1, f.view.queue.count { it.id == ref.id })
        assertTrue(f.socket.commands().isEmpty())
        assertTrue(f.channel.queueTrack(PlaybackTrackReference("new-choice")))
        val fresh = f.socket.commands().single()
        assertNotEquals(held.id, fresh.id)
        assertEquals(2L, fresh.basis.revision)
        assertEquals(3L, fresh.basis.generation)
        assertEquals(listOf(held), oldSocket.commands())
    }

    private companion object {
        const val WALL = 1_700_000_000_000L
        val rows = (1L..2L).map { PlaybackTrack("duplicate", "Same", emptyList(), "", "", 48.0, it, it, "low") }
        val first = AccountCursor(1, "first", 0, true)
        inline fun <reified T> encode(value: T) = playbackJson.encodeToJsonElement(value)
        fun commandWire(value: AccountCommand) = JsonObject(encode(value).jsonObject + fields("type" to "command"))
    }
}
