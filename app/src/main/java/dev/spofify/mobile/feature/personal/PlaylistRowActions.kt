package dev.spofify.mobile.feature.personal

import dev.spofify.mobile.core.playback.PlaybackContext
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.playback.PLAYBACK_ACTION_UNAVAILABLE
import dev.spofify.mobile.feature.library.RowPlayback

/** Context labels and positions can change while a song's playlist picker is open. */
internal data class PlaylistSongSelection(val identity: String, val trackId: String) {
    fun resolve(rows: List<PlaylistSong>) = rows.firstOrNull { it.identity == identity && it.track.id == trackId }
}

private fun playlistRowFailure(state: PlaylistDetailState, row: PlaylistSong, player: RowPlayback, downloaded: Boolean?,
    offlineConfirmed: Boolean = false): String? {
    if (state.deleted || state.context == null) return PLAYBACK_ACTION_UNAVAILABLE
    if (state.summary?.capabilities?.play != true && !(player.onlineReady && state.canRevalidateOnlineRow))
        return PLAYBACK_ACTION_UNAVAILABLE
    if (player.offline && downloaded == false) return if (offlineConfirmed) "Not available offline" else "Still connecting"
    if (!row.track.hasAudio) return if (state.audioConfirmed && downloaded == false) "Audio unavailable" else PLAYBACK_ACTION_UNAVAILABLE
    return if (row.reference(state.context) == null) PLAYBACK_ACTION_UNAVAILABLE else null
}

internal fun canPlayPlaylistRow(state: PlaylistDetailState, row: PlaylistSong, player: RowPlayback?, downloaded: Boolean?): Boolean =
    player?.canLoadTrack == true && row in state.rows && playlistRowFailure(state, row, player, downloaded) == null

internal fun canQueuePlaylistRow(state: PlaylistDetailState, row: PlaylistSong, player: RowPlayback?, downloaded: Boolean?): Boolean =
    row in state.rows && canQueueVisibleRow(state, row, player, downloaded)

// Lazy list items are already drawn from state.rows. Avoid scanning the playlist for every visible
// song during a fling. Menu actions and gesture dispatch still verify membership at execution.
internal fun canQueueVisibleRow(state: PlaylistDetailState, row: PlaylistSong, player: RowPlayback?, downloaded: Boolean?): Boolean =
    player?.canQueueTrack(downloaded) == true && playlistRowFailure(state, row, player, downloaded) == null &&
        // An add cannot target Go's queue while the recovered socket retains a private queue.
        (!player.isolatedOutput || state.summary?.capabilities?.play == true)

/** A refusal to play a playlist occurrence does not establish that its recording is missing. */
internal fun activatePlaylistRow(
    state: PlaylistDetailState,
    row: PlaylistSong,
    player: RowPlayback?,
    downloaded: Boolean?,
    offlineConfirmed: Boolean = false,
    play: (PlaybackTrackReference, PlaybackContext) -> Boolean,
    openDetails: () -> Unit,
): String? {
    if (row !in state.rows) return PLAYBACK_ACTION_UNAVAILABLE
    if (player?.canLoadTrack != true) {
        if (!row.track.hasAudio) return PLAYBACK_ACTION_UNAVAILABLE
        openDetails()
        return null
    }
    playlistRowFailure(state, row, player, downloaded, offlineConfirmed)?.let { return it }
    val context = requireNotNull(state.context)
    val reference = requireNotNull(row.reference(context))
    return if (play(reference, context)) null else PLAYBACK_ACTION_UNAVAILABLE
}
