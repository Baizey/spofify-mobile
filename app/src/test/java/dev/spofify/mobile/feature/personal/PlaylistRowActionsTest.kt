package dev.spofify.mobile.feature.personal

import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.core.playback.PlaybackConnectionState
import dev.spofify.mobile.core.playback.PlaybackView
import dev.spofify.mobile.playback.PLAYBACK_ACTION_UNAVAILABLE
import dev.spofify.mobile.playback.PlayerPresentation
import dev.spofify.mobile.feature.library.forRows
import org.junit.Assert.*
import org.junit.Test

class PlaylistRowActionsTest {
    private val summary = PersonalPlaylistSummary("list", "Mix", "", PersonalPlaylistKind.DERIVED,
        PersonalCountState.EXACT, 2, 2, PersonalPlaylistCapabilities(false, false, false, true, false, true, true), 1, "", "")
    private val track = PersonalTrack("track", "track", "Song", true, PersonalCoverage(1, 1, 1))
    private val first = PlaylistSong("first", 0, track, occurrenceId = "first")
    private val selected = PlaylistSong("second", 1, track, occurrenceId = "second")
    private val state = PlaylistDetailState(summary = summary, rows = listOf(first, selected), context = playlistContext(summary))
    private val online = PlayerPresentation(PlaybackView(connection = PlaybackConnectionState.READY, offline = false)).forRows()
    private val offline = PlayerPresentation(PlaybackView(offline = true, localOutput = true)).forRows()

    @Test fun visibleRowsShareFilteredResultsAndAStaleSwipeCannotQueueARemovedDuplicate() {
        val filtered = state.copy(filter = " song ", loaded = true)
        assertSame(filtered.visibleRows, filtered.visibleRows)
        assertEquals(listOf(first, selected), filtered.visibleRows)
        assertFalse(filtered.noMatches)
        assertTrue(filtered.copy(filter = "missing").noMatches)
        assertTrue(canQueueVisibleRow(filtered, selected, online, downloaded = false))
        val current = filtered.copy(rows = listOf(first))
        assertFalse(canQueuePlaylistRow(current, selected, online, downloaded = false))
        assertTrue(canQueuePlaylistRow(current, first, online, downloaded = false))
    }

    @Test fun privateQueueNeedsVerifiedAudioWithoutDisablingOnlinePlayOrRevalidatingAnIsolatedRow() {
        val retained = online.copy(isolatedOutput = true)
        assertTrue(canPlayPlaylistRow(state, selected, retained, downloaded = false))
        for (player in listOf(retained, offline)) {
            assertFalse(canQueueVisibleRow(state, selected, player, downloaded = false))
            assertFalse(canQueuePlaylistRow(state, selected, player, downloaded = null))
            assertTrue(canQueuePlaylistRow(state, selected, player, downloaded = true))
        }
        val stale = state.copy(summary = summary.copy(capabilities = summary.capabilities.copy(play = false)),
            canRevalidateOnlineRow = true)
        assertTrue(canPlayPlaylistRow(stale, selected, retained, downloaded = true))
        assertFalse(canQueuePlaylistRow(stale, selected, retained, downloaded = true))
    }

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
            offlineConfirmed = true,
            play = { _, _ -> error("Unexpected play") }, openDetails = { error("Unexpected fallback") }))
    }

    @Test fun pendingConnectionCannotEstablishAnOfflineMiss() {
        assertEquals("Still connecting", activatePlaylistRow(state, selected, offline, downloaded = false,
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
        assertEquals(PLAYBACK_ACTION_UNAVAILABLE, activatePlaylistRow(state.copy(rows = listOf(first, unprojected)),
            unprojected, offline, downloaded = null,
            play = { _, _ -> error("Unexpected play") }, openDetails = { error("Unexpected fallback") }))
    }

    @Test fun loadingLocalIndexCannotEstablishAnOfflineMiss() {
        val loading = PlayerPresentation(PlaybackView(offline = true, localOutput = true), localIndexReady = false).forRows()
        val unprojected = selected.copy(track = track.copy(hasAudio = false))
        assertEquals(PLAYBACK_ACTION_UNAVAILABLE, activatePlaylistRow(state.copy(rows = listOf(first, unprojected)),
            unprojected, loading, downloaded = false,
            play = { _, _ -> error("Unexpected play") }, openDetails = { error("Unexpected fallback") }))
    }
}
