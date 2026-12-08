package dev.spofify.mobile.playback

import dev.spofify.mobile.core.content.LyricLine
import dev.spofify.mobile.core.content.LyricsState
import dev.spofify.mobile.core.content.TrackLyrics
import dev.spofify.mobile.core.playback.*
import org.junit.Assert.*
import org.junit.Test

class LyricTimelineTest {
    private val first = PlaybackTrack("track", "Night Drive", emptyList(), "", "", 42.0, 1, 1, "low")
    private val second = first.copy(key = 2, order = 2)
    private val lyrics = TrackLyrics("track", LyricsState.TIMED, "recording", "source",
        lines = listOf(LyricLine(1250, "first"), LyricLine(1250, "second"), LyricLine(2300, ""), LyricLine(42000, "end")))

    @Test fun timingUsesOnlyRealStartsAndAReportedDuration() {
        val player = playback()
        val visit = requireNotNull(player.lyricVisit())
        val content = TrackContentState("track", visit.binding, lyrics = lyrics, lyricsRead = 7)
        fun seek(index: Int, p: PlayerPresentation = player) = LyricSeek(visit, "track", 7, lyrics, index).secondsIfCurrent(p, content)
        assertEquals(1.25, seek(1))
        assertNull(seek(2)) // Clearing marker.
        assertNull(seek(3)) // Exact-duration marker never seeks to EOF.
        assertNull(seek(0, playback(reported = false)))
        assertNull(seek(0, playback(duration = 0.0)))
        assertNull(seek(0, playback(duration = 41.0))) // One out-of-bounds start invalidates timing.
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

    @Test fun followsByMeasuredRowHeightAndShowsLeadingTextForOversizeRows() {
        assertEquals(0, lyricCenterOffset(rowOffset = 176, rowSize = 48, viewportSize = 400, edgePadding = 6))
        assertEquals(12, lyricCenterOffset(rowOffset = 152, rowSize = 120, viewportSize = 400, edgePadding = 6))
        assertEquals(14, lyricCenterOffset(rowOffset = 20, rowSize = 460, viewportSize = 400, edgePadding = 6))
    }

    private fun playback(track: PlaybackTrack = first, occurrence: String = "visit", duration: Double = 42.0,
        reported: Boolean = true, loading: Boolean = false): PlayerPresentation {
        val status = PlaybackStatus(1, 1, 1, occurrence, reported, 1.5, duration, false, false, loading, "")
        val q = PlaybackQueueState(queue = listOf(first, second), position = if (track.key == first.key) 0 else 1,
            occurrence = PlaybackOccurrence(track.key, track.id, occurrence, 0.0, reported))
        val snapshot = PlaybackSnapshot("room", 1, 1, q, status,
            listOf(PlaybackDevice("remote", "Fixture", true, true)), "remote", "", null, 0)
        return PlayerPresentation(PlaybackView(PlaybackConnectionState.READY, "room", "socket", "phone",
            snapshot, status, established = 1))
    }
}
