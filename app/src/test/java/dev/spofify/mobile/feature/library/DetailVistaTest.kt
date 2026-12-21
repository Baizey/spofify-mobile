package dev.spofify.mobile.feature.library

import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import org.junit.Assert.assertEquals
import org.junit.Test

class DetailVistaTest {
    private val album = MusicItem(MusicKind.ALBUM, "album", "Glass Coast", emptyList(), "", "",
        "2025-03-19", 0, 0, false, 8, 12)
    private fun song(ms: Long) = album.copy(kind = MusicKind.TRACK, durationMs = ms)

    @Test fun albumSummaryDescribesThePublishedSequenceRatherThanServerCoverage() {
        assertEquals("2025", albumMetadata(album, emptyList()))
        assertEquals("2025 · 1 song · 4 min", albumMetadata(album, listOf(song(225_000))))
        assertEquals("2025 · 12 songs · 48 min", albumMetadata(album, List(12) { song(240_000) }))
        assertEquals("2 songs · 1h 05m", albumMetadata(album.copy(releaseDate = ""), listOf(song(3_600_000), song(300_000))))
    }

    @Test fun partialUnknownAndOverflowingTimesAreNotShownAsCompleteDurations() {
        assertEquals("2025 · 2 songs", albumMetadata(album, listOf(song(90_000), song(0))))
        assertEquals("2025 · 2 songs", albumMetadata(album, listOf(song(Long.MAX_VALUE), song(1))))
        assertEquals("", albumMetadata(album.copy(releaseDate = "unknown"), emptyList()))
    }
}
