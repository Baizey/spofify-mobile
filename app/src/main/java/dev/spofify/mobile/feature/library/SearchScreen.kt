package dev.spofify.mobile.feature.library

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.playback.PlaybackContext
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.PlaylistQuickAdd
import kotlinx.coroutines.flow.collect

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SearchScreen(
    model: SearchViewModel, loader: ImageLoader, focusIntent: Int, onOpen: (MusicItem) -> Unit,
    playback: AppPlayback? = null,
    onMore: ((MusicItem) -> Unit)? = null,
    onNavigate: NavigateMusic,
    onBack: (() -> Unit)? = null,
    quickAdd: PlaylistQuickAdd? = null,
) {
    // The loader changes with the source; seed only the collection anew, not the list or focus.
    val state by key(model, loader) { model.state.collectAsStateWithLifecycle() }
    val requester = remember { FocusRequester() }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var editing by remember { mutableStateOf(false) }
    val player = playback?.observeRows()
    val ready = player?.canLoadTrack == true
    val imeVisible = WindowInsets.isImeVisible
    var ownsIme by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible) {
        // System Back may dismiss the IME without blurring the field. Only a show event
        // during this focus session can arm that dismissal: Done → Clear can refocus
        // before Android finishes hiding the keyboard for the previous session.
        if (!imeVisible && ownsIme) focus.clearFocus()
        ownsIme = imeVisible && editing
    }
    fun begin() {
        requester.requestFocus()
        keyboard?.show()
    }
    fun finish() {
        focus.clearFocus()
        keyboard?.hide()
    }
    fun queue(item: MusicItem) {
        if (item.kind == MusicKind.TRACK) playback?.queueTrack(PlaybackTrackReference(item.id), next = false, preview = item)
        else playback?.queueCollection(PlaybackContext(item.kind.name.lowercase(java.util.Locale.ROOT), item.id, item.name), false)
    }
    DisposableEffect(model) {
        onDispose { model.pause() }
    }
    val scoped = model.kind == null && state.filter != null
    val canClear = model.kind == null && state.query.isNotEmpty()
    BackHandler(editing || scoped || canClear || onBack != null) {
        when {
            editing -> finish()
            scoped -> model.filter(null)
            canClear -> model.query("")
            else -> onBack?.invoke()
        }
    }
    val quick = quickAdd?.takeUnless { state.device || model.kind == MusicKind.ARTIST }
    val addState = quick?.let { key(it) { it.state.collectAsStateWithLifecycle().value } }
    val pin = addState?.pin
    val destination = addState?.destination
    val generation = state.queryGeneration
    val filter = state.filter
    var picking by remember(quick) { mutableStateOf(false) }
    val choose: () -> Unit = { finish(); picking = true }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // On very short IME viewports keep the field reachable and let the rest scroll into view.
        val minimum = 182.dp + (if (pin != null) 58.dp else 0.dp) + with(LocalDensity.current) {
            (44.sp.toDp() - 44.dp).coerceAtLeast(0.dp)
        }
        val header = !editing && maxHeight >= minimum + 70.dp
        val short = maxHeight < 585.dp
        val compact = maxWidth < 400.dp
        val gutter = if (compact) 16 else MusicRowGeometry.EDGE_GUTTER
        val overflow = if (maxHeight < minimum) Modifier.verticalScroll(rememberScrollState(), reverseScrolling = true)
            .height(minimum) else Modifier
        Column(Modifier.fillMaxSize().then(overflow)) {
            if (header) SearchHeading(model.kind, gutter.dp, short,
                showPin = quick != null && pin == null, enabled = addState?.online == true, choose = choose)
            // Four independent positions for this query only. Swapping the result pane never replaces the field.
            val positions = key(generation) { rememberSaveableStateHolder() }
            positions.SaveableStateProvider(filter?.name ?: "all") {
                SearchResults(model, state, Modifier.weight(1f).fillMaxWidth()) { item ->
                    val playable = ready && if (item.kind == MusicKind.TRACK) item.hasAudio else item.availableTracks > 0
                    val addSong: (@Composable () -> Unit)? =
                        if (quick != null && addState != null && pin != null && destination != null && item.kind == MusicKind.TRACK && item.hasAudio) {
                            {
                                key(quick, pin, item.key, generation) {
                                    SearchAddButton(item.name, destination.name, addState.status(item.id)) {
                                        val current = model.state.value
                                        if (!current.device && current.queryGeneration == generation && current.filter == filter)
                                            quick.add(pin, item)
                                    }
                                }
                            }
                        } else null
                    MusicRow(item, loader, onNavigate = onNavigate, quickAction = addSong,
                        gutter = gutter, timing = RowTiming.Duration,
                        onQueue = if (playable) ({ queue(item) }) else null,
                        onMore = onMore?.let { more -> { more(item) } },
                        gestureBinding = listOf(item.key, generation, filter, pin, playback, player?.gestureContext, player?.stateVersion)) {
                        onOpen(item)
                    }
                }
            }
            val inset = if (compact) 11.dp else 13.dp
            if (model.kind == null) SearchFilters(filter, inset) { kind ->
                model.filter(kind)
                if (state.query.isBlank()) begin()
            }
            if (quick != null && addState != null && pin != null) SearchAddBar(quick, addState, loader, gutter.dp, choose)
            val showPin = !header && quick != null && pin == null
            Row(Modifier.fillMaxWidth().padding(start = inset, end = if (showPin) 7.dp else inset,
                top = 2.dp, bottom = if (imeVisible) 4.dp else 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    val scope = filter?.let { "Search ${it.plural}" }
                    MusicQueryField(
                        value = state.query, onChange = model::query, requester = requester,
                        label = scope ?: "Search music",
                        placeholder = scope ?: if (state.device) "Search this device" else "Search your music",
                        onFocus = { focused ->
                            editing = focused
                            if (!focused) ownsIme = false
                        },
                    )
                }
                if (showPin) IconButton(onClick = choose, enabled = addState?.online == true,
                    modifier = Modifier.padding(start = 4.dp).size(48.dp)) {
                    SpofifyIcon(SpofifyGlyph.PlaylistAdd, "Pin a playlist", Modifier.size(22.dp))
                }
            }
        }
        // Request focus only after the field has been subcomposed, even on first tab entry.
        LaunchedEffect(model, focusIntent) {
            val newFocus = model.consumeFocusIntent(focusIntent)
            if (newFocus) model.fresh()
            model.resume()
            if (newFocus) begin()
        }
    }
    if (picking && quick != null) key(quick) { QuickAddPicker(quick) { picking = false } }
}

