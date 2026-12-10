package dev.spofify.mobile.feature.library

import dev.spofify.mobile.core.playback.PlaybackTrackReference

internal const val ROW_CONNECTION_LOST = "Playback connection lost"

/** A playable row is a playback intent, even when that intent can't be sent. */
internal fun activateTrackRow(
    id: String,
    hasAudio: Boolean,
    play: (PlaybackTrackReference) -> Boolean?,
    openDetails: (() -> Unit)?,
    notice: (String?) -> Unit,
    connectionLost: () -> Boolean = { false },
) {
    when {
        hasAudio -> {
            val sent = play(PlaybackTrackReference(id)) == true
            notice(if (!sent && connectionLost()) ROW_CONNECTION_LOST else null)
        }
        openDetails != null -> openDetails()
        else -> notice("Track unavailable.")
    }
}
