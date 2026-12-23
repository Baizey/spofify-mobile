package dev.spofify.mobile.feature.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.designsystem.LocalActionNotice
import dev.spofify.mobile.designsystem.Spacing
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.feature.personal.HistoryTrackAccess
import dev.spofify.mobile.feature.personal.RankedMusicRow
import dev.spofify.mobile.feature.personal.RankedSongActions
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.playback.AccountMusic
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.CalendarHistoryView
import dev.spofify.mobile.playback.TopSelection
import dev.spofify.mobile.playback.TopStatus
import kotlinx.coroutines.flow.MutableStateFlow

@Composable
internal fun artistRanking(artistId: String, music: AccountMusic): CalendarHistoryView = key(music, artistId) {
    val history = music.personal.calendarHistory
    val selection = remember { MutableStateFlow(TopSelection(artistId = artistId)) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val initial = remember { history.snapshot(selection.value) }
    val view by remember { history.view(selection) }.collectAsStateWithLifecycle(initial)
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { history.watch(selection) }
    }
    view
}

@Composable
internal fun ArtistVista(
    state: DetailState, ranking: CalendarHistoryView?, access: HistoryTrackAccess,
    loader: ImageLoader, playback: AppPlayback?, onNavigate: NavigateMusic, onOpen: (MusicItem) -> Unit,
    personal: LivePersonal?, onToggleRank: () -> Unit, onPlay: () -> Unit, onMore: () -> Unit, loadState: @Composable () -> Unit,
) {
    val artist = requireNotNull(state.item)
    val trackIds = remember(ranking?.result) { ranking?.result?.items.orEmpty().map { it.id } }
    var song by remember(personal, artist.id, state.rankMode) { mutableStateOf<MusicItem?>(null) }
    CollectionVista(state, loader, playback, onNavigate, onPlay, onMore) { grid, width ->
        ArtistDiscographyGrid(artist.id, state.rows, loader, onOpen, grid, width,
            topTracks = {
                DetailTopTracks(state.rankMode, onToggleRank)
                if (state.rankMode == DetailRankMode.PERSONAL && ranking != null) {
                    ArtistPlays(ranking, trackIds, access, loader, onNavigate, playback) { song = it }
                } else RankStatus(if (access.workOffline) "Rankings unavailable offline" else DETAIL_RANKINGS_UNAVAILABLE)
            },
            loadState = loadState,
        )
    }
    song?.let { RankedSongActions(personal, it, ranking?.result, trackIds, loader, playback, access, onNavigate) { song = null } }
}

@Composable
private fun DetailTopTracks(mode: DetailRankMode, onToggle: () -> Unit) {
    val labelSize = MaterialTheme.typography.labelMedium.fontSize
    val labelWidth = with(LocalDensity.current) { labelSize.toDp() * 6.6f }
    val title = @Composable {
        Text("Top tracks", style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(vertical = 12.dp).semantics { heading() })
    }
    val toggle = @Composable {
        Row(Modifier.width(labelWidth + 26.dp).heightIn(min = Spacing.target)
            .clickable(role = Role.Button, onClick = onToggle).semantics {
                contentDescription = "Top tracks: ${mode.label}. Switch to ${mode.next.label}"
                selected = mode == DetailRankMode.PERSONAL
            }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
            Text(mode.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(7.dp))
            SpofifyIcon(SpofifyGlyph.Swap, null, Modifier.size(18.dp), MaterialTheme.colorScheme.primary)
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = Spacing.page)) {
        if (maxWidth < labelWidth * 2.5f + 32.dp) {
            Column(Modifier.fillMaxWidth()) {
                title()
                Box(Modifier.align(Alignment.End)) { toggle() }
            }
        } else {
            Row(Modifier.fillMaxWidth().heightIn(min = 51.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                title()
                toggle()
            }
        }
    }
}

@Composable
private fun ArtistPlays(
    view: CalendarHistoryView, trackIds: List<String>, access: HistoryTrackAccess, loader: ImageLoader,
    onNavigate: NavigateMusic, playback: AppPlayback?, onMore: (MusicItem) -> Unit,
) {
    when (view.status) {
        TopStatus.LOADING -> LinearProgressIndicator(Modifier.fillMaxWidth())
        TopStatus.UNAVAILABLE -> RankStatus(DETAIL_RANKINGS_UNAVAILABLE)
        TopStatus.OFFLINE -> if (view.result == null) RankStatus("Rankings unavailable offline")
        TopStatus.READY -> if (view.result?.items?.isEmpty() == true) RankStatus("No plays yet")
    }
    val result = view.result ?: return
    val player = playback?.observeRows()
    val notice = LocalActionNotice.current
    val largeText = LocalDensity.current.fontScale > 1.3f
    result.items.forEach { row ->
        key(row.id) {
            RankedMusicRow(row, result, trackIds, loader, onNavigate, playback, access, player, largeText, notice = notice, onMore = onMore)
        }
    }
}

@Composable
private fun RankStatus(message: String) {
    Text(message, Modifier.padding(horizontal = Spacing.page, vertical = 16.dp)
        .semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium)
}
