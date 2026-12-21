package dev.spofify.mobile.feature.personal

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.feature.library.MusicDestination
import dev.spofify.mobile.feature.library.NavigateMusic
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.feature.library.observeRows
import dev.spofify.mobile.feature.library.rememberHorizon
import dev.spofify.mobile.feature.library.forRows
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.PLAYBACK_ACTION_UNAVAILABLE
import dev.spofify.mobile.designsystem.LocalActionNotice

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaylistDetailScreen(
    api: dev.spofify.mobile.playback.LivePersonal,
    id: String,
    loader: ImageLoader,
    playback: AppPlayback?,
    music: dev.spofify.mobile.playback.AccountMusic?,
    onBack: () -> Unit,
    onNavigate: NavigateMusic,
    offline: Boolean = false,
    verifiedDownloads: Set<String>? = null,
    onRules: (String) -> Unit = {},
) {
    val owner = requireNotNull(LocalViewModelStoreOwner.current)
    val model: PlaylistDetailViewModel = viewModel(owner, key = "playlist-${System.identityHashCode(api)}-$id",
        factory = viewModelFactory { initializer { PlaylistDetailViewModel(api, id) } })
    val state by model.state.collectAsStateWithLifecycle()
    val player = playback?.observeRows()
    val ready = player?.canLoadTrack == true
    val context = state.context
    val summary = state.summary
    val hasAudio = remember(state.rows) { state.rows.any { it.track.hasAudio } }
    val playable = ready && context != null && summary?.capabilities?.play == true && hasAudio
    val offlineStatus = music?.offlinePlaylistStatuses?.collectAsStateWithLifecycle()?.value?.get(id)
    val downloaded = verifiedDownloads.orEmpty()
    val direct = music?.directDownloads?.collectAsStateWithLifecycle()?.value.orEmpty()
    val downloading = music?.trackDownloads?.collectAsStateWithLifecycle()?.value.orEmpty()
    val canDownload = music?.canManageDownloads?.collectAsStateWithLifecycle()?.value == true
    var menu by remember(model) { mutableStateOf(false) }
    var songMenu by remember(model) { mutableStateOf<PlaylistSongSelection?>(null) }
    val selectedSong = remember(songMenu, state.rows) { songMenu?.resolve(state.rows) }
    var renaming by remember(model) { mutableStateOf<PersonalPlaylistSummary?>(null) }
    var deleting by remember(model) { mutableStateOf<PersonalPlaylistSummary?>(null) }
    var removing by remember(model) { mutableStateOf<PlaylistSong?>(null) }
    val notice = LocalActionNotice.current
    val send: (() -> Boolean?) -> Unit = { action ->
        notice(if (action() == true) null else PLAYBACK_ACTION_UNAVAILABLE)
    }
    val playRow: (PlaylistSong) -> Unit = { row ->
        notice(activatePlaylistRow(state, row, playback?.presentation?.forRows(),
            downloaded = music?.hasDownloadedTrack(row.track.id),
            offlineConfirmed = offline,
            play = { track, playlist -> playback?.playTrack(track, playlist, row.track.musicItem()) == true },
            openDetails = { onNavigate(MusicDestination.Detail(MusicKind.TRACK, row.track.id)) }))
    }
    fun queueRow(row: PlaylistSong, next: Boolean = false) {
        send {
            val current = model.state.value
            val saved = if (music != null) music.hasDownloadedTrack(row.track.id) else verifiedDownloads?.contains(row.track.id)
            current.context == context &&
                canQueuePlaylistRow(current, row, playback?.presentation?.forRows(), saved) &&
                row.reference(context)?.let { playback?.queueTrack(it, context, next = next, preview = row.track.musicItem()) } == true
        }
    }
    DisposableEffect(model) {
        val watch = model.watch()
        onDispose { watch.close() }
    }
    if (songMenu != null && selectedSong == null) LaunchedEffect(songMenu) { songMenu = null }
    LaunchedEffect(state.deleted) { if (state.deleted) onBack() }
    BackHandler(onBack = onBack)

    val visibleRows = state.visibleRows
    // Filtering has its own anchor. Clearing the query reveals the exact prior occurrence.
    val songs = rememberLazyListState()
    val list = if (state.filter.isBlank()) songs else rememberLazyListState()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val viewportHeight = maxHeight
        val horizon = rememberHorizon(list, viewportHeight, reverseLayout = true)
        Column(Modifier.fillMaxSize()) {
            PlaylistHorizon(state, horizon, viewportHeight, loader, playback, playable,
                playlistSaveControl(state, music), offlineStatus,
                onPlay = {
                    if (playback != null && playback.presentation.currentPlaylistId() == id) playback.toggle()
                    else context?.let { send { playback?.playCollection(it) } }
                }, onMore = { menu = true })
            Box(Modifier.padding(horizontal = 20.dp)) {
                PersonalStatus(!state.loaded && state.message == null && !state.deleted, state.message)
            }
            if (state.rows.isNotEmpty() || state.filter.isNotBlank()) {
                PersonalSongFilter(state.filter, model::filter)
            }
            Box(Modifier.weight(1f).fillMaxWidth().nestedScroll(horizon)) {
                val emptyMessage = when {
                    state.noMatches -> "No matches"
                    state.showEmpty -> "No songs yet"
                    else -> null
                }
                if (emptyMessage != null) Text(emptyMessage, Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                // Index 0 is at the visual bottom. Reverse the lazy indices, not the playlist order.
                LazyColumn(Modifier.fillMaxSize(), state = list, reverseLayout = true, contentPadding = PaddingValues(bottom = 8.dp)) {
                    items(visibleRows.asReversed(), key = { it.identity }) { row ->
                        val saved = verifiedDownloads?.contains(row.track.id)
                        PersonalSongRow(row.track, loader, onNavigate = onNavigate, onPlay = { playRow(row) },
                            onMore = { songMenu = PlaylistSongSelection(row.identity, row.track.id) },
                            availability = state.availability(row, offline, saved), showTiming = true,
                            onQueue = if (canQueueVisibleRow(state, row, player, saved))
                                ({ queueRow(row) }) else null,
                            gestureBinding = playback to personalGestureBinding(row, context, player))
                    }
                }
            }
        }
    }

    if (menu) PlaylistCollectionSheet(state, playable, music,
        onPlay = {
            menu = false
            context?.let { send { playback?.playCollection(it) } }
        },
        onQueue = {
            menu = false
            context?.let { send { playback?.queueCollection(it) } }
        },
        onEdit = {
            menu = false
            renaming = summary
        },
        onRules = { menu = false; onRules(id) },
        onDelete = {
            menu = false
            deleting = summary
        },
        onDismiss = { menu = false })
    selectedSong?.let { row ->
        val downloadAction: Pair<String, () -> Unit>? = when {
            music == null -> null
            row.track.id in direct -> "Remove download" to { music.removeDownload(row.track.id) { notice("Couldn’t remove download.") } }
            canDownload && state.canSaveOnline && row.track.hasAudio && row.track.id !in downloaded -> "Download" to { music.download(row.track, id, row.identity) { notice("Couldn’t download this song.") } }
            else -> null
        }
        val rowDownloaded = music?.let { row.track.id in downloaded }
        PersonalSongActions(api, row.track.musicItem(), loader, canPlayPlaylistRow(state, row, player, rowDownloaded),
            onPlay = { playRow(row) }, onQueue = { queueRow(row) }, onPlayNext = { queueRow(row, next = true) }, onNavigate = onNavigate,
            queueable = canQueuePlaylistRow(state, row, player, verifiedDownloads?.contains(row.track.id)),
            onRemove = if (state.canRemoveEntries && row.entryId != null) ({
                removing = row
            }) else null, onDismiss = { songMenu = null }, downloadAction = downloadAction, downloading = row.track.id in downloading)
    }
    renaming?.let { original ->
        PlaylistNameSheet("Edit details", original.name, original.description, state.canRename(original),
            onDismiss = { renaming = null }) { name, description -> model.rename(original, name, description) }
    }
    deleting?.let { original ->
        PersonalConfirmSheet("Delete playlist?", "This removes the playlist, not the songs.", "Delete",
            enabled = state.canDelete(original), onDismiss = { deleting = null }) {
            if (model.delete(original)) deleting = null
        }
    }
    removing?.let { row ->
        PersonalConfirmSheet("Remove this entry?", "Other occurrences and music files are unchanged.", "Remove",
            enabled = state.canRemoveEntries && state.rows.any { it.entryId == row.entryId && it.track.id == row.track.id },
            onDismiss = { removing = null }) {
            if (model.remove(row)) removing = null
        }
    }
}
