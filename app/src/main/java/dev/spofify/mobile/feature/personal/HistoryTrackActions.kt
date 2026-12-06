package dev.spofify.mobile.feature.personal

import dev.spofify.mobile.core.personal.PersonalTrack
import dev.spofify.mobile.feature.library.activateTrackRow
import dev.spofify.mobile.playback.AppPlayback

/** Shared by Track-ranked History lists, not by ranks that open artist/album details. */
internal fun playHistoryTrack(
    track: PersonalTrack,
    orderedTrackIds: List<String>,
    playback: AppPlayback?,
    openDetails: (() -> Unit)?,
    notice: (String?) -> Unit,
) {
    val player = playback?.presentation
    if (!track.hasAudio && player?.view?.offline == true) {
        notice("This song isn’t downloaded.")
        return
    }
    activateTrackRow(track.id, track.hasAudio && player?.canLoadTrack == true,
        play = { playback?.playOrderedTrack(it.id, orderedTrackIds) }, openDetails = openDetails, notice = notice)
}
