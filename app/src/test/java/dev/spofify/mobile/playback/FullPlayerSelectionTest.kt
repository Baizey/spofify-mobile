package dev.spofify.mobile.playback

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
