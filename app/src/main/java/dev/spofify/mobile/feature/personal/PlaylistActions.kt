package dev.spofify.mobile.feature.personal

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.core.personal.PersonalPlaylistKind
import dev.spofify.mobile.core.personal.PersonalPlaylistSummary
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.project
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.playback.AccountMusic

/** Shared playlist menu for the list and detail screens. */
@Composable
internal fun PlaylistCollectionSheet(
    state: PlaylistDetailState,
    playable: Boolean,
    music: AccountMusic?,
    onPlay: () -> Unit,
    onQueue: () -> Unit,
    onEdit: () -> Unit,
    onRules: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val summary = state.summary
    val offline = music?.offlinePlaylists
    val wanted = offline?.wanted?.collectAsStateWithLifecycle()?.value
    val pending = offline?.pending?.collectAsStateWithLifecycle()?.value.orEmpty()
    val checked = summary?.id in wanted.orEmpty()
    val connected = music?.canManageDownloads?.collectAsStateWithLifecycle()?.value == true
    SpofifySheet(onDismiss) {
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 22.dp)) {
            item("heading") {
                SheetHeading(summary?.name ?: "Playlist")
                PersonalStatus(false, state.message)
            }
            if (state.rows.isNotEmpty() || summary?.trackCount?.let { it > 0 } == true) {
                item("play") { SheetAction("Play now", SpofifyGlyph.Play, playable, onPlay) }
                item("queue") { SheetAction("Queue", SpofifyGlyph.Queue, playable, onQueue) }
            }
            if (summary != null) {
                item("library") { SheetGroup("Library") }
                if (offline != null) item("save-offline") {
                    val enabled = wanted != null && summary.id !in pending && (checked || connected && state.canSaveOnline)
                    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp)
                        .toggleable(checked, enabled = enabled, role = Role.Switch) { music.setPlaylistOffline(summary.id, it) }
                        .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        SpofifyIcon(SpofifyGlyph.Down, null, Modifier.size(22.dp))
                        Text("Save for offline", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        SpofifySwitchIndicator(checked, enabled)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
                if (summary.kind == PersonalPlaylistKind.MANUAL && summary.capabilities.editMetadata) {
                    item("edit") { SheetAction("Edit details", SpofifyGlyph.Edit, state.canEdit, onEdit) }
                }
                if (summary.kind == PersonalPlaylistKind.DERIVED && summary.capabilities.editDefinition) {
                    item("rules") { SheetAction("Edit rules", SpofifyGlyph.Edit, state.canEditRules, onRules) }
                }
                if (summary.capabilities.delete) item("delete") {
                    SheetAction("Delete playlist", SpofifyGlyph.Trash, state.canEdit, onDelete)
                }
            }
        }
    }
}

/** A summary's More sheet resolves fresh action authority before enabling musical actions. */
@Composable
internal fun PlaylistSummaryActions(
    api: LivePersonal,
    summary: PersonalPlaylistSummary,
    playback: AppPlayback?,
    music: AccountMusic?,
    onRules: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val id = summary.id
    val owner = requireNotNull(LocalViewModelStoreOwner.current)
    val model: PlaylistDetailViewModel = viewModel(owner, key = "playlist-menu-${System.identityHashCode(api)}-$id",
        factory = viewModelFactory { initializer { PlaylistDetailViewModel(api, id) } })
    val state by model.state.collectAsStateWithLifecycle()
    val ready = playback?.observeState()?.project { it.canLoadTrack }?.value == true
    val context = state.context
    val playable = ready && context != null &&
        state.rows.isNotEmpty() && state.summary?.capabilities?.play == true
    var editing by remember { mutableStateOf<PersonalPlaylistSummary?>(null) }
    var deleting by remember { mutableStateOf<PersonalPlaylistSummary?>(null) }
    DisposableEffect(model) {
        val watch = model.watch()
        onDispose { watch.close() }
    }
    LaunchedEffect(state.deleted) { if (state.deleted) onDismiss() }
    when {
        editing != null -> {
            val original = requireNotNull(editing)
            PlaylistNameSheet("Edit details", original.name, original.description, state.canRename(original),
                onDismiss = { editing = null }) { name, description -> model.rename(original, name, description) }
        }
        deleting != null -> {
            val original = requireNotNull(deleting)
            PersonalConfirmSheet("Delete playlist?", "This removes the playlist, not the songs.", "Delete",
                enabled = state.canDelete(original), onDismiss = { deleting = null }) {
                if (model.delete(original)) deleting = null
            }
        }
        else -> PlaylistCollectionSheet(if (state.summary == null) state.copy(summary = summary) else state, playable, music,
            onPlay = {
                if (context != null && playback?.playCollection(context) == true) onDismiss()
            },
            onQueue = {
                if (context != null && playback?.queueCollection(context) == true) onDismiss()
            },
            onRules = { onDismiss(); onRules(id) },
            onEdit = { editing = state.summary }, onDelete = { deleting = state.summary },
            onDismiss = onDismiss)
    }
}
