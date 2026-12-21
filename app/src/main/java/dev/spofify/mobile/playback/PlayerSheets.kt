package dev.spofify.mobile.playback

import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.feature.library.CreditSheetAction
import dev.spofify.mobile.feature.library.MusicArtwork
import dev.spofify.mobile.feature.library.MusicCredits
import dev.spofify.mobile.feature.library.MusicRowGeometry
import dev.spofify.mobile.feature.library.NavigateMusic
import dev.spofify.mobile.feature.library.RowPlayback
import dev.spofify.mobile.feature.library.TrackCoverPreference
import dev.spofify.mobile.feature.library.artistCredits
import dev.spofify.mobile.feature.library.forRows

private data class DevicesView(
    val ready: Boolean, val devices: List<PlaybackDevice>, val deviceId: String,
    val selectedDeviceId: String?, val transferring: Boolean, val notice: String?,
)

internal fun outputGlyph(kind: PlaybackDeviceKind): SpofifyGlyph = when (kind) {
    PlaybackDeviceKind.DESKTOP -> SpofifyGlyph.DesktopOutput
    PlaybackDeviceKind.MOBILE -> SpofifyGlyph.MobileOutput
    PlaybackDeviceKind.NEUTRAL -> SpofifyGlyph.NeutralOutput
}

