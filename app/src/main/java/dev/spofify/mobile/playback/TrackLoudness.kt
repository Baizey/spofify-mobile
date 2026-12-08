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

/** Includes source and output authority; position/elapsed never invalidate a measurement. */
internal fun PlayerPresentation.trackContentBinding(trackKey: Long): String =
    "${view.sessionId}:${view.connectionId}:${view.snapshot?.outputVersion}:${view.snapshot?.selectedDeviceId}:" +
        "${view.offline}:${view.localOutput}:${queue?.occurrence?.eventId}:$trackKey"

internal fun TrackContentState.loudnessLabel(trackId: String, binding: String, duration: Double): String? {
    if (this.trackId != trackId || this.binding != binding || loadingWaveform) return null
    val measured = waveformForDuration(duration)?.takeIf { it.trackId == trackId }
        ?.integratedLoudnessLufs?.takeIf { it.isFinite() && it >= -70.0 } ?: return null
    val format = if (abs(measured) >= 1e6) "%.1e" else "%.1f"
    val magnitude = String.format(Locale.ROOT, format, abs(measured))
    return (if (measured < 0 && magnitude != "0.0") "−" else "") + magnitude + " LUFS"
}

@Composable
internal fun TrackLoudness(playback: State<PlayerPresentation>, content: State<TrackContentState>) {
    val label = playback.project { current ->
        val track = current.queue?.current ?: return@project null
        if (!current.onlineReady) return@project null
        content.value.loudnessLabel(track.id, current.trackContentBinding(track.key), current.duration)
    }.value ?: return
    Text(label, Modifier.padding(top = 2.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall)
}
