package dev.spofify.mobile.playback

import androidx.media3.common.PlaybackException
import dev.spofify.mobile.core.auth.AuthFailure
import dev.spofify.mobile.core.http.MissingTrackAudio
import dev.spofify.mobile.core.http.TransientAudioLoadFailure
import java.io.IOException

internal class OfflineAudioUnavailable : IOException("Audio unavailable offline")

/** Media3 failure is not itself evidence that the owner's recording is absent or malformed. */
internal fun nativeAudioFailure(errorCode: Int, failure: Throwable?): String {
    val causes = generateSequence(failure) { it.cause }.take(16).toList()
    return when {
        errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            causes.any { it is TransientAudioLoadFailure } -> "connection"
        causes.any { it is AuthFailure } -> "output"
        causes.any { it is OfflineAudioUnavailable } -> "unavailable"
        causes.any { it is MissingTrackAudio } || errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED -> "media"
        else -> "output"
    }
}
