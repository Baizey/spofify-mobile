package dev.spofify.mobile.playback

import dev.spofify.mobile.core.playback.PlaybackConnectionState
import dev.spofify.mobile.core.playback.PlaybackView

internal const val PLAYBACK_ACTION_UNAVAILABLE = "Playback action unavailable"

internal fun playbackNotice(view: PlaybackView): String? = when {
    view.superseded -> "Playback connection replaced"
    view.offline -> "Offline"
    view.connection == PlaybackConnectionState.CLOSED -> "Playback unavailable"
    view.error == "failed" || view.error == "unavailable" -> PLAYBACK_ACTION_UNAVAILABLE
    else -> null
}

internal fun playbackFailureNotice(error: String?): String? = when (error) {
    "blocked" -> "Audio output unavailable"
    "connection" -> "Paused: connection lost"
    "output" -> "Playback failed"
    "unavailable" -> "Audio not available offline"
    "media" -> "Audio unavailable"
    else -> null
}
