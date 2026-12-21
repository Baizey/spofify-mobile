package dev.spofify.mobile.playback

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.core.personal.PersonalPlaylistSummary
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.feature.library.MusicArtwork
import dev.spofify.mobile.feature.library.MusicCredits
import dev.spofify.mobile.feature.library.NavigateMusic
import dev.spofify.mobile.feature.library.QuickAddPicker
import dev.spofify.mobile.feature.library.TrackCoverPreference
import dev.spofify.mobile.feature.library.artistCredits
import kotlin.math.abs
import kotlinx.coroutines.delay

private val PlayerTouchTarget = Spacing.target
private val BloomCardShape = RoundedCornerShape(16.dp)

/** Crossing the restart threshold may change the preview, but never retarget a gesture to another queue entry. */
internal data class MiniSwipeBinding(
    val context: PlaybackGestureContext, val position: Int?, val previousKey: Long?, val nextKey: Long?,
)

private fun PlayerPresentation.miniSwipeBinding() = MiniSwipeBinding(
    gestureContext, queue?.position, view.previousTarget(atStart = true)?.key, view.nextTarget?.key,
)

internal data class MiniPlayerState(
    val binding: MiniSwipeBinding, val track: PlaybackTrack?, val previous: PlaybackTrack?, val next: PlaybackTrack?,
    val ready: Boolean, val wantsPause: Boolean, val cover: TrackCoverPreference.Installed,
)

internal fun PlayerPresentation.miniPlayerState(): MiniPlayerState {
    val track = queue?.current
    val privateQueue = view.offline || view.isolatedOutput
    // Resume can recover a detached output. Next/Previous cannot, and a pending Add is not yet a destination.
    val navigable = ready && !view.speculativeVisit && (view.localOutput || selectedOutput() != null) && track != null &&
        (privateQueue || isPublishedQueueKey(track.key))
    fun target(row: PlaybackTrack?) = row?.takeIf { navigable && (privateQueue || isPublishedQueueKey(it.key)) }
    return MiniPlayerState(miniSwipeBinding(), track, target(view.previousTarget()), target(view.nextTarget),
        ready, wantsPause, playingCover)
}

