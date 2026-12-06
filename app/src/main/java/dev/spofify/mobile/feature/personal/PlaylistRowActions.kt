package dev.spofify.mobile.feature.personal

import dev.spofify.mobile.core.playback.PlaybackContext
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.playback.PLAYBACK_ACTION_UNAVAILABLE
import dev.spofify.mobile.playback.PlayerPresentation

internal fun playlistPlaybackNotice(state: PlaylistDetailState, action: String?, player: String?): String? =
    if (state.summary?.invalidRecipe == true) state.message ?: action ?: player
    else action ?: state.message ?: player

private fun playlistRowFailure(state: PlaylistDetailState, row: PlaylistSong, player: PlayerPresentation, downloaded: Boolean?): String? {
    if (state.deleted || row !in state.rows || state.context == null) return PLAYBACK_ACTION_UNAVAILABLE
    if (state.summary?.capabilities?.play != true && !(player.onlineReady && state.canRevalidateOnlineRow))
        return PLAYBACK_ACTION_UNAVAILABLE
    if (player.view.offline && downloaded == false) return "Not available offline"
    if (!row.track.hasAudio) return "Audio unavailable"
    return if (row.reference(state.context) == null) PLAYBACK_ACTION_UNAVAILABLE else null
}

internal fun canPlayPlaylistRow(state: PlaylistDetailState, row: PlaylistSong, player: PlayerPresentation?, downloaded: Boolean?): Boolean =
    player?.canLoadTrack == true && playlistRowFailure(state, row, player, downloaded) == null

internal fun canQueuePlaylistRow(state: PlaylistDetailState, row: PlaylistSong, player: PlayerPresentation?, downloaded: Boolean?): Boolean =
    canPlayPlaylistRow(state, row, player, downloaded) &&
        // An add cannot target Go's queue while the recovered socket retains a private queue.
        (player?.view?.isolatedOutput != true || state.summary?.capabilities?.play == true)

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
    playlistRowFailure(state, row, player, downloaded)?.let { return it }
    val context = requireNotNull(state.context)
    val reference = requireNotNull(row.reference(context))
    return if (play(reference, context)) null else PLAYBACK_ACTION_UNAVAILABLE
}
