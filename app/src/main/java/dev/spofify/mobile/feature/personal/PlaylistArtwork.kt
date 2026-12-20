package dev.spofify.mobile.feature.personal

import androidx.compose.foundation.Image
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import dev.spofify.mobile.R
import coil3.ImageLoader
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import dev.spofify.mobile.core.personal.PersonalPlaylistSummary
import dev.spofify.mobile.core.personal.PlaylistArtworkRequest
import dev.spofify.mobile.core.personal.PlaylistArtworkSlot
import java.security.MessageDigest

/** The account loader owns decoded images. Never retain a painter from a different revision or account. */
@Composable
private fun bannerPainter(summary: PersonalPlaylistSummary, loader: ImageLoader): Painter? {
    if (summary.artworkRevision == 0L) return null
    val data = PlaylistArtworkRequest(summary.id, summary.artworkRevision, PlaylistArtworkSlot.BANNER)
    return key(loader, data) {
        val context = LocalContext.current
        val request = remember(context, data) {
            ImageRequest.Builder(context).data(data)
                .memoryCacheKey("playlist:${data.playlistId}:${data.revision}:${data.slot.path}").build()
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
internal fun PlaylistPanorama(summary: PersonalPlaylistSummary, loader: ImageLoader, modifier: Modifier,
    alignment: Alignment = Alignment.Center) {
    val banner = bannerPainter(summary, loader)
        ?: painterResource(remember(summary.id) { playlistScenery(summary.id) })
    Image(banner, null, modifier, alignment = alignment, contentScale = ContentScale.Crop)
}
