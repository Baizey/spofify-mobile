package dev.spofify.mobile.playback

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.core.personal.PersonalPlaylistSummary
import kotlinx.coroutines.delay
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.feature.library.MusicArtwork
import dev.spofify.mobile.feature.library.MusicCredits
import dev.spofify.mobile.feature.library.NavigateMusic
import dev.spofify.mobile.feature.library.QuickAddPicker
import dev.spofify.mobile.feature.library.TrackCoverPreference
import dev.spofify.mobile.feature.library.artistCredits

private val PlayerTouchTarget = 48.dp

/** Only the visible identity and its swipe neighbours affect the mini-player layout. */
internal data class MiniPlayerState(
    val context: PlaybackGestureContext, val position: Int, val track: PlaybackTrack?,
    val previous: PlaybackTrack?, val next: PlaybackTrack?, val ready: Boolean, val wantsPause: Boolean,
    val cover: TrackCoverPreference.Installed,
)

internal fun PlayerPresentation.miniPlayerState(): MiniPlayerState {
    val queue = this.queue
    val position = queue?.position ?: -1
    return MiniPlayerState(gestureContext, position, queue?.current, queue?.queue?.getOrNull(position - 1),
        queue?.queue?.getOrNull(position + 1), ready, wantsPause, playingCover)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MiniPlayer(
    controller: AppPlayback, loader: ImageLoader, onExpand: () -> Unit, onDevices: () -> Unit, onNavigate: NavigateMusic,
    quickAdd: PlaylistQuickAdd? = null,
) {
    val playback = controller.observeState()
    val state = playback.project { it.miniPlayerState() }.value
    val actionContext = state.context
    val track = state.track
    val ready = state.ready
    val position = state.position
    val previous = state.previous
    val next = state.next
    fun swipe(neighbour: PlaybackTrack?, step: Int): (() -> Unit)? {
        if (!ready || neighbour == null) return null
        return {
            val latest = controller.presentation
            if (latest.ready && latest.gestureContext == actionContext &&
                latest.queue?.queue?.getOrNull(position + step)?.key == neighbour.key) {
                if (step < 0) controller.previous() else controller.next()
            }
        }
    }
    val previousSwipe = swipe(previous, -1)
    val nextSwipe = swipe(next, 1)
    val binding = listOf(controller, actionContext, previous?.key, next?.key)
    var actions by remember(controller) { mutableStateOf(false) }
    LaunchedEffect(binding) { actions = false }
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surfaceContainerLow) {
        Column(Modifier.drawWithContent {
            drawContent()
            // Read clock samples in draw only, without recomposing the artwork, links or swipe targets.
            val frame = playback.value
            val progress = frame.queue?.current?.let { miniPlayerProgress(frame.elapsed, frame.duration) }
            if (progress != null) {
                val height = 2.dp.toPx()
                val bottomEdge = Offset(0f, size.height - height)
                drawRect(colors.outlineVariant, bottomEdge, Size(size.width, height))
                drawRect(colors.primary, bottomEdge, Size(size.width * progress, height))
            }
        }) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (track == null) {
                    Text("No song selected", Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    SwipeActionSurface(binding,
                        onRight = previousSwipe,
                        onLeft = nextSwipe,
                        modifier = Modifier.weight(1f), excludeEnd = 0.dp, slideOutOnCommit = true,
                        background = { offset, width ->
                            val neighbour = if (offset > 0) previous else next
                            if (neighbour != null) Box(Modifier.matchParentSize().clearAndSetSemantics { }.graphicsLayer {
                                translationX = if (offset > 0) -width + offset else width + offset
                            }) { MiniIdentity(neighbour, loader, Modifier.fillMaxSize(),
                                cover = TrackCoverPreference.Retained(state.cover.downloadOnly)) }
                        }) {
                        MiniIdentity(track, loader, Modifier.fillMaxWidth()
                            .semantics {
                                contentDescription = "Open player for ${track.name}"
                            }
                            .miniPlayerDirectionKeys(previousSwipe, nextSwipe)
                            .combinedClickable(role = Role.Button, onClick = onExpand,
                                onLongClickLabel = "Playback actions", onLongClick = { actions = true }), onNavigate,
                            cover = state.cover)
                    }
                }
                if (quickAdd != null && track != null) key(quickAdd, track.key, track.id) {
                    MiniAddButton(quickAdd, track)
                }
                PlayerOutputButton(playback, onDevices)
                IconButton({ controller.toggle() }, enabled = ready && track != null, modifier = Modifier.size(PlayerTouchTarget)) {
                    SpofifyIcon(if (state.wantsPause) SpofifyGlyph.Pause else SpofifyGlyph.Play,
                        if (state.wantsPause) "Pause" else "Play")
                }
            }
        }
    }
    if (actions && track != null) SpofifySheet({ actions = false }) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 22.dp)) {
            SheetHeading(track.name)
            SheetAction("Next", SpofifyGlyph.Next, nextSwipe != null) { actions = false; nextSwipe?.invoke() }
            SheetAction("Previous", SpofifyGlyph.Previous, previousSwipe != null) { actions = false; previousSwipe?.invoke() }
        }
    }
}