internal fun AppPlayback.commitMiniSwipe(binding: MiniSwipeBinding, previous: Boolean, shownKey: Long?) {
    val latest = presentation.miniPlayerState()
    if (shownKey == null || latest.binding != binding) return
    if (previous) {
        if (latest.previous?.key == shownKey) previousIfPreviewed(shownKey)
    } else if (latest.next?.key == shownKey) next()
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MiniPlayer(
    controller: AppPlayback, loader: ImageLoader, onExpand: () -> Unit, onDevices: () -> Unit, onNavigate: NavigateMusic,
    quickAdd: MiniPlaylistAdd? = null,
) {
    val playback = controller.observeState()
    val state = playback.project { it.miniPlayerState() }.value
    val track = state.track
    val ready = state.ready
    val previous = state.previous
    val next = state.next
    // A swipe owns its original queue binding, but the displayed target can become Restart during the drag.
    val shownPrevious by rememberUpdatedState(previous?.key)
    val previousSwipe = previous?.let { { controller.commitMiniSwipe(state.binding, previous = true, shownPrevious) } }
    val nextSwipe = next?.let { { controller.commitMiniSwipe(state.binding, previous = false, it.key) } }
    val binding = controller to state.binding
    var actions by remember(controller) { mutableStateOf(false) }
    LaunchedEffect(binding) { actions = false }
    val colors = MaterialTheme.colorScheme
    val origin = LocalBloomOrigin.current
    DisposableEffect(origin) { onDispose { origin?.card = null; origin?.cover = null } }
    val art = rememberBloomArt(loader, track?.id, state.cover, mini = true)
    val windowHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
    val minimum = if (windowHeight < 780.dp) 60.dp else 66.dp
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 5.dp, bottom = 1.dp)) {
        val narrow = maxWidth < 364.dp
        Row(
            Modifier.fillMaxWidth().heightIn(min = minimum).onGloballyPositioned { origin?.card = it.screenRect() }
                .shadow(5.dp, BloomCardShape).clip(BloomCardShape)
                .bloomBackdrop(art, BloomSurface.MINI)
                .drawWithContent {
                    drawContent()
                    // Continuous progress is draw-only. The projected preview changes just at the restart boundary.
                    val frame = playback.value
                    val progress = frame.queue?.current?.let { miniPlayerProgress(frame.elapsed, frame.duration) }
                    if (progress != null) {
                        val height = 2.dp.toPx()
                        val inset = 12.dp.toPx()
                        val width = (size.width - 2 * inset).coerceAtLeast(0f)
                        val bottomEdge = Offset(inset, size.height - height)
                        drawRect(colors.onSurface.copy(alpha = .13f), bottomEdge, Size(width, height))
                        drawRect(colors.primary, bottomEdge, Size(width * progress, height))
                    }
                }.padding(start = 10.dp, end = if (narrow) 6.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (narrow) 0.dp else 1.dp),
        ) {
            if (track == null) {
                Text("No song selected", Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            } else {
                SwipeActionSurface(binding,
                    onRight = previousSwipe,
                    onLeft = nextSwipe,
                    modifier = Modifier.weight(1f), excludeEnd = 0.dp, slideOutOnCommit = true,
                    background = { offset, width ->
                        val neighbour = if (offset > 0) previous else next
                        if (neighbour != null && offset != 0f) {
                            val preview = Modifier.matchParentSize().clearAndSetSemantics { }
                            if (neighbour.key == track.key) {
                                Box(preview, contentAlignment = if (offset > 0) Alignment.CenterStart else Alignment.CenterEnd) {
                                    Box(Modifier.fillMaxWidth(abs(offset) / width), contentAlignment = Alignment.Center) {
                                        SpofifyIcon(SpofifyGlyph.Repeat, null, Modifier.size(28.dp), tint = colors.onSurface)
                                    }
                                }
                            } else Box(preview.graphicsLayer {
                                translationX = if (offset > 0) -width + offset else width + offset
                            }) {
                                MiniIdentity(neighbour, loader, Modifier.fillMaxSize(), minimum, narrow,
                                    cover = TrackCoverPreference.Retained(state.cover.downloadOnly))
                            }
                        }
                    }) {
                    MiniIdentity(track, loader, Modifier.fillMaxWidth()
                        .semantics { contentDescription = "Open player for ${track.name}" }
                        .miniPlayerDirectionKeys(previousSwipe, nextSwipe)
                        .combinedClickable(role = Role.Button, onClick = onExpand,
                            onLongClickLabel = "Playback actions", onLongClick = { actions = true }),
                        minimum, narrow, state.cover, onNavigate, art, origin)
                }
            }
            if (quickAdd != null && track != null) key(quickAdd, track.key, track.id) {
                MiniAddButton(quickAdd, track)
            }
            PlayerOutputButton(playback, onDevices)
            val canToggle = ready && track != null
            IconButton({ controller.toggle() }, enabled = canToggle, modifier = Modifier.size(PlayerTouchTarget)) {
                Box(Modifier.size(42.dp).background(if (canToggle) colors.primary else colors.surfaceVariant, CircleShape),
                    contentAlignment = Alignment.Center) {
                    SpofifyIcon(if (state.wantsPause) SpofifyGlyph.Pause else SpofifyGlyph.Play,
                        if (state.wantsPause) "Pause" else "Play", Modifier.size(23.dp),
                        tint = if (canToggle) colors.onPrimary else colors.onSurfaceVariant)
                }
            }
        }
    }
    if (actions && track != null) SpofifySheet({ actions = false }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 22.dp)) {
            SheetHeading(track.name)
            SheetAction("Next", SpofifyGlyph.Next, nextSwipe != null) { actions = false; nextSwipe?.invoke() }
            val restart = previous?.key == track.key
            SheetAction(if (restart) "Restart" else "Previous", if (restart) SpofifyGlyph.Repeat else SpofifyGlyph.Previous,
                previousSwipe != null) { actions = false; previousSwipe?.invoke() }
        }
    }
}

/** The picker outlives the dock (hidden for the IME), but never its account or screen. */
internal class MiniPlaylistAdd(val quick: PlaylistQuickAdd) {
    var selection by mutableStateOf<PlaybackTrack?>(null)
    var sent by mutableStateOf<Receipt?>(null)

    class Receipt(val song: PlaybackTrack, val playlist: PersonalPlaylistSummary) {
        var status by mutableStateOf(AddStatus.PENDING)
    }
}

