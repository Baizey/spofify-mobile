package dev.spofify.mobile.feature.personal

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import dev.spofify.mobile.core.personal.PersonalPlaylistSummary
import dev.spofify.mobile.core.personal.PlaylistArtworkRequest
import dev.spofify.mobile.core.personal.PlaylistArtworkSlot
import dev.spofify.mobile.designsystem.SpofifySurfaces
import dev.spofify.mobile.feature.library.MusicRowGeometry
import dev.spofify.mobile.playback.PlaylistOfflineStatus

/** The account loader owns decoded images. Never retain a painter from a different revision or account. */
@Composable
private fun playlistPainter(summary: PersonalPlaylistSummary, slot: PlaylistArtworkSlot, loader: ImageLoader): Painter? {
    if (summary.artworkRevision == 0L) return null
    val data = PlaylistArtworkRequest(summary.id, summary.artworkRevision, slot)
    return key(loader, data) {
        val context = LocalContext.current
        val thumbnail = with(LocalDensity.current) { MusicRowGeometry.ARTWORK_SLOT.dp.roundToPx() }
        val request = remember(context, thumbnail) {
            ImageRequest.Builder(context).data(data).memoryCacheKey("playlist:${data.playlistId}:${data.revision}:${slot.path}")
                .apply { if (slot == PlaylistArtworkSlot.COVER) size(thumbnail, thumbnail) }.build()
        }
        val painter = rememberAsyncImagePainter(request, loader)
        val state by painter.state.collectAsState()
        painter.takeIf { state is AsyncImagePainter.State.Success }
    }
}

@Composable
internal fun PlaylistCover(summary: PersonalPlaylistSummary, loader: ImageLoader, status: PlaylistOfflineStatus?) {
    val painter = playlistPainter(summary, PlaylistArtworkSlot.COVER, loader)
    Box(Modifier.size(MusicRowGeometry.ARTWORK_SLOT.dp)) {
        if (painter == null) PlaylistOfflineIndicator(status, Modifier.matchParentSize(), tile = true)
        else {
            Image(painter, null, Modifier.matchParentSize().clip(SpofifySurfaces.artwork), contentScale = ContentScale.Crop)
            if (status != null) PlaylistOfflineIndicator(status,
                Modifier.align(Alignment.BottomEnd).defaultMinSize(minWidth = 24.dp, minHeight = 24.dp), tile = true)
        }
    }
}

@Composable
internal fun PlaylistBanner(summary: PersonalPlaylistSummary, loader: ImageLoader) {
    val slot = PlaylistArtworkSlot.BANNER
    val painter = playlistPainter(summary, slot, loader) ?: return // Keep the text header alone for a missing banner.
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Leave the heading, filter and rows usable with a short landscape or keyboard viewport.
        val height = minOf(maxWidth * slot.height / slot.width, maxHeight * .2f, 144.dp)
        Image(painter, null, Modifier.fillMaxWidth().height(height), contentScale = ContentScale.Crop)
    }
}
