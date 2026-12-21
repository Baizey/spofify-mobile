package dev.spofify.mobile.playback

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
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
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
private fun LyricsHeading(track: PlaybackTrack, art: BloomArt?, onNavigate: NavigateMusic, onDismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = Spacing.page, end = 12.dp, top = 4.dp, bottom = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(48.dp).clip(SpofifySurfaces.artwork).background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center) {
            val bitmap = art?.bitmap
            if (bitmap == null) SpofifyIcon(SpofifyGlyph.Note, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            else Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        Column(Modifier.weight(1f)) {
            Text(track.name, Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 20.sp,
                    lineHeight = 25.sp, letterSpacing = (-.8).sp),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            val credits = track.artistCredits()
            if (credits.isNotEmpty()) MusicCredits(credits, onNavigate, Modifier.padding(top = 3.dp),
                maxLines = 1, style = MaterialTheme.typography.bodyMedium)
        }
        IconButton(onDismiss, Modifier.size(Spacing.target)) {
            SpofifyIcon(SpofifyGlyph.Down, "Close lyrics", Modifier.size(26.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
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
    art: BloomArt? = null,
    onDismiss: () -> Unit,
) {
    val owner = remember(controller) { LyricsOverlayLifetime() }
    DisposableEffect(owner) { onDispose { owner.active = false } }
    val dismiss = { owner.active = false; onDismiss() }
    // Same modal/credit owner through loading and through the exact-occurrence return from artist.
    BloomDialog(dismiss) {
        val entry = remember { Animatable(0f) }
        LaunchedEffect(entry) { entry.animateTo(1f, tween(180, easing = CubicBezierEasing(.22f, .75f, .2f, 1f))) }
        Box(Modifier.fillMaxSize().graphicsLayer {
            alpha = .5f + .5f * entry.value
            translationY = 17.dp.toPx() * (1f - entry.value)
        }.bloomBackdrop(art, BloomSurface.LYRICS).windowInsetsPadding(WindowInsets.safeDrawing),
            contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 660.dp).fillMaxSize()) {
                LyricsHeading(track, art, { if (owner.active) { owner.active = false; onNavigate(it) } }, dismiss)
                val bound = content.value
                val lyrics = bound.lyrics
                when {
                    lyricEntry(bound) == LyricEntry.AVAILABLE && lyrics != null -> {
                        val visit by playback.project { it.lyricVisit()?.takeIf { visit -> visit.binding == bound.binding } }
                        val seekClock = playback.project { if (visit != null && it.lyricVisit() == visit) it.lyricClock() else null }
                        val recording = bound.recording
                        val clock = if (recording != null) playback.project { it.savedLyricClock(recording) } else seekClock
                        // Keep the last measured line and rail during a gap in reports. Only a
                        // fresh clock can enable a tap. A real clearing line still clears immediately.
                        var last by remember(visit, bound.binding, bound.recording, lyrics) {
                            mutableStateOf<Pair<LyricExtent, Int?>?>(null)
                        }
                        val sample by clock.project { reading ->
                            reading?.elapsedMs?.let { elapsed ->
                                LyricExtent(reading.throughMs, seekClock.value?.seekBeforeMs ?: reading.seekBeforeMs) to
                                    lyrics.timelineIndex(elapsed)
                            }
                        }
                        val failed by playback.project { !it.view.playback?.error.isNullOrEmpty() }
                        SideEffect { if (sample != null || failed) last = sample }
                        val shown = sample ?: last.takeUnless { failed }
                        val extent = shown?.first
                        val timed = remember(lyrics, extent) { extent?.takeIf { lyrics.hasTimeline(it.throughMs) } }
                        val index = shown?.second?.takeIf { timed != null }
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
    var following by rememberSaveable { mutableStateOf(true) }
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
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().graphicsLayer {
            compositingStrategy = CompositingStrategy.Offscreen
        }.drawWithCache {
            val fade = Brush.verticalGradient(0f to Color.Transparent, .05f to Color.Black,
                .95f to Color.Black, 1f to Color.Transparent)
            onDrawWithContent {
                drawContent()
                drawRect(fade, blendMode = BlendMode.DstIn)
            }
        }) {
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
                }, contentPadding = PaddingValues(start = lyricHorizontalInset, end = 14.dp, top = 15.dp, bottom = 15.dp)) {
                if (lyrics.state == LyricsState.PLAIN) item("plain") {
                    Text(lyrics.plainText, Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp, top = 8.dp, bottom = 36.dp),
                        style = lyricBodyStyle().copy(lineHeight = 27.2.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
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
    val style = MaterialTheme.typography.bodyMedium
    val height = maxOf(48.dp, with(LocalDensity.current) { style.lineHeight.toDp() } + 16.dp)
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp).height(height), contentAlignment = Alignment.CenterEnd) {
        if (following) Row(Modifier.padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            FollowDot()
            Text("Following", style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else FilledTonalButton(onResume, Modifier.fillMaxHeight(), shape = CircleShape,
            colors = ButtonDefaults.filledTonalButtonColors(contentColor = MaterialTheme.colorScheme.onSurface,
                containerColor = MaterialTheme.colorScheme.primary.copy(alpha = .16f)),
            contentPadding = PaddingValues(horizontal = 16.dp)) {
            FollowDot(target = true)
            Spacer(Modifier.width(9.dp))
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
    val background = if (active) Modifier.background(colors.primary.copy(alpha = .12f), RoundedCornerShape(10.dp)) else Modifier
    Row(Modifier.fillMaxWidth().padding(start = if (hasRail) lyricCueLaneWidth else 10.dp)
        .heightIn(min = 54.dp).then(background).then(tap)
        .semantics(mergeDescendants = true) {
            if (timestamped) stateDescription = (if (active) "Current lyric, " else "") + duration(line.startMs)
        }
        .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(line.text, Modifier.weight(1f), style = lyricBodyStyle().copy(lineBreak = LineBreak.Heading),
            color = when {
                previewed -> colors.tertiary
                active -> colors.onSurface
                else -> colors.onSurfaceVariant
            }, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
    }
}

@Composable
private fun lyricBodyStyle() = MaterialTheme.typography.bodyLarge.copy(
    fontSize = 16.sp, lineHeight = 22.72.sp,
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
