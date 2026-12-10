package dev.spofify.mobile.playback

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.spofify.mobile.core.cache.MusicRecording
import dev.spofify.mobile.core.content.TrackWaveform
import dev.spofify.mobile.feature.library.duration
import kotlin.math.max
import kotlin.math.roundToInt

internal data class SeekFrame(val elapsed: Double, val duration: Double, val ready: Boolean, val waveform: TrackWaveform?,
    val recording: MusicRecording? = null, val seekLimit: Double = duration) {
    val axisEnd: Float get() = if (recording != null) duration.toFloat() else duration.toFloat().coerceAtLeast(1f)
    fun previewAt(seconds: Float): Float = if (recording == null) seconds else seconds.coerceIn(0f, seekLimit.toFloat())
}

internal fun PlayerPresentation.seekFrame(content: TrackContentState): SeekFrame {
    val recording = content.recording
    if (recording != null) {
        val clock = savedPlaybackClock(recording)
        val waveform = clock?.let { content.waveformForDuration(it.duration) }
        if (clock != null && waveform != null)
            return SeekFrame(clock.elapsed, clock.duration, ready, waveform, recording, savedSeekLimit(clock.duration))
    }
    return SeekFrame(elapsed, duration, ready, if (recording == null && view.localRecording == null)
        content.waveformForDuration(duration) else null)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaybackSeek(
    playback: State<PlayerPresentation>, binding: PlaybackGestureContext, content: State<TrackContentState>,
    preferredStyle: SeekbarStyle, onSeek: (Double, MusicRecording?) -> Unit,
) {
    val state by playback.project { it.seekFrame(content.value) }
    val seconds = state.elapsed
    val total = state.duration
    val waveform = state.waveform
    key(binding) {
        var preview by remember(state.recording) { mutableStateOf<Float?>(null) }
        var focused by remember { mutableStateOf(false) }
        val value = (preview ?: seconds.toFloat()).coerceIn(0f, state.axisEnd)
        val enabled = state.ready && total > 0
        val colors = MaterialTheme.colorScheme
        val showFocus = enabled && focused
        val inactive = colors.onSurfaceVariant
        val active = when {
            !enabled -> inactive
            showFocus -> colors.tertiary
            else -> colors.primary
        }
        val style = if (waveform == null) SeekbarStyle.PLAIN else preferredStyle
        Column(Modifier.fillMaxWidth()) {
            Slider(value, onValueChange = { preview = state.previewAt(it) }, enabled = enabled,
                valueRange = 0f..state.axisEnd,
                onValueChangeFinished = { preview?.let { onSeek(it.toDouble(), state.recording) }; preview = null },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).onFocusChanged { focused = it.hasFocus }.semantics {
                    stateDescription = "${duration((value * 1000).toLong())} of ${duration((total * 1000).toLong())}"
                    contentDescription = if (style == SeekbarStyle.PLAIN) "Playback position" else "Waveform seek"
                },
                thumb = {
                    // Preserve Material Slider's original pointer-to-time mapping for both
                    // track layouts. While analysis is present, style only changes the paint.
                    if (waveform == null) Canvas(Modifier.size(14.dp)) { drawCircle(active) }
                    else Spacer(Modifier.size(0.dp))
                },
                track = {
                    val progress = value / state.axisEnd
                    if (waveform == null) Canvas(Modifier.fillMaxWidth().height(48.dp)) {
                        drawPlainSeekRail(size.width * progress, active, inactive.copy(alpha = .5f))
                    } else {
                        val bins = remember(waveform) { displayWaveformBins(waveform.bins) }
                        AnalyzedSeekTrack(style, bins, progress, preview != null, active)
                    }
                })
            Row(Modifier.fillMaxWidth()) {
                Box(Modifier.weight(1f).playerTimeLabelColumn(end = false)) {
                    Text(duration(((preview?.toDouble() ?: seconds) * 1000).toLong()),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.95.sp), color = inactive)
                }
                Box(Modifier.weight(1f).playerTimeLabelColumn(end = true)) {
                    Text(duration((total * 1000).toLong()),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.95.sp), color = inactive)
                }
            }
        }
    }
}

// Each label can use half the row for large fonts/long durations, while ordinary
// labels center above the first/last of the five equal transport columns.
internal fun playerTimeLabelOffset(halfWidth: Int, textWidth: Int, end: Boolean): Int {
    require(halfWidth >= 0 && textWidth >= 0)
    val center = halfWidth * if (end) .8f else .2f
    return (center - textWidth / 2f).roundToInt().coerceIn(0, (halfWidth - textWidth).coerceAtLeast(0))
}

private fun Modifier.playerTimeLabelColumn(end: Boolean): Modifier = layout { measurable, constraints ->
    val label = measurable.measure(constraints.copy(minWidth = 0))
    layout(constraints.maxWidth, label.height) {
        label.placeRelative(playerTimeLabelOffset(constraints.maxWidth, label.width, end), 0)
    }
}

/** Max pooling preserves peaks and original amplitude; there is no per-song gain/autoscaling. */
internal fun displayWaveformBins(bins: List<Int>, maximum: Int = 56): List<Int> {
    require(maximum > 0)
    if (bins.size <= maximum) return bins
    return List(maximum) { index ->
        val start = index * bins.size / maximum
        val end = (index + 1) * bins.size / maximum
        var peak = 0
        for (sample in start until end) peak = max(peak, bins[sample])
        peak
    }
}
