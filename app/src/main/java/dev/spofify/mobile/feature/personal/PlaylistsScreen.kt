package dev.spofify.mobile.feature.personal

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.personal.PersonalPlaylistSummary
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.feature.library.observeRows
import dev.spofify.mobile.playback.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
internal fun PlaylistsScreen(
    api: LivePersonal,
    playback: AppPlayback?,
    music: AccountMusic?,
    loader: ImageLoader,
    onRules: (String?) -> Unit,
    preferences: PlaylistSortPreferences? = null,
    onOpenPlaylist: (String) -> Unit,
) {
    val owner = requireNotNull(LocalViewModelStoreOwner.current)
    val model: PlaylistsViewModel = viewModel(owner, key = "playlists-${System.identityHashCode(api)}",
        factory = viewModelFactory { initializer { PlaylistsViewModel(api) } })
    val state by model.state.collectAsStateWithLifecycle()
    val offlineStatuses = music?.offlinePlaylistStatuses?.collectAsStateWithLifecycle()?.value.orEmpty()
    var sort by rememberSaveable { mutableStateOf(preferences?.read() ?: PlaylistSort.NAME) }
    var folderKey by rememberSaveable { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf(false) }
    val pages = rememberSaveableStateHolder()
    val folder = state.library.nodes[folderKey]
    LaunchedEffect(model) { model.refresh() }
    LaunchedEffect(state.loaded, folder, state.canCreate) {
        if (state.loaded && folder == null) folderKey = null
        if (!state.canCreate) editing = false
    }
    if (!state.loaded) {
        PersonalStatus(true, state.message)
        return
    }
    // Each folder retains its own search, facet and reverse-list position across drilldown and navigation.
    pages.SaveableStateProvider(folder?.key ?: "root") {
        PlaylistPage(api, playback, music, loader, model, state, offlineStatuses, folder, sort, editing,
            onEdit = { editing = !editing },
            onSort = { sort = it; preferences?.save(it) },
            onFolder = { child -> pages.removeState(child); folderKey = child },
            onParent = { folderKey = folder?.parent },
            onRules = onRules, onOpenPlaylist = onOpenPlaylist)
    }
}

