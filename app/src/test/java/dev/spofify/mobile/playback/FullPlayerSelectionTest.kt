package dev.spofify.mobile.playback

import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.designsystem.TrackRowCue
import org.junit.Assert.*
import dev.spofify.mobile.feature.library.forRows
import org.junit.Test

class FullPlayerSelectionTest {
    @Test fun browsingIgnoresElapsedSamplesButTracksQueueAuthorityAndAvailability() {
        val view = view()
        val snapshot = requireNotNull(view.snapshot)
        val rows = PlayerPresentation(view).forRows()
        val tick = snapshot.playback.copy(elapsed = 9.5, playbackSequence = 24)
        val advanced = view.copy(localDecodedElapsedSeconds = 9.5, playback = tick,
            snapshot = snapshot.copy(playback = tick, state = snapshot.state.copy(elapsed = 9.5)))
        assertEquals(rows, PlayerPresentation(advanced).forRows())
        assertNotEquals(rows, PlayerPresentation(view.copy(connectionId = "new")).forRows())
        assertNotEquals(rows, PlayerPresentation(view.copy(snapshot = snapshot.copy(stateVersion = 2))).forRows())
        // The shared notice observes failures independently of the browse rows.
        val failed = PlayerPresentation(view.copy(playback = tick.copy(error = "media")))
        assertEquals("Audio unavailable", failed.error)
        assertEquals(rows, failed.forRows())
        val offline = view.copy(offline = true, localOutput = true)
        assertNotEquals(PlayerPresentation(offline).forRows(), PlayerPresentation(offline, false).forRows())
    }

    @Test fun miniPlayerOnlyRebindsForVisibleOrActionableChanges() {
        val view = view()
        val snapshot = requireNotNull(view.snapshot)
        val track = requireNotNull(snapshot.state.current)
        val next = track.copy(key = 2, order = 2)
        val later = track.copy(key = 3, order = 3)
        val queue = snapshot.state.copy(queue = listOf(track, next, later))
        fun state(value: PlaybackQueueState) = PlayerPresentation(view.copy(snapshot = snapshot.copy(state = value))).miniPlayerState()
        val initial = state(queue)
        val tick = snapshot.playback.copy(elapsed = 15.5, playbackSequence = 12)
        val updated = view.copy(snapshot = snapshot.copy(state = queue.copy(elapsed = 15.5), playback = tick), playback = tick)
        assertEquals(initial, PlayerPresentation(updated).miniPlayerState())
        assertEquals(initial, state(queue.copy(queue = listOf(track, next))))
        assertNotEquals(initial, state(queue.copy(queue = listOf(track, later))))
        assertNotEquals(initial, state(queue.copy(occurrence = requireNotNull(queue.occurrence).copy(eventId = "repeat"))))
        assertNotEquals(initial, state(queue.copy(position = 1)))
    }

    @Test fun miniPlayerUsesQueueEntriesNotRecordingIdsAndOnlyRecomposesAtTheRestartBoundary() {
        val view = view()
        val snapshot = requireNotNull(view.snapshot).copy(devices = listOf(PlaybackDevice("device", "Phone", true, true)))
        val track = requireNotNull(snapshot.state.current)
        val rows = (1L..3L).map { track.copy(key = it, order = it) }
        fun state(position: Int, elapsed: Double, repeat: String = "off", queue: List<PlaybackTrack> = rows): MiniPlayerState {
            val state = snapshot.state.copy(queue = queue, position = position, elapsed = elapsed, repeat = repeat,
                occurrence = requireNotNull(snapshot.state.occurrence).copy(key = queue[position].key))
            return PlayerPresentation(view.copy(snapshot = snapshot.copy(state = state))).miniPlayerState()
        }
        val early = state(1, 3.0, "one")
        assertEquals(rows[0], early.previous)
        assertEquals(rows[2], early.next)
        assertEquals(early, state(1, 0.1, "one"))
        val restart = state(1, 3.001, "one")
        assertEquals(restart.track, restart.previous)
        assertEquals(restart, state(1, 30.0, "one"))
        assertEquals(early.binding, restart.binding)
        assertEquals(rows.first(), state(0, 0.0).previous)
        assertNull(state(2, 0.0, "one").next)
        val wrapped = state(0, 3.0, "all")
        assertEquals(rows.last(), wrapped.previous)
        assertEquals(rows.first(), state(0, 3.001, "all").previous)
        assertEquals(rows.first(), state(2, 20.0, "all").next)
        assertNotEquals(wrapped.binding, state(0, 3.0, "off").binding)
        assertNotEquals(wrapped.binding, state(0, 3.0, "all", rows.dropLast(1)).binding)
        val only = state(0, 1.0, "all", rows.take(1))
        assertEquals(only.track, only.previous)
        assertEquals(only.track, only.next)
        val empty = PlayerPresentation(PlaybackView()).miniPlayerState()
        assertNull(empty.previous)
        assertNull(empty.next)
    }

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

    @Test fun trackCueMatchesEveryOccurrenceOfTheRecordingButPlaybackReportsRemainVisitScoped() {
        val view = view()
        val snapshot = requireNotNull(view.snapshot)
        val track = requireNotNull(snapshot.state.current)
        val repeated = track.copy(key = 2, order = 2)
        val queued = snapshot.state.copy(queue = listOf(track, repeated))
        val playing = snapshot.playback.copy(isPlaying = true)
        val initial = view.copy(snapshot = snapshot.copy(state = queued), playback = playing)
        val cue = requireNotNull(PlayerPresentation(initial).currentTrackCue)
        assertEquals(TrackRowCue.PLAYING, cue.forTrack(repeated.id))
        assertEquals(TrackRowCue.NONE, cue.forTrack("different song"))
        assertEquals(TrackRowCue.PLAYING, cue.forTrack(track.id))
        assertNotEquals(track.key, repeated.key)

        val nextVisit = PlaybackOccurrence(repeated.key, repeated.id, "visit again", 0.0, false)
        val advanced = initial.copy(snapshot = snapshot.copy(state = queued.copy(position = 1, occurrence = nextVisit)))
        val advancedCue = requireNotNull(PlayerPresentation(advanced).currentTrackCue)
        // A report for the first visit cannot claim the second visit is already playing.
        assertEquals(TrackRowCue.CURRENT, advancedCue.forTrack(repeated.id))
        assertEquals(TrackRowCue.CURRENT, advancedCue.forTrack(track.id))
    }

    @Test fun trackCueDistinguishesPausedAndPrivatePlaybackFromAnUnavailableQueue() {
        val view = view()
        val paused = requireNotNull(PlayerPresentation(view).currentTrackCue)
        assertEquals(TrackRowCue.CURRENT, paused.forTrack("song"))
        val offline = view.copy(connection = PlaybackConnectionState.DISCONNECTED, offline = true, localOutput = true,
            playback = requireNotNull(view.playback).copy(isPlaying = true))
        assertEquals(TrackRowCue.PLAYING, PlayerPresentation(offline).currentTrackCue?.forTrack("song"))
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
