package dev.spofify.mobile.core.playback

import kotlinx.serialization.json.encodeToJsonElement
import org.junit.Assert.*
import org.junit.Test

class AccountProjectionTest {
    private val context = PlaybackContext("derived", "list", "Evening")
    private val ref = PlaybackTrackReference("song-id", targetId = context.id, occurrenceId = "second")
    private val song = PlaybackTrack(ref.id, "Sea of Light", listOf(PlaybackArtist("Aria Vale")),
        "Horizon", "album", 185.0, 0, 0, "")

    private fun preview(kind: String, local: LocalPlaybackRows?, tapped: PlaybackTrack?): List<PlaybackTrack> {
        val projection = AccountProjection(object : LocalPlaybackLibrary {
            override fun resolve(track: PlaybackTrackReference?, context: PlaybackContext?) = local
            override suspend fun hasAudio(track: PlaybackTrack, isAuthorized: () -> Boolean) = error("No audio")
        })
        val selection = fields("kind" to "track", "track" to playbackJson.encodeToJsonElement(ref),
            "context" to playbackJson.encodeToJsonElement(context))
        val command = AccountCommand("cmd", 0, AccountBasis("room", 1, 1),
            fields("type" to kind, "selection" to selection, "placement" to "low"))
        val pending = projection.prepare(command, tapped) { emptyList() }
        return projection.project(AccountState.Empty, listOf(pending)).queue
    }

    @Test fun cachedPlaylistRowsKeepRealTitlesAndRotateAtTheSelectedOccurrence() {
        val local = LocalPlaybackRows(listOf("first", "second").map { song.copy(targetId = context.id, occurrenceId = it) }, 1)
        val queue = preview("play", local, null)
        assertEquals(listOf("second", "first"), queue.map { it.occurrenceId })
        assertTrue(queue.all { it.name == song.name && it.playbackContext == context })
        assertEquals("second", preview("add", local, null).single().occurrenceId)
    }

    @Test fun unresolvedPlayAndAddUseTheTappedSongAndNeverPresentAnIdOrAnotherTrack() {
        for (kind in listOf("play", "add")) {
            val row = preview(kind, null, song).single()
            assertEquals(song.name, row.name)
            assertEquals(song.artists, row.artists)
            assertEquals(song.duration, row.duration, 0.0)
            assertTrue(ref.matches(row))
            assertTrue(preview(kind, null, song.copy(id = "other")).single().name.isEmpty())
            assertTrue(preview(kind, null, null).single().name.isEmpty())
        }
    }
}