@Composable
private fun MiniAddButton(quick: PlaylistQuickAdd, track: PlaybackTrack) {
    var choosing by remember { mutableStateOf(false) }
    var sent by remember { mutableStateOf<PersonalPlaylistSummary?>(null) }
    val target = sent
    var status by remember(target) { mutableStateOf(if (target == null) AddStatus.READY else AddStatus.PENDING) }
    val online by quick.state.collectAsStateWithLifecycle().project { it.online }
    if (target != null) LaunchedEffect(target) {
        status = quick.receipt(target.id, track.id)
        delay(2_000)
        sent = null
    }
    val colors = MaterialTheme.colorScheme
    IconButton({ choosing = true }, enabled = online, modifier = Modifier.size(PlayerTouchTarget)) {
        when (status) {
            AddStatus.PENDING -> CircularProgressIndicator(Modifier.size(18.dp).semantics {
                contentDescription = "Adding ${track.name} to ${target?.name}"
            }, strokeWidth = 2.dp)
            AddStatus.PRESENT -> SpofifyIcon(SpofifyGlyph.Check, "Added ${track.name} to ${target?.name}", tint = colors.primary)
            AddStatus.UNCONFIRMED -> SpofifyIcon(SpofifyGlyph.DownloadFailed, "Add unconfirmed", tint = colors.tertiary)
            else -> SpofifyIcon(SpofifyGlyph.Plus, "Add ${track.name} to playlist",
                tint = if (online) colors.primary else colors.onSurfaceVariant)
        }
    }
    if (choosing) QuickAddPicker(quick, track, onSent = { sent = it }) { choosing = false }
}

/** Install immediately before the miniplayer's own focusable click target. */
@Composable
internal fun Modifier.miniPlayerDirectionKeys(previous: (() -> Unit)?, next: (() -> Unit)?): Modifier {
    var selfFocused by remember { mutableStateOf(false) }
    return onFocusChanged { selfFocused = it.isFocused }.onPreviewKeyEvent { event ->
        if (!selfFocused || event.type != KeyEventType.KeyDown) false
        else when (event.key) {
            Key.DirectionLeft -> next?.let { it(); true } ?: false
            Key.DirectionRight -> previous?.let { it(); true } ?: false
            else -> false
        }
    }
}

internal fun miniPlayerProgress(elapsed: Double, duration: Double): Float? =
    if (elapsed.isFinite() && duration.isFinite() && duration > 0.0) {
        (elapsed.coerceIn(0.0, duration) / duration).toFloat()
    } else null

@Composable
private fun MiniIdentity(track: PlaybackTrack, loader: ImageLoader, modifier: Modifier, onNavigate: NavigateMusic? = null,
    cover: TrackCoverPreference? = null) {
    // The identity stays tappable when large text hides artwork, and can grow with the text.
    Row(
        modifier.heightIn(min = PlayerTouchTarget).background(MaterialTheme.colorScheme.surfaceContainerLow).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (LocalDensity.current.fontScale < 1.5f) MusicArtwork(MusicKind.TRACK, track.id, loader, Modifier.size(40.dp),
            cue = TrackRowCue.NONE, cover = cover)
        Column(Modifier.weight(1f)) {
            Text(track.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 12.9.sp, lineHeight = 16.77.sp, fontWeight = FontWeight.SemiBold))
            val credits = remember(track.artists, track.albumArtist) { track.artistCredits() }
            MusicCredits(credits, onNavigate, Modifier.padding(top = 3.dp), maxLines = 1,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.95.sp, lineHeight = 15.33.sp))
        }
    }
}

internal data class PlayerOutputState(
    val enabled: Boolean, val remote: Boolean, val playing: Boolean, val name: String?, val kind: PlaybackDeviceKind,
)

internal fun PlayerPresentation.outputState(): PlayerOutputState {
    val selected = if (onlineReady && !view.isolatedOutput) view.devices.firstOrNull {
        it.deviceId == view.snapshot?.selectedDeviceId && it.available && it.canPlay
    } else null
    val remote = isPlaying && selected != null && !view.localOutput
    val name = selected?.name ?: if (view.localOutput) "this phone" else null
    return PlayerOutputState(onlineReady, remote, isPlaying && name != null, name, selected?.kind ?: PlaybackDeviceKind.NEUTRAL)
}

@Composable
internal fun PlayerOutputButton(playback: State<PlayerPresentation>, onClick: () -> Unit) {
    val state by playback.project { it.outputState() }
    IconButton(onClick, enabled = state.enabled, modifier = Modifier.size(PlayerTouchTarget)) {
        Box(contentAlignment = Alignment.Center) {
            SpofifyIcon(outputGlyph(state.kind),
                if (state.name == null) "Playback devices: no output selected"
                else "Playback devices: ${if (state.playing) "playing" else "paused"} on ${state.name}",
                tint = if (state.remote) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            if (state.remote) Text("↗", Modifier.align(Alignment.TopEnd).offset(x = 8.dp, y = (-8).dp),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
    }
}
