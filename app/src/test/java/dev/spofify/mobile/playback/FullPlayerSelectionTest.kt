package dev.spofify.mobile.playback

import dev.spofify.mobile.core.content.TrackWaveform
import dev.spofify.mobile.core.content.WaveformState
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.designsystem.TrackRowCue
import org.junit.Assert.*
import org.junit.Test

class FullPlayerSelectionTest {
    @Test fun clockSamplesAndTransportChangesLeaveTheSongAndContentSelectionAlone() {
        val view = view()
        val snapshot = requireNotNull(view.snapshot)
        val state = snapshot.state
        val clock = snapshot.playback.copy(elapsed = 15.5, playbackSequence = 12, isPlaying = true)
        val changed = state.copy(elapsed = 15.5, desiredPlaying = true, shuffle = true, repeat = "all")
        val updated = view.copy(snapshot = snapshot.copy(stateVersion = 2, state = changed, playback = clock), playback = clock)

        assertEquals(PlayerPresentation(view).trackSelection(), PlayerPresentation(updated).trackSelection())
        assertEquals(PlayerPresentation(view).gestureContext, PlayerPresentation(updated).gestureContext)
    }

    @Test fun sameSongOnANewOccurrenceOrOutputGetsNewMetadataBinding() {
        val view = view()
        val snapshot = requireNotNull(view.snapshot)
        val state = snapshot.state
        val initial = PlayerPresentation(view).trackSelection()
        fun withSnapshot(changed: PlaybackSnapshot) = PlayerPresentation(view.copy(snapshot = changed)).trackSelection()

        val rerun = state.copy(occurrence = requireNotNull(state.occurrence).copy(eventId = "another visit"))
        assertNotEquals(initial?.binding, withSnapshot(snapshot.copy(state = rerun))?.binding)
        assertNotEquals(initial?.binding, withSnapshot(snapshot.copy(outputVersion = 2))?.binding)
        assertNotEquals(initial?.binding, withSnapshot(snapshot.copy(selectedDeviceId = "other device"))?.binding)
        assertNotEquals(initial?.binding, PlayerPresentation(view.copy(isolatedOutput = true)).trackSelection()?.binding)
        assertNotEquals(initial?.binding, PlayerPresentation(view.copy(established = view.established + 1)).trackSelection()?.binding)
        assertNull(withSnapshot(snapshot.copy(state = PlaybackQueueState())))
    }

    @Test fun creditBackRestoresItsExactPanelOnlyForTheSameOccurrence() {
        val view = view()
        val snapshot = requireNotNull(view.snapshot)
        val selected = requireNotNull(PlayerPresentation(view).trackSelection())
        val sameVisit = PlayerPresentation(view.copy(snapshot = snapshot.copy(stateVersion = 2))).trackSelection()
        val changedOccurrence = selected.copy(occurrenceId = "played again")
        val changedSong = selected.copy(track = selected.track.copy(id = "other"))
        for (place in PlayerCreditPlace.entries) {
            val returnTo = requireNotNull(selected.creditReturn(place))
            assertEquals(place, returnTo.placeFor(sameVisit))
            assertNull(returnTo.placeFor(changedOccurrence))
            assertNull(returnTo.placeFor(changedSong))
            assertNull(returnTo.placeFor(null))
        }
        assertNull(selected.copy(occurrenceId = null).creditReturn(PlayerCreditPlace.QUEUE))
        assertNull(selected.copy(occurrenceId = " ").creditReturn(PlayerCreditPlace.LYRICS))
    }

    @Test fun creditBackKeepsSafeDestinationsButDoesNotReopenLyricsAcrossContentRebind() {
        val view = view()
        val snapshot = requireNotNull(view.snapshot)
        val before = requireNotNull(PlayerPresentation(view).trackSelection())
        val rebound = listOf(
            view.copy(connectionId = "new connection"),
            view.copy(snapshot = snapshot.copy(outputVersion = 2, selectedDeviceId = "remote")),
            view.copy(isolatedOutput = true),
        ).map { requireNotNull(PlayerPresentation(it).trackSelection()) }
        for (next in rebound) {
            assertEquals(before.track.key, next.track.key)
            assertEquals(before.occurrenceId, next.occurrenceId)
            assertNotEquals(before.binding, next.binding)
            for (place in PlayerCreditPlace.entries) {
                val expected = if (place == PlayerCreditPlace.LYRICS) PlayerCreditPlace.NOW_PLAYING else place
                assertEquals(expected, before.creditReturn(place)?.placeFor(next))
            }
        }
    }

