package dev.spofify.mobile.feature.library

import androidx.compose.runtime.Composable
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.PlaybackGestureContext
import dev.spofify.mobile.playback.PlayerPresentation
import dev.spofify.mobile.playback.project

/** Facts used by browse rows. Playback clocks and decoder samples stay in the player.
 * The current-recording cue is delivered independently by LocalCurrentTrackCue. */
internal data class RowPlayback(
    val canLoadTrack: Boolean,
    val onlineReady: Boolean,
    val gestureContext: PlaybackGestureContext,
    val stateVersion: Long?,
    val isolatedOutput: Boolean,
    val error: String?,
    val commandError: String?,
) {
    val offline get() = gestureContext.offline
    val requiresDownloadedRecording get() = offline || isolatedOutput
}

internal fun PlayerPresentation.forRows() = RowPlayback(
    canLoadTrack, onlineReady, gestureContext, view.snapshot?.stateVersion, view.isolatedOutput, error, view.error,
)

@Composable
internal fun AppPlayback.observeRows(): RowPlayback = observeState().project { it.forRows() }.value
