package dev.spofify.mobile.playback

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import coil3.ImageLoader
import dev.spofify.mobile.core.cache.MusicRecording
import dev.spofify.mobile.core.cache.StoredSong
import dev.spofify.mobile.core.content.TrackContentApi
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.offline.RetainedTrackContent
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.feature.library.MusicArtwork
import dev.spofify.mobile.feature.library.MusicCreditLabel
import dev.spofify.mobile.feature.library.MusicDestination
import dev.spofify.mobile.feature.library.MusicCredits
import dev.spofify.mobile.feature.library.NavigateMusic
import dev.spofify.mobile.feature.library.albumCredit
import dev.spofify.mobile.feature.library.artistCredits
import java.io.Serializable
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.launch

internal data class PlayerTrackSelection(val track: PlaybackTrack, val binding: String, val occurrenceId: String?) {
    fun creditReturn(place: PlayerCreditPlace): PlayerCreditReturn? = occurrenceId?.takeIf(String::isNotBlank)?.let {
        PlayerCreditReturn(it, track.id, place, binding)
    }
}

internal enum class PlayerCreditPlace { NOW_PLAYING, QUEUE, LYRICS }

/** Saved with the destination entry, from the player selection that rendered the credit. */
internal data class PlayerCreditReturn(
    val occurrenceId: String, val trackId: String, val place: PlayerCreditPlace, val binding: String,
) : Serializable {
    fun placeFor(selection: PlayerTrackSelection?): PlayerCreditPlace? {
        if (selection == null || selection.occurrenceId != occurrenceId || selection.track.id != trackId) return null
        // The player root remains a safe destination; only the content-bound panel expires.
        return if (place == PlayerCreditPlace.LYRICS && binding != selection.binding) PlayerCreditPlace.NOW_PLAYING else place
    }
}

internal fun PlayerPresentation.trackSelection(): PlayerTrackSelection? {
    val track = queue?.current ?: return null
    val occurrence = queue?.occurrence?.eventId
    val binding = trackContentBinding(track.key)
    return PlayerTrackSelection(track, binding, occurrence)
}

private data class TransportState(val ready: Boolean, val wantsPause: Boolean, val shuffle: Boolean, val repeat: String)

// Queue edits and advances preserve the played prefix; starting a collection allocates fresh keys.
private data class QueueRoot(val session: String, val offline: Boolean, val firstKey: Long, val firstId: String)

private sealed interface PlayerOverlay : Serializable {
    data object Queue : PlayerOverlay
    data object Devices : PlayerOverlay
    data class Lyrics(val trackId: String, val binding: String) : PlayerOverlay {
        fun matches(selection: PlayerTrackSelection) = trackId == selection.track.id && binding == selection.binding
    }
}

private fun PlayerCreditReturn?.overlayFor(selection: PlayerTrackSelection): PlayerOverlay? = when (this?.placeFor(selection)) {
    PlayerCreditPlace.QUEUE -> PlayerOverlay.Queue
    PlayerCreditPlace.LYRICS -> PlayerOverlay.Lyrics(selection.track.id, selection.binding)
    else -> null
}

// Keep each read with its exact download as it moves from next/previous to current.
// Leaving the three-song window cancels the read and releases its content.
@Composable
private fun nearbyDownload(
    playback: State<PlayerPresentation>, music: AccountMusic, api: TrackContentApi,
    retained: Map<String, StoredSong>, current: String,
): RetainedTrackContent? {
    val nearby by playback.project { it.queue?.nearbyTrackIds().orEmpty() }
    val recordings = nearby.associateWith { retained[it]?.takeIf { song -> song.offline }?.contentRecording }
    var prepared by remember(music, api) { mutableStateOf(emptyMap<MusicRecording, RetainedTrackContent>()) }
    LaunchedEffect(music, api, recordings) {
        prepared = prepared.filterKeys { it in recordings.values }
        for ((id, recording) in recordings) {
            if (recording == null || recording in prepared) continue
            launch {
                val content = music.readRetainedContent(id, recording, true) { api.isCurrent } ?: return@launch
                prepared += recording to content
            }
        }
    }
    return recordings[current]?.let { prepared[it] }
}

internal fun PlaybackQueueState.nearbyTrackIds(): List<String> {
    if (current == null) return emptyList()
    return (-1..1).mapNotNull { offset ->
        val index = position + offset
        queue.getOrNull(if (repeat == "all") index.mod(queue.size) else index)?.id
    }.distinct()
}

