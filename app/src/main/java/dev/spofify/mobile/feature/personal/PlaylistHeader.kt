package dev.spofify.mobile.feature.personal

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.feature.library.MusicQueryField

@Composable
internal fun PlaylistHeader(
    folder: PlaylistNode?, compact: Boolean, state: PlaylistsState,
    query: String?, onQuery: (String?) -> Unit,
    filter: PlaylistFilter, onFilter: (PlaylistFilter) -> Unit,
    sort: PlaylistSort, onSort: () -> Unit,
    order: PlaylistOrder?, onEdit: () -> Unit, onCreate: () -> Unit, back: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val editing = order != null
    var focusSearch by remember { mutableStateOf(false) }
    val showEdit = sort == PlaylistSort.CUSTOM && filter == PlaylistFilter.ALL
    val parentDrop = order?.target?.placement == Placement.PARENT
    val highlight = if (parentDrop) Modifier.background(Color(0xFF25463C)).border(2.dp, colors.primary) else Modifier
    val inset = if (folder != null || query != null) 6.dp else if (compact) 14.dp else 20.dp
    Row(Modifier.fillMaxWidth().then(highlight).heightIn(min = 74.dp)
        .padding(start = inset, end = if (compact) 6.dp else 12.dp, top = 2.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (query != null) {
            IconButton({ onQuery(null) }) { SpofifyIcon(SpofifyGlyph.Back, "Close filter") }
            val requester = remember { FocusRequester() }
            MusicQueryField(query, onQuery, "Filter playlists", filter = true, requester = requester)
            LaunchedEffect(requester) {
                if (focusSearch) requester.requestFocus()
                focusSearch = false
            }
        } else {
            if (folder != null) IconButton(back) { SpofifyIcon(SpofifyGlyph.Back, "Back") }
            val size = when {
                folder != null -> 22.sp
                showEdit && compact -> 21.sp
                showEdit -> 25.sp
                compact -> 28.sp
                else -> 30.sp
            }
            Text(folder?.name ?: "Playlists", Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.headlineMedium.copy(fontSize = size, lineHeight = 36.sp),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (showEdit) {
                val lifted = order?.lifted != null
                TextButton({ if (order?.lifted != null) order.cancel() else onEdit() }, enabled = editing || state.canEditLayout,
                    contentPadding = PaddingValues(horizontal = if (editing) 16.dp else if (compact) 6.dp else 10.dp),
                    modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(containerColor = if (editing) Color(0xFF253E35) else Color.Transparent)) {
                    Text(if (lifted) "Cancel" else if (editing) "Done" else "Edit order",
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = if (compact) 12.sp else 13.sp,
                            fontWeight = FontWeight.SemiBold, letterSpacing = (-.4).sp))
                }
            }
            if (!editing) {
                IconButton({ focusSearch = true; onQuery("") }) {
                    SpofifyIcon(SpofifyGlyph.Search, "Filter playlists", Modifier.size(22.dp))
                }
                IconButton(onCreate, enabled = state.canCreate,
                    colors = IconButtonDefaults.iconButtonColors(contentColor = colors.primary)) {
                    SpofifyIcon(SpofifyGlyph.Plus, "New playlist or folder", Modifier.size(25.dp))
                }
            }
        }
    }
    if (order != null) OrderBar(order, folder != null)
    else Row(Modifier.fillMaxWidth().padding(start = if (compact) 12.dp else 18.dp, end = 12.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 8.dp)) {
            for (choice in PlaylistFilter.entries) {
                val selected = filter == choice
                Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).selectable(selected, role = Role.RadioButton) { onFilter(choice) },
                    contentAlignment = Alignment.Center) {
                    Text(choice.label, Modifier.background(if (selected) Color(0xFF233E34) else Color(0xFF242A2B), CircleShape)
                        .padding(vertical = 8.dp, horizontal = if (compact) 11.dp else 13.dp),
                        color = if (selected) colors.primary else Color(0xFFCCD4DC),
                        style = MaterialTheme.typography.bodyMedium, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                }
            }
        }
        IconButton(onSort) {
            SpofifyIcon(SpofifyGlyph.Sort, "Sort by: ${sort.label}", Modifier.size(22.dp),
                if (sort == PlaylistSort.NAME) Color(0xFFCBD4DA) else colors.primary)
        }
    }
}

@Composable
private fun OrderBar(order: PlaylistOrder, nested: Boolean) {
    val active = order.target?.placement == Placement.PARENT
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val accent = MaterialTheme.colorScheme.primary
    val parent = order.parent?.name ?: "Playlists"
    val modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(start = 16.dp, end = 8.dp, bottom = 6.dp)
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (order.keyboard) {
            val focus = remember { FocusRequester() }
            LaunchedEffect(focus) { focus.requestFocus() }
            Text(order.target?.label ?: "Lifted ${order.lifted?.name}", Modifier.weight(1f).focusRequester(focus)
                .onPreviewKeyEvent(order::key).focusable().semantics { liveRegion = LiveRegionMode.Polite },
                maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                color = if (order.target == null) muted else accent)
            IconButton({ order.aim(-1) }, enabled = order.canGoUp) { SpofifyIcon(SpofifyGlyph.Up, "Aim up") }
            IconButton({ order.aim(1) }, enabled = order.canGoDown) { SpofifyIcon(SpofifyGlyph.Down, "Aim down") }
            TextButton({ order.place() }, enabled = order.target != null) { Text("Place") }
        } else {
            val color = if (active) accent else muted
            if (nested) SpofifyIcon(SpofifyGlyph.Back, null, Modifier.size(18.dp), color)
            Text(if (nested) parent else "Custom order", Modifier.padding(start = if (nested) 10.dp else 4.dp),
                maxLines = 1, overflow = TextOverflow.Ellipsis, color = color,
                style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
internal fun LayoutMessage(notice: LayoutNotice, enabled: Boolean, undo: () -> Unit, dismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)
        .background(Color(0xFF323A3C), RoundedCornerShape(10.dp)).heightIn(min = 52.dp)
        .padding(start = 16.dp).semantics { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically) {
        Text(notice.text, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium)
        if (notice.undo != null) TextButton(undo, enabled = enabled) { Text("Undo") }
        IconButton(dismiss) { SpofifyIcon(SpofifyGlyph.Close, "Dismiss", Modifier.size(18.dp)) }
    }
}
