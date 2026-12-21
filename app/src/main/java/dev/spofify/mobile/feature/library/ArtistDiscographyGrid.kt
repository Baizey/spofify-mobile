package dev.spofify.mobile.feature.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.designsystem.Spacing
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon

@Composable
internal fun ArtistDiscographyGrid(
    artistId: String,
    releases: List<MusicItem>,
    loader: ImageLoader,
    onOpen: (MusicItem) -> Unit,
    grid: LazyGridState,
    width: Dp,
    topTracks: @Composable () -> Unit,
    loadState: @Composable () -> Unit,
) {
    val groups = remember(releases) { groupArtistDiscography(releases) }
    var appearancesExpanded by rememberSaveable(artistId) { mutableStateOf(false) }
    val scale = LocalDensity.current.fontScale
    val columns = when {
        width > 570.dp -> GridCells.Adaptive(136.dp * scale.coerceAtLeast(1f))
        scale > 1.4f -> GridCells.Fixed(1)
        width < 350.dp || scale > 1.2f -> GridCells.Fixed(2)
        else -> GridCells.Fixed(3)
    }
    LazyVerticalGrid(
        state = grid, columns = columns, modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(if (width < 388.dp) 11.dp else 13.dp),
        contentPadding = PaddingValues(start = Spacing.page, end = Spacing.page, bottom = 8.dp),
    ) {
        // The artist endpoint returns at most five tracks. They scroll with the grid, but their
        // hit areas and current-track paint extend to the screen edge like all listening rows.
        item("discography:tracks", span = { GridItemSpan(maxLineSpan) }) {
            Column(Modifier.requiredWidth(width)) { topTracks() }
        }
        if (groups.albums.isNotEmpty()) {
            item("discography:section:albums", span = { GridItemSpan(maxLineSpan) }) { DiscographyHeading("Albums") }
            items(groups.albums, key = { "discography:tile:${it.key}" }) { album -> DiscographyTile(album, loader, onOpen) }
        }
        if (groups.singles.isNotEmpty()) {
            item("discography:section:singles", span = { GridItemSpan(maxLineSpan) }) { DiscographyHeading("Singles") }
            items(groups.singles, key = { "discography:tile:${it.key}" }) { album -> DiscographyTile(album, loader, onOpen) }
        }
        // Keep one paging trigger at the visible end, even for an all-guest first page.
        // Use distinct keys so expanding cannot carry the scroll anchor past the guest tiles.
        if (!appearancesExpanded || groups.appearsOn.isEmpty()) {
            item("discography:load-state", span = { GridItemSpan(maxLineSpan) }) { Box { loadState() } }
        }
        if (groups.appearsOn.isNotEmpty()) {
            item("discography:section:appears-on", span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.fillMaxWidth().heightIn(min = Spacing.target)
                    .clickable(role = Role.Button) { appearancesExpanded = !appearancesExpanded }
                    .semantics {
                        heading()
                        stateDescription = if (appearancesExpanded) "Expanded" else "Collapsed"
                    }, verticalAlignment = Alignment.CenterVertically) {
                    Text("Appears on", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    SpofifyIcon(if (appearancesExpanded) SpofifyGlyph.Up else SpofifyGlyph.Down, null,
                        Modifier.size(20.dp), MaterialTheme.colorScheme.primary)
                }
            }
            if (appearancesExpanded) {
                items(groups.appearsOn, key = { "discography:tile:${it.key}" }) { album -> DiscographyTile(album, loader, onOpen) }
                item("discography:appearances-load-state", span = { GridItemSpan(maxLineSpan) }) { Box { loadState() } }
            }
        }
    }
}

@Composable
private fun DiscographyHeading(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(top = 16.dp, bottom = 17.dp).semantics { heading() })
}

@Composable
private fun DiscographyTile(album: MusicItem, loader: ImageLoader, onOpen: (MusicItem) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(bottom = 14.dp).heightIn(min = Spacing.target)
        .clickable(role = Role.Button) { onOpen(album) }) {
        MusicArtwork(album, loader, Modifier.fillMaxWidth().aspectRatio(1f))
        Text(album.name.ifBlank { "Unknown title" }, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
        releaseYear(album.releaseDate).takeIf(String::isNotBlank)?.let { year ->
            Text(year, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp))
        }
    }
}
