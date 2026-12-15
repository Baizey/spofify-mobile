package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.OnlineValidation
import dev.spofify.mobile.core.playback.PlaybackConnectionState
import dev.spofify.mobile.core.playback.PlaybackView

internal const val PLAYBACK_ACTION_UNAVAILABLE = "Playback action unavailable"

internal fun isAccountOffline(manual: Boolean, validation: OnlineValidation) =
    manual || validation == OnlineValidation.UNAVAILABLE

internal fun playbackStatus(view: PlaybackView): String? = when {
    view.superseded -> "Playback connection replaced"
    view.connection == PlaybackConnectionState.CLOSED -> "Playback unavailable"
    view.offlineConfirmed -> "Offline"
    else -> null
}

internal fun commandFailure(view: PlaybackView): String? =
    PLAYBACK_ACTION_UNAVAILABLE.takeIf { view.error == "failed" || view.error == "unavailable" }

internal fun playbackNotice(view: PlaybackView): String? = playbackStatus(view) ?: commandFailure(view)

internal fun playbackFailureNotice(error: String?): String? = when (error) {
    "blocked" -> "Audio output unavailable"
    "connection" -> "Paused: connection lost"
    "output" -> "Playback failed"
    "unavailable" -> "Audio not available offline"
    "media" -> "Audio unavailable"
    else -> null
}
