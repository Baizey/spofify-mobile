package dev.spofify.mobile.feature.personal

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.feature.library.MusicDestination
import dev.spofify.mobile.feature.library.NavigateMusic
import dev.spofify.mobile.core.personal.PersonalHistoryEntry
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.feature.library.observeRows
import dev.spofify.mobile.feature.library.forRows
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.PLAYBACK_ACTION_UNAVAILABLE
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.feature.library.MusicRowGeometry

/** History's Recent list: latest occurrence of each recording. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RecentScreen(
    api: LivePersonal,
    loader: ImageLoader,
    playback: AppPlayback?,
    onNavigate: NavigateMusic,
    access: HistoryTrackAccess = HistoryTrackAccess(),
) {
    val owner = requireNotNull(LocalViewModelStoreOwner.current)
    val model: RecentViewModel = viewModel(owner, key = "recent-${System.identityHashCode(api)}",
        factory = viewModelFactory { initializer { RecentViewModel(api) } })
    val state by model.state.collectAsStateWithLifecycle()
    val player = playback?.observeRows()
    var menu by remember(model, state.items) { mutableStateOf<PersonalHistoryEntry?>(null) }
    var actionError by remember(model) { mutableStateOf<String?>(null) }
    val trackIds = remember(state.items) { state.items.orEmpty().map { it.track.id } }
    val play: (PersonalHistoryEntry) -> Unit = { entry ->
        playHistoryTrack(entry.track, trackIds, playback,
            openDetails = if (entry.metadataMissing) null else ({ onNavigate(MusicDestination.Detail(MusicKind.TRACK, entry.track.id)) }),
            notice = { actionError = it }, access = access, shownPlayer = player)
    }
    fun queue(entry: PersonalHistoryEntry, next: Boolean = false) {
        if (access.canPlay(entry.track.id, entry.track.hasAudio, playback?.presentation?.forRows())) {
            actionError = if (playback?.queueTrack(PlaybackTrackReference(entry.track.id), next = next) == true) null
                else PLAYBACK_ACTION_UNAVAILABLE
        }
    }
    LifecycleResumeEffect(model) {
        val watch = model.watch()
        onPauseOrDispose { watch.close() }
    }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = MusicRowGeometry.EDGE_GUTTER.dp)) {
            val error = state.error ?: actionError ?: player?.error
            PersonalStatus(state.items == null && error == null, error)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (state.items?.isEmpty() == true && state.error == null) {
                Text("Nothing played yet", Modifier.padding(horizontal = MusicRowGeometry.EDGE_GUTTER.dp, vertical = 16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 8.dp)) {
                items(state.items.orEmpty(), key = { it.track.id }) { entry ->
                    PersonalSongRow(entry.track, loader, onNavigate = onNavigate, onPlay = { play(entry) }, onMore = { menu = entry },
                        onQueue = if (access.canPlay(entry.track.id, entry.track.hasAudio, player)) ({ queue(entry) }) else null,
                        gestureBinding = playback to personalGestureBinding(entry, null, player),
                        availability = access.badge(entry.track.id, metadataKnown = !entry.metadataMissing))
                }
            }
        }
    }
    menu?.let { entry ->
        PersonalSongActions(api, entry.track, loader, access.canPlay(entry.track.id, entry.track.hasAudio, player),
            metadataMissing = entry.metadataMissing, onPlay = { play(entry) }, onQueue = { queue(entry) },
            onNavigate = onNavigate, onDismiss = { menu = null }, onPlayNext = { queue(entry, next = true) })
    }
}
