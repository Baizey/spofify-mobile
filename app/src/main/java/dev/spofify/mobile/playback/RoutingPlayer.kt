package dev.spofify.mobile.playback

import androidx.media3.common.AudioAttributes
import androidx.media3.common.DeviceInfo
import androidx.media3.common.FlagSet
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi

/** Only a MediaSession controller request is a musical intent; framework cleanup is not. */
@UnstableApi
internal class RoutingPlayer(
    player: Player,
    private val controller: AppPlayback,
    private val isControllerRequest: () -> Boolean,
) : ForwardingPlayer(player) {
    private val listeners = mutableMapOf<Player.Listener, Player.Listener>()

    private fun dispatch(command: () -> Unit) {
        if (!isControllerRequest()) return
        command()
    }

    override fun play() { dispatch { controller.resume() } }
    override fun pause() { dispatch { controller.pause() } }
    override fun stop() { dispatch { controller.pause() } }
    override fun setPlayWhenReady(playWhenReady: Boolean) {
        dispatch { if (playWhenReady) controller.resume() else controller.pause() }
    }
    override fun seekTo(positionMs: Long) { dispatch { controller.seek(positionMs.coerceAtLeast(0) / 1000.0) } }
    override fun seekTo(mediaItemIndex: Int, positionMs: Long) { seekTo(positionMs) }
    override fun seekToDefaultPosition() { dispatch { controller.seek(0.0) } }
    override fun seekToDefaultPosition(mediaItemIndex: Int) { seekToDefaultPosition() }
    override fun seekToNext() { dispatch { controller.next() } }
    override fun seekToNextMediaItem() { seekToNext() }
    override fun seekToPrevious() { dispatch { controller.previous() } }
    override fun seekToPreviousMediaItem() { seekToPrevious() }
    override fun getSeekBackIncrement() = SEEK_INCREMENT_MS
    override fun getSeekForwardIncrement() = SEEK_INCREMENT_MS
    override fun seekBack() { seekBy(-seekBackIncrement) }
    override fun seekForward() { seekBy(seekForwardIncrement) }
    private fun seekBy(incrementMs: Long) {
        dispatch { controller.seek((controller.presentation.elapsed + incrementMs / 1000.0).coerceAtLeast(0.0)) }
    }
    override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) { dispatch { controller.setShuffle(shuffleModeEnabled) } }
    override fun setRepeatMode(repeatMode: Int) {
        dispatch {
            controller.setRepeat(when (repeatMode) {
                Player.REPEAT_MODE_ONE -> "one"
                Player.REPEAT_MODE_ALL -> "all"
                else -> "off"
            })
        }
    }

    override fun isCommandAvailable(command: Int) = availableCommands.contains(command)
    override fun getAvailableCommands(): Player.Commands = project(super.getAvailableCommands())

    override fun addListener(listener: Player.Listener) {
        if (listeners.containsKey(listener)) return
        val projected = object : RoutingPlayerListener(listener) {
            private var commands = availableCommands
            private var commandsChanged = false

            override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
                val updated = project(availableCommands)
                if (commands == updated) return
                commands = updated
                commandsChanged = true
                listener.onAvailableCommandsChanged(updated)
            }

            override fun onEvents(player: Player, events: Player.Events) {
                val changed = commandsChanged
                commandsChanged = false
                if (!events.contains(Player.EVENT_AVAILABLE_COMMANDS_CHANGED) || changed) {
                    listener.onEvents(player, events)
                    return
                }
                // A native-only seek capability can change without changing our exported commands.
                val flags = FlagSet.Builder()
                for (index in 0 until events.size()) {
                    val event = events[index]
                    if (event != Player.EVENT_AVAILABLE_COMMANDS_CHANGED) flags.add(event)
                }
                val filtered = Player.Events(flags.build())
                if (filtered.size() != 0) listener.onEvents(player, filtered)
            }
        }
        listeners[listener] = projected
        super.addListener(projected)
    }

    override fun removeListener(listener: Player.Listener) {
        listeners.remove(listener)?.let { super.removeListener(it) }
    }

    private companion object {
        const val SEEK_INCREMENT_MS = 10_000L

        fun project(native: Player.Commands): Player.Commands = native.buildUpon().apply {
            projectTransportCommands(add = { add(it) }, remove = { remove(it) })
        }.build()
    }
}

/** Kotlin `by` does not forward these Java default methods. MediaSession consumes the
 * individual callbacks to update its platform state and action mask, not just onEvents. */
@UnstableApi
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
private abstract class RoutingPlayerListener(private val downstream: Player.Listener) : Player.Listener {
    abstract override fun onAvailableCommandsChanged(availableCommands: Player.Commands)
    abstract override fun onEvents(player: Player, events: Player.Events)