@Composable
private fun SearchResults(model: SearchViewModel, state: SearchState, modifier: Modifier, row: @Composable (MusicItem) -> Unit) {
    val scroll = rememberLazyListState()
    val latestState = rememberUpdatedState(state)
    if (state.items.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) {
            if (state.query.isBlank()) SearchSignal()
            else SearchStatus(state, Modifier.verticalScroll(rememberScrollState()))
        }
        return
    }
    LaunchedEffect(model, state.queryGeneration) {
        if (model.consumeInitialAnchor(state.queryGeneration)) scroll.requestScrollToItem(0)
    }
    LaunchedEffect(scroll, model) {
        snapshotFlow {
            val current = latestState.value
            val layout = scroll.layoutInfo
            val lastVisible = layout.visibleItemsInfo.maxOfOrNull { it.index } ?: -1
            // Cursor/count changes re-arm even if a fast response conflates the busy=true frame.
            Triple(shouldLoadNextSearchPage(current, lastVisible, layout.totalItemsCount),
                current.nextCursor, current.items.size)
        }.collect { (loadNext, _, _) ->
            if (loadNext && model.state.value == latestState.value) model.more()
        }
    }
    LazyColumn(modifier, state = scroll, reverseLayout = true) {
        itemsIndexed(state.items, key = { _, item -> item.key }) { index, item ->
            // Keep each row's actions together, with the strongest result first in TalkBack as well.
            Box(Modifier.semantics { isTraversalGroup = true; traversalIndex = index.toFloat() }) { row(item) }
        }
        // The paging threshold includes this single footer, even when it has zero height.
        item("search-status") { SearchStatus(state) }
    }
}

@Composable
private fun SearchStatus(state: SearchState, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val message = when {
        state.error != null -> searchErrorMessage(state.error)
        state.empty -> if (state.device) "No matches on this device" else "No matches"
        else -> null
    }
    Column(modifier.fillMaxWidth().padding(horizontal = MusicRowGeometry.EDGE_GUTTER.dp)
        .semantics { liveRegion = LiveRegionMode.Polite; traversalIndex = state.items.size.toFloat() },
        horizontalAlignment = Alignment.CenterHorizontally) {
        if (state.busy) CircularProgressIndicator(Modifier.padding(16.dp).size(24.dp)
            .semantics { contentDescription = "Searching" })
        else if (message != null) {
            if (state.items.isEmpty()) SpofifyIcon(
                if (state.error == null) SpofifyGlyph.Search else SpofifyGlyph.DownloadFailed,
                null, Modifier.size(34.dp), colors.onSurfaceVariant)
            Text(message, Modifier.padding(vertical = 12.dp), textAlign = TextAlign.Center,
                style = if (state.items.isEmpty()) MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodySmall)
        }
    }
}

private val signal = intArrayOf(6, 12, 25, 11, 7, 23, 41, 20, 10, 26, 52, 81, 44, 28, 63, 108,
    71, 22, 47, 83, 56, 31, 16, 41, 23, 12, 8, 18, 31, 16, 6)

@Composable
private fun SearchSignal() {
    val accent = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(228.dp, 136.dp)) {
        val scale = minOf(size.width / 228f, size.height / 136f)
        val edge = accent.copy(alpha = .02f)
        val brush = Brush.horizontalGradient(listOf(edge, accent, edge), center.x - 114 * scale, center.x + 114 * scale)
        signal.forEachIndexed { index, height ->
            val x = center.x + (index - signal.size / 2) * 7 * scale
            val half = height * scale / 2
            drawLine(brush, Offset(x, center.y - half), Offset(x, center.y + half), 3.5f * scale, StrokeCap.Round)
        }
    }
}
