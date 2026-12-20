package dev.spofify.mobile.feature.personal

import androidx.compose.runtime.mutableStateListOf
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.core.playback.isPublishedQueueKey
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.playback.PlayerPresentation
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun PlayerPresentation.currentPlaylistId(): String? {
    if (!ready) return null
    // A standalone song can follow a downloaded playlist without changing the queue's origin.
    val context = queue?.current?.playbackContext ?: return null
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

/** Only a newer Play supersedes a Play. Swipes are additive, including repeated swipes on the same row. */
internal class PlaylistListen(
    private val scope: CoroutineScope,
    private val api: LivePersonal,
    private val playback: AppPlayback,
    private val notice: (String?) -> Unit,
) {
    private val additions = Mutex()
    private var appended = 0L
    private var pendingPlay: Job? = null
    private val loading = mutableStateListOf<String>()

    fun isLoading(id: String) = id in loading

    fun listen(summary: PersonalPlaylistSummary, queue: Boolean) {
        if (!scope.isActive) return
        if (!queue) {
            pendingPlay?.cancel()
            if (summary.id == playback.presentation.currentPlaylistId()) {
                playback.toggle()
                return
            }
        }
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            loading.add(summary.id)
            try {
                val sent = if (queue) enqueue(summary) else api.startPlaylist(summary, playback, queue = false)
                if (!sent) notice("Playlist unavailable.")
                else if (queue) notice("Queued ${summary.name}")
            } finally { loading.remove(summary.id) }
        }
        if (!queue) pendingPlay = job
    }

    private suspend fun enqueue(summary: PersonalPlaylistSummary): Boolean {
        val target = playback.presentation
        val prior = appended
        return additions.withLock {
            if (!target.sameQueue(playback.presentation, allowFill = appended != prior)) return false
            if (!api.startPlaylist(summary, playback, queue = true)) return false
            appended++
            true
        }
    }
}

/** An earlier append can fill an empty queue, then exchange its preview key for a published one. */
private fun PlayerPresentation.sameQueue(live: PlayerPresentation, allowFill: Boolean = false): Boolean {
    val target = gestureContext
    if (live.gestureContext == target) return true
    if (live.gestureContext.copy(occurrence = target.occurrence, key = target.key) != target) return false
    val before = view.current ?: return allowFill
    val after = live.view.current ?: return false
    return !isPublishedQueueKey(before.key) && isPublishedQueueKey(after.key) &&
        before.id == after.id && before.playbackContext == after.playbackContext
}

/** Resolve only the requested collection. Never play a deferred tap into another queue, output or revision. */
private suspend fun LivePersonal.startPlaylist(summary: PersonalPlaylistSummary, playback: AppPlayback, queue: Boolean): Boolean {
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
    // Confirmation of the previous append advances stateVersion without replacing the queue.
    val sameTarget = if (queue) initial.sameQueue(live) else live.gestureContext == initial.gestureContext &&
        live.view.snapshot?.stateVersion == initial.view.snapshot?.stateVersion
    if (!sameTarget || current.revision != summary.revision || !current.capabilities.play || !canStart(current, live.view.offline)) return false
    return if (queue) playback.queueCollection(playlistContext(current)) else playback.playCollection(playlistContext(current))
}
