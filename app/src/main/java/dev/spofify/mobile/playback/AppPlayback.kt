package dev.spofify.mobile.playback

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.core.cache.MusicRecording
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.designsystem.TrackRowCue
import dev.spofify.mobile.feature.library.TrackCoverPreference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** One command target for the account lifetime, regardless of socket or playback mode. */
internal class AppPlayback(val controller: AccountChannel,
    private val localIndexReady: StateFlow<Boolean> = ImmediateIndex, private val current: () -> Boolean) {
    val presentation get() = PlayerPresentation(controller.state.value, localIndexReady.value)

    @Composable fun observe(): PlayerPresentation = observeState().value

    @Composable fun observeState(): State<PlayerPresentation> = key(this) {
        val view = controller.state.collectAsStateWithLifecycle()
        val index = localIndexReady.collectAsStateWithLifecycle()
        remember(view, index) { derivedStateOf(structuralEqualityPolicy()) { PlayerPresentation(view.value, index.value) } }
    }

    private companion object { val ImmediateIndex: StateFlow<Boolean> = MutableStateFlow(true) }

    private inline fun <R> dispatch(command: AccountChannel.() -> R): R? = if (current()) controller.command() else null

    fun pause() { dispatch { pause() } }
    fun resume() { dispatch { resume() } }
    fun toggle() { dispatch { toggle() } }
    fun next() { dispatch { next() } }
    fun previous() { dispatch { previous() } }
    fun seek(seconds: Double) { dispatch { seek(seconds) } }
    fun seek(expected: PlaybackGestureContext, seconds: Double, source: SeekSource = SeekSource.Ordinary): Boolean {
        val currentPresentation = presentation
        if (!current() || currentPresentation.gestureContext != expected || !currentPresentation.ready) return false
        val local = currentPresentation.view.localOutput
        val target = when (source) {
            SeekSource.Ordinary -> seconds
            is SeekSource.RecordedSlider -> {
                if (!local || !controller.matchesLiveLocalRecording(source.recording)) return false
                seconds
            }
            is SeekSource.Waveform -> {
                val recording = source.recording
                if (recording == null) {
                    if (local && !controller.matchesLiveLocalRecording(null)) return false
                    seconds // A remote waveform remains scoped by the shared output/occurrence.
                } else {
                    if (!local) return false
                    val duration = controller.liveLocalDurationFor(recording) ?: return false
                    seconds.coerceIn(0.0, currentPresentation.savedSeekLimit(duration))
                }
            }
        }
        return dispatch { seek(target) } == true
    }

    fun lyricSeek(target: LyricSeek, content: TrackContentState?, activate: Boolean): Boolean {
        if (!current()) return false
        val present = presentation
        val live = if (present.view.localOutput) {
            val duration = controller.liveLocalDurationFor(content?.recording) ?: return false
            present.copy(view = present.view.copy(localDecodedDurationSeconds = duration, localRecording = content?.recording))
        } else present
        val seconds = target.secondsIfCurrent(live, content) ?: return false
        return !activate || seek(target.visit.context, seconds)
    }
    fun jump(key: Long) { dispatch { jump(key) } }
    fun remove(key: Long) { dispatch { remove(key) } }
    fun moveUpcoming(key: Long, after: Long?) { dispatch { moveUpcoming(key, after) } }
    fun lostConnectionSince(onlineWhenShown: Boolean): Boolean =
        onlineWhenShown && current() && !controller.hasOpenPlaybackConnection

    fun playTrack(track: PlaybackTrackReference, context: PlaybackContext? = null, preview: MusicItem? = null): Boolean =
        presentation.canLoadTrack && dispatch { playTrack(track, context, preview?.toPlayback()) } == true
    fun playOrderedTrack(item: MusicItem, orderedTrackIds: List<String>): Boolean =
        presentation.canLoadTrack && dispatch { playOrderedTrack(item.id, orderedTrackIds, item.toPlayback()) } == true
    fun playCollection(context: PlaybackContext): Boolean = presentation.canLoadTrack && dispatch { playCollection(context) } == true
    fun queueCollection(context: PlaybackContext, next: Boolean = false): Boolean =
        presentation.canLoadTrack && dispatch { queueCollection(context, next) } == true
    fun queueTrack(track: PlaybackTrackReference, context: PlaybackContext? = null, next: Boolean = false, preview: MusicItem? = null): Boolean =
        presentation.canLoadTrack && dispatch { queueTrack(track, context, next, preview?.toPlayback()) } == true
    fun toggleShuffle() { dispatch { toggleShuffle() } }
    fun cycleRepeat() { dispatch { cycleRepeat() } }
    fun setShuffle(enabled: Boolean) { dispatch { setShuffle(enabled) } }
    fun setRepeat(mode: String) { dispatch { setRepeat(mode) } }
}

/** Read a stable projection in the scope that renders it, not in the owning screen. */
@Composable
internal fun <T, R> State<T>.project(select: (T) -> R): State<R> = remember(this, select) {
    derivedStateOf(structuralEqualityPolicy()) { select(value) }
}

internal sealed interface SeekSource {
    data object Ordinary : SeekSource
    data class Waveform(val recording: MusicRecording?) : SeekSource
    data class RecordedSlider(val recording: MusicRecording) : SeekSource
}

