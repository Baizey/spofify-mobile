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
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.feature.library.MusicRowGeometry
import dev.spofify.mobile.feature.library.PageTitle
import dev.spofify.mobile.feature.library.activateTrackRow

/** History's Recent list: latest occurrence of each recording. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RecentScreen(
    api: LivePersonal,
    loader: ImageLoader,
    playback: AppPlayback?,
    onNavigate: NavigateMusic,
) {
    val owner = requireNotNull(LocalViewModelStoreOwner.current)
    val model: RecentViewModel = viewModel(owner, key = "recent-${System.identityHashCode(api)}",
        factory = viewModelFactory { initializer { RecentViewModel(api) } })
    val state by model.state.collectAsStateWithLifecycle()
    val player = playback?.observe()
    val ready = player?.canLoadTrack == true
    val currentTrack = player?.currentTrackCue
    var menu by remember(model) { mutableStateOf<PersonalHistoryEntry?>(null) }
    var actionError by remember(model) { mutableStateOf<String?>(null) }
    val send: (() -> Boolean?) -> Unit = { action -> action(); actionError = null }
    val play: (PersonalHistoryEntry) -> Unit = play@{ entry ->
        if (!entry.track.hasAudio && player?.view?.offline == true) {
            actionError = "This song isn’t downloaded."
            return@play
        }
        activateTrackRow(entry.track.id, entry.track.hasAudio && playback?.presentation?.canLoadTrack == true,
            play = { playback?.playTrack(it) },
            openDetails = if (entry.metadataMissing) null else ({ onNavigate(MusicDestination.Detail(MusicKind.TRACK, entry.track.id)) }),
            notice = { actionError = it })
    }
    val queue: (PersonalHistoryEntry) -> Unit = { entry ->
        if (ready && entry.track.hasAudio) send { playback?.queueTrack(PlaybackTrackReference(entry.track.id)) }
    }
    LifecycleResumeEffect(model) {
        val watch = model.watch()
        onPauseOrDispose { watch.close() }
    }
    LaunchedEffect(state.items) { menu = null }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = MusicRowGeometry.EDGE_GUTTER.dp)) {
            PageTitle("Recently Played")
            val error = state.error ?: actionError ?: player?.error
            if (error != null) PersonalStatus(false, error)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (state.items?.isEmpty() == true && state.error == null) {
                Text("Nothing played yet", Modifier.padding(horizontal = MusicRowGeometry.EDGE_GUTTER.dp, vertical = 16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 8.dp)) {
                items(state.items.orEmpty(), key = { it.track.id }) { entry ->
                    PersonalSongRow(entry.track, loader, onNavigate = onNavigate, onPlay = { play(entry) }, onMore = { menu = entry },
                        onQueue = if (ready && entry.track.hasAudio) ({ queue(entry) }) else null,
                        gestureBinding = playback to personalGestureBinding(entry, null, player?.view), currentTrack = currentTrack)
                }
            }
        }
    }
    menu?.let { entry ->
        PersonalSongActions(api, entry.track, loader, ready && entry.track.hasAudio, metadataMissing = entry.metadataMissing,
            onPlay = { play(entry) }, onQueue = { queue(entry) }, onNavigate = onNavigate, onDismiss = { menu = null })
    }
}
