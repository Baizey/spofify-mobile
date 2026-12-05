package dev.spofify.mobile.core.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PlaybackContextTest {
    @Test fun accountContextRejectsRetiredKind() {
        assertThrows(IllegalArgumentException::class.java) {
            playbackJson.decodeFromString<PlaybackContext>("""{"kind":"likes","id":"liked-songs","name":"Old"}""")
        }
        for (kind in listOf("album", "artist", "playlist", "derived")) {
            val context = playbackJson.decodeFromString<PlaybackContext>("""{"kind":"$kind","id":"id","name":"Source"}""")
            assertEquals(kind, context.kind)
        }
    }
}
