package dev.spofify.mobile.feature.personal

import dev.spofify.mobile.core.personal.PersonalTrack
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.feature.library.activateTrackRow
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.feature.library.RowPlayback
import dev.spofify.mobile.feature.library.forRows

/** null is unverified inventory, not evidence that a download is absent. */
internal data class HistoryTrackAccess(val workOffline: Boolean = false, val verifiedDownloads: Set<String>? = null) {
    fun canPlay(id: String, hasAudio: Boolean, player: RowPlayback?): Boolean {
        if (player?.canLoadTrack != true || workOffline && !player.offline) return false
        return if (player.offline) verifiedDownloads?.contains(id) == true else hasAudio
    }

    fun badge(id: String, metadataKnown: Boolean = true): String? =
        "Not downloaded".takeIf { metadataKnown && workOffline && verifiedDownloads?.contains(id) == false }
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