@Composable
private fun PlayerSheetHeading(title: String, onClose: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = Spacing.page, end = 10.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge.copy(
            fontSize = 20.sp, lineHeight = 26.sp, letterSpacing = (-.8).sp, fontWeight = FontWeight.Bold))
        IconButton(onClose, Modifier.size(Spacing.target)) {
            SpofifyIcon(SpofifyGlyph.Close, "Close ${title.replaceFirstChar { it.lowercase() }}",
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun DevicesSheet(controller: AccountChannel, onDismiss: () -> Unit) {
    val state by controller.state.collectAsStateWithLifecycle().project {
        DevicesView(!it.offline && it.connection == PlaybackConnectionState.READY, it.devices, it.deviceId,
            it.snapshot?.selectedDeviceId, it.transferPending, playbackNotice(it))
    }
    val ready = state.ready
    var renaming by remember { mutableStateOf<PlaybackDevice?>(null) }
    SpofifySheet(onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 22.dp)) {
            PlayerSheetHeading("Playback devices", onDismiss)
            state.devices.forEach { device ->
                val active = device.deviceId == state.selectedDeviceId
                val available = ready && device.available && device.canPlay
                ListRowIndication(onClick = { controller.selectDevice(device.deviceId) },
                    enabled = available, role = Role.Button) { target ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.weight(1f).heightIn(min = 80.dp).then(target)
                            .semantics { selected = active }.padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            val tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            SpofifyIcon(outputGlyph(device.kind), null, tint = tint)
                            Column(Modifier.weight(1f)) {
                                Text(device.name, color = tint)
                                val kind = when {
                                    !device.available -> "Unavailable"
                                    !device.canPlay -> "Controller only"
                                    device.deviceId == state.deviceId -> "This phone"
                                    else -> null
                                }
                                if (kind != null) Text(kind, Modifier.padding(top = 4.dp),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Box(Modifier.width(18.dp)) { if (active) SpofifyIcon(SpofifyGlyph.Check, null, Modifier.size(18.dp), tint) }
                        }
                        TextButton({ renaming = device }, enabled = ready, contentPadding = PaddingValues(vertical = 8.dp),
                            modifier = Modifier.semantics { contentDescription = "Rename ${device.name}" }) {
                            Text("Rename", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                ListRowDivider()
            }
            val notice = when {
                state.transferring -> "Switching output"
                state.notice != null -> state.notice
                state.devices.isEmpty() -> "No connected devices"
                else -> null
            }
            if (notice != null) Text(notice, Modifier.padding(horizontal = 20.dp, vertical = if (state.devices.isEmpty()) 24.dp else 12.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    renaming?.let { device -> DeviceNameSheet(controller, device) { renaming = null } }
}

@Composable
private fun DeviceNameSheet(controller: AccountChannel, device: PlaybackDevice, onDismiss: () -> Unit) {
    val (ready, currentName) = controller.state.collectAsStateWithLifecycle().project {
        (!it.offline && it.connection == PlaybackConnectionState.READY) to it.devices.firstOrNull { row -> row.deviceId == device.deviceId }?.name
    }.value
    var name by remember(device.deviceId) { mutableStateOf(device.name) }
    var focused by remember { mutableStateOf(false) }
    val problem = when {
        !ready || currentName == null -> "Device unavailable"
        name.isBlank() -> "Enter a device name"
        !isValidDeviceName(name) -> "Use 1–64 printable characters"
        else -> null
    }
    val canSave = problem == null && currentName != name.trim()
    fun save() {
        if (!canSave) return
        controller.renameDevice(name.trim(), device.deviceId)
        onDismiss()
    }
    SpofifySheet(onDismiss) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(bottom = 22.dp)) {
            PlayerSheetHeading("Rename device", onDismiss)
            Text("Device name", Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 9.dp), style = MaterialTheme.typography.bodySmall)
            BasicTextField(name, { name = it }, Modifier.fillMaxWidth().padding(horizontal = Spacing.page).heightIn(min = 52.dp)
                .onFocusChanged { focused = it.isFocused }.spofifyField(focused)
                .semantics {
                    contentDescription = "Device name"
                    if (problem != null) error(problem)
                }.padding(horizontal = 20.dp, vertical = 14.dp),
                singleLine = true, textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (canSave) save() else defaultKeyboardAction(ImeAction.Done) }),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary))
            if (problem != null) Text(problem, Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            SheetFormActions("Save", canSave, onDismiss,
                Modifier.padding(start = Spacing.page, end = Spacing.page, top = 18.dp), onConfirm = ::save)
        }
    }
}

private const val REPEATED_CURRENT_TRACK = "Same song as the current track"

private data class QueueView(
    val ready: Boolean, val player: RowPlayback, val tracks: List<PlaybackTrack>, val position: Int,
    val currentCover: TrackCoverPreference.Installed,
) {
    val context get() = player.gestureContext
    val stateVersion get() = player.stateVersion
}

@Composable
internal fun QueueSheet(controller: AppPlayback, loader: ImageLoader, onNavigate: NavigateMusic,
    verifiedDownloads: Set<String>?, list: LazyListState = rememberLazyListState(), onDismiss: () -> Unit) {
    val state = controller.observeState().project {
        QueueView(it.ready, it.forRows(), it.queue?.queue.orEmpty(), it.queue?.position ?: -1, it.playingCover)
    }.value
    val ready = state.ready
    val upcoming = remember(state.tracks, state.position) {
        state.tracks.subList((state.position + 1).coerceIn(0, state.tracks.size), state.tracks.size)
    }
    var actions by remember(controller) { mutableStateOf<Long?>(null) }
    fun editable(key: Long) = state.context.offline || isPublishedQueueKey(key)
    fun current() = controller.presentation.let { it.ready && it.gestureContext == state.context &&
        it.view.snapshot?.stateVersion == state.stateVersion && it.queue?.queue == state.tracks }
    var notice by remember(controller, state.context) { mutableStateOf<String?>(null) }
    fun canAdd(id: String) = state.player.canQueueTrack(verifiedDownloads?.contains(id))
    fun add(id: String) {
        if (!current()) return
        val sent = controller.presentation.forRows().canQueueTrack(verifiedDownloads?.contains(id)) &&
            controller.queueTrack(PlaybackTrackReference(id))
        notice = if (sent) null else PLAYBACK_ACTION_UNAVAILABLE
    }
    val selected = actions?.let { key -> upcoming.firstOrNull { it.key == key && editable(it.key) } }
    LaunchedEffect(state.context) { actions = null }
    val entries: @Composable () -> Unit = {
        LazyColumn(Modifier.fillMaxWidth(), state = list, contentPadding = PaddingValues(bottom = 22.dp)) {
            item("heading") { PlayerSheetHeading("Queue", onDismiss) }
            state.tracks.getOrNull(state.position)?.let { current -> item("current") {
                Box(Modifier.padding(horizontal = 20.dp)) { SheetGroup("Current song") }
                QueueTrack(current, loader, onNavigate, currentEntry = true, cover = state.currentCover)
            } }
            item("up-next") { Box(Modifier.padding(horizontal = 20.dp)) { SheetGroup("Up next") } }
            itemsIndexed(upcoming, key = { _, track -> track.key }) { _, track ->
                // Only move surviving entries. The swipe gesture owns the outgoing face.
                ListRowIndication(
                    onClick = if (ready && editable(track.key)) ({ if (current()) controller.jump(track.key) }) else null,
                    role = Role.Button,
                    modifier = Modifier.animateItem(fadeInSpec = null, placementSpec = tween(180), fadeOutSpec = null),
                ) { target ->
                    // The outer layer paints the gutters; the inset face keeps its original
                    // divider, measured swipe width, action exclusion, and translation clip.
                    ListRowDivider(Modifier.align(Alignment.BottomCenter))
                    SwipeActionSurface(binding = listOf(controller, state.context, state.stateVersion, upcoming, track.key),
                        onRight = if (canAdd(track.id)) ({ add(track.id) }) else null,
                        modifier = Modifier.padding(horizontal = 20.dp),
                        onLeft = if (ready && editable(track.key)) ({ if (current()) controller.remove(track.key) }) else null,
                        slideOutOnLeft = true) {
                        QueueTrack(track, loader, onNavigate, currentEntry = false, target = target,
                            onMore = if (editable(track.key)) ({ actions = track.key }) else null,
                            gutter = 0.dp, cover = TrackCoverPreference.Retained(state.currentCover.downloadOnly))
                    }
                }
            }
            if (upcoming.isEmpty()) item("empty") {
                Text("Nothing up next", Modifier.padding(horizontal = 20.dp, vertical = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    SpofifySheet(onDismiss) {
        Box(Modifier.weight(1f, fill = false).fillMaxWidth()) {
            entries()
            MusicNotices(syncIssue = null, playbackError = null, action = notice, clearAction = { notice = null },
                bottomAnchoredList = false)
        }
    }
    if (selected != null) SpofifySheet({ actions = null }) {
        val index = upcoming.indexOfFirst { it.key == selected.key }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 22.dp)) {
            val cue = currentTrackCue(MusicKind.TRACK, selected.id)
            SheetHeading(selected.name, Modifier.trackRowCue(cue, REPEATED_CURRENT_TRACK), cue.titleColor())
            // Avoid duplicating one-step moves. The endpoints still address exact upcoming keys.
            if (index > 1) SheetAction("Play next", SpofifyGlyph.Next, ready) {
                actions = null
                if (current()) controller.moveUpcoming(selected.key, null)
            }
            if (index < upcoming.lastIndex - 1) SheetAction("Move to end", SpofifyGlyph.Down, ready && editable(upcoming.last().key)) {
                actions = null
                if (current()) controller.moveUpcoming(selected.key, upcoming.last().key)
            }
            SheetAction("Move up", SpofifyGlyph.Up, ready && index > 0 && upcoming.getOrNull(index - 2)?.let { editable(it.key) } != false) {
                actions = null
                if (current()) controller.moveUpcoming(selected.key, upcoming.getOrNull(index - 2)?.key)
            }
            SheetAction("Move down", SpofifyGlyph.Down, ready && index >= 0 && upcoming.getOrNull(index + 1)?.let { editable(it.key) } == true) {
                actions = null
                if (current()) controller.moveUpcoming(selected.key, upcoming[index + 1].key)
            }
            SheetAction("Add to queue", SpofifyGlyph.Queue, canAdd(selected.id)) {
                actions = null
                add(selected.id)
            }
            SheetAction("Remove from queue", SpofifyGlyph.Trash, ready) {
                actions = null
                if (current()) controller.remove(selected.key)
            }
            val artists = selected.artistCredits().filter { it.destination != null }
            if (artists.isNotEmpty()) SheetGroup("Go to")
            artists.forEach { credit ->
                CreditSheetAction(credit, SpofifyGlyph.Artist) { actions = null; onNavigate(it) }
            }
        }
    }
}

@Composable
private fun QueueTrack(
    track: PlaybackTrack,
    loader: ImageLoader,
    onNavigate: NavigateMusic,
    currentEntry: Boolean,
    target: Modifier = Modifier,
    onMore: (() -> Unit)? = null,
    gutter: Dp = 20.dp,
    cover: TrackCoverPreference? = null,
) {
    val cue = currentTrackCue(MusicKind.TRACK, track.id)
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = gutter).heightIn(min = 72.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = 70.dp).then(target)
                .trackRowCue(cue, if (currentEntry) null else REPEATED_CURRENT_TRACK).padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MusicRowGeometry.IDENTITY_GAP.dp)) {
                MusicArtwork(MusicKind.TRACK, track.id, loader, Modifier.size(45.dp), cue = TrackRowCue.NONE, cover = cover)
                Column(Modifier.weight(1f)) {
                    Text(track.name, maxLines = 1, overflow = TextOverflow.Ellipsis, color = cue.titleColor(),
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold))
                    val credits = remember(track.artists, track.albumArtist) { track.artistCredits() }
                    if (credits.isNotEmpty()) MusicCredits(credits, onNavigate, Modifier.padding(top = 3.dp), maxLines = 1,
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (currentEntry) Box(Modifier.size(MusicRowGeometry.ACTION_SLOT.dp), contentAlignment = Alignment.Center) {
                CurrentTrackMarker(cue, Modifier.size(20.dp))
            }
            if (onMore != null) IconButton(onMore, Modifier.size(MusicRowGeometry.ACTION_SLOT.dp)) {
                SpofifyIcon(SpofifyGlyph.More, "More actions for ${track.name}")
            }
        }
        ListRowDivider()
    }
}