    @Test fun retainedPrivateOutputCannotShowServerLoudnessEvenAfterTheContentRebinds() {
        val view = view().copy(localOutput = true, localDecodedDurationSeconds = 60.0)
        val shared = PlayerPresentation(view)
        val isolated = PlayerPresentation(view.copy(isolatedOutput = true))
        val previous = measuredContent(shared)
        val renewed = measuredContent(isolated)
        assertTrue(isolated.onlineReady)
        assertNotEquals(previous.binding, renewed.binding)
        assertEquals("−21.1 LUFS", shared.currentLoudnessLabel(previous))
        assertNull(isolated.currentLoudnessLabel(previous))
        assertNull(isolated.currentLoudnessLabel(renewed))
    }

    @Test fun remoteLoudnessUsesCatalogDurationRatherThanAClaimedDecodedOrReportedDuration() {
        val view = view()
        val report = requireNotNull(view.playback)
        val remote = PlayerPresentation(view.copy(playback = report.copy(duration = 90.0)))
        assertEquals("−21.1 LUFS", remote.currentLoudnessLabel(measuredContent(remote)))
        val snapshot = requireNotNull(view.snapshot)
        val track = requireNotNull(snapshot.state.current).copy(duration = 90.0)
        val mismatch = PlayerPresentation(view.copy(localDecodedDurationSeconds = 60.0,
            snapshot = snapshot.copy(state = snapshot.state.copy(queue = listOf(track)))))
        assertNull(mismatch.currentLoudnessLabel(measuredContent(mismatch)))
    }

    @Test fun sharedLocalLoudnessRequiresMatchingDecodedDurationAndExactVisit() {
        val view = view().copy(localOutput = true)
        for (duration in listOf(null, 90.0, Double.NaN, 0.0, 60.0)) {
            val local = PlayerPresentation(view.copy(localDecodedDurationSeconds = duration))
            assertEquals(if (duration == 60.0) "−21.1 LUFS" else null,
                local.currentLoudnessLabel(measuredContent(local)))
        }
        val snapshot = requireNotNull(view.snapshot)
        val visit = requireNotNull(snapshot.state.occurrence)
        val good = PlayerPresentation(view.copy(localDecodedDurationSeconds = 60.0))
        val catalogMismatch = good.copy(view = good.view.copy(snapshot = snapshot.copy(
            state = snapshot.state.copy(queue = listOf(requireNotNull(snapshot.state.current).copy(duration = 90.0))))))
        assertEquals("−21.1 LUFS", catalogMismatch.currentLoudnessLabel(measuredContent(catalogMismatch)))
        val otherVisit = good.copy(view = good.view.copy(snapshot = snapshot.copy(
            state = snapshot.state.copy(occurrence = visit.copy(eventId = "repeated")))))
        assertNull(otherVisit.currentLoudnessLabel(measuredContent(good)))
        for (badVisit in listOf(null, visit.copy(trackId = "wrong"), visit.copy(key = 2))) {
            val bad = good.copy(view = good.view.copy(snapshot = snapshot.copy(state = snapshot.state.copy(occurrence = badVisit))))
            assertNull(bad.currentLoudnessLabel(measuredContent(bad)))
        }
    }

    private fun measuredContent(player: PlayerPresentation): TrackContentState {
        val selected = requireNotNull(player.trackSelection())
        return TrackContentState(selected.track.id, selected.binding,
            waveform = TrackWaveform(selected.track.id, WaveformState.READY, "synthetic", "product",
                "peak-u8-two-pass-v1-half-up", frames = 60_000, sampleRate = 1000,
                channels = 1, durationSeconds = 60.0, bins = List(2048) { 24 }, integratedLoudnessLufs = -21.1))
    }

    @Test fun oldSeekContextCannotCrossRebindModeOrRepeatedVisit() {
        val online = view()
        val context = PlayerPresentation(online).gestureContext
        assertNotEquals(context, PlayerPresentation(online.copy(connectionId = "rebound")).gestureContext)
        assertNotEquals(context, PlayerPresentation(online.copy(offline = true, localOutput = true)).gestureContext)
        val snapshot = requireNotNull(online.snapshot)
        val visit = requireNotNull(snapshot.state.occurrence)
        assertNotEquals(context, PlayerPresentation(online.copy(snapshot = snapshot.copy(
            state = snapshot.state.copy(occurrence = visit.copy(eventId = "repeat"))))).gestureContext)
    }