@Composable
internal fun FullPlayer(
    controller: AppPlayback,
    loader: ImageLoader,
    contentApi: TrackContentApi,
    localContent: Boolean,
    creditReturn: PlayerCreditReturn?,
    onCreditReturnUsed: () -> Unit,
    onNavigate: (MusicDestination, PlayerCreditReturn?) -> Unit,
    accountMusic: AccountMusic? = null,
    seekbarStyle: SeekbarStyle = SeekbarStyle.default,
    expanded: Boolean = true,
    onDismiss: () -> Unit,
) {
    val playback = controller.observeState()
    val contentModel: TrackContentViewModel = viewModel(key = "track-content-${System.identityHashCode(contentApi)}",
        factory = viewModelFactory { initializer { TrackContentViewModel(contentApi, accountMusic?.catalog) } })
    val selection = playback.project { it.trackSelection() }.value
    if (selection == null) {
        LaunchedEffect(contentModel) { contentModel.select(null, "") }
        return
    }
    val track = selection.track
    val binding = selection.binding
    val recording by playback.project { it.displayRecording }
    val downloadOnly by playback.project { it.requiresDownloadedRecording }
    val duration by playback.project { it.waveformDuration }
    val inventory = accountMusic?.retainedExtras?.collectAsStateWithLifecycle()?.value.orEmpty()
    val retained = inventory[track.id]
    val nearby = if (downloadOnly && accountMusic != null) {
        nearbyDownload(playback, accountMusic, contentApi, inventory, track.id)
    } else null
    val retainedRecording = retained?.contentRecording?.takeIf {
        (!downloadOnly || retained.offline) && (recording == null || it == recording)
    }
    val allowLive = if (accountMusic == null) !localContent else playback.project { it.allowsLiveTrackContent }.value && !localContent
    // Offline reads are shared with the neighbour window, including on first open.
    val hasContent = retainedRecording != null && (!downloadOnly || nearby != null)
    LaunchedEffect(contentModel, binding, track.id, recording, downloadOnly, retainedRecording, hasContent, allowLive, expanded, duration) {
        contentModel.select(track.id, binding, recording, allowLive,
            if (hasContent && accountMusic != null) suspend {
                nearby ?: accountMusic.readRetainedContent(track.id, requireNotNull(retainedRecording), downloadOnly) { contentApi.isCurrent }
            } else null, expanded = expanded, retainedRecording = retainedRecording.takeIf { hasContent },
            durationSeconds = duration)
    }
    val motion = rememberBloomMotion(expanded)
    // Keep the anchor through credit navigation and edits, but never apply it to a replacement queue.
    val queueRoot by playback.project { frame ->
        frame.queue?.queue?.firstOrNull()?.let { QueueRoot(frame.view.sessionId, frame.view.offline, it.key, it.id) }
    }
    val queueList = key(controller, queueRoot) { rememberLazyListState() }
    if (!expanded && !motion.visible) return

    val content = contentModel.state.collectAsStateWithLifecycle()
    fun TrackContentState.matchesCurrent(): Boolean = contentApi.isCurrent && trackId == track.id && this.binding == binding && this.recording == recording
    val currentContent = content.project { it.takeIf { value -> value.matchesCurrent() }
        ?: TrackContentState(trackId = track.id, binding = binding, recording = recording) }

    var overlay by rememberSaveable(controller, contentApi) { mutableStateOf(creditReturn.overlayFor(selection)) }
    LaunchedEffect(expanded, creditReturn) {
        if (!expanded) overlay = null
        else if (creditReturn != null) {
            overlay = creditReturn.overlayFor(selection)
            onCreditReturnUsed()
        }
    }
    val session = motion.inputSession.takeIf { expanded }
    val interactive = session != null
    fun send(command: AppPlayback.() -> Unit) {
        if (session != null && motion.inputSession === session && overlay == null) controller.command()
    }
    val dismiss = {
        motion.dismiss()
        onDismiss()
    }
    fun creditNavigation(place: PlayerCreditPlace): NavigateMusic = {
        if (session != null && motion.inputSession === session) {
            motion.dismiss(forCredit = true)
            onNavigate(it, selection.creditReturn(place))
        }
    }
    val headerNavigation = creditNavigation(PlayerCreditPlace.NOW_PLAYING)
    LaunchedEffect(binding, track.id) {
        if ((overlay as? PlayerOverlay.Lyrics)?.matches(selection) == false) overlay = null
    }
    val scroll = rememberScrollState()
    val dismissWithoutScrolling by remember(scroll) {
        derivedStateOf { scroll.maxValue == 0 && scroll.value == 0 }
    }
    val cover = playback.project { it.playingCover }.value
    val art = rememberBloomArt(loader, track.id, cover)
    BloomDialog({ if (expanded) dismiss() }) {
        val dismissGesture = Modifier.playerDismissGesture(binding, interactive && dismissWithoutScrolling, motion, dismiss)
        val input = if (interactive) Modifier else Modifier.clearAndSetSemantics { }.onPreviewKeyEvent { true }
        BoxWithConstraints(Modifier.fillMaxSize().then(input).then(motion.frame).bloomBackdrop(art, BloomSurface.PLAYER)) {
            val metrics = remember(maxWidth, maxHeight) { PlayerMetrics(maxWidth, maxHeight) }
            val safe = WindowInsets.safeDrawing.union(WindowInsets(top = metrics.statusClearance))
            BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(safe).padding(bottom = metrics.bottom)) {
                val height = maxHeight
                Box(Modifier.fillMaxSize().verticalScroll(scroll), contentAlignment = Alignment.TopCenter) {
                    PlayerBodyLayout(
                        metrics = metrics, availableHeight = height, largeText = LocalDensity.current.fontScale >= 1.5f,
                        modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(horizontal = metrics.gutter)
                            .semantics { customActions = listOf(CustomAccessibilityAction("Dismiss player") { dismiss(); true }) },
                        header = { PlayerHeader(track, metrics, headerNavigation, dismiss) },
                        artwork = { size ->
                            Box(Modifier.size(size).then(motion.coverBounds).then(dismissGesture)) {
                                MusicArtwork(MusicKind.TRACK, track.id, loader, Modifier.fillMaxSize().then(motion.coverTransform)
                                    .shadow(24.dp, RoundedCornerShape(16.dp), clip = true),
                                    cue = TrackRowCue.NONE, cover = cover, onImage = art.onImage)
                            }
                        },
                        gap = { gap ->
                            FullPlayerLyricEntry(playback, currentContent, gap, dismissGesture) {
                                overlay = PlayerOverlay.Lyrics(track.id, binding)
                            }
                        },
                        controls = {
                            Column(Modifier.fillMaxWidth()) {
                                PlayerIdentity(track, metrics, headerNavigation)
                                val seekContext = playback.project { it.gestureContext }.value
                                val preview = if (contentApi.isCurrent && (recording == null || retainedRecording == recording)) nearby?.waveform else null
                                // Dropping these nodes cancels captured pointers. The session check also
                                // rejects a Slider finish callback dispatched by cancellation itself.
                                key(session) {
                                    PlaybackSeek(playback, seekContext, currentContent, seekbarStyle, preview) { seconds, source ->
                                        send { seek(seekContext, seconds, source) }
                                    }
                                    FullPlayerTransport(playback, metrics, ::send)
                                }
                                PlayerFooter(playback, metrics, { overlay = PlayerOverlay.Devices }, { overlay = PlayerOverlay.Queue })
                                FullPlayerNotice(playback)
                            }
                        },
                    )
                }
            }
            // The reveal mask clips drawing, not hit testing. Block new touches in both directions.
            if (!interactive) Box(Modifier.matchParentSize().pointerInput(Unit) {
                awaitEachGesture { awaitFirstDown(requireUnconsumed = false).consume() }
            }.clearAndSetSemantics { })
        }
        if (interactive) when (val panel = overlay) {
            PlayerOverlay.Queue -> QueueSheet(controller, loader, creditNavigation(PlayerCreditPlace.QUEUE),
                onDismiss = { overlay = null }, list = queueList)
            PlayerOverlay.Devices -> DevicesSheet(controller.controller) { overlay = null }
            is PlayerOverlay.Lyrics -> if (panel.matches(selection)) {
                PlayerLyricsSheet(track, currentContent, playback, controller, {
                    contentModel.liveLyrics()?.takeIf { it.matchesCurrent() }
                }, creditNavigation(PlayerCreditPlace.LYRICS), art) { overlay = null }
            }
            null -> Unit
        }
    }
}

