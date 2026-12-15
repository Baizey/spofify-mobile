package dev.spofify.mobile.feature.library

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.designsystem.spofifyField
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.ImageLoader
import dev.spofify.mobile.core.library.*
import dev.spofify.mobile.core.playback.*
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
    val scroll = rememberLazyListState()
    val latestState = rememberUpdatedState(state)
    val requester = remember { FocusRequester() }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var editing by remember { mutableStateOf(false) }
    val player = playback?.observeRows()
    val ready = player?.canLoadTrack == true
    val imeVisible = WindowInsets.isImeVisible
    var imeWasVisible by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible) {
        if (imeWasVisible && !imeVisible) focus.clearFocus()
        imeWasVisible = imeVisible
    }
    fun queue(item: MusicItem, next: Boolean) {
        if (item.kind == MusicKind.TRACK) playback?.queueTrack(PlaybackTrackReference(item.id), next = next, preview = item)
        else playback?.queueCollection(PlaybackContext(item.kind.name.lowercase(java.util.Locale.ROOT), item.id, item.name), next)
    }
    DisposableEffect(model) {
        onDispose { model.pause() }
    }
    LaunchedEffect(model, focusIntent) {
        val newFocus = model.consumeFocusIntent(focusIntent)
        if (newFocus) model.query("")
        model.resume()
        if (newFocus) {
            requester.requestFocus()
            keyboard?.show()
        }
    }
    val hasResults = state.items.isNotEmpty()
    LaunchedEffect(model, state.queryGeneration, hasResults) {
        if (hasResults && model.consumeInitialAnchor(state.queryGeneration)) {
            // Override the loading row's key anchor on the next measure. In reverseLayout, 0 is by the input.
            scroll.requestScrollToItem(0)
        }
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
            if (loadNext) model.more()
        }
    }
    BackHandler(editing || onBack != null) {
        if (editing) {
            focus.clearFocus()
            keyboard?.hide()
        } else onBack?.invoke()
    }
    val artistsOnly = model.kind == MusicKind.ARTIST
    val quick = quickAdd?.takeUnless { artistsOnly }
    val addState = quick?.let { key(it) { it.state.collectAsStateWithLifecycle().value } }
    val pin = addState?.pin
    val destination = addState?.destination
    val generation = state.queryGeneration
    var picking by remember(quick) { mutableStateOf(false) }
    val choose: () -> Unit = {
        focus.clearFocus()
        keyboard?.hide()
        picking = true
    }
    Column(Modifier.fillMaxSize()) {
        if (!editing) Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { PageTitle(if (artistsOnly) "Search artists" else "Search") }
            if (quick != null && pin == null) TextButton(onClick = choose, enabled = addState?.online == true,
                modifier = Modifier.padding(top = 8.dp).heightIn(min = 48.dp)) {
                SpofifyIcon(SpofifyGlyph.PlaylistAdd, "Pin a playlist")
                if (LocalDensity.current.fontScale < 1.4f) {
                    Spacer(Modifier.width(6.dp))
                    Text("Quick add")
                }
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll, reverseLayout = true,
            contentPadding = PaddingValues(top = 8.dp)) {
            items(state.items, key = MusicItem::key) { item ->
                val playable = ready && if (item.kind == MusicKind.TRACK) item.hasAudio else item.availableTracks > 0
                val addSong: (@Composable () -> Unit)? =
                    if (quick != null && addState != null && pin != null && destination != null && item.kind == MusicKind.TRACK && item.hasAudio) {
                        {
                            key(quick, pin, item.key, generation) {
                                SearchAddButton(item.name, destination.name, addState.status(item.id)) {
                                    if (model.state.value.queryGeneration == generation) quick.add(pin, item)
                                }
                            }
                        }
                    } else null
                MusicRow(item, loader, onNavigate = onNavigate, quickAction = addSong,
                    onQueue = if (playable) ({ queue(item, false) }) else null,
                    onMore = onMore?.let { more -> { more(item) } },
                    gestureBinding = listOf(item.key, state.query, pin, playback, player?.gestureContext, player?.stateVersion)) { onOpen(item) }
            }
            if (state.query.isNotBlank()) {
                item("search-status") {
                    Column(Modifier.fillMaxWidth().padding(horizontal = MusicRowGeometry.EDGE_GUTTER.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        state.error?.let { error ->
                            Text(searchErrorMessage(error), Modifier.fillMaxWidth().padding(vertical = 12.dp),
                                style = MaterialTheme.typography.bodySmall)
                        }
                        if (state.loading) CircularProgressIndicator(Modifier.padding(16.dp).size(24.dp)
                            .semantics { contentDescription = "Searching" })
                        else if (state.empty) Text("No matches", Modifier.padding(vertical = 24.dp))
                    }
                }
            }
        }
        if (quick != null && addState != null && pin != null) SearchAddBar(quick, addState, choose)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                MusicQueryField(
                    value = state.query, onChange = model::query, requester = requester,
                    label = if (artistsOnly) "Search artists" else "Search music",
                    placeholder = if (artistsOnly) "Search artists" else "Search your music",
                    onFocus = { editing = it },
                )
            }
            if (editing && quick != null && pin == null) IconButton(onClick = choose, enabled = addState?.online == true,
                modifier = Modifier.size(48.dp)) {
                SpofifyIcon(SpofifyGlyph.PlaylistAdd, "Pin a playlist")
            }
        }
        Spacer(Modifier.height(2.dp))
    }
    if (picking && quick != null) key(quick) { QuickAddPicker(quick) { picking = false } }
}

/** Keep focus animation in the field so it cannot recompose the results list. */
@Composable
internal fun MusicQueryField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    placeholder: String = label,
    filter: Boolean = false,
    requester: FocusRequester = remember { FocusRequester() },
    onFocus: (Boolean) -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var editing by remember { mutableStateOf(false) }
    val illumination by animateFloatAsState(if (editing) 1f else 0f, tween(150), label = "Query focus")
    val glow = colors.primary.copy(alpha = .16f * illumination)
    val gradient = if (filter) Brush.verticalGradient(0f to glow, .8f to Color.Transparent)
        else Brush.verticalGradient(.2f to Color.Transparent, 1f to glow)
    val finish: () -> Unit = { focus.clearFocus(); keyboard?.hide() }
    Row(Modifier.fillMaxWidth().heightIn(min = if (filter) 48.dp else 56.dp)
        .spofifyField(editing, illumination = gradient)
        .padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        SpofifyIcon(SpofifyGlyph.Search, null, Modifier.size(20.dp),
            if (editing) colors.primary else colors.onSurfaceVariant)
        BasicTextField(value, onChange, Modifier.weight(1f).heightIn(min = 48.dp)
            .padding(horizontal = 8.dp, vertical = 12.dp)
            .focusRequester(requester).onFocusChanged { editing = it.isFocused; onFocus(it.isFocused) }
            .semantics { contentDescription = label },
            textStyle = style.copy(color = colors.onSurface), singleLine = true,
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(imeAction = if (filter) ImeAction.Done else ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { finish() }, onDone = { finish() }),
            decorationBox = { input ->
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) Text(placeholder, color = colors.onSurfaceVariant, style = style)
                    input()
                }
            })
        if (value.isNotEmpty()) IconButton({
            onChange("")
            if (!filter || editing) {
                requester.requestFocus()
                keyboard?.show()
            }
        }, Modifier.size(48.dp)) {
            SpofifyIcon(SpofifyGlyph.Close, if (filter) "Clear filter" else "Clear search", Modifier.size(20.dp))
        }
    }
}