internal data class PlaybackGestureContext(
    val session: String, val connection: String, val generation: Long?, val offline: Boolean,
    val localOutput: Boolean, val occurrence: String?, val key: Long?,
)

/** Every appearance of a recording shares its cue. Queue actions still address individual entry keys. */
internal data class CurrentTrackCue(val trackId: String, val cue: TrackRowCue) {
    fun forTrack(id: String): TrackRowCue = if (id == trackId) cue else TrackRowCue.NONE
}

internal val LocalCurrentTrackCue = compositionLocalOf<CurrentTrackCue?> { null }

@Composable
internal fun currentTrackCue(kind: MusicKind?, id: String): TrackRowCue =
    if (kind == MusicKind.TRACK) LocalCurrentTrackCue.current?.forTrack(id) ?: TrackRowCue.NONE else TrackRowCue.NONE

internal data class SavedPlaybackClock(val elapsed: Double, val duration: Double)

/** Queue intent and accepted observations are independent; intent never proves sound. */
internal data class PlayerPresentation(val view: PlaybackView, private val localIndexReady: Boolean = true) {
    val queue get() = view.snapshot?.state
    internal val actual get() = view.playback?.takeIf {
        ready && it.hasReportedPlayback && it.outputVersion == view.snapshot?.outputVersion && it.eventId == queue?.occurrence?.eventId
    }
    val duration get() = (actual?.duration?.takeIf { it > 0.0 } ?: queue?.current?.duration ?: 0.0).coerceAtLeast(0.0)
    val elapsed get() = (actual?.elapsed ?: queue?.elapsed ?: 0.0).coerceIn(0.0, duration)
    val isPlaying get() = actual?.isPlaying == true
    val currentTrackCue get() = queue?.current?.takeIf { ready && it.id.isNotBlank() }?.let {
        CurrentTrackCue(it.id, if (isPlaying) TrackRowCue.PLAYING else TrackRowCue.CURRENT)
    }
    val wantsPause get() = ready && view.wantsPause
    val onlineReady get() = !view.offline && !view.superseded && view.connection == PlaybackConnectionState.READY
    val ready get() = !view.superseded && (onlineReady || view.offline && view.localOutput)
    // A transport operation on an existing queue doesn't need to resolve a catalog row.
    val canLoadTrack get() = ready && (!view.offline || localIndexReady)
    val error get() = playbackFailureNotice(view.playback?.error)
    val gestureContext get() = PlaybackGestureContext(view.sessionId, view.connectionId, view.snapshot?.outputVersion,
        view.offline, view.localOutput, queue?.occurrence?.eventId, queue?.current?.key)

    /** Source, output, and occurrence identity; independent of play/pause and clock samples. */
    fun trackContentBinding(trackKey: Long): String =
        "${view.sessionId}:${view.connectionId}:${view.established}:${view.snapshot?.outputVersion}:${view.snapshot?.selectedDeviceId}:" +
            "${view.offline}:${view.localOutput}:${view.isolatedOutput}:${queue?.occurrence?.eventId}:$trackKey"

    val requiresDownloadedRecording get() = view.offline || view.isolatedOutput
    val displayRecording get() = view.localRecording ?: view.localDisplay?.recording
    val playingCover get() = TrackCoverPreference.Installed(
        displayRecording.takeIf { ready && view.localOutput }, requiresDownloadedRecording)

    /** Drawing only. Gesture dispatch still checks the live decoder on the player looper. */
    fun savedPlaybackClock(recording: MusicRecording): SavedPlaybackClock? {
        if (!ready || !view.localOutput || displayRecording != recording || !view.playback?.error.isNullOrEmpty()) return null
        val display = view.localDisplay?.takeIf { it.recording == recording }
        val duration = (display?.duration ?: view.localDecodedDurationSeconds)?.takeIf { it.isFinite() && it > 0 } ?: return null
        val elapsed = (display?.elapsed ?: view.localDecodedElapsedSeconds)?.takeIf { it.isFinite() && it >= 0 } ?: return null
        return SavedPlaybackClock(elapsed.coerceAtMost(duration), duration)
    }

    fun savedSeekLimit(decoded: Double): Double {
        val sharedCap = queue?.current?.duration?.takeIf { onlineReady && !view.isolatedOutput && it.isFinite() && it > 0 }
        return if (sharedCap == null) decoded else minOf(decoded, sharedCap)
    }

    /** Unversioned live content must never annotate verified audio from a different blob. */
    val allowsLiveTrackContent get() = onlineReady && !view.isolatedOutput && !view.transferPending &&
        displayRecording == null && (!view.localOutput || view.localContentReady || view.localDisplay != null)

    /** Server content tied to a shared visit must not follow a retained private output. */
    fun sharedTrackSelection(): PlayerTrackSelection? {
        if (!onlineReady || view.isolatedOutput || view.transferPending || view.snapshot?.transfer != null) return null
        val selection = trackSelection() ?: return null
        val visit = queue?.occurrence ?: return null
        return selection.takeIf {
            visit.eventId.isNotBlank() && visit.key == it.track.key && visit.trackId == it.track.id
        }
    }
}
