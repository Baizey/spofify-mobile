package dev.spofify.mobile.feature.personal

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.core.personal.AccountPersonalReplica
import dev.spofify.mobile.core.personal.PlaylistLayout
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.playback.AccountMusic
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.LivePersonal

internal sealed interface PlaylistPanel {
    data object Sort : PlaylistPanel
    data object New : PlaylistPanel
    data object Manual : PlaylistPanel
    data class More(val key: String) : PlaylistPanel
    data class Folder(val layout: PlaylistLayout, val parent: String?, val rename: PlaylistNode? = null) : PlaylistPanel
    data class Dissolve(val layout: PlaylistLayout, val node: PlaylistNode) : PlaylistPanel
}

@Composable
private fun PlaylistOptions(title: String, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    SpofifySheet(dismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp)) {
            SheetHeading(title)
            content()
        }
    }
}

@Composable
internal fun PlaylistPanels(
    panel: PlaylistPanel, show: (PlaylistPanel?) -> Unit, api: LivePersonal, playback: AppPlayback?, music: AccountMusic?,
    model: PlaylistsViewModel, state: PlaylistsState, folder: PlaylistNode?, sort: PlaylistSort,
    onSort: (PlaylistSort) -> Unit, onRules: (String?) -> Unit, onCreated: () -> Unit,
) {
    val dismiss = { show(null) }
    val library = state.library
    val layout = library.layout
    when (panel) {
        PlaylistPanel.Sort -> PlaylistOptions("Sort by", dismiss) {
            Column(Modifier.selectableGroup()) {
                for (choice in PlaylistSort.entries) {
                    val selected = sort == choice
                    val color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).selectable(selected, role = Role.RadioButton) {
                        onSort(choice)
                        dismiss()
                    }, verticalAlignment = Alignment.CenterVertically) {
                        Text(choice.label, Modifier.weight(1f), color = color, style = MaterialTheme.typography.bodyLarge)
                        if (selected) SpofifyIcon(SpofifyGlyph.Check, null, Modifier.size(22.dp), color)
                    }
                }
            }
        }
        PlaylistPanel.New -> PlaylistOptions("New", dismiss) {
            val playlists = state.canCreate && state.items.size < AccountPersonalReplica.PLAYLIST_QUOTA
            if (folder != null) SheetGroup("In Playlists")
            SheetAction("Manual playlist", SpofifyGlyph.Playlists, playlists) { show(PlaylistPanel.Manual) }
            SheetAction("Rule playlist", SpofifyGlyph.Rules, playlists && api.rules != null) {
                dismiss()
                onRules(null)
            }
            if (folder != null) SheetGroup("In ${folder.name}")
            SheetAction("Folder", SpofifyGlyph.Folder, state.canEditLayout && library.canAddFolder(folder?.key)) {
                show(PlaylistPanel.Folder(layout, folder?.key))
            }
        }
        PlaylistPanel.Manual -> PlaylistNameSheet("New playlist", enabled = state.canCreate,
            onDismiss = dismiss) { name, description ->
            model.create(name, description).also { if (it) onCreated() }
        }
        is PlaylistPanel.More -> {
            val node = library.nodes[panel.key]
            if (node == null) LaunchedEffect(panel) { dismiss() }
            else if (node.summary != null) PlaylistSummaryActions(api, node.summary, playback, music, onRules, dismiss)
            else PlaylistOptions(node.name, dismiss) {
                SheetAction("New subfolder", SpofifyGlyph.Plus, state.canEditLayout && library.canAddFolder(node.key)) {
                    show(PlaylistPanel.Folder(layout, node.key))
                }
                SheetAction("Rename folder", SpofifyGlyph.Edit, state.canEditLayout) {
                    show(PlaylistPanel.Folder(layout, node.parent, node))
                }
                SheetAction("Dissolve folder", SpofifyGlyph.Folder, state.canEditLayout) {
                    show(PlaylistPanel.Dissolve(layout, node))
                }
            }
        }
        is PlaylistPanel.Folder -> {
            val original = panel.rename
            PlaylistNameSheet(if (original != null) "Rename folder" else "New folder", initialName = original?.name.orEmpty(),
                enabled = state.canEditLayout && panel.layout == layout, onDismiss = dismiss, folder = true) { name, _ ->
                if (original != null) name == original.name ||
                    model.editLayout(layout.renameFolder(original.key, name), "Folder renamed", original.key)
                else {
                    val next = layout.createFolder(name, panel.parent)
                    val added = next?.rows?.firstOrNull { it.key !in library.nodes }?.key
                    model.editLayout(next, "Folder created", added).also { if (it) onCreated() }
                }
            }
        }
        is PlaylistPanel.Dissolve -> {
            val parent = library.nodes[panel.node.parent]?.name ?: "Playlists"
            PersonalConfirmSheet("Dissolve folder?", "Keep its contents in $parent.", "Dissolve",
                enabled = state.canEditLayout && panel.layout == layout, onDismiss = dismiss,
                unavailable = "Folder editing unavailable.") {
                if (model.editLayout(layout.dissolveFolder(panel.node.key), "Folder dissolved")) dismiss()
            }
        }
    }
}
