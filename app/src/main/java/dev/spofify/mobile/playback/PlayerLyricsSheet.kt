package dev.spofify.mobile.playback

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.scrollToIndex
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.spofify.mobile.core.content.LyricLine
import dev.spofify.mobile.core.content.LyricsState
import dev.spofify.mobile.core.content.TrackLyrics
import dev.spofify.mobile.core.playback.PlaybackTrack
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.feature.library.MusicCredits
import dev.spofify.mobile.feature.library.NavigateMusic
import dev.spofify.mobile.feature.library.artistCredits
import dev.spofify.mobile.feature.library.duration
import kotlinx.coroutines.launch

@Composable
private fun LyricsHeading(track: PlaybackTrack, onNavigate: NavigateMusic, onDismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onDismiss, Modifier.size(48.dp)) {
            SpofifyIcon(SpofifyGlyph.Back, "Close lyrics", Modifier.scale(
                scaleX = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f, scaleY = 1f),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(Modifier.weight(1f)) {
            Text(track.name, Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp),
                fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            val credits = track.artistCredits()
            if (credits.isNotEmpty()) MusicCredits(credits, onNavigate,
                maxLines = 1, style = MaterialTheme.typography.bodyMedium)
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

private class LyricsOverlayLifetime { var active = true }
private data class LyricExtent(val throughMs: Long, val seekBeforeMs: Long)

@Composable
internal fun PlayerLyricsSheet(
    track: PlaybackTrack,
    content: State<TrackContentState>,
    playback: State<PlayerPresentation>,
    controller: AppPlayback,
    liveContent: () -> TrackContentState?,
    onNavigate: NavigateMusic,
    onDismiss: () -> Unit,
) {
    val owner = remember(controller) { LyricsOverlayLifetime() }
    DisposableEffect(owner) { onDispose { owner.active = false } }
    val dismiss = { owner.active = false; onDismiss() }
    // Same modal/credit owner through loading and through the exact-occurrence return from artist.
    Dialog(dismiss, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        SpofifyDialogSystemBars()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                LyricsHeading(track, { if (owner.active) { owner.active = false; onNavigate(it) } }, dismiss)
                val bound = content.value
                val lyrics = bound.lyrics
                when {
                    lyricEntry(bound) == LyricEntry.AVAILABLE && lyrics != null -> {
                        val visit by playback.project { it.lyricVisit()?.takeIf { visit -> visit.binding == bound.binding } }
                        val seekClock = playback.project { if (visit != null && it.lyricVisit() == visit) it.lyricClock() else null }
                        val recording = bound.recording
                        val clock = if (recording != null) playback.project { it.savedLyricClock(recording) } else seekClock
                        val hasReport by playback.project { it.actual != null }
                        // A pending command can hide the report. Keep the known duration for this
                        // visit, but never derive a highlight or an action from speculative elapsed.
                        var verifiedExtent by remember(visit, bound.binding, bound.recording, lyrics.recordingVersion, lyrics.sourceGeneration) {
                            mutableStateOf<LyricExtent?>(null)
                        }
                        // Follow the saved decoder's timeline, but bound interactive cues by the shared seek clock.
                        // Keep elapsed ticks out of composition until the active line or its eligibility changes.
                        val reportedExtent by clock.project { sample ->
                            sample?.let { LyricExtent(it.throughMs, seekClock.value?.seekBeforeMs ?: it.seekBeforeMs) }
                        }
                        SideEffect { if (reportedExtent != null || hasReport) verifiedExtent = reportedExtent }
                        val extent = reportedExtent ?: if (hasReport) null else verifiedExtent
                        val timed = remember(lyrics, extent) { extent?.takeIf { lyrics.hasTimeline(it.throughMs) } }
                        val index by clock.project { if (timed != null) it?.elapsedMs?.let(lyrics::timelineIndex) else null }
                        val seekable by clock.project { it?.elapsedMs != null && seekClock.value?.elapsedMs != null }
                        val renderedVisit = visit?.takeIf { timed != null && seekable &&
                            !bound.loadingLyrics && lyrics.trackId == track.id && lyrics.recordingVersion.isNotBlank() &&
                            lyrics.sourceGeneration.isNotBlank() }
                        key(bound.binding, bound.recording, lyrics.recordingVersion, lyrics.sourceGeneration) {
                            LyricsViewport(lyrics, timed, index, seekEnabled = renderedVisit != null, seekTarget = { i ->
                                renderedVisit?.let { LyricSeek(it, track.id, bound.lyricsRead, lyrics, i) }
                            }, seek = { target, activate ->
                                owner.active && controller.lyricSeek(target, liveContent(), activate)
                            }, modifier = Modifier.weight(1f).fillMaxWidth())
                        }
                    }
                    bound.trackId != track.id || bound.loadingLyrics ->
                        CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp))
                    else -> Text("Lyrics unavailable", Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun LyricsViewport(
    lyrics: TrackLyrics,
    extent: LyricExtent?,
    active: Int?,
    seekEnabled: Boolean,
    seekTarget: (Int) -> LyricSeek?,
    seek: (LyricSeek, activate: Boolean) -> Boolean,
    modifier: Modifier = Modifier,
) {
    val list = rememberLazyListState()
    val scale = remember(lyrics, extent) { extent?.let { LyricCueScale(lyrics, it.seekBeforeMs) } }
    var railPress by remember { mutableStateOf<LyricRailPress?>(null) }
    val railPreview = railPress?.cue?.takeIf { seekEnabled }
    var focusedCue by remember { mutableStateOf<LyricSeek?>(null) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var following by remember { mutableStateOf(true) }
    var browseEpoch by remember { mutableIntStateOf(0) }
    val manual = { browseEpoch++; following = false }
    val scroll = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) manual()
                return Offset.Zero
            }
        }
    }
    val scope = rememberCoroutineScope()
    val action by rememberUpdatedState(seek)
    val currentTarget by rememberUpdatedState(seekTarget)
    val currentScale by rememberUpdatedState(scale)
    val density = LocalDensity.current
    Column(modifier) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val railPressed = railPress != null
            LaunchedEffect(active, following, extent, constraints, density, railPressed) {
                if (extent != null && following && active != null && !railPressed) list.centerLyric(active)
            }
            LazyColumn(state = list, modifier = Modifier.fillMaxSize().nestedScroll(scroll)
                .lyricRailInput(list, rtl, { currentScale }, { currentTarget(it) }, { target, activate ->
                    action(target, activate)
                }, { browseEpoch }, { railPress = it })
                .onPreviewKeyEvent {
                    if (it.type == KeyEventType.KeyDown && it.key in listOf(Key.DirectionDown, Key.DirectionUp,
                            Key.PageDown, Key.PageUp, Key.MoveHome, Key.MoveEnd)) manual()
                    false
                }.pointerInput(list) {
                    awaitPointerEventScope {
                        while (true) if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Scroll) manual()
                    }
                }.semantics {
                    // LazyColumn's default accessibility scroll is programmatic, not nested UserInput.
                    scrollBy { _, y -> manual(); scope.launch { list.animateScrollBy(y) }; true }
                    scrollToIndex { index ->
                        if (index !in 0 until list.layoutInfo.totalItemsCount) false
                        else { manual(); scope.launch { list.scrollToItem(index) }; true }
                    }
                }, contentPadding = PaddingValues(horizontal = lyricHorizontalInset, vertical = 6.dp)) {
                if (lyrics.state == LyricsState.PLAIN) item("plain") {
                    Text(lyrics.plainText, Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                        style = lyricBodyStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else itemsIndexed(lyrics.lines, key = { i, _ -> i }) { i, line ->
                    val target = if (scale != null && i in scale) seekTarget(i) else null
                    val tap = if (target != null) Modifier.lyricTap(target,
                        eligible = { !list.isScrollInProgress && action(target, false) },
                        epoch = { browseEpoch }, activate = { action(target, true) }, onFocus = { focused ->
                            if (focused) focusedCue = target
                            else if (focusedCue == target) focusedCue = null
                        }) else Modifier
                    val timestamped = extent != null && line.startMs <= extent.throughMs && line.text.isNotBlank()
                    LyricRow(line, hasRail = scale?.first != null, timestamped = timestamped,
                        active = timestamped && i == active, previewed = i == railPreview || target != null && target == focusedCue,
                        tap = tap)
                }
            }
            if (scale != null) Box(Modifier.matchParentSize().padding(horizontal = lyricHorizontalInset)) {
                LyricCueRail(list, scale, active, railPreview, seekEnabled, focused = focusedCue != null,
                    modifier = Modifier.align(Alignment.TopStart).width(lyricCueLaneWidth).fillMaxHeight())
            }
        }
        if (extent != null) LyricsFollowRail(following) { following = true }
    }
}

private suspend fun LazyListState.centerLyric(index: Int) {
    if (layoutInfo.visibleItemsInfo.none { it.index == index }) scrollToItem(index)
    val layout = layoutInfo
    val row = layout.visibleItemsInfo.firstOrNull { it.index == index } ?: return
    val offset = lyricCenterOffset(row.offset - layout.viewportStartOffset, row.size,
        layout.viewportEndOffset - layout.viewportStartOffset, layout.beforeContentPadding)
    if (offset != 0) scrollBy(offset.toFloat()) // Clamped by the list at the first and last row.
}

@Composable
private fun LyricsFollowRail(following: Boolean, onResume: () -> Unit) {
    val style = MaterialTheme.typography.labelMedium
    val height = maxOf(48.dp, with(LocalDensity.current) { style.lineHeight.toDp() } + 16.dp)
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Box(Modifier.fillMaxWidth().height(height).padding(horizontal = 12.dp), contentAlignment = Alignment.CenterEnd) {
        if (following) Row(Modifier.padding(end = 2.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FollowDot()
            Text("Following", style = style, fontWeight = FontWeight.Normal, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else FilledTonalButton(onResume, Modifier.fillMaxHeight(), shape = SpofifySurfaces.control,
            colors = ButtonDefaults.filledTonalButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
            contentPadding = PaddingValues(horizontal = 12.dp)) {
            FollowDot(target = true)
            Spacer(Modifier.width(6.dp))
            Text("Current line", maxLines = 1, style = style, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun FollowDot(target: Boolean = false) {
    val color = MaterialTheme.colorScheme.primary
    Spacer(Modifier.size(if (target) 10.dp else 6.dp).drawBehind {
        if (target) drawCircle(color, 4.5.dp.toPx(), style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
        drawCircle(color, (if (target) 1.5.dp else 3.dp).toPx())
    })
}

@Composable
private fun LyricRow(line: LyricLine, hasRail: Boolean, timestamped: Boolean, active: Boolean,
    previewed: Boolean, tap: Modifier) {
    val colors = MaterialTheme.colorScheme
    val background = if (active) Modifier.background(colors.primary.copy(alpha = .12f), SpofifySurfaces.control) else Modifier
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).then(background).then(tap)
        .semantics(mergeDescendants = true) {
            if (timestamped) stateDescription = (if (active) "Current lyric, " else "") + duration(line.startMs)
        }
        .padding(start = if (hasRail) lyricCueLaneWidth else 8.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(line.text, Modifier.weight(1f), style = lyricBodyStyle(),
            color = when {
                previewed -> colors.tertiary
                active -> colors.onSurface
                else -> colors.onSurfaceVariant
            }, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
    }
}

@Composable
private fun lyricBodyStyle() = MaterialTheme.typography.bodyLarge.copy(
    fontSize = 16.sp, lineHeight = 20.sp,
)

/** A press binds exactly one rendered row, before any scroll, and rechecks its live fences on release. */
@Composable
private fun Modifier.lyricTap(target: LyricSeek, eligible: () -> Boolean, epoch: () -> Int, activate: () -> Boolean,
    onFocus: (Boolean) -> Unit): Modifier {
    var keyboardPress by remember(target) { mutableStateOf<Pair<Key, Int>?>(null) }
    DisposableEffect(target) { onDispose { onFocus(false) } }
    return pointerInput(target) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val startEpoch = epoch()
            if (!eligible()) return@awaitEachGesture
            down.consume()
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.singleOrNull()?.takeIf { it.id == down.id } ?: break
                if (event.type == PointerEventType.Scroll || change.isConsumed || epoch() != startEpoch ||
                    (change.position - down.position).getDistance() > viewConfiguration.touchSlop ||
                    change.position.x !in 0f..size.width.toFloat() || change.position.y !in 0f..size.height.toFloat()) break
                if (!change.pressed) {
                    if (eligible()) { change.consume(); activate() }
                    break
                }
                if (awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }) break
            }
        }
    }.onKeyEvent {
        if (it.key != Key.Enter && it.key != Key.NumPadEnter && it.key != Key.DirectionCenter && it.key != Key.Spacebar) false
        else {
            when (it.type) {
                KeyEventType.KeyDown -> if (it.nativeKeyEvent.repeatCount == 0 && eligible()) keyboardPress = it.key to epoch()
                KeyEventType.KeyUp -> {
                    val armed = keyboardPress == (it.key to epoch())
                    keyboardPress = null
                    if (armed && eligible()) activate()
                }
            }
            true
        }
    }.onFocusChanged {
        onFocus(it.isFocused)
        if (!it.isFocused) keyboardPress = null
    }.focusable().semantics {
        role = Role.Button
        onClick(label = "Seek to ${duration(target.lyrics.lines[target.index].startMs)}") { eligible() && activate() }
    }
}