@Composable
internal fun MiniAddPicker(add: MiniPlaylistAdd, enabled: Boolean = true) {
    key(add) {
        add.selection?.let { song ->
            QuickAddPicker(add.quick, song, enabled = enabled, onSent = { add.sent = MiniPlaylistAdd.Receipt(song, it) }) {
                add.selection = null
            }
        }
        add.sent?.let { receipt ->
            LaunchedEffect(receipt) {
                receipt.status = add.quick.receipt(receipt.playlist.id, receipt.song.id)
                delay(2_000)
                if (add.sent === receipt) add.sent = null
            }
        }
    }
}

@Composable
private fun MiniAddButton(add: MiniPlaylistAdd, track: PlaybackTrack) {
    val receipt = add.sent?.takeIf { it.song.key == track.key && it.song.id == track.id }
    val target = receipt?.playlist
    val status = receipt?.status ?: AddStatus.READY
    val online by add.quick.state.collectAsStateWithLifecycle().project { it.online }
    val colors = MaterialTheme.colorScheme
    IconButton({ add.selection = track }, enabled = online, modifier = Modifier.size(PlayerTouchTarget)) {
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
private fun MiniIdentity(
    track: PlaybackTrack, loader: ImageLoader, modifier: Modifier, minimum: Dp, narrow: Boolean,
    cover: TrackCoverPreference, onNavigate: NavigateMusic? = null, art: BloomArt? = null, origin: BloomOrigin? = null,
) {
    // A scaled identity can grow; don't squeeze the last readable characters out of a narrow card.
    Row(modifier.heightIn(min = minimum).padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 11.dp)) {
        if (!narrow || LocalDensity.current.fontScale < 1.5f) {
            DisposableEffect(origin) { onDispose { origin?.cover = null } }
            MusicArtwork(MusicKind.TRACK, track.id, loader,
                Modifier.size(if (narrow) 40.dp else 43.dp).onGloballyPositioned { origin?.cover = it.screenRect() },
                cue = TrackRowCue.NONE, cover = cover, onImage = art?.onImage)
        }
        Column(Modifier.weight(1f).padding(end = 3.dp)) {
            Text(track.name, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = if (narrow) 13.5.sp else 14.sp,
                    lineHeight = 18.sp, fontWeight = FontWeight.SemiBold))
            val credits = remember(track.artists, track.albumArtist) { track.artistCredits() }
            if (credits.isNotEmpty()) MusicCredits(credits, onNavigate, Modifier.padding(top = 3.dp), maxLines = 1,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = if (narrow) 11.5.sp else 12.sp, lineHeight = 16.sp))
        }
    }
}

internal data class PlayerOutputState(
    val enabled: Boolean, val remote: Boolean, val playing: Boolean, val name: String?, val kind: PlaybackDeviceKind,
)

private fun PlayerPresentation.selectedOutput() = if (onlineReady && !view.isolatedOutput) view.devices.firstOrNull {
    it.deviceId == view.snapshot?.selectedDeviceId && it.available && it.canPlay
} else null

internal fun PlayerPresentation.outputState(): PlayerOutputState {
    val selected = selectedOutput()
    val remote = isPlaying && selected != null && !view.localOutput
    val name = selected?.name ?: if (view.localOutput) "this phone" else null
    return PlayerOutputState(onlineReady, remote, isPlaying && name != null, name, selected?.kind ?: PlaybackDeviceKind.NEUTRAL)
}

internal val PlayerOutputState.description: String
    get() = if (name == null) "Playback devices: no output selected"
        else "Playback devices: ${if (playing) "playing" else "paused"} on $name"

@Composable
internal fun PlayerOutputGlyph(state: PlayerOutputState) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
        SpofifyIcon(outputGlyph(state.kind), null, tint = when {
            state.remote -> colors.primary
            !state.enabled -> colors.onSurfaceVariant
            else -> LocalContentColor.current
        })
        if (state.remote) Text("↗", Modifier.align(Alignment.TopEnd).offset(x = 6.dp, y = (-7).dp).clearAndSetSemantics { },
            style = MaterialTheme.typography.labelSmall, color = colors.primary)
    }
}

@Composable
internal fun PlayerOutputButton(playback: State<PlayerPresentation>, onClick: () -> Unit) {
    val state by playback.project { it.outputState() }
    IconButton(onClick, enabled = state.enabled, modifier = Modifier.size(PlayerTouchTarget)
        .semantics { contentDescription = state.description }) {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) { PlayerOutputGlyph(state) }
    }
}
