package dev.spofify.mobile.playback

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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

private sealed interface PlayerOverlay {
    data object Queue : PlayerOverlay
    data object Devices : PlayerOverlay
    data class Lyrics(val trackId: String, val binding: String) : PlayerOverlay {
        fun matches(selection: PlayerTrackSelection) = trackId == selection.track.id && binding == selection.binding
    }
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
        factory = viewModelFactory { initializer { TrackContentViewModel(contentApi, local = localContent) } })
    val selection = playback.project { it.trackSelection() }.value
    if (selection == null) {
        LaunchedEffect(contentModel) { contentModel.select(null, "") }
        return
    }
    val track = selection.track
    val binding = selection.binding
    val recording by playback.project { it.displayRecording }
    val downloadOnly by playback.project { it.requiresDownloadedRecording }
    val inventory = accountMusic?.retainedExtras?.collectAsStateWithLifecycle()?.value.orEmpty()
    val retained = inventory[track.id]
    val nearby = if (downloadOnly && accountMusic != null) {
        nearbyDownload(playback, accountMusic, contentApi, inventory, track.id)
    } else null
    val canReadRetained = recording != null && retained?.contentRecording == recording && (!downloadOnly || retained?.offline == true)
    val allowLive = if (accountMusic == null) !localContent else playback.project { it.allowsLiveTrackContent }.value && !localContent
    // Offline reads are shared with the neighbour window, including on first open.
    val hasContent = canReadRetained && (!downloadOnly || nearby != null)
    LaunchedEffect(contentModel, binding, track.id, recording, downloadOnly, hasContent, allowLive, expanded) {
        contentModel.select(track.id, binding, recording, allowLive,
            if (hasContent && accountMusic != null) suspend {
                nearby ?: accountMusic.readRetainedContent(track.id, requireNotNull(recording), downloadOnly) { contentApi.isCurrent }
            } else null, expanded = expanded)
    }
    if (!expanded) return

    val content = contentModel.state.collectAsStateWithLifecycle()
    fun TrackContentState.matchesCurrent(): Boolean = contentApi.isCurrent && trackId == track.id && this.binding == binding && this.recording == recording &&
        (if (recording != null) canReadRetained else allowLive)
    val currentContent = content.project { it.takeIf { value -> value.matchesCurrent() }
        ?: TrackContentState(trackId = track.id, binding = binding, recording = recording,
            retainedWaveformAbsent = contentApi.isCurrent && recording != null && retained != null &&
                retained.recording == recording && retained.contentRecording == null && (!downloadOnly || retained.offline)) }

    var overlay by remember(controller, contentApi) {
        mutableStateOf(when (creditReturn?.placeFor(selection)) {
            PlayerCreditPlace.QUEUE -> PlayerOverlay.Queue
            PlayerCreditPlace.LYRICS -> PlayerOverlay.Lyrics(track.id, binding)
            else -> null
        })
    }
    LaunchedEffect(creditReturn) { if (creditReturn != null) onCreditReturnUsed() }
    fun creditNavigation(place: PlayerCreditPlace): NavigateMusic = { onNavigate(it, selection.creditReturn(place)) }
    val headerNavigation = creditNavigation(PlayerCreditPlace.NOW_PLAYING)
    LaunchedEffect(binding, track.id) {
        if ((overlay as? PlayerOverlay.Lyrics)?.matches(selection) == false) overlay = null
    }
    val scroll = rememberScrollState()
    val dismissWithoutScrolling by remember(scroll) {
        derivedStateOf { scroll.maxValue == 0 && scroll.value == 0 }
    }
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        SpofifyDialogSystemBars()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                val density = LocalDensity.current
                val largeText = density.fontScale >= 1.5f
                val horizontal = if (largeText) 16.dp else 20.dp
                val dismissGesture = Modifier.playerDismissGesture(binding, dismissWithoutScrolling, onDismiss)
                PlayerBodyLayout(
                    availableHeight = (maxHeight - 34.dp).coerceAtLeast(0.dp),
                    largeText = largeText,
                    modifier = Modifier.fillMaxWidth().verticalScroll(scroll)
                        .padding(start = horizontal, end = horizontal, top = 16.dp, bottom = 18.dp)
                        .semantics { customActions = listOf(CustomAccessibilityAction("Dismiss player") { onDismiss(); true }) },
                    header = {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            val header = Modifier.weight(1f).heightIn(min = 48.dp)
                            val album = albumCredit(track.albumName, track.albumId, fallbackLabel = "Open album")
                            if (album == null) Spacer(header)
                            else MusicCreditLabel(album, headerNavigation, header,
                                style = MaterialTheme.typography.bodyLarge.merge(playerSupportingTextStyle))
                            IconButton(onDismiss, Modifier.size(48.dp)) {
                                SpofifyIcon(SpofifyGlyph.Down, "Collapse player")
                            }
                        }
                    },
                    artwork = { size ->
                        // Keep the swipe region's original corners; MusicArtwork paints the shared tile.
                        MusicArtwork(MusicKind.TRACK, track.id, loader,
                            Modifier.size(size).clip(RoundedCornerShape(7.dp)).then(dismissGesture),
                            cue = TrackRowCue.NONE, cover = playback.project { it.playingCover }.value)
                    },
                    gap = { height ->
                        FullPlayerLyricEntry(playback, currentContent, height, dismissGesture) {
                            overlay = PlayerOverlay.Lyrics(track.id, binding)
                        }
                    },
                    controls = { Column(Modifier.fillMaxWidth()) {
                        val credits = remember(track.artists, track.albumArtist) { track.artistCredits() }
                        Column(Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(track.name, Modifier.semantics { heading() }, style = MaterialTheme.typography.bodyLarge.copy(fontSize = 22.5.sp,
                                lineHeight = 26.1.sp, fontWeight = FontWeight.Bold))
                            if (credits.any { it.label.isNotBlank() }) MusicCredits(credits, headerNavigation, Modifier.fillMaxWidth().padding(top = 2.dp),
                                style = MaterialTheme.typography.bodyLarge.merge(playerSupportingTextStyle))
                        }
                        val seekContext = playback.project { it.gestureContext }.value
                        val preview = if (contentApi.isCurrent && (recording == null || canReadRetained)) nearby?.waveform else null
                        PlaybackSeek(playback, seekContext, currentContent, seekbarStyle, preview) { seconds, source ->
                            controller.seek(seekContext, seconds, source)
                        }
                        FullPlayerTransport(playback, controller)
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                PlayerOutputButton(playback) { overlay = PlayerOverlay.Devices }
                            }
                            Spacer(Modifier.weight(3f))
                            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                IconButton({ overlay = PlayerOverlay.Queue }, Modifier.size(48.dp)) { SpofifyIcon(SpofifyGlyph.Queue, "See queue") }
                            }
                        }
                        FullPlayerNotice(playback)
                    }
                })
            }
        }
        when (val panel = overlay) {
            PlayerOverlay.Queue -> QueueSheet(controller, loader, creditNavigation(PlayerCreditPlace.QUEUE)) { overlay = null }
            PlayerOverlay.Devices -> DevicesSheet(controller.controller) { overlay = null }
            is PlayerOverlay.Lyrics -> if (panel.matches(selection)) {
                PlayerLyricsSheet(track, currentContent, playback, controller, {
                    contentModel.liveLyrics()?.takeIf { it.matchesCurrent() &&
                        (recording == null || accountMusic?.hasRetainedContent(track.id, requireNotNull(recording), downloadOnly) == true) }
                },
                    creditNavigation(PlayerCreditPlace.LYRICS)) { overlay = null }
            }
            null -> Unit
        }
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
        currentLine != null -> Column(Modifier.fillMaxWidth().height(height)) {
            PlayerLyricViewport(currentLine, (height - 8.dp).coerceAtLeast(0.dp), onOpen)
            Spacer(Modifier.height(8.dp))
        }
        entry == LyricEntry.HIDDEN -> Spacer(Modifier.fillMaxWidth().height(height).then(dismissGesture))
        else -> Box(Modifier.fillMaxWidth().height(height), contentAlignment = Alignment.Center) {
            if (entry == LyricEntry.AVAILABLE) TextButton(onOpen) { Text("View lyrics") }
            else Text("Lyrics unavailable", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun FullPlayerTransport(playback: State<PlayerPresentation>, controller: AppPlayback) {
    val state by playback.project { TransportState(it.ready, it.wantsPause, it.queue?.shuffle == true, it.queue?.repeat ?: "off") }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        TransportSlot(Modifier.weight(1f), "Shuffle", SpofifyGlyph.Shuffle, state.ready, active = state.shuffle) { controller.toggleShuffle() }
        TransportSlot(Modifier.weight(1f), "Previous song", SpofifyGlyph.Previous, state.ready) { controller.previous() }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            FilledIconButton({ controller.toggle() }, Modifier.size(64.dp), enabled = state.ready, shape = CircleShape) {
                SpofifyIcon(if (state.wantsPause) SpofifyGlyph.Pause else SpofifyGlyph.Play,
                    if (state.wantsPause) "Pause" else "Play")
            }
        }
        TransportSlot(Modifier.weight(1f), "Next song", SpofifyGlyph.Next, state.ready) { controller.next() }
        val repeat = state.repeat
        TransportSlot(Modifier.weight(1f), "Repeat ${if (repeat == "all") "queue" else repeat}",
            if (repeat == "one") SpofifyGlyph.RepeatOne else SpofifyGlyph.Repeat, state.ready,
            active = repeat != "off") { controller.cycleRepeat() }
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
                SpofifyIcon(glyph, label, tint = tint)
                if (active) Box(Modifier.align(Alignment.BottomCenter).size(4.dp).background(tint, CircleShape))
            }
        }
    }
}

private fun Modifier.playerDismissGesture(binding: String, eligible: Boolean, onDismiss: () -> Unit): Modifier =
    pointerInput(binding, eligible) {
        if (!eligible) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var peak = 0f
            while (true) {
                val event = awaitPointerEvent()
                val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                val dx = pointer.position.x - down.position.x
                val dy = pointer.position.y - down.position.y
                if (pointer.isConsumed || event.changes.count { it.pressed } > 1 || dy < -12.dp.toPx() ||
                    (abs(dx) > 12.dp.toPx() && abs(dx) > abs(dy) / 1.5f) ||
                    (peak > 24.dp.toPx() && dy < peak - 20.dp.toPx())) break
                peak = max(peak, dy)
                if (dy > 16.dp.toPx() && dy > abs(dx) * 1.5f) pointer.consume()
                if (!pointer.pressed) {
                    if (dy >= 72.dp.toPx() && peak - dy <= 20.dp.toPx() && abs(dx) < 40.dp.toPx() && dy > abs(dx) * 1.5f) onDismiss()
                    break
                }
            }
        }
    }
