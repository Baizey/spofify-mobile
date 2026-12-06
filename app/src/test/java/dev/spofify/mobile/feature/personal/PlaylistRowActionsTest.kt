package dev.spofify.mobile.feature.personal

import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.core.playback.PlaybackConnectionState
import dev.spofify.mobile.core.playback.PlaybackView
import dev.spofify.mobile.playback.PLAYBACK_ACTION_UNAVAILABLE
import dev.spofify.mobile.playback.PlayerPresentation
import org.junit.Assert.*
import org.junit.Test

class PlaylistRowActionsTest {
    private val summary = PersonalPlaylistSummary("list", "Mix", "", PersonalPlaylistKind.DERIVED,
        PersonalCountState.EXACT, 2, 2, PersonalPlaylistCapabilities(false, false, false, true, false, true, true), 1, "", "")
    private val track = PersonalTrack("track", "track", "Song", true, PersonalCoverage(1, 1, 1))
    private val first = PlaylistSong("first", 0, track, occurrenceId = "first")
    private val selected = PlaylistSong("second", 1, track, occurrenceId = "second")
    private val state = PlaylistDetailState(summary = summary, rows = listOf(first, selected), context = playlistContext(summary))
    private val online = PlayerPresentation(PlaybackView(connection = PlaybackConnectionState.READY, offline = false))
    private val offline = PlayerPresentation(PlaybackView(offline = true, localOutput = true))

    @Test fun onlineRejectionIsVisibleAndDoesNotFallBackToAnotherOccurrence() {
        var calls = 0
        val result = activatePlaylistRow(state, selected, online, downloaded = false, play = { ref, context ->
            calls++
            assertEquals("track", ref.id)
            assertEquals("second", ref.occurrenceId)
            assertEquals("list", ref.targetId)
            assertEquals(state.context, context)
            false
        }, openDetails = { error("Unexpected fallback") })
        assertEquals(1, calls)
        assertEquals(PLAYBACK_ACTION_UNAVAILABLE, result)
    }

    @Test fun acceptedOnlinePlaybackDoesNotRequireADownload() {
        assertNull(activatePlaylistRow(state, selected, online, downloaded = false,
            play = { ref, _ -> ref.occurrenceId == "second" }, openDetails = { error("Unexpected fallback") }))
    }

    @Test fun actualOfflineMissDoesNotDispatchUsingStaleOnlineAudioAvailability() {
        assertEquals("Not available offline", activatePlaylistRow(state, selected, offline, downloaded = false,
            play = { _, _ -> error("Unexpected play") }, openDetails = { error("Unexpected fallback") }))
    }

    @Test fun missingPlaylistContextAndRejectedLocalPlaybackAreNotMissingDownloadMessages() {
        assertEquals(PLAYBACK_ACTION_UNAVAILABLE, activatePlaylistRow(state.copy(context = null), selected, offline,
            downloaded = true, play = { _, _ -> error("Unexpected play") }, openDetails = { error("Unexpected fallback") }))
        assertEquals(PLAYBACK_ACTION_UNAVAILABLE, activatePlaylistRow(state, selected, offline, downloaded = true,
            play = { _, _ -> false }, openDetails = { error("Unexpected fallback") }))
    }

    @Test fun unavailableDownloadInventoryCannotEstablishAnOfflineMiss() {
        val unprojected = selected.copy(track = track.copy(hasAudio = false))
        assertEquals("Audio unavailable", activatePlaylistRow(state.copy(rows = listOf(first, unprojected)),
            unprojected, offline, downloaded = null,
            play = { _, _ -> error("Unexpected play") }, openDetails = { error("Unexpected fallback") }))
    }

    @Test fun recentPlayRefusalIsVisibleOverTheRetainedPlaylistStatus() {
        assertEquals(PLAYBACK_ACTION_UNAVAILABLE, playlistPlaybackNotice(
            state.copy(message = "Account library unavailable."), PLAYBACK_ACTION_UNAVAILABLE, null))
    }

    @Test fun loadingLocalIndexCannotEstablishAnOfflineMiss() {
        val loading = PlayerPresentation(offline.view, localIndexReady = false)
        val unprojected = selected.copy(track = track.copy(hasAudio = false))
        assertEquals(PLAYBACK_ACTION_UNAVAILABLE, activatePlaylistRow(state.copy(rows = listOf(first, unprojected)),
            unprojected, loading, downloaded = false,
            play = { _, _ -> error("Unexpected play") }, openDetails = { error("Unexpected fallback") }))
    }
}
