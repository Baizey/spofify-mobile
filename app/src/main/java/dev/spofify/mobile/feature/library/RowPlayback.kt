package dev.spofify.mobile.feature.library

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.playback.PlaybackContext
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.playback.AccountMusic
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.PLAYBACK_ACTION_UNAVAILABLE
import dev.spofify.mobile.playback.PlaybackGestureContext
import dev.spofify.mobile.playback.PlayerPresentation
import dev.spofify.mobile.playback.project

/** Facts used by browse rows. Playback clocks and decoder samples stay in the player.
 * The current-recording cue is delivered independently by LocalCurrentTrackCue. */
internal data class RowPlayback(
    val canLoadTrack: Boolean,
    val onlineReady: Boolean,
    val gestureContext: PlaybackGestureContext,
    val stateVersion: Long?,
    val isolatedOutput: Boolean,
) {
    val offline get() = gestureContext.offline
    val requiresDownloadedRecording get() = offline || isolatedOutput

    // Play can switch to shared output after reconnect. Queue edits still target the private queue.
    fun canQueueTrack(downloaded: Boolean?) = canLoadTrack && (!requiresDownloadedRecording || downloaded == true)
}

internal fun PlayerPresentation.forRows() = RowPlayback(
    canLoadTrack, onlineReady, gestureContext, view.snapshot?.stateVersion, view.isolatedOutput,
)

@Composable
internal fun AppPlayback.observeRows(): RowPlayback = observeState().project { it.forRows() }.value

@Composable
internal fun AccountMusic.observeVerifiedDownloads() = key(this) { verifiedDownloads.collectAsStateWithLifecycle().value }

internal fun MusicItem.canQueue(player: RowPlayback?, verifiedDownloads: Set<String>?): Boolean = when (kind) {
    MusicKind.TRACK -> hasAudio && player?.canQueueTrack(verifiedDownloads?.contains(id)) == true
    MusicKind.ALBUM, MusicKind.ARTIST -> canPlay() && player?.canLoadTrack == true
}

internal fun queueMusicItem(item: MusicItem, playback: AppPlayback?, verifiedDownloads: Set<String>?,
    notice: (String?) -> Unit, context: PlaybackContext? = null, next: Boolean = false) {
    val sent = when {
        playback == null || !item.canQueue(playback.presentation.forRows(), verifiedDownloads) -> false
        item.kind == MusicKind.TRACK -> playback.queueTrack(PlaybackTrackReference(item.id), context, next, preview = item)
        else -> playback.queueCollection(context ?: requireNotNull(item.collectionContext()), next)
    }
    notice(if (sent) null else PLAYBACK_ACTION_UNAVAILABLE)
}
