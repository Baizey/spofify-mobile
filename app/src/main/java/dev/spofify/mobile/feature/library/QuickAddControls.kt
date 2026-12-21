package dev.spofify.mobile.feature.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.ImageLoader
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.feature.personal.PlaylistNameSheet
import dev.spofify.mobile.feature.personal.naturalPlaylistOrder
import dev.spofify.mobile.feature.personal.playlistCount
import dev.spofify.mobile.feature.personal.playlistScenery
import dev.spofify.mobile.playback.*
import dev.spofify.mobile.core.personal.PersonalIntent
import dev.spofify.mobile.core.personal.PersonalPlaylistSummary
import dev.spofify.mobile.core.personal.PlaylistArtworkRequest
import dev.spofify.mobile.core.personal.PlaylistArtworkSlot
import dev.spofify.mobile.core.playback.PlaybackTrack
import kotlinx.coroutines.delay

@Composable
internal fun SearchAddBar(quick: PlaylistQuickAdd, state: QuickAddState, loader: ImageLoader, gutter: Dp, onPick: () -> Unit) {
    val pin = state.pin ?: return
    DisposableEffect(quick, pin) {
        val subscription = quick.source.watch(pin.id)
        onDispose { subscription.close() }
    }
    val colors = MaterialTheme.colorScheme
    val summary = state.destination
    var unavailable by remember(pin, state.members == null, state.online) { mutableStateOf(false) }
    if (state.members == null) LaunchedEffect(pin, state.online) {
        delay(QUICK_ADD_TIMEOUT_MS)
        unavailable = true
    }
    val detail = when {
        unavailable -> "Playlist unavailable"
        !state.online || summary == null || state.members == null -> "Checking playlist…"
        AddStatus.NOT_SENT in state.pinnedAttempts.values -> "Add not sent"
        AddStatus.UNCONFIRMED in state.pinnedAttempts.values -> "Add unconfirmed"
        else -> playlistCount(summary)
    }
    Surface(color = colors.primary.copy(alpha = .12f)) {
        Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = 58.dp)
                .clickable(enabled = state.online, role = Role.Button, onClickLabel = "Change playlist", onClick = onPick)
                .padding(start = gutter, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (summary != null) PinnedArtwork(summary, loader)
                else SpofifyIcon(SpofifyGlyph.Playlists, null, Modifier.size(36.dp), colors.primary)
                Column(Modifier.weight(1f)) {
                    Text(summary?.name ?: "Quick add", maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = colors.primary, style = MaterialTheme.typography.titleSmall)
                    Text(detail, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                SpofifyIcon(SpofifyGlyph.Down, null, Modifier.size(19.dp), colors.primary)
            }
            TextButton(onClick = quick::clear, modifier = Modifier.heightIn(min = 48.dp)) { Text("Done") }
        }
    }
}