    override fun onTimelineChanged(timeline: Timeline, reason: Int) = downstream.onTimelineChanged(timeline, reason)
    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = downstream.onMediaItemTransition(mediaItem, reason)
    override fun onTracksChanged(tracks: Tracks) = downstream.onTracksChanged(tracks)
    override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) = downstream.onMediaMetadataChanged(mediaMetadata)
    override fun onPlaylistMetadataChanged(mediaMetadata: MediaMetadata) = downstream.onPlaylistMetadataChanged(mediaMetadata)
    override fun onIsLoadingChanged(isLoading: Boolean) = downstream.onIsLoadingChanged(isLoading)
    override fun onLoadingChanged(isLoading: Boolean) = downstream.onLoadingChanged(isLoading)
    override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) =
        downstream.onTrackSelectionParametersChanged(parameters)
    override fun onPlayerStateChanged(playWhenReady: Boolean, playbackState: Int) =
        downstream.onPlayerStateChanged(playWhenReady, playbackState)
    override fun onPlaybackStateChanged(playbackState: Int) = downstream.onPlaybackStateChanged(playbackState)
    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = downstream.onPlayWhenReadyChanged(playWhenReady, reason)
    override fun onPlaybackSuppressionReasonChanged(reason: Int) = downstream.onPlaybackSuppressionReasonChanged(reason)
    override fun onIsPlayingChanged(isPlaying: Boolean) = downstream.onIsPlayingChanged(isPlaying)
    override fun onRepeatModeChanged(repeatMode: Int) = downstream.onRepeatModeChanged(repeatMode)
    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = downstream.onShuffleModeEnabledChanged(shuffleModeEnabled)
    override fun onPlayerError(error: PlaybackException) = downstream.onPlayerError(error)
    override fun onPlayerErrorChanged(error: PlaybackException?) = downstream.onPlayerErrorChanged(error)
    override fun onPositionDiscontinuity(reason: Int) = downstream.onPositionDiscontinuity(reason)
    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) =
        downstream.onPositionDiscontinuity(oldPosition, newPosition, reason)
    override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) =
        downstream.onPlaybackParametersChanged(playbackParameters)
    override fun onSeekBackIncrementChanged(seekBackIncrementMs: Long) = downstream.onSeekBackIncrementChanged(seekBackIncrementMs)
    override fun onSeekForwardIncrementChanged(seekForwardIncrementMs: Long) = downstream.onSeekForwardIncrementChanged(seekForwardIncrementMs)
    override fun onMaxSeekToPreviousPositionChanged(maxSeekToPreviousPositionMs: Long) =
        downstream.onMaxSeekToPreviousPositionChanged(maxSeekToPreviousPositionMs)
    override fun onAudioSessionIdChanged(audioSessionId: Int) = downstream.onAudioSessionIdChanged(audioSessionId)
    override fun onAudioAttributesChanged(audioAttributes: AudioAttributes) = downstream.onAudioAttributesChanged(audioAttributes)
    override fun onVolumeChanged(volume: Float) = downstream.onVolumeChanged(volume)
    override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) = downstream.onSkipSilenceEnabledChanged(skipSilenceEnabled)
    override fun onDeviceInfoChanged(deviceInfo: DeviceInfo) = downstream.onDeviceInfoChanged(deviceInfo)
    override fun onDeviceVolumeChanged(volume: Int, muted: Boolean) = downstream.onDeviceVolumeChanged(volume, muted)
    override fun onVideoSizeChanged(videoSize: VideoSize) = downstream.onVideoSizeChanged(videoSize)
    override fun onSurfaceSizeChanged(width: Int, height: Int) = downstream.onSurfaceSizeChanged(width, height)
    override fun onRenderedFirstFrame() = downstream.onRenderedFirstFrame()
    override fun onCues(cues: List<Cue>) = downstream.onCues(cues)
    override fun onCues(cueGroup: CueGroup) = downstream.onCues(cueGroup)
    override fun onMetadata(metadata: Metadata) = downstream.onMetadata(metadata)
}

/** Independent of whether the current deck has a physical neighbor or can seek. */
@UnstableApi
internal fun projectTransportCommands(add: (Int) -> Unit, remove: (Int) -> Unit) {
    remove(Player.COMMAND_SET_MEDIA_ITEM)
    remove(Player.COMMAND_CHANGE_MEDIA_ITEMS)
    remove(Player.COMMAND_PREPARE)
    // At EOF Media3 otherwise sends both a default seek and Play. The app controller owns replay.
    remove(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)
    remove(Player.COMMAND_SEEK_TO_MEDIA_ITEM)
    remove(Player.COMMAND_SET_SPEED_AND_PITCH)
    add(Player.COMMAND_PLAY_PAUSE)
    add(Player.COMMAND_STOP)
    add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
    // Hardware uses the generic commands; other controllers can also use the media-item forms.
    // The deprecated window constants already alias these media-item command IDs.
    add(Player.COMMAND_SEEK_TO_NEXT)
    add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
    add(Player.COMMAND_SEEK_TO_PREVIOUS)
    add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
    add(Player.COMMAND_SEEK_BACK)
    add(Player.COMMAND_SEEK_FORWARD)
    add(Player.COMMAND_SET_SHUFFLE_MODE)
    add(Player.COMMAND_SET_REPEAT_MODE)
}