    @Test fun miniPlayerProofAndProgressAreScopedToGenerationAndOccurrence() {
        val view = view()
        val snapshot = requireNotNull(view.snapshot)
        val playing = snapshot.playback.copy(isPlaying = true, elapsed = 72.0)
        val confirmed = PlayerPresentation(view.copy(playback = playing))
        assertTrue(confirmed.isPlaying)
        assertEquals(60.0, confirmed.elapsed, 0.0)
        assertFalse(PlayerPresentation(view.copy(playback = playing.copy(outputVersion = 0))).isPlaying)
        assertFalse(PlayerPresentation(view.copy(playback = playing.copy(eventId = "first visit"))).isPlaying)
        val pending = PlayerPresentation(view.copy(snapshot = snapshot.copy(state = snapshot.state.copy(elapsed = 14.0)),
            playback = playing.copy(hasReportedPlayback = false)))
        assertFalse(pending.isPlaying)
        assertEquals(14.0, pending.elapsed, 0.0)
        assertEquals(60.0, pending.duration, 0.0)
    }

    @Test fun trackCueMatchesRecordingInCatalogAndOnlyTheCursorOccurrenceInQueue() {
        val view = view()
        val snapshot = requireNotNull(view.snapshot)
        val track = requireNotNull(snapshot.state.current)
        val repeated = track.copy(key = 2, order = 2)
        val queued = snapshot.state.copy(queue = listOf(track, repeated))
        val playing = snapshot.playback.copy(isPlaying = true)
        val initial = view.copy(snapshot = snapshot.copy(state = queued), playback = playing)
        val cue = requireNotNull(PlayerPresentation(initial).currentTrackCue)
        assertEquals(TrackRowCue.PLAYING, cue.catalogRow(repeated.id))
        assertEquals(TrackRowCue.NONE, cue.catalogRow("different song"))
        assertEquals(TrackRowCue.PLAYING, cue.queueRow(track.key))
        assertEquals(TrackRowCue.NONE, cue.queueRow(repeated.key))

        val nextVisit = PlaybackOccurrence(repeated.key, repeated.id, "visit again", 0.0, false)
        val advanced = initial.copy(snapshot = snapshot.copy(state = queued.copy(position = 1, occurrence = nextVisit)))
        val advancedCue = requireNotNull(PlayerPresentation(advanced).currentTrackCue)
        // A report for the first visit cannot claim the second visit is already playing.
        assertEquals(TrackRowCue.CURRENT, advancedCue.queueRow(repeated.key))
        assertEquals(TrackRowCue.NONE, advancedCue.queueRow(track.key))
    }

    @Test fun trackCueDistinguishesPausedAndPrivatePlaybackFromAnUnavailableQueue() {
        val view = view()
        val paused = requireNotNull(PlayerPresentation(view).currentTrackCue)
        assertEquals(TrackRowCue.CURRENT, paused.catalogRow("song"))
        val offline = view.copy(connection = PlaybackConnectionState.DISCONNECTED, offline = true, localOutput = true,
            playback = requireNotNull(view.playback).copy(isPlaying = true))
        assertEquals(TrackRowCue.PLAYING, PlayerPresentation(offline).currentTrackCue?.catalogRow("song"))
        assertNull(PlayerPresentation(offline.copy(localOutput = false)).currentTrackCue)
        assertNull(PlayerPresentation(view.copy(superseded = true)).currentTrackCue)
        assertNull(PlayerPresentation(view.copy(snapshot = null)).currentTrackCue)
    }

    private fun view(): PlaybackView {
        val track = PlaybackTrack(id = "song", name = "Song", artists = emptyList(), albumName = "Album", albumId = "album",
            duration = 60.0, key = 1, order = 1, intent = "explicit")
        val queue = PlaybackQueueState(queue = listOf(track), position = 0, duration = 60.0,
            occurrence = PlaybackOccurrence(1, track.id, "visit", 0.0, false))
        val status = PlaybackStatus(1, 1, 1, "visit", true, 0.0, 60.0, false, false, false, "")
        return PlaybackView(connection = PlaybackConnectionState.READY, sessionId = "session", deviceId = "device", playback = status,
            snapshot = PlaybackSnapshot("session", 1, 1, queue, status, emptyList(), "device", "connection", null, 0))
    }
}