@Composable
private fun PinnedArtwork(summary: PersonalPlaylistSummary, loader: ImageLoader) {
    val context = LocalContext.current
    val fallback = painterResource(remember(summary.id) { playlistScenery(summary.id) })
    val request = remember(context, summary.id, summary.artworkRevision) {
        if (summary.artworkRevision == 0L) null else {
            val cover = PlaylistArtworkRequest(summary.id, summary.artworkRevision, PlaylistArtworkSlot.COVER)
            ImageRequest.Builder(context).data(cover)
                .memoryCacheKey("playlist:${cover.playlistId}:${cover.revision}:${cover.slot.path}").build()
        }
    }
    key(loader, request) {
        AsyncImage(request, null, loader, Modifier.size(36.dp).clip(SpofifySurfaces.artwork),
            placeholder = fallback, error = fallback, fallback = fallback, contentScale = ContentScale.Crop)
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
internal fun QuickAddPicker(
    quick: PlaylistQuickAdd,
    track: PlaybackTrack? = null,
    enabled: Boolean = true,
    onSent: (PersonalPlaylistSummary) -> Unit = {},
    onDismiss: () -> Unit,
) {
    val api = quick.source
    val view by api.replica.view.collectAsStateWithLifecycle()
    val destinations = remember(view.playlists) { naturalPlaylistOrder(view.playlists.filter { it.canPin() }) }
    val state by quick.state.collectAsStateWithLifecycle()
    var creating by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<PersonalPlaylistSummary?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val connected = enabled && view.connected
    LaunchedEffect(api, enabled) { if (enabled) api.refreshAccount() }
    LaunchedEffect(connected, creating) { if (!connected && !creating) onDismiss() }
    val target = selected
    if (connected && track != null && target != null) LaunchedEffect(target, track.id) {
        when (quick.addOnce(target.id, track.id)) {
            AddStatus.PENDING -> { onSent(target); onDismiss() }
            AddStatus.PRESENT -> notice = "Already in playlist"
            AddStatus.UNCONFIRMED -> notice = "Add unconfirmed"
            else -> notice = "Add not sent"
        }
        selected = null
    }
    if (creating) PlaylistNameSheet("New playlist", enabled = connected, onDismiss = { creating = false }) { name, description ->
        api.command(PersonalIntent("createPlaylist", name = name, description = description))
    } else SpofifySheet(onDismiss) {
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 20.dp)) {
            item {
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
                    SheetHeading(if (track == null) "Pin a playlist" else "Add to playlist")
                    if (track != null) Text(track.name, Modifier.padding(bottom = 12.dp), style = MaterialTheme.typography.bodyMedium)
                    val status = when {
                        notice != null -> notice
                        destinations.isEmpty() -> "No editable playlists"
                        else -> null
                    }
                    if (status != null) Text(status, Modifier.padding(bottom = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item { SheetListAction("New playlist", SpofifyGlyph.Plus, connected && target == null) { creating = true } }
            items(destinations, key = { it.id }) { list ->
                val selectedPin = track == null && list.id == state.pin?.id
                val detail = view.details[list.id]
                val member = remember(track?.id, list.id, list.revision, detail?.revision, detail?.hasContinuity) {
                    track != null && view.includes(list.id, track.id) == true
                }
                val status = when {
                    member -> AddStatus.PRESENT
                    track != null -> state.attempts[list.id]?.get(track.id)
                    else -> null
                }
                val subtitle = when {
                    target?.id == list.id -> "Checking playlist…"
                    status == AddStatus.PRESENT -> "Already in playlist"
                    status == AddStatus.PENDING -> "Adding…"
                    status == AddStatus.UNCONFIRMED -> "Add unconfirmed"
                    status == AddStatus.NOT_SENT -> "Add not sent"
                    else -> playlistCount(list)
                }
                val selectable = connected && target == null &&
                    (status == null || status == AddStatus.NOT_SENT)
                ListRowIndication({
                    if (track == null) {
                        quick.pin(list.id)
                        onDismiss()
                    } else { notice = null; selected = list }
                }, selectable, Role.Button) { action ->
                    val colors = MaterialTheme.colorScheme
                    Row(Modifier.fillMaxWidth().then(action).padding(horizontal = 20.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        SpofifyIcon(SpofifyGlyph.Playlists, null, Modifier.size(22.dp), colors.onSurfaceVariant)
                        Column(Modifier.weight(1f)) {
                            Text(list.name, style = MaterialTheme.typography.titleSmall)
                            val description = if (destinations.count { it.name == list.name } > 1 && list.description.isNotBlank())
                                " · ${list.description}" else ""
                            Text(subtitle + description, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                        if (selectedPin || member) SpofifyIcon(SpofifyGlyph.Check, if (selectedPin) "Pinned" else null, tint = colors.primary)
                        if (status == AddStatus.PENDING || target?.id == list.id)
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                }
                ListRowDivider()
            }
        }
    }
}
