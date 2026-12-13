package dev.spofify.mobile.feature.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.feature.personal.PlaylistNameSheet
import dev.spofify.mobile.feature.personal.naturalPlaylistOrder
import dev.spofify.mobile.feature.personal.playlistCount
import dev.spofify.mobile.playback.*
import dev.spofify.mobile.core.personal.PersonalIntent
import dev.spofify.mobile.core.playback.PlaybackTrack

@Composable
internal fun SearchAddBar(quick: PlaylistQuickAdd, state: QuickAddState, onPick: () -> Unit) {
    val pin = state.pin ?: return
    DisposableEffect(quick, pin) {
        val subscription = quick.source.watch(pin.id)
        onDispose { subscription.close() }
    }
    val colors = MaterialTheme.colorScheme
    val summary = state.destination
    val detail = when {
        !state.online || summary == null -> "Offline"
        state.members == null -> "Checking playlist…"
        AddStatus.NOT_SENT in state.attempts.values -> "Add not sent"
        state.attempts.any { (id, status) -> status == AddStatus.UNCONFIRMED && id !in state.members } -> "Add unconfirmed"
        else -> playlistCount(summary)
    }
    Surface(color = colors.primary.copy(alpha = .09f)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = 54.dp)
                .clickable(enabled = state.online, role = Role.Button, onClickLabel = "Change playlist", onClick = onPick)
                .padding(start = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SpofifyIcon(SpofifyGlyph.Playlists, null, tint = colors.primary)
                Column(Modifier.weight(1f)) {
                    Text(summary?.name ?: "Quick add", maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = colors.primary, style = MaterialTheme.typography.titleSmall)
                    Text(detail, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                SpofifyIcon(SpofifyGlyph.Down, null, tint = colors.primary)
            }
            TextButton(onClick = quick::clear, modifier = Modifier.heightIn(min = 48.dp)) { Text("Done") }
        }
    }
}

@Composable
internal fun SearchAddButton(title: String, destination: String, status: AddStatus, add: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val label = when (status) {
        AddStatus.PRESENT -> "$title is in $destination"
        AddStatus.PENDING -> "Adding $title to $destination"
        AddStatus.CHECKING -> "Checking $destination"
        AddStatus.UNCONFIRMED -> "Add unconfirmed for $title in $destination"
        AddStatus.NOT_SENT -> "Add $title to $destination, last add not sent"
        AddStatus.READY -> "Add $title to $destination"
    }
    val enabled = status == AddStatus.READY || status == AddStatus.NOT_SENT
    IconButton(onClick = add, enabled = enabled, modifier = Modifier.size(48.dp).semantics {
        contentDescription = label
    }) {
        when (status) {
            AddStatus.PENDING -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            AddStatus.PRESENT -> SpofifyIcon(SpofifyGlyph.Check, null, tint = colors.primary)
            AddStatus.UNCONFIRMED -> SpofifyIcon(SpofifyGlyph.DownloadFailed, null, tint = colors.tertiary)
            else -> SpofifyIcon(SpofifyGlyph.Plus, null,
                tint = if (!enabled) colors.onSurfaceVariant.copy(alpha = .4f)
                    else if (status == AddStatus.NOT_SENT) colors.tertiary else colors.primary)
        }
    }
}

/** Pinning and the mini-player use the same manual destinations. Never guess a new list's ID from its name. */
@Composable
internal fun QuickAddPicker(quick: PlaylistQuickAdd, track: PlaybackTrack? = null, onDismiss: () -> Unit) {
    val api = quick.source
    val view by api.replica.view.collectAsStateWithLifecycle()
    val destinations = remember(view.playlists) { naturalPlaylistOrder(view.playlists.filter { it.canPin() }) }
    val pinned = quick.state.collectAsStateWithLifecycle().value.pin
    var creating by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(api) { api.refreshAccount() }
    LaunchedEffect(view.connected) { if (!view.connected) onDismiss() }
    val target = selected
    if (track != null && target != null) LaunchedEffect(target, track.id) {
        when (quick.addOnce(target, track.id)) {
            AddStatus.PENDING -> onDismiss()
            AddStatus.PRESENT -> notice = "Already in playlist"
            AddStatus.UNCONFIRMED -> notice = "Add unconfirmed"
            else -> notice = "Add not sent"
        }
        selected = null
    }
    if (creating) PlaylistNameSheet("New playlist", onDismiss = { creating = false }) { name, description ->
        creating = false
        if (!api.command(PersonalIntent("createPlaylist", name = name, description = description))) notice = "Playlist not created"
    } else SpofifySheet(onDismiss) {
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 20.dp)) {
            item {
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
                    SheetHeading(if (track == null) "Pin a playlist" else "Add to playlist")
                    if (track != null) Text(track.name, Modifier.padding(bottom = 12.dp), style = MaterialTheme.typography.bodyMedium)
                    val status = when {
                        target != null -> "Checking playlist…"
                        notice != null -> notice
                        destinations.isEmpty() -> "No editable playlists"
                        else -> null
                    }
                    if (status != null) Text(status, Modifier.padding(bottom = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item { SheetListAction("New playlist", SpofifyGlyph.Plus, view.connected && target == null) { creating = true } }
            items(destinations, key = { it.id }) { list ->
                val selectedPin = track == null && list.id == pinned?.id
                val count = playlistCount(list)
                val label = if (destinations.count { it.name == list.name } > 1)
                    list.name + " · " + count + list.description.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                    else list.name
                SheetListAction(label, if (selectedPin) SpofifyGlyph.Check else SpofifyGlyph.Playlists, view.connected && target == null) {
                    if (track == null) {
                        quick.pin(list.id)
                        onDismiss()
                    } else { notice = null; selected = list.id }
                }
            }
        }
    }
}
