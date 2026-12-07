package dev.spofify.mobile.core.library

import dev.spofify.mobile.core.offline.OfflineCollectionKind
import dev.spofify.mobile.core.offline.OfflineCollectionRef
import dev.spofify.mobile.core.offline.OfflineParser
import dev.spofify.mobile.core.personal.PersonalArtist
import dev.spofify.mobile.core.personal.PersonalTrack
import dev.spofify.mobile.core.playback.PlaybackArtist
import dev.spofify.mobile.core.playback.PlaybackTrack
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class AlbumArtistContractTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val fields = """"id":"track","name":"Song","artists":[{"id":"","name":"Shared"},{"id":"other","name":"Shared"}]"""
    private val track = """$fields,"kind":"track","hasAudio":true,"coverage":{"tracks":1,"inLibrary":1,"albums":1}"""
    private val queue = """$fields,"albumId":"album","albumName":"Release","duration":1.0,"key":1,"order":0,"intent":"low""""
    private val owner = AlbumArtist("exact-owner", "Shared")
    private val valid = """, "albumArtist":{"id":"exact-owner","name":"Shared"}"""

    private fun library(input: String) = projectMusicItem(json.decodeFromString<MusicItemWire>(input))
    private fun search(input: String) = PositiveMusicItemProjection.decode(json.parseToJsonElement(input))
    private fun personal(input: String) = json.decodeFromString<PersonalTrack>(input)
    private fun playback(input: String) = json.decodeFromString<PlaybackTrack>(input)
    private fun offline(input: String) = OfflineParser.page("""
        {"version":1,"playlist":{"id":"list","kind":"manual","name":"List","description":"","revision":1},
        "fence":"fixture","items":[{"occurrenceId":"row","position":0,"track":$input}],
        "total":1,"recordedAudioTotal":1,"limit":100,"nextCursor":null}
    """.trimIndent().encodeToByteArray(), OfflineCollectionRef(OfflineCollectionKind.PLAYLIST, "list"), 0, 100)
        .items.single().track

    @Test fun allTrackReadersPreserveTheFieldSeparatelyAndOmitItWhenAbsent() {
        val input = "{$track$valid}"
        val authored = listOf(Artist("", "Shared"), Artist("other", "Shared"))
        for (item in listOf(library(input), search(input))) {
            assertEquals(owner, item.albumArtist)
            assertEquals(authored, item.artists)
        }
        val personal = personal(input)
        assertEquals(owner, personal.albumArtist)
        assertEquals(authored.map { PersonalArtist(it.id, it.name) }, personal.artists)
        assertEquals(personal, offline(input))
        assertEquals(personal, Json.decodeFromString<PersonalTrack>(Json.encodeToString(personal)))
        val playback = playback("{$queue$valid}")
        assertEquals(owner, playback.albumArtist)
        assertEquals(authored.map { PlaybackArtist(it.name, it.id) }, playback.artists)
        assertEquals(playback, Json.decodeFromString<PlaybackTrack>(Json.encodeToString(playback)))
        assertNull(library("{$track}").albumArtist)
        assertNull(search("{$track}").albumArtist)
        assertNull(offline("{$track}").albumArtist)
        assertFalse("albumArtist" in json.encodeToString(personal("{$track}")))
        assertFalse("albumArtist" in json.encodeToString(playback("{$queue}")))
    }

    @Test fun malformedAlbumArtistFailsEvenWithForwardCompatibleParents() {
        val malformed = listOf("null", "[]", "{}", "\"guess\"", """{"id":"x"}""",
            """{"id":7,"name":"Shared"}""", """{"id":"a","name":false}""",
            """{"id":"","name":"Shared"}""", """{"id":" a ","name":"Shared"}""",
            """{"id":"\ud800","name":"Shared"}""", """{"id":"a","name":"\u0000"}""",
            """{"id":"a","name":"Shared","other":2}""")
        for (value in malformed) {
            val input = "{$track,\"albumArtist\":$value}"
            assertFails("Library $value") { library(input) }
            assertFails("Search $value") { search(input) }
            assertFails("Personal/History $value") { personal(input) }
            assertFails("Offline $value") { offline(input) }
            assertFails("Playback $value") { playback("{$queue,\"albumArtist\":$value}") }
        }
        val nonTrack = "{$track$valid}".replace("\"kind\":\"track\"", "\"kind\":\"album\"")
        assertFails { library(nonTrack) }
        assertFails { search(nonTrack) }
        assertFails { personal(nonTrack) }
    }

    private fun assertFails(message: String = "Malformed field was accepted", block: () -> Any?) {
        assertTrue(message, runCatching(block).isFailure)
    }
}
