package dev.spofify.mobile.core.playback

import dev.spofify.mobile.core.cache.MusicRecording
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AccountPlayStartTest {
    @Test fun exactLocalManualRowMakesSoundBeforeEchoAndEofWaitsForCanonicalTraversal() = runTest {
        val f = Rig(this)
        assertTrue(f.channel.playTrack(PlaybackTrackReference("song", "selected"), playlist))
        runCurrent()
        val trial = f.audio.starts.single()
        assertEquals("selected", trial.row.entryId)
        assertTrue(trial.localOnly)
        assertTrue(f.audio.facts().isPlaying)
        assertEquals(1L, f.view.snapshot?.stateVersion)
        assertNull(f.channel.confirmedAudioEvent(trial.binding))
        assertNull(f.channel.liveLocalDecodedDurationSeconds())
        assertTrue(f.reports.isEmpty())
        assertEquals(0, f.audio.arms)

        f.hint(f.command.id)
        f.audio.eof()
        runCurrent()
        assertEquals(1, f.audio.starts.size)
        assertTrue(f.reports.isEmpty())

        f.echo(f.command, listOf(duplicate, selected, tail), selected)
        assertEquals(listOf("other", "selected", "tail"), f.view.queue.map { it.entryId })
        assertEquals(listOf("selected", "tail"), f.audio.starts.map { it.row.entryId })
        assertEquals(1, f.reports.count { "advance" in it })
        val from = f.reports.first { "advance" in it }.getValue("advance").jsonObject
        assertEquals("go-visit", from.string("fromOccurrence"))
        assertEquals(11L, from.long("fromKey"))
        assertEquals(tail.key, from.long("toKey"))
    }

    @Test fun ownerVerifiedHintStartsWithoutLocalIndexAndAdoptsAnInFlightNativeOperation() = runTest {
        val f = Rig(this, local = false)
        val gate = CompletableDeferred<Unit>()
        f.audio.gate = gate
        val cmd = f.remoteCommand()
        f.hint(cmd.id)
        val trial = f.audio.starts.single()
        assertEquals("song", trial.row.id)
        assertFalse(trial.localOnly)
        assertTrue(f.audio.facts().isPlaying)
        assertTrue(f.view.queue.isEmpty())
        assertTrue(f.reports.isEmpty())
        assertEquals(0, f.audio.arms)
        f.audio.latest = f.audio.latest.copy(elapsed = 0.75)
        f.echo(cmd, listOf(duplicate, selected, tail), selected)
        assertEquals(1, f.view.snapshot!!.state.position)
        assertEquals(selected, f.view.current)
        assertEquals(1, f.audio.starts.size)
        assertEquals(0, f.audio.pauses)
        assertEquals("go-visit", f.channel.confirmedAudioEvent(trial.binding))
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, f.audio.starts.size)
        assertEquals(0.75, f.view.snapshot!!.state.elapsed, 0.0)
        assertEquals(42.0, f.channel.liveLocalDecodedDurationSeconds()!!, 0.0)
        assertEquals("go-visit", f.reports.last().getValue("observation").jsonObject.string("occurrence"))
        assertEquals(1, f.audio.arms)
        assertTrue(trial.authorized())
    }

    @Test fun adoptedCacheTrialExposesOnlyItsConfirmedRecordingAndDecoderClock() = runTest {
        val f = Rig(this)
        assertTrue(f.channel.playTrack(PlaybackTrackReference("song", "selected"), playlist))
        runCurrent()
        val trial = f.audio.starts.single()
        val recording = MusicRecording("a".repeat(64), "cached")
        f.audio.latest = f.audio.latest.copy(elapsed = 0.75, localRecording = recording)
        assertNull(f.view.localRecording)
        assertNull(f.channel.liveLocalDurationFor(recording))

        f.echo(f.command, listOf(duplicate, selected, tail), selected)
        assertEquals(1, f.audio.starts.size)
        assertNotEquals("go-visit", trial.binding.eventId)
        assertEquals(recording, f.view.localRecording)
        assertEquals(0.75, f.view.localDecodedElapsedSeconds!!, 0.0)
        assertEquals(42.0, f.channel.liveLocalDurationFor(recording)!!, 0.0)
        assertNull(f.channel.liveLocalDurationFor(recording.copy(instance = "replacement")))

        f.audio.latest = f.audio.latest.copy(isBuffering = true)
        assertNull(f.channel.liveLocalDurationFor(recording))
    }

    @Test fun timeoutRejectionCancelDemotionAndDetachRevokeTrialBeforeALateEcho() = runTest {
        for (cause in listOf("timeout", "stale", "cancel", "demotion", "detach", "supersede", "grant")) {
            val f = Rig(this)
            assertTrue(f.channel.playTrack(PlaybackTrackReference("song")))
            runCurrent()
            val cmd = f.command
            val trial = f.audio.starts.single()
            assertTrue("$cause initial audio", f.audio.facts().isPlaying)
            when (cause) {
                "timeout" -> { advanceTimeBy(3_250); runCurrent() }
                "stale" -> f.receive(fields("type" to "result", "id" to cmd.id, "status" to "stale", "revision" to 1L))
                "cancel" -> {
                    f.receive(fields("type" to "playStartCancel", "generation" to 0L, "commandId" to cmd.id))
                    f.receive(fields("type" to "playStartCancel", "generation" to 1L, "commandId" to "old"))
                    assertTrue(trial.authorized())
                    f.receive(fields("type" to "playStartCancel", "generation" to 1L, "commandId" to cmd.id))
                }
                "demotion" -> f.receive(fields("type" to "ownership", "owner" to f.encode(AccountOwner(2, "other")),
                    "devices" to JsonArray(emptyList())))
                "detach" -> { f.socket.close(); runCurrent() }
                "supersede" -> { assertTrue(f.channel.playTrack(PlaybackTrackReference("tail"))); runCurrent() }
                "grant" -> { f.granted = false; advanceTimeBy(250); runCurrent() }
            }
            assertFalse("$cause sound", f.audio.facts().isPlaying)
            assertFalse("$cause guard", trial.authorized())
            assertTrue("$cause reports", f.reports.isEmpty())
            if (cause in listOf("timeout", "stale", "cancel")) {
                f.hint(cmd.id)
                assertEquals("$cause ignores late hint", 1, f.audio.starts.size)
                f.echo(cmd, listOf(bare))
                assertEquals("$cause uses ordinary canonical execution", 2, f.audio.starts.size)
                assertFalse(f.audio.starts.last().localOnly)
            }
            f.channel.close()
        }
    }

    @Test fun staleManualContextAndWrongOccurrenceCannotAdoptGuess() = runTest {
        val f = Rig(this)
        assertTrue(f.channel.playTrack(PlaybackTrackReference("song", "selected"), playlist))
        runCurrent()
        val wrongRow = duplicate.copy(key = selected.key)
        f.echo(f.command, listOf(wrongRow, tail))
        assertEquals(listOf("selected", "other"), f.audio.starts.map { it.row.entryId })
        assertFalse(f.audio.starts.first().authorized())

        val stale = Rig(this)
        assertTrue(stale.channel.playTrack(PlaybackTrackReference("song", "selected"), playlist))
        runCurrent()
        stale.currentDetail = false
        advanceTimeBy(250); runCurrent()
        assertFalse(stale.audio.facts().isPlaying)
        assertTrue(stale.reports.isEmpty())
    }

    @Test fun aHintCannotEraseTheOutgoingNativeEofLatch() = runTest {
        val f = Rig(this, initial = outgoing)
        f.audio.eof(signal = false)
        f.hint(f.remoteCommand().id)
        assertEquals(listOf("outgoing", "tail"), f.audio.starts.map { it.row.id })
        val advance = f.reports.single { "advance" in it }.getValue("advance").jsonObject
        assertEquals("outgoing-visit", advance.string("fromOccurrence"))
        assertEquals(tail.key, advance.long("toKey"))
    }

    @Test fun adoptedLocalAttemptThatLosesItsPinRunsCanonicalPlayOnce() = runTest {
        val f = Rig(this)
        val gate = CompletableDeferred<Unit>()
        f.audio.gate = gate
        f.audio.localResult = AudioResult.REJECTED
        assertTrue(f.channel.playTrack(PlaybackTrackReference("song")))
        runCurrent()
        val local = f.audio.starts.single()
        assertTrue(local.localOnly)
        f.echo(f.command, listOf(bare))
        assertEquals(1, f.audio.starts.size)
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(true, false), f.audio.starts.map { it.localOnly })
        assertFalse(local.authorized())
        assertTrue(f.view.isPlaying)
        assertEquals("go-visit", f.reports.last().getValue("observation").jsonObject.string("occurrence"))
    }

    @Test fun withdrawnRemoteHintRestoresTheStillOwnedCanonicalVisit() = runTest {
        val f = Rig(this, initial = outgoing)
        val remote = f.remoteCommand()
        f.hint(remote.id)
        val trial = f.audio.starts.last()
        assertEquals(listOf("outgoing", "song"), f.audio.starts.map { it.row.id })
        f.receive(fields("type" to "playStartCancel", "generation" to 1L, "commandId" to remote.id))
        assertFalse(trial.authorized())
        assertTrue(f.audio.facts().isPlaying)
        assertEquals(listOf("outgoing", "song", "outgoing"), f.audio.starts.map { it.row.id })
        assertEquals("outgoing-visit", f.channel.confirmedAudioEvent(f.audio.starts.last().binding))
    }

    @Test fun authoritativeDemotionDoesNotReopenOutgoingAudio() = runTest {
        val f = Rig(this, initial = outgoing)
        f.hint(f.remoteCommand().id)
        val trial = f.audio.starts.last()
        f.receive(fields("type" to "ownership", "owner" to f.encode(AccountOwner(2, "other")), "devices" to JsonArray(emptyList())))
        assertFalse(trial.authorized())
        assertFalse(f.audio.facts().isPlaying)
        assertEquals(listOf("outgoing", "song"), f.audio.starts.map { it.row.id })
    }

    @Test fun pauseSilencesTrialAndAddressesTheCommittedPlayWithoutRestartingIt() = runTest {
        val f = Rig(this)
        assertTrue(f.channel.playTrack(PlaybackTrackReference("song")))
        runCurrent()
        val play = f.command
        assertTrue(f.channel.pause())
        assertFalse(f.audio.facts().isPlaying)
        assertEquals(play.id, f.command.id) // No Pause against the outgoing visit.
        f.echo(play, listOf(bare))
        val pause = f.command
        assertEquals("pause", pause.action.kind)
        assertEquals(AccountBasis("room", 1, 2, "go-visit", bare.key), pause.basis)
        assertEquals(1, f.audio.starts.size)
        assertFalse(f.audio.facts().isPlaying)
        assertFalse(f.view.wantsPause)
    }

    @Test fun noLocalAttemptForFollowerUnverifiedAudioOrImplicitSelection() = runTest {
        val ref = PlaybackTrackReference("song")
        val follower = Rig(this, owner = false)
        assertTrue(follower.channel.playTrack(ref))
        runCurrent()
        follower.hint(follower.command.id)
        follower.echo(follower.command, listOf(bare))
        assertTrue(follower.audio.starts.isEmpty())

        val missing = Rig(this, fileAvailable = false)
        assertTrue(missing.channel.playTrack(ref))
        runCurrent()
        assertTrue(missing.audio.starts.isEmpty())
        missing.hint(missing.command.id) // Only the owner-bound server verification may take the online path.
        assertFalse(missing.audio.starts.single().localOnly)

        val implicit = Rig(this)
        assertTrue(implicit.channel.playTrack(ref, playlist)) // No exact entry, even though its audio is local.
        runCurrent()
        assertTrue(implicit.audio.starts.isEmpty())
    }

    private class Rig(private val test: TestScope, owner: Boolean = true, local: Boolean = true, fileAvailable: Boolean = true,
        initial: AccountState = AccountState.Empty) {
        val socket = Socket()
        val audio = Audio()
        var currentDetail = true
        var granted = true
        private val clock = object : PlaybackClock {
            override fun monotonicMs() = test.testScheduler.currentTime
            override fun wallTimeMs() = 50_000 + monotonicMs()
        }
        val channel = AccountChannel(PlaybackTransport { _, _, _ -> socket }, audio, test.backgroundScope, clock,
            library = object : LocalPlaybackLibrary {
                override fun resolve(track: PlaybackTrackReference?, context: PlaybackContext?): LocalPlaybackRows? {
                    if (!local) return null
                    val row = when (context) {
                        null -> if (track?.id == "song") bare else null
                        playlist -> listOf(selected, duplicate).firstOrNull { it.entryId == track?.entryId }?.takeIf { currentDetail }
                        else -> null
                    }
                    return row?.let { LocalPlaybackRows(listOf(it)) }
                }
                override suspend fun hasAudio(track: PlaybackTrack, isAuthorized: () -> Boolean) = fileAvailable && isAuthorized()
            }, isStartGrantCurrent = { granted })
        val view get() = channel.state.value
        val reports get() = socket.sent.filter { it.kind == "report" }
        val command get() = playbackJson.decodeFromJsonElement<AccountCommand>(socket.sent.last { it.kind == "command" })
        init {
            channel.connect("Phone", "android")
            test.runCurrent()
            receive(fields("type" to "snapshot", "sessionId" to "room", "connectionId" to "socket", "revision" to 1L,
                "owner" to encode(AccountOwner(1, if (owner) "android" else "other")),
                "devices" to encode(listOf(AccountDevice("android", "Phone", true), AccountDevice("other", "Other", true))),
                "player" to encode(initial), "serverTimeMs" to clock.wallTimeMs()))
        }
        fun remoteCommand() = AccountCommand("other:1", clock.wallTimeMs(), AccountBasis("room", 1, 1), fields(
            "type" to "play", "selection" to fields("kind" to "track", "track" to encode(PlaybackTrackReference("song", "selected")),
                "context" to encode(playlist))))
        fun hint(id: String) = receive(fields("type" to "playStart", "generation" to 1L, "revision" to 1L,
            "commandId" to id, "trackId" to "song"))
        fun echo(command: AccountCommand, rows: List<PlaybackTrack>, current: PlaybackTrack = rows.first()) =
            receive(fields("type" to "state", "generation" to 1L, "revision" to 2L, "command" to encode(command),
                "delta" to encode(AccountDelta(AccountQueueEdit("replace", rows,
                    collectionFirst = if (current.playbackContext == null) 0 else rows.first().key),
                    AccountCursor(current.key, "go-visit", 0, true), shuffle = false))))
        fun receive(frame: JsonObject) { check(socket.frames.trySend(frame.toString()).isSuccess); test.runCurrent() }
        inline fun <reified T> encode(value: T) = playbackJson.encodeToJsonElement(value)
    }

    private class Socket : PlaybackConnection {
        val frames = Channel<String>(Channel.UNLIMITED)
        override val messages = frames.receiveAsFlow()
        override var isOpen = true
        val sent = mutableListOf<JsonObject>()
        override fun send(text: String): Boolean { sent += playbackJson.parseToJsonElement(text).jsonObject; return isOpen }
        override fun close() { isOpen = false; frames.close() }
    }

    private class Audio : AudioExecutor {
        data class Start(val binding: AudioBinding, val row: PlaybackTrack, val localOnly: Boolean, val authorized: () -> Boolean)
        override val observations = MutableSharedFlow<AudioObservation>(extraBufferCapacity = 8)
        override val supportsLocalStart = true
        val starts = mutableListOf<Start>()
        var gate: CompletableDeferred<Unit>? = null
        var localResult = AudioResult.OK
        var latest = AudioFacts()
        var arms = 0
        var pauses = 0
        override fun facts() = latest
        override fun pause() { pauses++; latest = latest.copy(isPlaying = false) }
        override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double) = error("Unfenced prepare")
        override suspend fun executeLocal(binding: AudioBinding, track: PlaybackTrack, isAuthorized: () -> Boolean,
            onlineCacheAllowed: () -> Boolean): AudioResult {
            assertTrue(onlineCacheAllowed())
            val result = start(binding, track, true, true, isAuthorized)
            return if (result == AudioResult.OK) localResult else result
        }
        override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double,
            desiredPlaying: Boolean, isAuthorized: () -> Boolean) = start(binding, requireNotNull(track), false, desiredPlaying, isAuthorized)
        private suspend fun start(binding: AudioBinding, row: PlaybackTrack, localOnly: Boolean, play: Boolean,
            authorized: () -> Boolean): AudioResult {
            if (!authorized()) return AudioResult.REJECTED
            starts += Start(binding, row, localOnly, authorized)
            latest = AudioFacts(binding, duration = 42.0, isPlaying = play)
            gate?.await()
            return if (authorized()) AudioResult.OK else AudioResult.REJECTED
        }
        override fun armCrossfade(binding: AudioBinding, successor: () -> PlaybackTrack?) { arms++ }
        fun eof(signal: Boolean = true) {
            latest = latest.copy(isPlaying = false, ended = true, elapsed = 42.0)
            if (signal) check(observations.tryEmit(AudioObservation(requireNotNull(latest.binding), latest)))
        }
    }

    private companion object {
        val playlist = PlaybackContext("playlist", "manual", "Playlist")
        val bare = PlaybackTrack("song", "Song", emptyList(), "", "", 42.0, 11, 11, "low")
        val selected = bare.copy(entryId = "selected", playbackContext = playlist)
        val duplicate = selected.copy(key = 10, order = 10, entryId = "other")
        val tail = selected.copy(id = "tail", key = 13, order = 13, entryId = "tail")
        val outgoing = AccountState(listOf(bare.copy(id = "outgoing", key = 1), tail),
            AccountCursor(1, "outgoing-visit", 0, true), "off", false)
    }
}
