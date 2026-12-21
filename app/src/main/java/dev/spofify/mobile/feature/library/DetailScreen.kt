package dev.spofify.mobile.feature.library

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.playback.PlaybackContext
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.designsystem.LocalActionNotice
import dev.spofify.mobile.designsystem.SheetAction
import dev.spofify.mobile.designsystem.SheetGroup
import dev.spofify.mobile.designsystem.Spacing
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.designsystem.SpofifySheet
import dev.spofify.mobile.feature.personal.HistoryTrackAccess
import dev.spofify.mobile.feature.personal.PersonalSongActions
import dev.spofify.mobile.playback.AccountMusic
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.PLAYBACK_ACTION_UNAVAILABLE

@Composable
internal fun DetailScreen(
    model: DetailViewModel,
    loader: ImageLoader,
    onBack: () -> Unit,
    onOpen: (MusicItem) -> Unit,
    playback: AppPlayback? = null,
    onNavigate: NavigateMusic,
    onMore: ((MusicItem, PlaybackContext?) -> Unit)? = null,
    music: AccountMusic? = null,
    workOffline: Boolean = false,
) {
    val state by key(model) { model.state.collectAsStateWithLifecycle() }
    val player = playback?.observeRows()
    val ready = player?.canLoadTrack == true
    var menuItem by remember(model) { mutableStateOf<MusicItem?>(null) }
    val notice = LocalActionNotice.current
    val item = state.item
    val context = item?.collectionContext(state.revision)
    val send: (() -> Boolean?) -> Unit = { action ->
        notice(if (action() == true) null else PLAYBACK_ACTION_UNAVAILABLE)
    }
    val playRow: (MusicItem) -> Unit = { row ->
        when {
            playback == null -> onOpen(row)
            !row.hasAudio -> notice("Audio unavailable for this song.")
            !ready -> onOpen(row)
            // The server selects/rotates the complete album, not a local page or subset.
            else -> activateTrackRow(row.id, true, play = { playback.playTrack(it, context, row) },
                openDetails = null, notice = notice,
                connectionLost = { playback.lostConnectionSince(player.onlineReady) })
        }
    }
    val playCollection = {
        send {
            if (context != null) playback?.playCollection(context)
            else item?.let { playback?.playTrack(PlaybackTrackReference(it.id), preview = it) }
        }
    }

    BackHandler(onBack = onBack)
    key(item?.key) {
        when (item?.kind) {
            null -> Box(Modifier.padding(horizontal = Spacing.page)) { DetailLoadState(state, model) }
            MusicKind.ARTIST -> {
                val ranking = if (state.rankMode == DetailRankMode.PERSONAL && music != null) artistRanking(item.id, music) else null
                val verified = if (music != null && ranking?.result != null) key(music) {
                    music.verifiedDownloads.collectAsStateWithLifecycle().value
                } else null
                ArtistVista(state, ranking, HistoryTrackAccess(workOffline, verified), loader, playback, onNavigate, onOpen,
                    personal = music?.personal, onToggleRank = model::toggleRankMode, onPlay = playCollection, onMore = { menuItem = item },
                    loadState = { DetailLoadState(state, model) })
            }
            MusicKind.ALBUM -> CollectionVista(state, loader, playback, onNavigate, playCollection, { menuItem = item }) { grid, _ ->
                // A sole keyed footer would anchor the grid to the end when tracks arrive.
                if (state.rows.isEmpty()) {
                    Box(Modifier.padding(horizontal = Spacing.page)) { DetailLoadState(state, model) }
                    return@CollectionVista
                }
                val largeText = LocalDensity.current.fontScale > 1.3f
                LazyVerticalGrid(GridCells.Fixed(1), Modifier.fillMaxSize(), state = grid, contentPadding = PaddingValues(bottom = 22.dp)) {
                    itemsIndexed(state.rows, key = { _, row -> row.key }) { index, row ->
                        MusicRow(row, loader, onNavigate = onNavigate,
                            onQueue = if (ready && row.hasAudio) ({ send { playback.queueTrack(PlaybackTrackReference(row.id), context, preview = row) } }) else null,
                            trackNumber = index + 1, stackAvailability = largeText,
                            gestureBinding = (playback to player?.gestureContext) to (context to row.key),
                            onMore = { if (onMore != null) onMore(row, context) else menuItem = row },
                        ) { playRow(row) }
                    }
                    item("load-state") {
                        Box(Modifier.padding(horizontal = Spacing.page)) { DetailLoadState(state, model) }
                    }
                }
            }
            MusicKind.TRACK -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Spacing.page)) {
                SongDetail(item, loader, onNavigate, ready, playCollection) { menuItem = item }
                DetailLoadState(state, model)
            }
        }
    }

    val selected = menuItem
    if (selected != null) {
        val playable = ready && selected.canPlay()
        if (selected.kind == MusicKind.TRACK) {
            val track = PlaybackTrackReference(selected.id)
            PersonalSongActions(music?.personal, selected, loader, playable,
                onPlay = { send { playback?.playTrack(track, context, selected) } },
                onQueue = { send { playback?.queueTrack(track, context, preview = selected) } },
                onPlayNext = { send { playback?.queueTrack(track, context, next = true, preview = selected) } },
                onNavigate = onNavigate, onDismiss = { menuItem = null }, cover = null, linkCredits = true)
            return
        }
        val selectedContext = requireNotNull(selected.collectionContext(state.revision))
        val openCredit: NavigateMusic = { menuItem = null; onNavigate(it) }
        SpofifySheet(onDismiss = { menuItem = null }) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = Spacing.page, end = Spacing.page, bottom = 22.dp)) {
                DetailMenuHeading(selected, loader, openCredit)
                SheetAction("Play now", SpofifyGlyph.Play, playable) {
                    menuItem = null
                    send { playback?.playCollection(selectedContext) }
                }
                SheetAction("Add to queue", SpofifyGlyph.Queue, playable) {
                    menuItem = null
                    send { playback?.queueCollection(selectedContext) }
                }
                // Full-size alternatives to every inline credit, including ellipsized album credits.
                val artists = selected.artistCredits().filter { it.destination != null }
                if (artists.isNotEmpty()) SheetGroup("Go to")
                artists.forEach { CreditSheetAction(it, SpofifyGlyph.Artist, openCredit) }
            }
        }
    }
}