@Composable
private fun PlaylistPage(
    api: LivePersonal, playback: AppPlayback?, music: AccountMusic?, loader: ImageLoader,
    model: PlaylistsViewModel, state: PlaylistsState, statuses: Map<String, PlaylistOfflineStatus>,
    folder: PlaylistNode?, sort: PlaylistSort, editing: Boolean, onEdit: () -> Unit,
    onSort: (PlaylistSort) -> Unit, onFolder: (String) -> Unit, onParent: () -> Unit,
    onRules: (String?) -> Unit, onOpenPlaylist: (String) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf<String?>(null) }
    var filter by rememberSaveable { mutableStateOf(PlaylistFilter.ALL) }
    var panel by remember { mutableStateOf<PlaylistPanel?>(null) }
    var header by remember { mutableIntStateOf(0) }
    val library = state.library
    val siblings = remember(library, folder, sort, query, filter, statuses) {
        library.children(folder?.key, sort, filter, query.orEmpty(), statuses)
    }
    val list = key(sort, filter, query) { rememberLazyListState() }
    val order = if (editing && state.canCreate && sort == PlaylistSort.CUSTOM && filter == PlaylistFilter.ALL && query == null) {
        remember(library.layout, folder?.key, state.savingLayout) {
            PlaylistOrder(library.layout, folder, library.nodes[folder?.parent], siblings) { layout, text, reveal ->
                model.editLayout(layout, text, reveal)
            }
        }
    } else null
    // A folder may have been entered from search or a filtered parent, where placement is unavailable.
    LaunchedEffect(editing, order == null) {
        if (editing && order == null && state.canCreate) onEdit()
    }
    val back: () -> Unit = {
        when {
            order?.lifted != null -> order.cancel()
            query != null -> query = null
            folder != null -> onParent()
            editing -> onEdit()
        }
    }
    val canBack = query != null || folder != null || editing
    BackHandler(enabled = canBack, onBack = back)
    val notice = state.notice
    LaunchedEffect(notice) {
        if (notice == null) return@LaunchedEffect
        if (notice.reveal != null) {
            val index = siblings.indexOfFirst { it.key == notice.reveal }
            if (index >= 0 && list.layoutInfo.visibleItemsInfo.none { it.key == notice.reveal }) list.scrollToItem(index)
        }
        delay(6_000)
        model.dismiss(notice)
    }
    val aim = order?.target.takeIf { order?.keyboard == true }
    LaunchedEffect(aim) {
        if (aim?.node == null || aim.placement == Placement.PARENT) return@LaunchedEffect
        val index = siblings.indexOfFirst { it.key == aim.node.key }
        val info = list.layoutInfo
        if (index >= 0 && info.visibleItemsInfo.none { it.index == index && it.offset >= 0 && it.offset + it.size <= info.viewportEndOffset }) {
            list.scrollToItem(index)
        }
    }
    val first = siblings.firstOrNull()?.key
    var priorFirst by remember(list) { mutableStateOf(first) }
    LaunchedEffect(first) {
        if (sort == PlaylistSort.RECENT && first != null && priorFirst != first) list.scrollToItem(0)
        priorFirst = first
    }
    val player = playback?.observeRows()
    val active = playback?.observeState()?.project { it.currentPlaylistId() to it.wantsPause }?.value
    val actionNotice = LocalActionNotice.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<Job?>(null) }
    var loading by remember { mutableStateOf<String?>(null) }
    fun listen(summary: PersonalPlaylistSummary, queue: Boolean) {
        if (playback == null) return
        pending?.cancel()
        loading = null
        if (!queue && summary.id == playback.presentation.currentPlaylistId()) {
            playback.toggle()
            return
        }
        pending = scope.launch {
            loading = summary.id
            try {
                if (!api.startPlaylist(summary, playback, queue)) actionNotice("Playlist unavailable.")
                else if (queue) actionNotice("Queued ${summary.name}")
            } finally { if (isActive) loading = null }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().onPreviewKeyEvent { event ->
        if (canBack && event.key == Key.Escape && event.type == KeyEventType.KeyDown) { back(); true } else false
    }) {
        val compact = maxWidth <= 375.dp
        val gutter = if (compact) 12.dp else 16.dp
        val available = (maxHeight.value - 136f).coerceAtLeast(1f)
        val count = (available / 101f).roundToInt().coerceAtLeast(1)
        val folders = siblings.take(count).count { it.folder }
        val height = ((available + 24f * folders) / count - 10f).coerceIn(86f, 112f).dp
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.onSizeChanged { header = it.height }) {
                PlaylistHeader(folder, compact, state, query, { query = it }, filter, { filter = it }, sort,
                    { panel = PlaylistPanel.Sort }, order, onEdit, { panel = PlaylistPanel.New }, back)
                Box(Modifier.padding(horizontal = 20.dp)) {
                    PersonalStatus(state.savingLayout || state.syncing && state.items.isEmpty(), state.message)
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth().orderGestures(order.takeIf { state.canEditLayout }, list, header,
                with(LocalDensity.current) { gutter.toPx() })) {
                if (siblings.isEmpty()) {
                    if (!state.syncing && state.message == null) Text(when {
                        !query.isNullOrBlank() || filter != PlaylistFilter.ALL -> "No matches"
                        folder != null -> "Empty folder"
                        else -> "No playlists"
                    }, Modifier.align(Alignment.Center), color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else LazyColumn(Modifier.fillMaxSize(), state = list, reverseLayout = true,
                    verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.Bottom),
                    contentPadding = PaddingValues(start = gutter, end = gutter, top = 4.dp, bottom = 14.dp)) {
                    items(siblings, key = { it.key }) { node ->
                        val modifier = if (order != null && state.canEditLayout) order.rowModifier(node) else Modifier
                        val feedback = order?.feedback(node) ?: CardFeedback()
                        val more = if (order == null) ({ panel = PlaylistPanel.More(node.key) }) else null
                        val summary = node.summary
                        if (summary == null) FolderRow(node, modifier, compact, height, feedback, more) {
                            when {
                                order?.keyboard == true -> order.select(node)
                                else -> onFolder(node.key)
                            }
                        } else {
                            val current = active?.first == summary.id
                            val playable = player?.canLoadTrack == true && api.canStart(summary, player.offline)
                            PlaylistSummaryRow(summary, loader, statuses[summary.id], modifier, node.duration, compact, height,
                                active = current, pause = current && active.second, loading = loading == summary.id,
                                editing = order != null, feedback = feedback,
                                onPlay = if (current || playable) ({ listen(summary, false) }) else null,
                                onQueue = if (playable) ({ listen(summary, true) }) else null,
                                onMore = more,
                                gestureBinding = playback to personalGestureBinding(summary.copy(artworkRevision = 0, durationMs = 0), null, player)) {
                                if (order == null) onOpenPlaylist(summary.id) else if (state.canEditLayout) order.select(node)
                            }
                        }
                    }
                }
                if (notice != null && order?.lifted == null) Box(Modifier.align(Alignment.TopCenter)) {
                    LayoutMessage(notice, state.canEditLayout, { model.undo(notice) }, { model.dismiss(notice) })
                }
                if (order != null) OrderDrag(order, library, list, header, loader)
            }
        }
    }
    panel?.let {
        PlaylistPanels(it, { panel = it }, api, playback, music, model, state, folder, sort, onSort, onRules) {
            filter = PlaylistFilter.ALL
            query = null
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AddTrackToPlaylistSheet(
    api: LivePersonal,
    track: MusicItem,
    onDismiss: () -> Unit,
) {
    val owner = requireNotNull(LocalViewModelStoreOwner.current)
    val model: PlaylistsViewModel = viewModel(owner, key = "playlist-picker-${System.identityHashCode(api)}-${track.id}",
        factory = viewModelFactory { initializer { PlaylistsViewModel(api, manualOnly = true) } })
    val state by model.state.collectAsStateWithLifecycle()
    val scroll = rememberLazyListState()
    var creating by remember { mutableStateOf(false) }
    val priorSent = remember(model) { model.state.value.addSent }
    LaunchedEffect(state.addSent) { if (state.addSent != priorSent) onDismiss() }
    LaunchedEffect(model) { model.refresh() }
    if (creating) PlaylistNameSheet("New playlist", enabled = state.canCreate,
        onDismiss = { creating = false }, onSave = model::create)
    else SpofifySheet(onDismiss) {
        Box {
            LazyColumn(Modifier.fillMaxWidth(), state = scroll,
                contentPadding = PaddingValues(bottom = 22.dp)) {
                item("heading") {
                    Column(Modifier.padding(horizontal = 20.dp)) {
                        SheetHeading("Add to playlist")
                        PersonalStatus(!state.loaded || state.syncing, state.message)
                    }
                    SheetListAction("New playlist", SpofifyGlyph.Plus, state.canCreate) { creating = true }
                }
                items(state.items.filter { it.capabilities.addTracks }, key = { it.id }) { summary ->
                    SheetListAction(summary.name, SpofifyGlyph.Playlists,
                        state.canCreate && track.kind == MusicKind.TRACK && track.hasAudio) {
                        model.add(track.id, summary)
                    }
                }
                if (state.canCreate && state.message == null && state.items.none { it.capabilities.addTracks }) item("empty") {
                    Text("No playlists", Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
