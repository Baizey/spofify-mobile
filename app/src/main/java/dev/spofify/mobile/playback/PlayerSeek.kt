package dev.spofify.mobile.playback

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
import dev.spofify.mobile.core.content.TrackContentFailure
import dev.spofify.mobile.core.content.TrackWaveform
import dev.spofify.mobile.core.content.WaveformState
import dev.spofify.mobile.feature.library.duration
import kotlin.math.max
import kotlin.math.roundToInt

internal data class SeekFrame(val elapsed: Double, val duration: Double, val ready: Boolean, val waveform: TrackWaveform?,
    val source: SeekSource, val seekLimit: Double = duration, val downloading: Boolean = false,
    val waveformUnavailable: Boolean = false) {
    fun style(preferred: SeekbarStyle) = if (waveformUnavailable) SeekbarStyle.PLAIN else preferred
    private val savedWaveform get() = (source as? SeekSource.Waveform)?.recording != null
    val axisEnd: Float get() = if (savedWaveform) duration.toFloat() else duration.toFloat().coerceAtLeast(1f)
    fun previewAt(seconds: Float): Float = if (!savedWaveform) seconds else seconds.coerceIn(0f, seekLimit.toFloat())

    /** Keep the originating authority until release, even if a new slider frame renders mid-drag. */
    fun drag(previous: SeekDrag?, seconds: Float): SeekDrag = if (previous != null && previous.source != source) previous
        else SeekDrag(previewAt(seconds), source)
}

internal data class SeekDrag(val seconds: Float, val source: SeekSource)

private fun TrackContentState.waveformUnavailable(actualSeconds: Double?): Boolean {
    if (loadingWaveform) return false
    val product = waveform ?: return retainedWaveformAbsent || waveformFailure == TrackContentFailure.NOT_FOUND
    if (product.trackId != trackId) return false
    return when (product.state) {
        WaveformState.QUEUED, WaveformState.RUNNING -> false
        WaveformState.READY -> product.bins.isNotEmpty() && actualSeconds != null && actualSeconds.isFinite() && actualSeconds > 0 &&
            product.durationSeconds?.let { it.isFinite() && it > 0 } == true && product.waveformForDuration(actualSeconds) == null
        WaveformState.UNAVAILABLE, WaveformState.STALE, WaveformState.UNSUPPORTED, WaveformState.MISSING,
        WaveformState.ERROR, WaveformState.TIMEOUT, WaveformState.CANCELLED -> true
    }
}

internal fun PlayerPresentation.seekFrame(content: TrackContentState, downloaded: TrackWaveform? = null): SeekFrame {
    val preview = downloaded?.takeIf { ready && requiresDownloadedRecording && it.trackId == view.current?.id }
    val recording = content.recording
    val clock = recording?.let(::savedPlaybackClock)
    if (recording != null) {
        val waveform = clock?.let { content.waveformForDuration(it.duration) ?: preview?.waveformForDuration(it.duration) }
        if (clock != null && waveform != null)
            return SeekFrame(clock.elapsed, clock.duration, ready, waveform, SeekSource.Waveform(recording), savedSeekLimit(clock.duration))
    }
    // While opening the file, the selected download can supply pixels only.
    // The prepared decoder still owns the timeline, gestures and lyric clock.
    if (view.preparingDownload && preview != null) {
        val knownDuration = duration.takeIf { it > 0 } ?: preview.durationSeconds
        return SeekFrame(elapsed, duration, ready, knownDuration?.let(preview::waveformForDuration), SeekSource.Ordinary)
    }
    val localRecording = displayRecording
    val live = recording == null && localRecording == null
    // A stream's catalog length can be rounded. Only the exact prepared/retained
    // decoder can disprove a local product; it doesn't change shared seek bounds.
    val validationDuration = when {
        !live -> clock?.duration
        view.localOutput -> view.localDecodedDurationSeconds ?: view.localDisplay?.duration
        else -> duration
    }
    val liveWaveform = if (live) content.waveformForDuration(validationDuration ?: duration) else null
    val source = when {
        liveWaveform != null -> SeekSource.Waveform(null)
        localRecording != null -> SeekSource.RecordedSlider(localRecording)
        else -> SeekSource.Ordinary
    }
    val unavailable = content.trackId == view.current?.id && recording == localRecording &&
        content.waveformUnavailable(validationDuration)
    return SeekFrame(elapsed, duration, ready, liveWaveform, source,
        downloading = live && onlineReady && content.loadingWaveform, waveformUnavailable = unavailable)
}

// Only an in-flight network read may use a level rail. It never supplies timing or seek authority.
private const val DisplayBins = 56
private val downloadRail = List(DisplayBins) { 102 }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaybackSeek(
    playback: State<PlayerPresentation>, binding: PlaybackGestureContext, content: State<TrackContentState>,
    preferredStyle: SeekbarStyle, downloaded: TrackWaveform? = null, onSeek: (Double, SeekSource) -> Unit,
) {
    // Capture the rendered frame rather than reading a newer projection in a gesture callback.
    val state = playback.project { it.seekFrame(content.value, downloaded) }.value
    val seconds = state.elapsed
    val total = state.duration
    val waveform = state.waveform
    key(binding) {
        var drag by remember { mutableStateOf<SeekDrag?>(null) }
        val preview = drag?.takeIf { it.source == state.source }?.seconds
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
        val style = state.style(preferredStyle)
        val hasWaveform = waveform != null && style != SeekbarStyle.PLAIN
        Column(Modifier.fillMaxWidth()) {
            Slider(value, onValueChange = { drag = state.drag(drag, it) }, enabled = enabled,
                valueRange = 0f..state.axisEnd,
                onValueChangeFinished = {
                    val submitted = drag
                    drag = null
                    submitted?.let { onSeek(it.seconds.toDouble(), it.source) }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).onFocusChanged { focused = it.hasFocus }.semantics {
                    stateDescription = "${duration((value * 1000).toLong())} of ${duration((total * 1000).toLong())}"
                    contentDescription = if (hasWaveform) "Waveform seek" else "Playback position"
                },
                // A single thumb and track keep pointer mapping stable as samples arrive.
                thumb = { Spacer(Modifier.size(0.dp)) },
                track = {
                    val bins = remember(waveform) { waveform?.let { displayWaveformBins(it.bins) } }
                    SeekTrack(style, bins ?: downloadRail.takeIf { state.downloading },
                        value / state.axisEnd, preview != null, active)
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

/** Blend 7/8 mean with 1/8 maximum so isolated transients don't flatten the server's energy contour. */
internal fun displayWaveformBins(bins: List<Int>, maximum: Int = DisplayBins): List<Int> {
    require(maximum > 0)
    if (bins.size <= maximum) return bins
    return List(maximum) { index ->
        val start = index * bins.size / maximum
        val end = (index + 1) * bins.size / maximum
        val count = end - start
        var sum = 0
        var highest = 0
        for (sample in start until end) {
            val level = bins[sample]
            sum += level
            highest = max(highest, level)
        }
        // Round half up once, after weighting. With at most 2048 u8 levels, the numerator fits in Int.
        (7 * sum + count * highest + 4 * count) / (8 * count)
    }
}
