package dev.spofify.mobile.designsystem

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

internal enum class TrackRowCue(val description: String?) {
    NONE(null), CURRENT("Current track"), PLAYING("Playing");

    @Composable fun titleColor(): Color = if (this == NONE) Color.Unspecified else MaterialTheme.colorScheme.primary
}

internal fun Modifier.trackRowCue(cue: TrackRowCue, description: String? = null): Modifier = cue.description?.let { state ->
    semantics(mergeDescendants = true) { stateDescription = description ?: state }
} ?: this

@Composable
internal fun TrackArtworkCue(cue: TrackRowCue, modifier: Modifier = Modifier) {
    if (cue == TrackRowCue.NONE) return
    Box(modifier.size(20.dp).background(MaterialTheme.colorScheme.surface, RoundedCornerShape(5.dp)),
        contentAlignment = Alignment.Center) { CurrentTrackMarker(cue) }
}

private val bars = arrayOf(
    intArrayOf(7, 9, 10, 8, 6, 5, 5, 6),
    intArrayOf(14, 12, 10, 11, 13, 14, 12, 13),
    intArrayOf(9, 11, 12, 10, 8, 7, 8, 10),
    intArrayOf(4, 5, 7, 8, 7, 6, 5, 4),
)

@Composable
internal fun CurrentTrackMarker(cue: TrackRowCue, modifier: Modifier = Modifier) {
    if (cue == TrackRowCue.NONE) return
    val color = MaterialTheme.colorScheme.primary
    val phase = if (cue == TrackRowCue.PLAYING) {
        rememberInfiniteTransition(label = "Track playback").animateFloat(0f, 8f,
            infiniteRepeatable(tween(1000, easing = LinearEasing)), label = "Equalizer phase")
    } else null
    // Draw animation in the canvas, without recomposing the row or moving its contents.
    Canvas(modifier.size(16.dp)) {
        if (phase == null) drawCircle(color, radius = 3.dp.toPx())
        else {
            val progress = phase.value
            val frame = progress.toInt().coerceIn(0, 7)
            val fraction = progress - frame
            val unit = size.width / 24f
            bars.forEachIndexed { index, heights ->
                val from = heights[frame]
                val to = heights[(frame + 1) % heights.size]
                val height = (from + (to - from) * fraction + 2f) * unit
                drawRoundRect(color, Offset((4 + index * 5) * unit, 20 * unit - height),
                    Size(2 * unit, height), CornerRadius(unit))
            }
        }
    }
}
