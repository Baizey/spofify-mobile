package dev.spofify.mobile.feature.library

import dev.spofify.mobile.core.cache.MusicOwner
import dev.spofify.mobile.core.cache.MusicRecording
import dev.spofify.mobile.core.cache.SongKey
import dev.spofify.mobile.core.cache.StoredSong
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.playback.PlaybackConnectionState
import dev.spofify.mobile.core.playback.PlaybackView
import dev.spofify.mobile.playback.PlayerPresentation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class RetainedCoverPolicyTest {
    private val id = "track"
    private val recording = MusicRecording("sha", "pinned")
    private val auto = StoredSong(SongKey(MusicOwner("https://library.test", "account"), id), "Track", 3,
        auto = true, offline = false, contentRecording = recording)

    @Test fun prefetchKeepsVisibleCatalogueArtOnlyWhileTheRowAllowsIt() {
        val preference = TrackCoverPreference.Retained()
        val shown = requireNotNull(coverPlan(MusicKind.TRACK, id, null, preference).primary)
        val cached = coverPlan(MusicKind.TRACK, id, auto, preference)
        assertSame(shown, cached.initialRequest(shown))
        assertEquals(recording, cached.initialRequest(null)?.recording)
        assertEquals(cached.primary, cached.initialRequest(shown.copy(id = "another")))

        val installed = TrackCoverPreference.Installed(recording, false)
        assertSame(shown, coverPlan(MusicKind.TRACK, id, auto, installed).initialRequest(shown))
        assertEquals(shown, coverPlan(MusicKind.TRACK, id, null, installed).initialRequest(shown))
        val replacement = auto.copy(contentRecording = recording.copy(instance = "new"))
        assertEquals(replacement.contentRecording,
            coverPlan(MusicKind.TRACK, id, replacement, preference).initialRequest(cached.primary)?.recording)
    }

    @Test fun exactMissCannotFetchOrCacheCataloguePixelsUnderRetainedKey() = runBlocking {
        var catalogueReads = 0
        val catalogue: suspend (MusicKind, String) -> ByteArray? = { _, id ->
            assertEquals(this@RetainedCoverPolicyTest.id, id)
            catalogueReads++
            byteArrayOf(1)
        }
        val retained: suspend (String, MusicRecording, Boolean) -> ByteArray? = { _, requested, _ ->
            assertEquals(recording, requested)
            null // Released, corrupt or missing optional cover.
        }
        val exact = coverPlan(MusicKind.TRACK, id, auto, TrackCoverPreference.Installed(recording, false))
        assertEquals(CoverRequest(MusicKind.TRACK, id), exact.fallback)
        val request = requireNotNull(exact.primary)
        assertTrue(runCatching { request.bytes(catalogue, retained) }.exceptionOrNull() is IOException)
        assertEquals(0, catalogueReads)

        val row = coverPlan(MusicKind.TRACK, id, auto, TrackCoverPreference.Retained())
        assertEquals(request, row.primary)
        val fallback = requireNotNull(row.fallback)
        assertNotEquals(request.memoryKey, fallback.memoryKey)
        assertNull(fallback.recording)
        assertArrayEquals(byteArrayOf(1), fallback.bytes(catalogue, retained))
        assertEquals(1, catalogueReads)
        assertEquals(row, coverPlan(MusicKind.TRACK, id, auto, preference = null)) // General browse.
        assertNull(coverPlan(MusicKind.ALBUM, id, auto, TrackCoverPreference.Retained()).primary?.recording)
    }

    @Test fun isolatedPlaybackNeverBorrowsAutoCoverEvenBeforeOnlineSourceChanges() = runBlocking {
        val online = PlayerPresentation(PlaybackView(connection = PlaybackConnectionState.READY, localOutput = true, localRecording = recording))
        val initial = requireNotNull(coverPlan(MusicKind.TRACK, id, auto, online.playingCover).primary)
        assertFalse(initial.downloadOnly)
        for (privateOutput in listOf(online.view.copy(isolatedOutput = true), online.view.copy(offline = true))) {
            val preference = PlayerPresentation(privateOutput).playingCover // Same selector used by mini and full player.
            assertTrue(preference.downloadOnly)
            assertEquals(CoverRequest(MusicKind.TRACK, id, downloadOnly = true), coverPlan(MusicKind.TRACK, id, auto, preference).primary)
            val verified = requireNotNull(coverPlan(MusicKind.TRACK, id, auto.copy(offline = true), preference).primary)
            assertNotEquals(initial.memoryKey, verified.memoryKey) // A previous AUTO cache hit cannot bypass checked IO.
            assertEquals(CoverRequest(MusicKind.TRACK, id, downloadOnly = true), coverPlan(MusicKind.TRACK, id, auto.copy(offline = true,
                contentRecording = recording.copy(instance = "replacement")), preference).primary)
            assertArrayEquals(byteArrayOf(2), verified.bytes({ _, _ -> error("No catalogue fallback") }) { _, exact, downloadOnly ->
                assertEquals(recording, exact)
                assertTrue(downloadOnly)
                byteArrayOf(2)
            })
        }
    }
}
