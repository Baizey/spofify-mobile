package dev.spofify.mobile.feature.personal

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.playback.LivePersonal
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class PlaylistsState(
    val items: List<PersonalPlaylistSummary> = emptyList(),
    val loaded: Boolean = false,
    val canCreate: Boolean = false,
    val message: String? = null,
    val addSent: Long = 0,
    val syncing: Boolean = false,
    val library: PlaylistLibrary = PlaylistLibrary(PersonalReplicaView()),
    val savingLayout: Boolean = false,
    val notice: LayoutNotice? = null,
) {
    val canEditLayout get() = canCreate && !savingLayout
}

internal class LayoutNotice(val text: String, val undo: PlaylistLayout? = null, val reveal: String? = null)

private data class LayoutWrite(val proposal: PlaylistLayout, val success: LayoutNotice)

internal class PlaylistsViewModel(private val source: LivePersonal, private val manualOnly: Boolean = false) : ViewModel() {
    private val mutable = MutableStateFlow(PlaylistsState())
    val state = mutable.asStateFlow()
    private var pending: LayoutWrite? = null
    private var deadline: Job? = null

    init {
        viewModelScope.launch {
            source.replica.view.collect { snapshot ->
                val rows = snapshot.playlists.filter { !manualOnly || it.kind == PersonalPlaylistKind.MANUAL }
                val library = if (manualOnly) mutable.value.library else PlaylistLibrary(snapshot)
                val notice = updateLayoutNotice(snapshot)
                mutable.value = mutable.value.copy(items = naturalPlaylistOrder(rows), loaded = snapshot.ready,
                    library = library, savingLayout = pending != null, notice = notice,
                    canCreate = snapshot.connected, syncing = snapshot.syncIssue == PersonalSyncIssue.RETRYING, message = when {
                        snapshot.syncIssue == PersonalSyncIssue.UNAVAILABLE ->
                            if (rows.isEmpty()) "Playlists unavailable." else "Playlists are read-only."
                        !snapshot.ready || snapshot.personalUnavailable -> null
                        !snapshot.listsKnown -> "Playlists not saved on this device."
                        !snapshot.listsComplete && manualOnly && rows.isEmpty() -> "No manual playlists in the available list."
                        else -> null
                    })
            }
        }
    }

    private fun updateLayoutNotice(view: PersonalReplicaView): LayoutNotice? {
        val write = pending
        if (write == null) return mutable.value.notice?.takeIf {
            it.undo == null || view.connected && it.undo.revision == view.layout.revision
        }
        if (view.connected && view.layout.revision == write.proposal.revision) return null
        deadline?.cancel()
        pending = null
        return when {
            !view.connected -> LayoutNotice("Order not confirmed.")
            view.layout.revision == write.proposal.revision + 1 && view.layout.rows == write.proposal.rows -> write.success
            else -> LayoutNotice("Playlists changed on another device.")
        }
    }

    /** Send exactly once against the layout shown when the gesture or folder sheet began. */
    fun editLayout(proposal: PlaylistLayout?, message: String, reveal: String? = null, undoable: Boolean = true): Boolean {
        val before = mutable.value.library.layout
        val live = source.replica.view.value
        if (manualOnly || pending != null || proposal == null || !proposal.isValid() || proposal == before) return false
        if (!live.connected || before.revision != proposal.revision || before != live.layout.arranged(live.playlists)) {
            mutable.value = mutable.value.copy(notice = LayoutNotice("Order changed. Edit not sent."))
            return false
        }
        val undo = if (undoable) before.copy(revision = before.revision + 1) else null
        val write = LayoutWrite(proposal, LayoutNotice(message, undo, reveal))
        pending = write
        mutable.value = mutable.value.copy(savingLayout = true, notice = null)
        if (!source.command(PersonalIntent("setPlaylistLayout", layout = proposal))) {
            pending = null
            mutable.value = mutable.value.copy(savingLayout = false, notice = LayoutNotice("Order couldn’t be sent."))
            return false
        }
        deadline = viewModelScope.launch {
            delay(10_000)
            if (pending === write) {
                pending = null
                mutable.value = mutable.value.copy(savingLayout = false, notice = LayoutNotice("Order not confirmed."))
            }
        }
        return true
    }

    fun undo(notice: LayoutNotice) {
        if (mutable.value.notice !== notice) return
        editLayout(notice.undo?.arranged(mutable.value.items), "Order restored", undoable = false)
    }

    fun dismiss(notice: LayoutNotice) {
        if (mutable.value.notice === notice) mutable.value = mutable.value.copy(notice = null)
    }

    fun refresh() = source.refreshAccount()

    fun create(name: String, description: String) = source.replica.view.value.connected &&
        source.command(PersonalIntent("createPlaylist", name = name, description = description))

    fun add(trackId: String, summary: PersonalPlaylistSummary) {
        val live = source.replica.view.value
        val target = live.playlists.firstOrNull { it.id == summary.id } ?: return
        if (!live.connected || !summary.capabilities.addTracks || target.kind != PersonalPlaylistKind.MANUAL ||
            !target.capabilities.addTracks) return
        if (source.command(PersonalIntent("addEntry", playlistId = summary.id, trackId = trackId))) {
            mutable.value = mutable.value.copy(addSent = mutable.value.addSent + 1)
        }
    }
}
