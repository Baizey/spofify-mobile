package dev.spofify.mobile.feature.personal

import dev.spofify.mobile.core.playback.PlaybackConnectionState
import dev.spofify.mobile.core.playback.PlaybackView
import dev.spofify.mobile.playback.PlayerPresentation
import dev.spofify.mobile.feature.library.forRows
import org.junit.Assert.*
import org.junit.Test

class HistoryTrackActionsTest {
    private val online = PlayerPresentation(PlaybackView(connection = PlaybackConnectionState.READY)).forRows()
    private val local = PlayerPresentation(PlaybackView(offline = true, localOutput = true)).forRows()

    @Test fun daybookReversesTheFullWindowIncludingUnavailableTracksWithoutReorderingRows() {
        val rows = listOf("D" to true, "C" to true, "missing" to false, "B" to true, "A" to true)
        assertEquals(listOf("A", "B", "missing", "C", "D"), daybookPlaybackIds(rows) { it.first })
        assertEquals("D", rows.first().first)
    }

    @Test fun explicitOfflineRequiresVerifiedInventoryAndNeverUsesTheOnlinePlayer() {
        val unknown = HistoryTrackAccess(workOffline = true)
        assertFalse(unknown.canPlay("track", hasAudio = true, local))
        assertFalse(unknown.canQueue("track", hasAudio = true, local))
        assertNull(unknown.badge("track"))
        val loaded = HistoryTrackAccess(workOffline = true, verifiedDownloads = setOf("downloaded"))
        assertTrue(loaded.canPlay("downloaded", hasAudio = false, local))
        assertFalse(loaded.canPlay("downloaded", hasAudio = true, online))
        assertTrue(loaded.canQueue("downloaded", hasAudio = false, local))
        assertFalse(loaded.canQueue("downloaded", hasAudio = true, online))
        assertFalse(loaded.canQueue("not-saved", hasAudio = true, local))
        assertFalse(loaded.canPlay("not-saved", hasAudio = true, local))
        assertEquals("Not downloaded", loaded.badge("not-saved"))
        assertNull(loaded.badge("downloaded"))
        assertNull(loaded.badge("unresolved", metadataKnown = false))
    }

    @Test fun onlineUsesItsOwnAudioFactsAndImplicitDisconnectDoesNotInventABadge() {
        val access = HistoryTrackAccess(verifiedDownloads = setOf("downloaded"))
        assertTrue(access.canPlay("online-only", hasAudio = true, online))
        assertTrue(access.canQueue("online-only", hasAudio = true, online))
        assertFalse(access.canPlay("downloaded", hasAudio = false, online))
        assertTrue(access.canPlay("downloaded", hasAudio = false, local))
        assertFalse(access.canPlay("online-only", hasAudio = true, local))
        assertNull(access.badge("online-only"))
    }
}