@Composable
private fun PlayerHeader(track: PlaybackTrack, metrics: PlayerMetrics, navigate: NavigateMusic, onDismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = metrics.headerHeight), verticalAlignment = Alignment.CenterVertically) {
        val header = Modifier.weight(1f).heightIn(min = Spacing.target)
        val album = albumCredit(track.albumName, track.albumId, fallbackLabel = "Open album")
        if (album == null) Spacer(header)
        else MusicCreditLabel(album, navigate, header,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
        IconButton(onDismiss, Modifier.offset(x = 10.dp).size(Spacing.target)) {
            SpofifyIcon(SpofifyGlyph.Down, "Collapse player", Modifier.size(26.dp))
        }
    }
}

@Composable
private fun PlayerIdentity(track: PlaybackTrack, metrics: PlayerMetrics, navigate: NavigateMusic) {
    val credits = remember(track.artists, track.albumArtist) { track.artistCredits() }
    Column(Modifier.fillMaxWidth().padding(bottom = metrics.identityGap).heightIn(min = metrics.identityHeight)) {
        Text(track.name, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium.copy(
            fontSize = metrics.titleSize, lineHeight = metrics.titleSize * 1.19f, letterSpacing = (-.05).em))
        if (credits.any { it.label.isNotBlank() }) MusicCredits(credits, navigate, Modifier.fillMaxWidth().padding(top = 5.dp),
            style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 22.5.sp))
    }
}

