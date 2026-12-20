package dev.spofify.mobile.feature.personal

import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.playback.PlayerPresentation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal fun PlayerPresentation.currentPlaylistId(): String? {
    if (!ready) return null
    val context = queue?.current?.playbackContext ?: queue?.context ?: return null
    return context.id.takeIf { context.kind == "playlist" || context.kind == "derived" }
}

/** An exact rule summary can be playable on Go before its occurrence IDs are installed locally. */
internal fun LivePersonal.canStart(summary: PersonalPlaylistSummary, offline: Boolean): Boolean {
    if ((summary.trackCount ?: 0) <= 0) return false
    val view = replica.view.value
    if (offline) return summary.capabilities.play && view.details[summary.id]?.rows?.any { it.track.hasAudio } == true
    if (!view.connected || (summary.availableCount ?: 0) <= 0) return false
    if (summary.id in view.sharedPlayablePlaylistIds) return true
    return summary.kind == PersonalPlaylistKind.DERIVED && summary.evaluationState == PersonalEvaluationState.READY &&
        summary.id !in view.failedDetails && replica.snapshots.value.playlists.any {
            it.id == summary.id && it.revision == summary.revision && it.capabilities.play
        }
}

/** Resolve only the requested collection. Never play a deferred tap into another queue, output or revision. */
internal suspend fun LivePersonal.startPlaylist(summary: PersonalPlaylistSummary, playback: AppPlayback, queue: Boolean): Boolean {
    val initial = playback.presentation
    val id = summary.id
    if (!initial.canLoadTrack || !canStart(summary, initial.view.offline)) return false
    if (!initial.view.offline && id !in replica.view.value.sharedPlayablePlaylistIds) {
        watch(id).use {
            withTimeoutOrNull(12_000) {
                replica.view.first { view ->
                    !view.connected || id in view.failedDetails || id in view.sharedPlayablePlaylistIds ||
                        view.playlists.none { it.id == id && it.revision == summary.revision }
                }
            } ?: return false
        }
    }
    val live = playback.presentation
    val current = replica.view.value.playlists.firstOrNull { it.id == id } ?: return false
    if (live.gestureContext != initial.gestureContext || live.view.snapshot?.stateVersion != initial.view.snapshot?.stateVersion ||
        current.revision != summary.revision || !current.capabilities.play || !canStart(current, live.view.offline)) return false
    return if (queue) playback.queueCollection(playlistContext(current)) else playback.playCollection(playlistContext(current))
}
