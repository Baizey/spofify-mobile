package dev.spofify.mobile.feature.personal

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.R
import coil3.ImageLoader
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import dev.spofify.mobile.core.personal.PersonalPlaylistSummary
import dev.spofify.mobile.core.personal.PlaylistArtworkRequest
import dev.spofify.mobile.core.personal.PlaylistArtworkSlot
import dev.spofify.mobile.designsystem.SpofifySurfaces
import dev.spofify.mobile.feature.library.MusicRowGeometry
import java.security.MessageDigest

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

// Keep the palette and exact ID seed in sync with Desktop's PlaylistArt and cover_seed.
private val banners = intArrayOf(R.drawable.playlist_drive, R.drawable.playlist_tide, R.drawable.playlist_eclipse,
    R.drawable.playlist_forest, R.drawable.playlist_waves, R.drawable.playlist_shapes, R.drawable.playlist_orbit,
    R.drawable.playlist_peaks)

internal fun playlistScenery(id: String): Int {
    val seed = MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).first().toInt() and 0xff
    return banners[seed % banners.size]
}

@Composable
internal fun PlaylistPanorama(summary: PersonalPlaylistSummary, loader: ImageLoader, modifier: Modifier) {
    val banner = playlistPainter(summary, PlaylistArtworkSlot.BANNER, loader)
        ?: painterResource(remember(summary.id) { playlistScenery(summary.id) })
    Image(banner, null, modifier, contentScale = ContentScale.Crop)
}

@Composable
internal fun PlaylistLogo(summary: PersonalPlaylistSummary, loader: ImageLoader, modifier: Modifier) {
    val cover = playlistPainter(summary, PlaylistArtworkSlot.COVER, loader) ?: return
    Image(cover, null, modifier.clip(SpofifySurfaces.artwork), contentScale = ContentScale.Crop)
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