@Composable
private fun FullPlayerLyricEntry(
    playback: State<PlayerPresentation>, content: State<TrackContentState>, height: Dp,
    dismissGesture: Modifier, onOpen: () -> Unit,
) {
    val entry by content.project(::lyricEntry)
    val line by playback.project {
        val current = content.value
        if (lyricEntry(current) == LyricEntry.AVAILABLE) {
            if (current.recording == null) lyricViewportKey(current, (it.elapsed * 1000).toLong(), (it.duration * 1000).toLong())
            else it.savedLyricClock(current.recording)?.let { clock ->
                clock.elapsedMs?.let { elapsed -> lyricViewportKey(current, elapsed, clock.throughMs) }
            }
        } else null
    }
    val currentLine = line
    when {
        currentLine != null -> PlayerLyricViewport(currentLine, height, onOpen)
        entry == LyricEntry.HIDDEN -> Spacer(Modifier.fillMaxWidth().height(height).then(dismissGesture))
        else -> Box(Modifier.fillMaxWidth().height(height), contentAlignment = Alignment.Center) {
            val style = MaterialTheme.typography.bodyLarge.merge(playerSupportingTextStyle)
            if (entry == LyricEntry.AVAILABLE) TextButton(onOpen) { Text("View lyrics", style = style) }
            else Text("Lyrics unavailable", color = MaterialTheme.colorScheme.onSurfaceVariant, style = style)
        }
    }
}

@Composable
private fun FullPlayerTransport(playback: State<PlayerPresentation>, metrics: PlayerMetrics,
    send: (AppPlayback.() -> Unit) -> Unit) {
    val state by playback.project { TransportState(it.ready, it.wantsPause, it.queue?.shuffle == true, it.queue?.repeat ?: "off") }
    Row(Modifier.fillMaxWidth().padding(top = metrics.timesGap).heightIn(min = metrics.transportHeight),
        verticalAlignment = Alignment.CenterVertically) {
        TransportSlot(Modifier.weight(1f), "Shuffle", SpofifyGlyph.Shuffle, state.ready, active = state.shuffle) { send(AppPlayback::toggleShuffle) }
        TransportSlot(Modifier.weight(1f), "Previous song", SpofifyGlyph.Previous, state.ready) { send(AppPlayback::previous) }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            FilledIconButton({ send(AppPlayback::toggle) }, Modifier.size(metrics.playDiameter).aspectRatio(1f), enabled = state.ready, shape = CircleShape) {
                SpofifyIcon(if (state.wantsPause) SpofifyGlyph.Pause else SpofifyGlyph.Play,
                    if (state.wantsPause) "Pause" else "Play", Modifier.size(30.dp))
            }
        }
        TransportSlot(Modifier.weight(1f), "Next song", SpofifyGlyph.Next, state.ready) { send(AppPlayback::next) }
        val repeat = state.repeat
        TransportSlot(Modifier.weight(1f), "Repeat ${if (repeat == "all") "queue" else repeat}",
            if (repeat == "one") SpofifyGlyph.RepeatOne else SpofifyGlyph.Repeat, state.ready,
            active = repeat != "off") { send(AppPlayback::cycleRepeat) }
    }
}

