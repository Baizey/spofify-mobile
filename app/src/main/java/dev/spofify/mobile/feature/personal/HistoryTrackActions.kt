package dev.spofify.mobile.feature.personal

import androidx.compose.runtime.Composable
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.personal.PersonalTrack
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.designsystem.LocalActionNotice
import dev.spofify.mobile.feature.library.NavigateMusic
import dev.spofify.mobile.feature.library.RowPlayback
import dev.spofify.mobile.feature.library.TrackCoverPreference
import dev.spofify.mobile.feature.library.activateTrackRow
import dev.spofify.mobile.feature.library.forRows
import dev.spofify.mobile.feature.library.observeRows
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.playback.PLAYBACK_ACTION_UNAVAILABLE

/** Recent and Top lay out index zero at the bottom. Play the full window from top to bottom. */
internal fun <T> daybookPlaybackIds(rows: List<T>, trackId: (T) -> String): List<String> =
    rows.asReversed().map(trackId)

/** null is unverified inventory, not evidence that a download is absent. */
internal data class HistoryTrackAccess(val workOffline: Boolean = false, val verifiedDownloads: Set<String>? = null) {
    fun canPlay(id: String, hasAudio: Boolean, player: RowPlayback?): Boolean {
        if (player?.canLoadTrack != true || workOffline && !player.offline) return false
        return if (player.offline) verifiedDownloads?.contains(id) == true else hasAudio
    }

    fun canQueue(id: String, hasAudio: Boolean, player: RowPlayback?): Boolean =
        canPlay(id, hasAudio, player) && player?.canQueueTrack(verifiedDownloads?.contains(id)) == true

    fun badge(id: String, metadataKnown: Boolean = true): String? =
        "Not downloaded".takeIf { metadataKnown && workOffline && verifiedDownloads?.contains(id) == false }
}

internal fun queueHistoryTrack(item: MusicItem, playback: AppPlayback?, access: HistoryTrackAccess,
    notice: (String?) -> Unit, next: Boolean = false) {
    val sent = playback != null && access.canQueue(item.id, item.hasAudio, playback.presentation.forRows()) &&
        playback.queueTrack(PlaybackTrackReference(item.id), next = next, preview = item)
    notice(if (sent) null else PLAYBACK_ACTION_UNAVAILABLE)
}

/** A sheet belongs to the selected recording, never to its position in a changing list. */
@Composable
internal fun HistorySongActions(
    api: LivePersonal?, selection: MusicItem, current: MusicItem?, metadataMissing: Boolean,
    orderedTrackIds: List<String>, loader: ImageLoader, playback: AppPlayback?, access: HistoryTrackAccess,
    navigate: NavigateMusic, onDismiss: () -> Unit,
) {
    val player = playback?.observeRows()
    val notice = LocalActionNotice.current
    // A snapshot can identify an open draft, not authorize playback or writes after removal.
    val track = current ?: selection
    val playable = current != null && access.canPlay(track.id, track.hasAudio, player)
    PersonalSongActions(api, track, loader, playable, metadataMissing,
        queueable = current != null && access.canQueue(track.id, track.hasAudio, player),
        onPlay = { playHistoryTrack(track, orderedTrackIds, playback, null, notice, access, player) },
        onQueue = { queueHistoryTrack(track, playback, access, notice) },
        onPlayNext = { queueHistoryTrack(track, playback, access, notice, next = true) },
        onNavigate = navigate, onDismiss = onDismiss,
        cover = TrackCoverPreference.Retained(access.workOffline || player?.requiresDownloadedRecording == true),
        addable = current != null && !access.workOffline && !metadataMissing && track.hasAudio)
}

/** Shared by Track-ranked History lists, not by ranks that open artist/album details. */
internal fun playHistoryTrack(
    track: PersonalTrack,
    orderedTrackIds: List<String>,
    playback: AppPlayback?,
    openDetails: (() -> Unit)?,
    notice: (String?) -> Unit,
    access: HistoryTrackAccess = HistoryTrackAccess(),
    shownPlayer: RowPlayback? = playback?.presentation?.forRows(),
) = playHistoryTrack(track.musicItem(), orderedTrackIds, playback, openDetails, notice, access, shownPlayer)

internal fun playHistoryTrack(
    item: MusicItem,
    orderedTrackIds: List<String>,
    playback: AppPlayback?,
    openDetails: (() -> Unit)?,
    notice: (String?) -> Unit,
    access: HistoryTrackAccess,
    shownPlayer: RowPlayback? = playback?.presentation?.forRows(),
) {
    activateTrackRow(item.id, access.canPlay(item.id, item.hasAudio, shownPlayer),
        play = { playback?.playOrderedTrack(item, orderedTrackIds) }, openDetails = openDetails, notice = notice,
        connectionLost = { playback?.lostConnectionSince(shownPlayer?.onlineReady == true) == true })
}
