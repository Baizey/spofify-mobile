package dev.spofify.mobile.feature.personal

import dev.spofify.mobile.core.playback.PlaybackContext
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.playback.PLAYBACK_ACTION_UNAVAILABLE
import dev.spofify.mobile.playback.PlayerPresentation

internal fun playlistPlaybackNotice(state: PlaylistDetailState, action: String?, player: String?): String? =
    if (state.summary?.invalidRecipe == true) state.message ?: action ?: player
    else action ?: state.message ?: player

/** A refusal to play a playlist occurrence does not establish that its recording is missing. */
internal fun activatePlaylistRow(
    state: PlaylistDetailState,
    row: PlaylistSong,
    player: PlayerPresentation?,
    downloaded: Boolean?,
    play: (PlaybackTrackReference, PlaybackContext) -> Boolean,
    openDetails: () -> Unit,
): String? {
    if (row !in state.rows) return PLAYBACK_ACTION_UNAVAILABLE
    if (player?.canLoadTrack != true) {
        if (!row.track.hasAudio) return PLAYBACK_ACTION_UNAVAILABLE
        openDetails()
        return null
    }
    val context = state.context ?: return PLAYBACK_ACTION_UNAVAILABLE
    if (state.summary?.capabilities?.play != true) return PLAYBACK_ACTION_UNAVAILABLE
    if (player.view.offline && downloaded == false) return "Not available offline"
    if (!row.track.hasAudio) return "Audio unavailable"
    val reference = row.reference(context) ?: return PLAYBACK_ACTION_UNAVAILABLE
    return if (play(reference, context)) null else PLAYBACK_ACTION_UNAVAILABLE
}