internal fun PlayerPresentation.outputCaption(): String = when {
    view.offlineConfirmed -> "Offline"
    view.localOutput -> "This phone"
    else -> outputState().name?.takeIf { it.isNotBlank() } ?: "Devices"
}

@Composable
private fun PlayerFooter(playback: State<PlayerPresentation>, metrics: PlayerMetrics, devices: () -> Unit, queue: () -> Unit) {
    val state by playback.project { it.outputState() }
    val label by playback.project { it.outputCaption() }
    val colors = MaterialTheme.colorScheme
    val space = if (metrics.narrow) 6.dp else 9.dp
    val padding = if (metrics.narrow) 4.dp else 6.dp
    val style = MaterialTheme.typography.bodyMedium
    Row(Modifier.fillMaxWidth().padding(top = metrics.footerGap).heightIn(min = metrics.footerHeight),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        val button = Modifier.heightIn(min = Spacing.target)
        Row(button.weight(1f, fill = false).semantics { contentDescription = state.description }
            .clickable(enabled = state.enabled, role = Role.Button, onClick = devices).padding(horizontal = padding),
            horizontalArrangement = Arrangement.spacedBy(space), verticalAlignment = Alignment.CenterVertically) {
            val tint = if (state.remote) colors.primary else colors.onSurfaceVariant
            CompositionLocalProvider(LocalContentColor provides tint) { PlayerOutputGlyph(state) }
            Text(label, Modifier.clearAndSetSemantics { }, color = tint, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Row(button.semantics { contentDescription = "See queue" }.clickable(role = Role.Button, onClick = queue)
            .padding(horizontal = padding), horizontalArrangement = Arrangement.spacedBy(space), verticalAlignment = Alignment.CenterVertically) {
            SpofifyIcon(SpofifyGlyph.Queue, null, Modifier.size(22.dp), tint = colors.onSurfaceVariant)
            Text("Queue", Modifier.clearAndSetSemantics { }, style = style, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun FullPlayerNotice(playback: State<PlayerPresentation>) {
    val notice = playback.project { it.error }.value ?: return
    SelectionContainer {
        Text(notice, Modifier.padding(vertical = 12.dp), color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun TransportSlot(modifier: Modifier, label: String, glyph: SpofifyGlyph, enabled: Boolean, active: Boolean = false, onClick: () -> Unit) {
    Box(modifier, contentAlignment = Alignment.Center) {
        IconButton(onClick, Modifier.size(48.dp).semantics { if (label == "Shuffle") stateDescription = if (active) "On" else "Off" }, enabled = enabled) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val tint = when {
                    !enabled -> LocalContentColor.current
                    active -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurface
                }
                val size = if (glyph == SpofifyGlyph.Previous || glyph == SpofifyGlyph.Next) 28.dp else 23.dp
                SpofifyIcon(glyph, label, Modifier.size(size), tint)
                if (active) Box(Modifier.align(Alignment.BottomCenter).size(4.dp).background(tint, CircleShape))
            }
        }
    }
}

private fun Modifier.playerDismissGesture(binding: String, eligible: Boolean, motion: BloomMotion, onDismiss: () -> Unit): Modifier =
    pointerInput(binding, eligible, motion) {
        if (!eligible) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var peak = 0f
            var dragging = false
            var dismissed = false
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val pointer = event.changes.singleOrNull()?.takeIf { it.id == down.id } ?: break
                    val dx = pointer.position.x - down.position.x
                    val dy = pointer.position.y - down.position.y
                    if (pointer.isConsumed || dy < -12.dp.toPx() ||
                        (abs(dx) > 12.dp.toPx() && abs(dx) > abs(dy) / 1.5f) ||
                        (peak > 24.dp.toPx() && dy < peak - 20.dp.toPx())) break
                    peak = max(peak, dy)
                    if (dy > 16.dp.toPx() && dy > abs(dx) * 1.5f) {
                        dragging = true
                        motion.drag(dy)
                        pointer.consume()
                    }
                    if (!pointer.pressed) {
                        dismissed = dragging && dy >= 72.dp.toPx() && abs(dx) < 40.dp.toPx()
                        if (dismissed) onDismiss()
                        break
                    }
                }
            } finally {
                if (dragging && !dismissed) motion.cancelDrag()
            }
        }
    }
