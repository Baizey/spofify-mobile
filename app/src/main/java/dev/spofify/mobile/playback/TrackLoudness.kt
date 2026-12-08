package dev.spofify.mobile.playback

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.abs

internal fun TrackContentState.loudnessLabel(trackId: String, binding: String, duration: Double): String? {
    if (this.trackId != trackId || this.binding != binding || loadingWaveform) return null
    val measured = waveformForDuration(duration)?.takeIf { it.trackId == trackId }
        ?.integratedLoudnessLufs?.takeIf { it.isFinite() && it >= -70.0 } ?: return null
    val format = if (abs(measured) >= 1e6) "%.1e" else "%.1f"
    val magnitude = String.format(Locale.ROOT, format, abs(measured))
    return (if (measured < 0 && magnitude != "0.0") "−" else "") + magnitude + " LUFS"
}

internal fun PlayerPresentation.currentLoudnessLabel(content: TrackContentState): String? {
    val selection = sharedTrackSelection() ?: return null
    // v3 has no remote decoded-duration fact. For the shared local owner, never
    // fall back to metadata: this fact is already scoped to the prepared visit.
    val duration = if (view.localOutput) view.localDecodedDurationSeconds ?: return null else selection.track.duration
    return content.loudnessLabel(selection.track.id, selection.binding, duration)
}

@Composable
internal fun TrackLoudness(playback: State<PlayerPresentation>, content: State<TrackContentState>) {
    val label = playback.project { it.currentLoudnessLabel(content.value) }.value ?: return
    Text(label, Modifier.padding(top = 2.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall)
}
