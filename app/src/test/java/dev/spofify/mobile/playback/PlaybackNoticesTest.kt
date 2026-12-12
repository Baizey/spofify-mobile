package dev.spofify.mobile.playback

import androidx.media3.common.PlaybackException
import dev.spofify.mobile.core.auth.AuthFailure
import dev.spofify.mobile.core.http.MissingTrackAudio
import dev.spofify.mobile.core.playback.PlaybackConnectionState
import dev.spofify.mobile.core.playback.PlaybackView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackNoticesTest {
    @Test fun onlyLocalMediaEvidenceNamesUnavailableAudio() {
        assertEquals("Audio unavailable", playbackFailureNotice("media"))
        assertEquals("Audio not available offline", playbackFailureNotice("unavailable"))
        assertEquals("Audio output unavailable", playbackFailureNotice("blocked"))
        assertEquals("Paused: connection lost", playbackFailureNotice("connection"))
        assertEquals("Playback failed", playbackFailureNotice("output"))
        assertNull(playbackFailureNotice("failed")) // Command result, never a native failure.
        assertEquals(PLAYBACK_ACTION_UNAVAILABLE, playbackNotice(PlaybackView(
            connection = PlaybackConnectionState.READY, error = "unavailable")))
    }

    @Test fun onlyAuthoritativeMissingAudioAndMalformedMediaArePositiveEvidence() {
        assertEquals("media", nativeAudioFailure(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, MissingTrackAudio()))
        assertEquals("media", nativeAudioFailure(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, null))
        assertEquals("unavailable", nativeAudioFailure(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, OfflineAudioUnavailable()))
        assertEquals("connection", nativeAudioFailure(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, null))
        assertEquals("output", nativeAudioFailure(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, AuthFailure(AuthFailure.Kind.UNAUTHORIZED)))
        assertEquals("output", nativeAudioFailure(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED, null))
        assertEquals("output", nativeAudioFailure(PlaybackException.ERROR_CODE_DECODING_FAILED, null))
        assertEquals("output", nativeAudioFailure(PlaybackException.ERROR_CODE_UNSPECIFIED, null))
    }
}
