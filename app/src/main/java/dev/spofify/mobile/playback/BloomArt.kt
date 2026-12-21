package dev.spofify.mobile.playback

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil3.BitmapImage
import coil3.Image
import coil3.ImageLoader
import dev.spofify.mobile.feature.library.TrackCoverPreference
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Like the cover placeholder, the opening wash may borrow only this account's exact thumbnail. */
internal class BloomPreview(val loader: ImageLoader, val trackId: String?, val cover: TrackCoverPreference, val art: BloomArt)

/** Receives the actual visible MusicArtwork result, including retained-art fallback. No second request. */
internal class BloomArt(preview: BloomArt?) {
    var bitmap: Bitmap? by mutableStateOf(preview?.bitmap)
        private set
    var tint: ImageBitmap? by mutableStateOf(preview?.tint)
    val onImage: (Image?) -> Unit = { image ->
        bitmap = (image as? BitmapImage)?.bitmap
        if (bitmap == null) tint = null
    }
}

@Composable
internal fun rememberBloomArt(loader: ImageLoader, trackId: String?, cover: TrackCoverPreference, mini: Boolean = false): BloomArt {
    val origin = LocalBloomOrigin.current
    val art = remember(loader, trackId, cover.downloadOnly) {
        val preview = origin?.preview?.takeIf { !mini && it.loader === loader && it.trackId == trackId && it.cover == cover }
        BloomArt(preview?.art)
    }
    if (mini && origin != null) DisposableEffect(origin, art, cover) {
        origin.preview = BloomPreview(loader, trackId, cover, art)
        onDispose { origin.preview = null }
    }
    val bitmap = art.bitmap
    LaunchedEffect(art, bitmap) {
        if (bitmap != null) art.tint = withContext(Dispatchers.Default) { bloomTint(bitmap) }
    }
    return art
}

/**
 * A small filtered mip chain approximates the broad blur on every supported Android version.
 * Halving instead of one large resize averages a neighbourhood, not just 64 isolated pixels.
 * Never mutate or recycle the shared Coil bitmap, or read hardware pixels on the UI thread.
 */
internal fun bloomTint(bitmap: Bitmap): ImageBitmap? {
    val source = if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null else bitmap
    val side = minOf(source.width, source.height)
    val x = (source.width - side) / 2
    val y = (source.height - side) / 2
    var sample = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    Canvas(sample).drawBitmap(source, Rect(x, y, x + side, y + side), Rect(0, 0, 64, 64), Paint(Paint.FILTER_BITMAP_FLAG))
    for (size in intArrayOf(32, 16, 8)) sample = Bitmap.createScaledBitmap(sample, size, size, true)
    return sample.asImageBitmap()
}

internal enum class BloomSurface { MINI, PLAYER, LYRICS }

@Composable
internal fun Modifier.bloomBackdrop(art: BloomArt?, surface: BloomSurface): Modifier {
    val colors = MaterialTheme.colorScheme
    return drawWithCache {
        val image = art?.tint
        val mini = surface == BloomSurface.MINI
        val lyrics = surface == BloomSurface.LYRICS
        val base = when (surface) {
            BloomSurface.MINI -> colors.surface
            BloomSurface.PLAYER -> colors.background
            BloomSurface.LYRICS -> colors.surfaceContainerLow
        }
        val saturation = if (mini) 1.3f else if (lyrics) 1f else 1.15f
        val filter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(saturation) })
        val opacity = if (mini) .37f else if (lyrics) .38f else .67f
        val edge = when (surface) {
            BloomSurface.MINI -> size.width + 72.dp.toPx()
            BloomSurface.PLAYER -> maxOf(size.width * 1.44f, size.height * .9f)
            BloomSurface.LYRICS -> maxOf(size.width + 60.dp.toPx(), size.height * .48f)
        }.roundToInt()
        val centerY = size.height * when (surface) {
            BloomSurface.MINI -> .5f
            BloomSurface.PLAYER -> .3f
            BloomSurface.LYRICS -> .22f
        }
        val offset = IntOffset(((size.width - edge) / 2).roundToInt(), (centerY - edge / 2f).roundToInt())
        val wash = when (surface) {
            BloomSurface.MINI -> Brush.linearGradient(
                0f to Color(0xA0140F20), .75f to Color(0x5112191E), 1f to Color(0x5E14161E),
                end = Offset(size.width, size.height))
            BloomSurface.PLAYER -> Brush.verticalGradient(
                0f to Color(0xB813121B), .32f to Color(0x2410151B), .66f to base)
            BloomSurface.LYRICS -> Brush.verticalGradient(0f to Color(0x44101319), .48f to base)
        }
        onDrawBehind {
            drawRect(base)
            if (image != null) clipRect {
                drawImage(image, dstOffset = offset, dstSize = IntSize(edge, edge), alpha = opacity,
                    colorFilter = filter, filterQuality = FilterQuality.Low)
                drawRect(wash)
            }
            if (mini) drawLine(colors.onSurface.copy(alpha = .09f), Offset.Zero, Offset(size.width, 0f), 1.dp.toPx())
        }
    }
}
