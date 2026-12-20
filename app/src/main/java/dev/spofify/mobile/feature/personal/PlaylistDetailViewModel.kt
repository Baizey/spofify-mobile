package dev.spofify.mobile.feature.personal

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.core.playback.PlaybackContext
import dev.spofify.mobile.playback.LivePersonal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class PlaylistDetailState(
    val summary: PersonalPlaylistSummary? = null,
    val rows: List<PlaylistSong> = emptyList(),
    val context: PlaybackContext? = null,
    val loaded: Boolean = false,
    val canSaveOnline: Boolean = false,
    val showEmpty: Boolean = false,
    val filter: String = "",
    val message: String? = null,
    val deleted: Boolean = false,
    val canRevalidateOnlineRow: Boolean = false,
    val canEditRules: Boolean = false,
    val canRemoveEntries: Boolean = false,
    val audioConfirmed: Boolean = false,
    val duration: String? = null,
) {
    // A row can lose playback authority during a refresh without losing its recording.
    fun availability(row: PlaylistSong, offline: Boolean, downloaded: Boolean?): String? = when {
        downloaded != false -> null
        offline -> "Not downloaded"
        audioConfirmed && !row.track.hasAudio -> "Unavailable"
        else -> null
    }

    val visibleRows: List<PlaylistSong> by lazy(LazyThreadSafetyMode.NONE) {
        val query = filter.trim()
        if (query.isEmpty()) rows else rows.filter { row -> row.track.name.contains(query, ignoreCase = true) ||
            row.track.artists.any { it.name.contains(query, ignoreCase = true) } }
    }
    val noMatches: Boolean get() = loaded && filter.isNotBlank() && visibleRows.isEmpty()
    val canEdit: Boolean get() = summary != null && (loaded || summary.invalidRecipe || canEditRules) && !deleted
    fun canRename(original: PersonalPlaylistSummary) =
        summary?.revision == original.revision && summary.capabilities.editMetadata
    fun canDelete(original: PersonalPlaylistSummary) =
        summary?.revision == original.revision && summary.capabilities.delete
}

internal class PlaylistDetailViewModel(private val source: LivePersonal, private val id: String) : ViewModel() {
    private val mutable = MutableStateFlow(PlaylistDetailState())
    val state = mutable.asStateFlow()

    init {
        viewModelScope.launch {
            source.replica.view.collect { snapshot ->
                val summary = snapshot.playlists.firstOrNull { it.id == id }
                if (summary == null) {
                    if (snapshot.ready) mutable.value = PlaylistDetailState(filter = mutable.value.filter,
                        deleted = id in snapshot.deletedPlaylists,
                        message = when (snapshot.syncIssue) {
                            PersonalSyncIssue.RETRYING -> null
                            PersonalSyncIssue.UNAVAILABLE -> "Playlist unavailable."
                            null -> "Not saved on this device."
                        })
                    return@collect
                }
                val detail = snapshot.details[id]
                val current = detail?.hasContinuity == true && detail.revision == summary.revision
                val shared = id in snapshot.sharedPlayablePlaylistIds
                val derived = summary.kind == PersonalPlaylistKind.DERIVED
                val rows = detail?.rows.orEmpty().map { row ->
                    PlaylistSong(row.id, row.position, row.track, entryId = row.id.takeUnless { derived },
                        occurrenceId = row.id.takeIf { derived })
                }
                mutable.value = mutable.value.copy(summary = summary, rows = rows, loaded = detail != null, deleted = false,
                    duration = playlistDuration(summary, detail),
                    audioConfirmed = snapshot.playbackOnline && shared && current && id !in snapshot.failedDetails,
                    canSaveOnline = shared,
                    canRemoveEntries = summary.capabilities.editEntries && current,
                    canEditRules = snapshot.connected && !snapshot.personalUnavailable && id in snapshot.definitions,
                    canRevalidateOnlineRow = id in snapshot.revalidatableManualPlaylistIds,
                    showEmpty = !snapshot.personalUnavailable && detail?.rows?.isEmpty() == true && (!derived || detail.hasContinuity),
                    message = when {
                        summary.invalidRecipe -> "This playlist’s rules are no longer valid."
                        snapshot.syncIssue == PersonalSyncIssue.UNAVAILABLE || id in snapshot.failedDetails ->
                            if (rows.isEmpty()) "Playlist unavailable." else "Couldn’t update playlist."
                        snapshot.personalUnavailable -> null
                        derived && snapshot.connected && summary.evaluationState == PersonalEvaluationState.ERROR ->
                            "Playlist update unavailable."
                        derived && snapshot.connected && detail == null -> "Updating playlist…"
                        snapshot.ready && !snapshot.connected && detail == null -> "Not saved on this device."
                        else -> null
                    },
                    context = detail?.let { playlistContext(summary) })
            }
        }
    }

    fun watch() = source.watch(id)

    fun filter(value: String) { mutable.value = mutable.value.copy(filter = value) }

    // A sheet may outlive both its rendered revision and a loss of edit authority.
    private fun current() = source.replica.view.value.takeIf { it.connected }?.playlists?.firstOrNull { it.id == id }

    fun rename(original: PersonalPlaylistSummary, name: String, description: String) =
        current()?.let { it.revision == original.revision && it.capabilities.editMetadata } == true &&
            source.command(PersonalIntent("renamePlaylist", playlistId = id, name = name, description = description))

    fun remove(row: PlaylistSong): Boolean {
        val entryId = row.entryId ?: return false
        val list = current() ?: return false
        val detail = source.replica.view.value.details[id] ?: return false
        if (!list.capabilities.editEntries || !detail.hasContinuity || detail.revision != list.revision ||
            detail.rows.none { it.id == entryId && it.track.id == row.track.id }) return false
        return source.command(PersonalIntent("removeEntry", playlistId = id, entryId = entryId))
    }

    fun delete(original: PersonalPlaylistSummary) =
        current()?.let { it.revision == original.revision && it.capabilities.delete } == true &&
            source.command(PersonalIntent("deletePlaylist", playlistId = id))
}
