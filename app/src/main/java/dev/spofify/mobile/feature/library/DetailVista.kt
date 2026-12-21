package dev.spofify.mobile.feature.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.designsystem.Spacing
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.PlayerPresentation
import dev.spofify.mobile.playback.project

/** Count and time describe the actual, atomically published sequence, including in the local
 * catalogue. Never combine a server-wide coverage count with a partial or unknown duration. */
internal fun albumMetadata(album: MusicItem, songs: List<MusicItem>): String = buildList {
    releaseYear(album.releaseDate).takeIf(String::isNotEmpty)?.let { add(it) }
    if (songs.isEmpty()) return@buildList
    add(if (songs.size == 1) "1 song" else "${songs.size} songs")
    var ms = 0L
    for (song in songs) {
        if (song.durationMs <= 0 || song.durationMs > Long.MAX_VALUE - ms) return@buildList
        ms += song.durationMs
    }
    val minutes = ms / 60_000 + if (ms % 60_000 >= 30_000) 1 else 0
    add(when {
        minutes == 0L -> "<1 min"
        minutes < 60 -> "$minutes min"
        else -> "${minutes / 60}h ${(minutes % 60).toString().padStart(2, '0')}m"
    })
}.joinToString(" · ")

private fun PlayerPresentation.isCurrentCollection(item: MusicItem): Boolean {
    val source = queue?.current?.playbackContext ?: return false
    return ready && source.id == item.id && source.kind == item.collectionContext()?.kind
}

@Composable
internal fun CollectionVista(
    state: DetailState, loader: ImageLoader, playback: AppPlayback?, onNavigate: NavigateMusic,
    onPlay: () -> Unit, onMore: () -> Unit,
    content: @Composable (LazyGridState, Dp) -> Unit,
) {
    val item = requireNotNull(state.item)
    val artist = item.kind == MusicKind.ARTIST
    val title = item.name.ifBlank { if (artist) "Unknown artist" else "Unknown title" }
    val metadata = remember(item, state.rows) {
        if (artist) item.genres.joinToString(" · ") else albumMetadata(item, state.rows)
    }
    val transport = playback?.observeState()?.project {
        val current = it.isCurrentCollection(item)
        (current || it.canLoadTrack && item.canPlay()) to (current && it.wantsPause)
    }?.value
    val pause = transport?.second == true
    val grid = rememberLazyGridState()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = maxWidth
        val height = maxHeight
        val horizon = rememberHorizon(grid, height)
        val short = height < 420.dp
        val narrow = width < 388.dp
        val largeText = LocalDensity.current.fontScale > 1.3f
        val heroHeight = if (artist) (height * .31f).coerceIn(163.dp, 252.dp)
            else (height * .34f).coerceIn(168.dp, 284.dp)
        Column(Modifier.fillMaxSize().nestedScroll(horizon)) {
            HorizonHeader(horizon, title, if (artist) "artist" else "album", short,
                artwork = { folded ->
                    val bias = when { folded -> -.04f; artist -> -.44f; else -> -.08f }
                    MusicArtwork(item.kind, item.id, loader, Modifier.matchParentSize(), panoramic = true,
                        alignment = BiasAlignment(0f, bias))
                },
            ) {
                Row(Modifier.fillMaxWidth().heightIn(min = if (short) 86.dp else heroHeight - 60.dp)
                    .padding(start = Spacing.page, end = Spacing.page, bottom = when {
                        short -> 6.dp; artist -> 10.dp; else -> 17.dp
                    }), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Column(Modifier.weight(1f)) {
                        if (!artist && metadata.isNotEmpty() && !horizon.constrained) {
                            Text(metadata, Modifier.padding(bottom = 6.dp), color = Color.White,
                                style = MaterialTheme.typography.labelMedium, maxLines = if (short) 1 else 2,
                                overflow = TextOverflow.Ellipsis)
                        }
                        val size = when {
                            short || largeText -> 22
                            width < 350.dp -> 26
                            narrow -> 29
                            else -> 34
                        }
                        Text(title, Modifier.semantics { heading() }, color = Color.White,
                            style = MaterialTheme.typography.headlineMedium.copy(fontSize = size.sp,
                                lineHeight = (size + 5).sp, letterSpacing = if (narrow) (-1).sp else (-1.8).sp),
                            maxLines = if (short) 1 else 2, overflow = TextOverflow.Ellipsis)
                        if (artist) {
                            Text(metadata.ifBlank { "Artist" }, Modifier.padding(top = 8.dp, bottom = 6.dp),
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
                                maxLines = if (short) 1 else 2, overflow = TextOverflow.Ellipsis)
                        } else AlbumCredits(item, loader, onNavigate)
                    }
                    Row(Modifier.padding(bottom = if (artist || short) 0.dp else 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (narrow) 2.dp else 7.dp)) {
                        IconButton(onMore) {
                            SpofifyIcon(SpofifyGlyph.More, "More actions for $title", tint = Color.White)
                        }
                        FilledIconButton(onClick = {
                            if (playback != null && playback.presentation.isCurrentCollection(item)) playback.toggle()
                            else onPlay()
                        }, enabled = transport?.first == true, modifier = Modifier.size(if (narrow) 50.dp else 54.dp)) {
                            SpofifyIcon(if (pause) SpofifyGlyph.Pause else SpofifyGlyph.Play,
                                if (pause) "Pause $title" else "Play $title", Modifier.size(28.dp))
                        }
                    }
                }
            }
            content(grid, width)
        }
    }
}

@Composable
private fun AlbumCredits(item: MusicItem, loader: ImageLoader, onNavigate: NavigateMusic) {
    val credits = remember(item) { item.artistCredits() }
    if (credits.isEmpty()) return
    val destination = credits.singleOrNull()?.destination as? MusicDestination.Detail
    val target = if (destination == null) Modifier else Modifier.clickable(role = Role.Button) { onNavigate(destination) }
    Row(target.heightIn(min = Spacing.target), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (destination != null) MusicArtwork(destination.kind, destination.id, loader, Modifier.size(27.dp))
        MusicCredits(credits, if (destination != null) null else onNavigate, Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.bodyMedium, maxLines = 2)
        if (destination != null) SpofifyIcon(SpofifyGlyph.Right, null, Modifier.size(16.dp), Color.White)
    }
}
