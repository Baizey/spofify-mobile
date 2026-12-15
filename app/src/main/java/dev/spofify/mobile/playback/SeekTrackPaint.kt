package dev.spofify.mobile.playback

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.dp
import kotlin.math.min

internal const val SeekBarCount = 56

// A level rail uses the selected geometry without implying any peaks in the music.
// These values are paint only. Seek timing always comes from the playback frame.
private val uniformRail = List(SeekBarCount) { 102 }

private fun DrawScope.drawPlainSeekRail(cursor: Float, played: Color, unplayed: Color, inset: Float) {
    val right = size.width - inset
    val split = cursor.coerceIn(inset, right)
    val y = size.height / 2f
    val thickness = 3.dp.toPx()
    drawLine(unplayed, Offset(inset, y), Offset(right, y), strokeWidth = thickness)
    drawLine(played, Offset(inset, y), Offset(split, y), strokeWidth = thickness)
}

@Composable
internal fun SeekTrack(style: SeekbarStyle, samples: List<Int>?, progress: Float, seeking: Boolean, played: Color) {
    val bins = samples ?: uniformRail
    val colors = MaterialTheme.colorScheme
    val unplayed = colors.onSurfaceVariant.copy(alpha = if (style == SeekbarStyle.PLAIN) .5f else .65f)
    val background = colors.background
    val currentProgress = rememberUpdatedState(progress)
    val isSeeking = rememberUpdatedState(seeking)
    Spacer(Modifier.fillMaxWidth().height(48.dp).drawWithCache {
        val middle = size.height / 2f
        val step = size.width / bins.size
        val barWidth = min(step * .64f, 6.dp.toPx())
        val halfHeights = bins.map { it / 255f * 17.dp.toPx() }
        val ribbon = if (style == SeekbarStyle.RIBBON) Path().apply {
            trace(halfHeights, middle, size.width, -1f)
            lineTo(size.width, middle + halfHeights.last())
            trace(halfHeights, middle, size.width, 1f, reverse = true)
            close()
        } else null
        val threads = if (style == SeekbarStyle.THREADED_RIBBON) {
            listOf(-1f, -.64f, -.28f, .28f, .64f, 1f).map { thickness ->
                Path().apply { trace(halfHeights, middle, size.width, thickness) }
            }
        } else emptyList()
        fun intensity(color: Color): Brush {
            val stops = bins.map { color.copy(alpha = color.alpha * (.22f + .78f * it / 255f)) }
            return Brush.horizontalGradient(if (stops.size == 1) stops + stops else stops, endX = size.width)
        }
        val playedIntensity = if (style == SeekbarStyle.INTENSITY) intensity(played) else null
        val unplayedIntensity = if (style == SeekbarStyle.INTENSITY) intensity(unplayed) else null

        onDrawBehind {
            val cursor = size.width * currentProgress.value
            val inset = min(7.dp.toPx(), size.width / 2f)
            when (style) {
                SeekbarStyle.PLAIN -> drawPlainSeekRail(cursor, played, unplayed, inset)
                SeekbarStyle.INTENSITY -> {
                    val height = 8.dp.toPx()
                    val topLeft = Offset(0f, middle - height / 2f)
                    val band = Size(size.width, height)
                    clipRect(right = cursor) { drawRect(requireNotNull(playedIntensity), topLeft, band) }
                    clipRect(left = cursor) { drawRect(requireNotNull(unplayedIntensity), topLeft, band) }
                }
                else -> {
                    fun DrawScope.drawEnvelope(color: Color) {
                        when (style) {
                            SeekbarStyle.CAPSULE_BARS -> halfHeights.forEachIndexed { index, halfHeight ->
                                if (halfHeight > 0f) {
                                    val height = halfHeight * 2f
                                    drawRoundRect(color, Offset((index + .5f) * step - barWidth / 2f, middle - halfHeight),
                                        Size(barWidth, height), CornerRadius(min(barWidth, height) / 2f))
                                }
                            }
                            SeekbarStyle.RIBBON -> drawPath(requireNotNull(ribbon), color)
                            SeekbarStyle.THREADED_RIBBON -> threads.forEach { drawPath(it, color, style = Stroke(width = 1.dp.toPx())) }
                            SeekbarStyle.SPARSE_PEAKS -> {
                                drawLine(color, Offset(0f, middle), Offset(size.width, middle), strokeWidth = .75.dp.toPx())
                                bins.forEachIndexed { index, peak ->
                                    // Absolute peak threshold, not per-song gain or a loudness measurement.
                                    val height = (peak - 46).coerceAtLeast(0) / (255f - 46f) * 22.dp.toPx()
                                    if (height > 0f) drawRect(color, Offset((index + .5f) * step - barWidth / 2f, middle - height),
                                        Size(barWidth, height))
                                }
                            }
                        }
                    }
                    clipRect(right = cursor) { drawEnvelope(played) }
                    clipRect(left = cursor) { drawEnvelope(unplayed) }
                }
            }
            val thumb = Offset(cursor.coerceIn(inset, size.width - inset), middle)
            val radius = if (isSeeking.value) 8.dp.toPx() else 7.dp.toPx()
            drawCircle(background, radius + 1.5.dp.toPx(), thumb)
            drawCircle(played, radius, thumb)
        }
    })
}

/** Cubics interpolate the peak envelope without overshooting either neighboring peak. */
private fun Path.trace(heights: List<Float>, center: Float, width: Float, factor: Float, reverse: Boolean = false) {
    fun y(index: Int) = center + factor * heights[index]
    if (!reverse) moveTo(0f, y(0))
    if (heights.size == 1) {
        lineTo(if (reverse) 0f else width, y(0))
        return
    }
    val steps = if (reverse) heights.lastIndex downTo 1 else 0 until heights.lastIndex
    for (from in steps) {
        val to = if (reverse) from - 1 else from + 1
        val midX = (from + to) / 2f / heights.lastIndex * width
        cubicTo(midX, y(from), midX, y(to), to.toFloat() / heights.lastIndex * width, y(to))
    }
}
