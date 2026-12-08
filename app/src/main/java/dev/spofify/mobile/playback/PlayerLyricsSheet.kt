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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.SansSerif, fontSize = 18.sp),
                fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (track.artists.isNotEmpty()) MusicCredits(track.artistCredits(), onNavigate,
                maxLines = 1, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.SansSerif))
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

private class LyricsOverlayLifetime { var active = true }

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
                        val clock by playback.project {
                            val recording = bound.recording
                            if (recording != null) it.savedLyricClock(recording)
                            else if (it.lyricVisit() == visit && visit != null) it.lyricClock() else null
                        }
                        val seekClock by playback.project { if (it.lyricVisit() == visit && visit != null) it.lyricClock() else null }
                        val hasReport by playback.project { it.actual != null }
                        // A pending command can hide the report. Keep the known duration for this
                        // visit, but never derive a highlight or an action from speculative elapsed.
                        var verifiedDuration by remember(visit, bound.binding, bound.recording, lyrics.recordingVersion) { mutableStateOf<Long?>(null) }
                        val reportedDuration = clock?.takeIf { it.elapsedMs != null }?.throughMs
                        SideEffect { if (reportedDuration != null || hasReport && clock == null) verifiedDuration = reportedDuration }
                        val throughMs = reportedDuration ?: if (hasReport && clock == null) null else verifiedDuration
                        val timedThrough = remember(lyrics, throughMs) { throughMs?.takeIf(lyrics::hasTimeline) }
                        val index = if (timedThrough != null) clock?.elapsedMs?.let(lyrics::timelineIndex) else null
                        val renderedVisit = visit?.takeIf { timedThrough != null && clock?.elapsedMs != null && !bound.loadingLyrics &&
                            lyrics.trackId == track.id && lyrics.recordingVersion.isNotBlank() && lyrics.sourceGeneration.isNotBlank() }
                        key(bound.binding, bound.recording, lyrics.recordingVersion, lyrics.sourceGeneration) {
                            LyricsViewport(lyrics, timedThrough, index, seekTarget = { i, line ->
                                renderedVisit?.takeIf { line.text.isNotBlank() && line.startMs < (seekClock?.seekBeforeMs ?: 0) }
                                    ?.let { LyricSeek(it, track.id, bound.lyricsRead, lyrics, i) }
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
    timedThrough: Long?,
    active: Int?,
    seekTarget: (Int, LyricLine) -> LyricSeek?,
    seek: (LyricSeek, activate: Boolean) -> Boolean,
    modifier: Modifier = Modifier,
) {
    val timed = timedThrough != null
    val list = rememberLazyListState()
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
    val stampStyle = MaterialTheme.typography.labelSmall
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val gutter = if (timedThrough != null) remember(lyrics, timedThrough, measurer, stampStyle, density) {
        val stamps = lyrics.lines.takeWhile { it.startMs <= timedThrough }.map { duration(it.startMs) }.distinct()
        val widthPx = stamps.maxOf { measurer.measure(it, style = stampStyle.copy(fontWeight = FontWeight.Bold)).size.width }
        with(density) { widthPx.toDp() } + 2.dp
    } else 0.dp
    Column(modifier) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            LaunchedEffect(active, following, timed, constraints, density) {
                if (timed && following && active != null) list.centerLyric(active)
            }
            LazyColumn(state = list, modifier = Modifier.fillMaxSize().nestedScroll(scroll)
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
                }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)) {
                if (lyrics.state == LyricsState.PLAIN) item("plain") {
                    Text(lyrics.plainText, Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                        style = lyricBodyStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else itemsIndexed(lyrics.lines, key = { i, _ -> i }) { i, line ->
                    val target = seekTarget(i, line)
                    val tap = if (target != null) Modifier.lyricTap(target,
                        eligible = { !list.isScrollInProgress && action(target, false) },
                        epoch = { browseEpoch }, activate = { action(target, true) }) else Modifier
                    val timestamped = timedThrough != null && line.startMs <= timedThrough
                    LyricRow(line, timeline = timed, timestamped = timestamped,
                        active = timestamped && i == active && line.text.isNotBlank(), gutter = gutter,
                        first = i == 0, last = timedThrough != null && (lyrics.lines.getOrNull(i + 1)?.startMs ?: Long.MAX_VALUE) > timedThrough,
                        reached = active != null && i <= active, tap = tap)
                }
            }
        }
        if (timed) LyricsFollowRail(following) { following = true }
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
    val style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.SansSerif)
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
private fun LyricRow(line: LyricLine, timeline: Boolean, timestamped: Boolean, active: Boolean, gutter: Dp,
    first: Boolean, last: Boolean, reached: Boolean, tap: Modifier) {
    val colors = MaterialTheme.colorScheme
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val rail = if (timestamped) Modifier.drawBehind {
        val fromStart = (6.dp + gutter + 8.dp).toPx()
        val x = if (rtl) size.width - fromStart else fromStart
        val y = size.height / 2
        val completed = colors.primary.copy(alpha = .45f)
        if (!first) drawLine(if (reached) completed else colors.outlineVariant, Offset(x, 0f), Offset(x, y), 1.dp.toPx())
        if (!last) drawLine(if (reached && !active) completed else colors.outlineVariant,
            Offset(x, y), Offset(x, size.height), 1.dp.toPx())
        drawCircle(if (active) colors.primary else colors.onSurfaceVariant, (if (active) 4.dp else 2.5.dp).toPx(), Offset(x, y))
    } else Modifier
    val background = if (active) Modifier.background(colors.primary.copy(alpha = .12f), SpofifySurfaces.control) else Modifier
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).then(background).then(rail).then(tap)
        .semantics(mergeDescendants = true) { if (active) stateDescription = "Current lyric" }
        .padding(start = if (timeline) 6.dp else 8.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (timeline) {
            if (timestamped) Text(duration(line.startMs), Modifier.width(gutter), textAlign = TextAlign.End, maxLines = 1, softWrap = false,
                style = MaterialTheme.typography.labelSmall, color = if (active) colors.primary else colors.onSurfaceVariant,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
            else Spacer(Modifier.width(gutter))
            Spacer(Modifier.width(19.dp))
        }
        Text(line.text, Modifier.weight(1f), style = lyricBodyStyle(),
            color = if (active) colors.onSurface else colors.onSurfaceVariant,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
    }
}

@Composable
private fun lyricBodyStyle() = MaterialTheme.typography.bodyLarge.copy(
    fontFamily = FontFamily.SansSerif, fontSize = 16.sp, lineHeight = 20.sp,
)

/** A press binds exactly one rendered row, before any scroll, and rechecks its live fences on release. */
@Composable
private fun Modifier.lyricTap(target: LyricSeek, eligible: () -> Boolean, epoch: () -> Int, activate: () -> Boolean): Modifier {
    var focused by remember(target) { mutableStateOf(false) }
    var keyboardPress by remember(target) { mutableStateOf<Pair<Key, Int>?>(null) }
    val focusColor = MaterialTheme.colorScheme.primary.copy(alpha = .16f)
    return drawBehind { if (focused) drawRect(focusColor) }.pointerInput(target) {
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
        focused = it.isFocused
        if (!focused) keyboardPress = null
    }.focusable().semantics {
        role = Role.Button
        onClick(label = "Seek to ${duration(target.lyrics.lines[target.index].startMs)}") { eligible() && activate() }
    }
}
