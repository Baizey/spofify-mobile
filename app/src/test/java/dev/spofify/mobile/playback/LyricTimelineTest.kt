package dev.spofify.mobile.playback

import dev.spofify.mobile.core.cache.MusicRecording
import dev.spofify.mobile.core.content.LyricLine
import dev.spofify.mobile.core.content.LyricsState
import dev.spofify.mobile.core.content.TrackContentFailure
import dev.spofify.mobile.core.content.TrackLyrics
import dev.spofify.mobile.core.content.TrackWaveform
import dev.spofify.mobile.core.content.WaveformState
import dev.spofify.mobile.core.playback.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LyricTimelineTest {
    private val first = PlaybackTrack("track", "Night Drive", emptyList(), "", "", 42.0, 1, 1, "low")
    private val second = first.copy(key = 2, order = 2)
    private val lyrics = TrackLyrics("track", LyricsState.TIMED, "recording", "source",
        lines = listOf(LyricLine(1250, "first"), LyricLine(1250, "second"), LyricLine(2300, ""), LyricLine(42000, "end")))

    @Test fun timingUsesOnlyRealStartsAndAReportedDuration() {
        val player = playback()
        val visit = requireNotNull(player.lyricVisit())
        val content = TrackContentState("track", visit.binding, lyrics = lyrics, lyricsRead = 7)
        fun seek(index: Int, p: PlayerPresentation = player): Double? =
            LyricSeek(visit, "track", 7, lyrics, index).secondsIfCurrent(p, content)

        val local = playback(local = true, decoded = 1.5)
        val localVisit = requireNotNull(local.lyricVisit())
        val localContent = content.copy(binding = localVisit.binding)
        val localTarget = LyricSeek(localVisit, "track", 7, lyrics, 0)
        fun localSeek(p: PlayerPresentation = local): Double? = localTarget.secondsIfCurrent(p, localContent)
        assertEquals(1.25, seek(1))
        assertNull(seek(2)) // Clearing marker.
        assertNull(seek(3)) // Exact-duration marker never seeks to EOF.
        assertNull(seek(0, playback(reported = false)))
        assertNull(seek(0, playback(duration = 0.0)))
        assertEquals(1.25, seek(0, playback(duration = 41.0))) // Valid prefix survives an out-of-range final row.
        assertNull(seek(3, playback(duration = 41.0)))
        assertEquals(1.25, seek(0, playback(duration = 1.2504))) // Still strictly before the fractional endpoint.
        assertNull(seek(0, playback(duration = 1.25)))
        assertEquals(visit.context.occurrence, localVisit.context.occurrence)
        assertNotEquals(visit.binding, localVisit.binding)
        assertNull(seek(0, local))
        assertNull(localTarget.secondsIfCurrent(local, content)) // Old output's content, even with a current target.
        assertNull(localSeek(playback(local = true, decoded = 1.25)))
        assertEquals(1.25, localSeek())
        assertNull(localSeek(playback(duration = 1.25, local = true, decoded = 60.0)))
        assertNull(localSeek(playback(local = true))) // No current decoder proof; no catalog fallback on owner.
        assertNull(seek(0, playback(loading = true)))
        assertNull(seek(0, player.copy(view = player.view.copy(isolatedOutput = true))))
        assertNull(seek(0, player.copy(view = player.view.copy(transferPending = true))))
        assertNull(seek(0, player.copy(view = player.view.copy(offline = true, localOutput = true))))
        assertFalse(lyrics.copy(state = LyricsState.PLAIN).hasTimeline(42000))
        assertFalse(lyrics.copy(lines = lyrics.lines.reversed()).hasTimeline(42000))
        assertFalse(lyrics.copy(lines = listOf(LyricLine(-1, "invalid"))).hasTimeline(42000))
        assertEquals(1, lyrics.currentLineIndex(1250, 42000)) // Last equal timestamp wins.
        assertNull(lyrics.currentLineIndex(1249, 42000))
    }

    @Test fun fencesCurrentOccurrenceConnectionAndExactSourcePublication() {
        val player = playback()
        val visit = requireNotNull(player.lyricVisit())
        val content = TrackContentState("track", visit.binding, lyrics = lyrics, lyricsRead = 7)
        val seek = LyricSeek(visit, "track", 7, lyrics, 0)
        assertEquals(1.25, seek.secondsIfCurrent(player, content))
        assertNull(seek.secondsIfCurrent(playback(second, "visit-2"), content))
        assertNull(seek.secondsIfCurrent(playback(second), content)) // Same track ID (even if occurrence label were reused).
        assertNull(seek.secondsIfCurrent(playback(occurrence = "visit-2"), content))
        assertNull(seek.secondsIfCurrent(player.copy(view = player.view.copy(established = 2)), content))
        assertNull(seek.secondsIfCurrent(player.copy(view = player.view.copy(connectionId = "new")), content))
        assertNull(seek.secondsIfCurrent(player, content.copy(binding = "other")))
        assertNull(seek.secondsIfCurrent(player, content.copy(lyrics = lyrics.copy(sourceGeneration = "new"))))
        assertNull(seek.secondsIfCurrent(player, content.copy(lyrics = lyrics.copy(recordingVersion = "new"))))
        assertNull(seek.secondsIfCurrent(player, content.copy(loadingLyrics = true)))
        assertNull(seek.secondsIfCurrent(player, content.copy(lyricsRead = 8)))
        assertNull(seek.secondsIfCurrent(player, null))
    }

    @Test fun plainFallbackRequiresASettledCurrentResultAndNeverInspectsEnergy() {
        val player = playback(reported = false)
        val wave = TrackWaveform(first.id, WaveformState.READY, "wave", "product", "energy-u8-v1",
            durationSeconds = 42.0, bins = List(2048) { 0 })
        val blank = TrackContentState(first.id)
        val preferred = SeekbarStyle.CAPSULE_BARS
        fun style(content: TrackContentState) = player.seekFrame(content).style(preferred)
        for (state in WaveformState.entries) {
            val content = blank.copy(waveform = if (state == WaveformState.READY) wave else wave.copy(state = state, bins = emptyList()))
            val pendingOrReady = state in setOf(WaveformState.READY, WaveformState.QUEUED, WaveformState.RUNNING)
            assertEquals(state.name, if (pendingOrReady) preferred else SeekbarStyle.PLAIN, style(content))
            assertEquals(preferred, style(content.copy(loadingWaveform = true)))
            assertEquals(SeekbarStyle.PLAIN, player.seekFrame(content).style(SeekbarStyle.PLAIN))
        }
        val ready = blank.copy(waveform = wave)
        assertSame(wave, player.seekFrame(ready).waveform)
        assertEquals(preferred, style(blank))
        assertEquals(preferred, style(blank.copy(waveformFailure = TrackContentFailure.UNAVAILABLE)))
        assertEquals(preferred, style(blank.copy(waveformFailure = TrackContentFailure.INVALID_RESPONSE)))
        assertEquals(SeekbarStyle.PLAIN, style(blank.copy(waveformFailure = TrackContentFailure.NOT_FOUND)))
        assertEquals(preferred, style(ready.copy(waveform = wave.copy(bins = emptyList()))))
        assertEquals(preferred, style(ready.copy(waveform = wave.copy(durationSeconds = null))))
        assertEquals(preferred, playback(duration = 0.0, reported = false).seekFrame(ready).style(preferred))
        assertEquals(preferred, style(ready.copy(waveform = wave.copy(durationSeconds = 42.25))))
        assertEquals(SeekbarStyle.PLAIN, style(ready.copy(waveform = wave.copy(durationSeconds = 42.251))))
        assertEquals(preferred, style(ready.copy(waveform = wave.copy(trackId = "other", state = WaveformState.MISSING))))
    }

    @Test fun localStreamUsesItsDecoderForWaveformValidationNotRoundedCatalogMetadata() {
        val product = TrackWaveform(first.id, WaveformState.READY, "wave", "product", "energy-u8-v1",
            durationSeconds = 42.5, bins = List(2048) { 0 })
        val content = TrackContentState(first.id, waveform = product)
        val stream = playback(local = true, decoded = 42.5, reported = false)
        assertEquals(42.0, stream.duration, 0.0)
        val matching = stream.seekFrame(content)
        assertSame(product, matching.waveform)
        assertFalse(matching.waveformUnavailable)
        assertEquals(SeekSource.Waveform(null), matching.source)
        assertTrue(stream.seekFrame(content.copy(waveform = product.copy(durationSeconds = 42.0))).waveformUnavailable)
        val unknown = stream.copy(view = stream.view.copy(localDecodedDurationSeconds = null))
        assertFalse(unknown.seekFrame(content).waveformUnavailable)
        val held = unknown.copy(view = unknown.view.copy(localDisplay = LocalMediaDisplay(null, 42.5, 1.0)))
        assertSame(product, held.seekFrame(content).waveform)
    }

    @Test fun downloadedNeighbourCanPaintDuringTheSkipButCannotSupplyThePlaybackClock() {
        val track = first.copy(duration = 120.0)
        val connected = playback(track, local = true, duration = 120.0)
        val preparing = connected.copy(view = connected.view.copy(offline = true, preparingDownload = true))
        val wave = TrackWaveform(track.id, WaveformState.READY, "wave", "product", "energy-u8-v1",
            durationSeconds = 120.0, bins = listOf(53, 210, 108))
        val empty = TrackContentState(track.id)
        val frame = preparing.seekFrame(empty, wave)
        assertSame(wave, frame.waveform)
        assertEquals(SeekSource.Ordinary, frame.source)
        assertFalse(frame.downloading)
        assertNull(preparing.seekFrame(empty, wave.copy(trackId = "other")).waveform)
        assertNull(preparing.seekFrame(empty, wave.copy(durationSeconds = 200.0)).waveform)
        val noDuration = playback(duration = 0.0, local = true, reported = false)
        val unmeasured = noDuration.copy(view = noDuration.view.copy(offline = true, preparingDownload = true)).seekFrame(empty, wave)
        assertSame(wave, unmeasured.waveform)
        assertEquals(0.0, unmeasured.duration, 0.0)
        assertNull(connected.seekFrame(empty, wave).waveform)
        assertNull(preparing.copy(view = preparing.view.copy(preparingDownload = false)).seekFrame(empty, wave).waveform)

        val recording = MusicRecording("sha", "instance")
        val prepared = preparing.copy(view = preparing.view.copy(preparingDownload = false, localRecording = recording,
            localDecodedDurationSeconds = 120.0, localDecodedElapsedSeconds = 2.0))
        val installed = empty.copy(recording = recording)
        val ready = prepared.seekFrame(installed, wave)
        assertSame(wave, ready.waveform)
        val absent = installed.copy(retainedWaveformAbsent = true)
        assertTrue(prepared.seekFrame(absent).waveformUnavailable)
        assertFalse(prepared.seekFrame(installed).waveformUnavailable)
        assertFalse(prepared.seekFrame(absent.copy(loadingWaveform = true)).waveformUnavailable)
        assertFalse(prepared.seekFrame(absent.copy(recording = recording.copy(instance = "old"))).waveformUnavailable)
        assertFalse(prepared.seekFrame(absent, wave).waveformUnavailable)
        assertTrue(prepared.seekFrame(installed.copy(waveform = wave.copy(durationSeconds = 200.0))).waveformUnavailable)
        assertEquals(SeekSource.Waveform(recording), ready.source)
        assertEquals(2.0, ready.elapsed, 0.0)
        assertNull(prepared.seekFrame(installed.copy(recording = recording.copy(instance = "replaced")), wave).waveform)
    }

    @Test fun onlyNearbyDownloadsAreReadIncludingWrapAndDuplicateRows() {
        val tracks = listOf("a", "b", "c", "d").map { first.copy(id = it) }
        val q = PlaybackQueueState(queue = tracks, position = 0)
        assertEquals(listOf("a", "b"), q.nearbyTrackIds())
        assertEquals(listOf("b", "c", "d"), q.copy(position = 2).nearbyTrackIds())
        assertEquals(listOf("d", "a", "b"), q.copy(repeat = "all").nearbyTrackIds())
        assertEquals(listOf("c", "d", "a"), q.copy(position = 3, repeat = "all").nearbyTrackIds())
        assertEquals(listOf("track"), q.copy(queue = listOf(first, second), repeat = "all").nearbyTrackIds())
        assertTrue(PlaybackQueueState().nearbyTrackIds().isEmpty())
    }

    @Test fun retainedPresentationDuringSeekKeepsTheWaveformLyricsAndArtButCannotSeek() {
        val saved = MusicRecording("sha", "saved")
        val start = playback(local = true)
        val wave = TrackWaveform("track", WaveformState.READY, "wave", "product", "energy-u8-v1", durationSeconds = 42.0, bins = List(2048) { 0 })
        val visit = requireNotNull(start.lyricVisit())
        val content = TrackContentState("track", visit.binding, wave, lyrics, lyricsRead = 7, recording = saved)
        val pending = start.copy(view = start.view.copy(playback = start.view.playback?.copy(hasReportedPlayback = false),
            localDisplay = LocalMediaDisplay(saved, 42.0, 1.5)))
        assertSame(wave, pending.seekFrame(content).waveform)
        assertEquals(1500L, pending.savedLyricClock(saved)?.elapsedMs)
        assertEquals(saved, pending.playingCover.recording)
        assertFalse(pending.allowsLiveTrackContent)
        assertNull(LyricSeek(visit, "track", 7, lyrics, 0).secondsIfCurrent(pending, content))
        val stream = pending.copy(view = pending.view.copy(localDisplay = LocalMediaDisplay(null, 42.0, 1.5)))
        assertTrue(stream.allowsLiveTrackContent)
        assertNull(stream.seekFrame(content).waveform)
        assertNull(stream.playingCover.recording)
    }

    @Test fun savedPresentationUsesUnclampedDecoderGeometryAndClockButSharedSeekCapsAtCatalogue() {
        val recording = MusicRecording("sha", "pinned")
        val shared = playback(duration = 1.5, local = true, decoded = 3.0).let {
            it.copy(view = it.view.copy(localRecording = recording, localDecodedElapsedSeconds = 2.4))
        }
        val wave = TrackWaveform("track", WaveformState.READY, "wave", "product", "energy-u8-v1", durationSeconds = 3.0, bins = List(2048) { 0 })
        val content = TrackContentState("track", requireNotNull(shared.lyricVisit()).binding, waveform = wave, recording = recording)
        val frame = shared.seekFrame(content)
        assertEquals(1.5, shared.elapsed, 0.0) // Account playback remains catalog-clamped.
        assertEquals(3.0, frame.duration, 0.0)
        assertEquals(2.4, frame.elapsed, 0.0)
        assertEquals(3f, frame.axisEnd, 0f)
        assertEquals(1.5f, frame.previewAt(2.7f), 0f)
        assertSame(wave, frame.waveform)
        assertEquals(2400L, shared.savedLyricClock(recording)?.elapsedMs)
        assertEquals(3000L, shared.savedLyricClock(recording)?.throughMs)
        assertEquals(1500L, shared.lyricClock()?.throughMs) // The existing shared lyric seek cap remains.
        val isolated = shared.copy(view = shared.view.copy(isolatedOutput = true))
        assertEquals(2.7f, isolated.seekFrame(content).previewAt(2.7f), 0f)
        assertEquals(2400L, isolated.savedLyricClock(recording)?.elapsedMs)
        assertNull(isolated.lyricVisit())
        val old = recording.copy(instance = "duplicate-storage-entry")
        assertNull(shared.seekFrame(content.copy(recording = old)).waveform)
        assertNull(shared.savedLyricClock(old))
        assertNull(shared.copy(view = shared.view.copy(localDecodedElapsedSeconds = null)).seekFrame(content).waveform)
        assertNull(shared.seekFrame(content.copy(waveform = wave.copy(durationSeconds = 4.0))).waveform)
        assertNull(shared.seekFrame(content.copy(recording = null)).waveform) // A stale live DTO is not the installed blob.

        val short = shared.copy(view = shared.view.copy(localDecodedDurationSeconds = 0.5, localDecodedElapsedSeconds = 0.25))
        assertEquals(0.5f, short.seekFrame(content.copy(waveform = wave.copy(durationSeconds = 0.5))).axisEnd, 0f)
        val remote = playback()
        val remoteWave = wave.copy(durationSeconds = remote.duration)
        assertSame(remoteWave, remote.seekFrame(content.copy(waveform = remoteWave, recording = null)).waveform)
        assertEquals(remote.elapsed, remote.seekFrame(content.copy(recording = null)).elapsed, 0.0)
    }

    @Test fun exactPausedSeekDispatchesOnceAndNeverStartsAudio() = runTest {
        val frames = Channel<String>(Channel.UNLIMITED)
        val commands = mutableListOf<JsonObject>()
        val socket = object : PlaybackConnection {
            override val isOpen get() = true
            override val messages = frames.receiveAsFlow()
            override fun send(text: String): Boolean {
                val message = Json.parseToJsonElement(text).jsonObject
                if (message["type"]?.jsonPrimitive?.content == "command") commands += message
                return true
            }
            override fun close() { frames.close() }
        }
        val executions = mutableListOf<Pair<Double, Boolean>>()
        var decoded = 2.0
        var nativeFacts = AudioFacts()
        var installNewBinding = true
        val audio = object : AudioExecutor {
            override val observations = emptyFlow<AudioObservation>()
            override fun facts() = nativeFacts
            override fun pause() { nativeFacts = nativeFacts.copy(isPlaying = false) }
            override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double) = error("not used")
            override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double,
                desiredPlaying: Boolean, isAuthorized: () -> Boolean): AudioResult {
                if (!isAuthorized()) return AudioResult.REJECTED
                executions += elapsed to desiredPlaying
                if (installNewBinding) nativeFacts = AudioFacts(binding, elapsed, decoded, isPlaying = desiredPlaying)
                return AudioResult.OK
            }
        }
        val channel = AccountChannel(PlaybackTransport { _, _, _ -> socket }, audio, backgroundScope)
        var accountCurrent = true
        val app = AppPlayback(channel) { accountCurrent }
        try {
            channel.connect("Phone", "phone")
            frames.trySend(accountSnapshot("socket", true)).getOrThrow()
            runCurrent()
            // Ordinary pause revokes playback authority, but leaves exactly this prepared media.
            frames.trySend("""{"type":"state","generation":1,"revision":2,
                "delta":{"cursor":{"key":1,"occurrence":"visit","positionMs":0,"desiredPlaying":false}}}""").getOrThrow()
            runCurrent()
            assertFalse(app.presentation.wantsPause)
            assertEquals(2.0, channel.liveLocalDecodedDurationSeconds())
            val visit = requireNotNull(app.presentation.lyricVisit())
            val content = TrackContentState("track", visit.binding, lyrics = lyrics, lyricsRead = 7)
            val target = LyricSeek(visit, "track", 7, lyrics, 0)
            assertFalse(app.lyricSeek(target, content.copy(lyricsRead = 8), activate = true))
            accountCurrent = false
            assertFalse(app.lyricSeek(target, content, activate = true))
            accountCurrent = true
            assertTrue(app.lyricSeek(target, content, activate = false))
            val prepared = nativeFacts
            nativeFacts = nativeFacts.copy(duration = 1.25)
            // The composited/published snapshot still shows 2s; dispatch reads the actual binding.
            assertEquals(2.0, app.presentation.view.localDecodedDurationSeconds)
            assertFalse(app.lyricSeek(target, content, activate = true))
            val waveform = TrackWaveform("track", WaveformState.READY, "wave", "product", "energy-u8-v1",
                durationSeconds = app.presentation.view.localDecodedDurationSeconds, bins = listOf(0))
            val held = app.presentation.seekFrame(content.copy(waveform = waveform)).drag(null, 1.25f)
            assertEquals(SeekSource.Waveform(null), held.source)
            assertEquals(SeekSource.Ordinary, app.presentation.seekFrame(content).source)
            val recording = MusicRecording("sha", "newly-installed")
            nativeFacts = prepared.copy(localRecording = recording)
            // Same occurrence and valid, NONNULL live lyrics, but their unversioned decoder was replaced.
            assertNull(app.presentation.view.localRecording)
            assertNotNull(content.lyrics)
            assertFalse(app.lyricSeek(target, content, activate = false))
            assertFalse(app.lyricSeek(target, content, activate = true))
            // Model a held release before recomposition, and another pointer move after a new frame.
            assertFalse(app.seek(app.presentation.gestureContext, held.seconds.toDouble(), held.source))
            val installed = app.presentation.copy(view = app.presentation.view.copy(localRecording = recording))
            val generic = installed.seekFrame(content)
            assertEquals(SeekSource.RecordedSlider(recording), generic.source)
            assertEquals(held, generic.drag(held, 1.75f))
            val heldGeneric = generic.drag(null, 1.25f)
            nativeFacts = prepared.copy(localRecording = recording.copy(instance = "replacement"))
            assertFalse(app.seek(app.presentation.gestureContext, heldGeneric.seconds.toDouble(), heldGeneric.source))
            assertFalse(app.seek(app.presentation.gestureContext, 1.25, SeekSource.Waveform(recording)))
            assertNull(target.secondsIfCurrent(installed, content))
            nativeFacts = prepared
            assertTrue(commands.isEmpty())
            assertTrue(app.lyricSeek(target, content, activate = true))
            val command = commands.single()
            assertEquals(Json.parseToJsonElement("""{"type":"seek","positionMs":1250}"""), command["action"])
            assertEquals(Json.parseToJsonElement("""{"sessionId":"room","generation":1,"revision":2,"occurrence":"visit","key":1}"""), command["basis"])
            val execute = """{"type":"execute","generation":1,"revision":2,"command":$command}"""
            repeat(2) { frames.trySend(execute).getOrThrow(); runCurrent() }
            assertEquals(listOf(0.0 to true, 1.25 to false), executions)
            assertFalse(app.presentation.wantsPause)
            assertFalse(app.presentation.isPlaying)
            assertEquals(1, commands.size)

            // Same recording, same output generation, but another visit. A delayed decoder still
            // reporting the old visit must not authorize even an otherwise valid current row.
            installNewBinding = false
            frames.trySend(accountSnapshot("socket", true, revision = 3, occurrence = "visit-2")).getOrThrow()
            runCurrent()
            val successor = requireNotNull(app.presentation.lyricVisit())
            assertNotEquals(visit, successor)
            assertEquals("visit", nativeFacts.binding?.eventId)
            assertNull(channel.liveLocalDecodedDurationSeconds())
            val newContent = content.copy(binding = successor.binding)
            assertFalse(app.lyricSeek(target, content, activate = true))
            assertFalse(app.lyricSeek(target.copy(visit = successor), newContent, activate = true))
            assertEquals(1, commands.size)
        } finally {
            channel.close()
        }
    }

    @Test fun followsByMeasuredRowHeightAndShowsLeadingTextForOversizeRows() {
        assertEquals(0, lyricCenterOffset(rowOffset = 176, rowSize = 48, viewportSize = 400, edgePadding = 6))
        assertEquals(12, lyricCenterOffset(rowOffset = 152, rowSize = 120, viewportSize = 400, edgePadding = 6))
        assertEquals(14, lyricCenterOffset(rowOffset = 20, rowSize = 460, viewportSize = 400, edgePadding = 6))
    }

    private fun playback(track: PlaybackTrack = first, occurrence: String = "visit", duration: Double = 42.0,
        reported: Boolean = true, loading: Boolean = false, local: Boolean = false, decoded: Double? = null): PlayerPresentation {
        val status = PlaybackStatus(1, 1, 1, occurrence, reported, 1.5, 120.0, false, false, loading, "")
        val q = PlaybackQueueState(queue = listOf(first.copy(duration = duration), second.copy(duration = duration)),
            position = if (track.key == first.key) 0 else 1,
            occurrence = PlaybackOccurrence(track.key, track.id, occurrence, 0.0, reported))
        val snapshot = PlaybackSnapshot("room", 1, 1, q, status,
            listOf(PlaybackDevice("remote", "Fixture", true, true)), "remote", "", null, 0)
        return PlayerPresentation(PlaybackView(PlaybackConnectionState.READY, "room", "socket", "phone",
            snapshot, status, localOutput = local, established = 1, localDecodedDurationSeconds = decoded))
    }
}