@Composable
private fun SongDetail(
    item: MusicItem, loader: ImageLoader, onNavigate: NavigateMusic, ready: Boolean,
    onPlay: () -> Unit, onMore: () -> Unit,
) {
    val largeText = LocalDensity.current.fontScale > 1.4f
    Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(15.dp),
        verticalAlignment = if (largeText) Alignment.Top else Alignment.CenterVertically) {
        MusicArtwork(item, loader, Modifier.size(if (largeText) 52.dp else 76.dp))
        Column(Modifier.weight(1f)) {
            MusicItemHeading(item.kind, item.id, item.name.ifBlank { "Unknown title" },
                MaterialTheme.typography.bodyLarge.copy(fontSize = 22.5.sp, lineHeight = 26.1.sp, fontWeight = FontWeight(650)))
            item.artistCredits().forEach { credit ->
                MusicCreditLabel(credit.copy(label = credit.label.ifBlank { "Unknown artist" }), onNavigate,
                    if (credit.destination != null) Modifier.heightIn(min = Spacing.target) else Modifier,
                    style = MaterialTheme.typography.bodyMedium, contentModifier = Modifier.padding(vertical = 8.dp))
            }
            Text("Song", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (item.genres.isNotEmpty()) Text(item.genres.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 5.dp))
        }
    }
    Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (item.canPlay()) FilledIconButton(onPlay, Modifier.size(Spacing.target), enabled = ready) {
            SpofifyIcon(SpofifyGlyph.Play, "Play ${item.name}")
        }
        Spacer(Modifier.weight(1f))
        IconButton(onMore) { SpofifyIcon(SpofifyGlyph.More, "More actions for ${item.name}") }
    }
    albumCredit(item.albumName, item.albumId)?.let { album ->
        MusicCreditLabel(album, onNavigate, Modifier.heightIn(min = Spacing.target), style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun DetailMenuHeading(item: MusicItem, loader: ImageLoader, onNavigate: NavigateMusic) {
    Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(15.dp)) {
        MusicArtwork(item, loader, Modifier.size(Spacing.target))
        Column(Modifier.weight(1f)) {
            MusicItemHeading(item.kind, item.id, item.name.ifBlank { "Unknown title" },
                MaterialTheme.typography.bodyLarge.copy(fontSize = 22.5.sp, lineHeight = 26.1.sp, fontWeight = FontWeight(650)))
            val credits = item.artistCredits()
            if (credits.isNotEmpty()) MusicCredits(credits, onNavigate, Modifier.padding(top = 3.dp))
            if (item.kind != MusicKind.TRACK && item.genres.isNotEmpty()) {
                Text(item.genres.joinToString(" · "), Modifier.padding(top = 3.dp), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun DetailLoadState(state: DetailState, model: DetailViewModel) {
    // Only the artist grid has a continuation, composed at the end of the visible releases.
    LaunchedEffect(state.nextOffset, state.loading, state.failed) {
        if (state.nextOffset != null && !state.loading && !state.failed) model.more()
    }
    when {
        state.loading -> CircularProgressIndicator(Modifier.padding(vertical = 24.dp).size(24.dp)
            .semantics { contentDescription = "Loading music" })
        state.failed -> Text(if (state.failure == DetailFailure.NOT_SAVED) "Not saved on this device." else "Can’t load music",
            Modifier.padding(vertical = 24.dp).semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        state.loaded && state.rows.isEmpty() && state.item?.kind != MusicKind.TRACK ->
            Text(if (state.item?.kind == MusicKind.ARTIST) "No releases yet" else "No songs yet",
                Modifier.padding(vertical = 24.dp), style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
