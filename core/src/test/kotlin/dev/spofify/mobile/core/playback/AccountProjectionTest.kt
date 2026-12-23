package dev.spofify.mobile.core.playback

import kotlinx.serialization.json.encodeToJsonElement
import org.junit.Assert.*
import org.junit.Test

class AccountProjectionTest {
    private val context = PlaybackContext("derived", "list", "Evening")
    private val ref = PlaybackTrackReference("song-id", targetId = context.id, occurrenceId = "second")
    private val song = PlaybackTrack(ref.id, "Sea of Light", listOf(PlaybackArtist("Aria Vale")),
        "Horizon", "album", 185.0, 0, 0, "")

    private fun preview(kind: String, local: LocalPlaybackRows?, tapped: PlaybackTrack?): PlaybackQueueState {
        val projection = AccountProjection(object : LocalPlaybackLibrary {
            override fun resolve(track: PlaybackTrackReference?, context: PlaybackContext?) = local
            override suspend fun hasAudio(track: PlaybackTrack, isAuthorized: () -> Boolean) = error("No audio")
        })
        val selection = fields("kind" to "track", "track" to playbackJson.encodeToJsonElement(ref),
            "context" to playbackJson.encodeToJsonElement(context))
        val command = AccountCommand("cmd", 0, AccountBasis("room", 1, 1),
            fields("type" to kind, "selection" to selection, "placement" to "low"))
        val pending = projection.prepare(command, tapped) { emptyList() }
        return projection.project(AccountState.Empty, listOf(pending)).presentation()
    }

    @Test fun cachedPlaylistRowsKeepRealTitlesAndSelectTheExactOccurrenceInPlace() {
        val local = LocalPlaybackRows(listOf("first", "second", "third").map { song.copy(targetId = context.id, occurrenceId = it) }, 1)
        val state = preview("play", local, null)
        assertEquals(listOf("first", "second", "third"), state.queue.map { it.occurrenceId })
        assertEquals(listOf(1L, 2L, 3L), state.queue.map { it.order })
        assertEquals(1, state.position)
        assertEquals("second", state.current?.occurrenceId)
        assertTrue(state.queue.all { it.name == song.name && it.playbackContext == context })
        assertEquals("second", preview("add", local, null).queue.single().occurrenceId)
    }

    @Test fun unresolvedPlayAndAddUseTheTappedSongAndNeverPresentAnIdOrAnotherTrack() {
        for (kind in listOf("play", "add")) {
            val row = preview(kind, null, song).queue.single()
            assertEquals(song.name, row.name)
            assertEquals(song.artists, row.artists)
            assertEquals(song.duration, row.duration, 0.0)
            assertTrue(ref.matches(row))
            assertTrue(preview(kind, null, song.copy(id = "other")).queue.single().name.isEmpty())
            assertTrue(preview(kind, null, null).queue.single().name.isEmpty())
        }
    }
}
