package dev.spofify.mobile.core.playback

import dev.spofify.mobile.core.cache.MusicRecording

import dev.spofify.mobile.core.library.AlbumArtist
import dev.spofify.mobile.core.library.OptionalAlbumArtistSerializer
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

@Serializable
data class PlaybackArtist(val name: String, val id: String? = null)

@Serializable
data class PlaybackContext(
    val kind: String,
    val id: String,
    val name: String,
    val revision: Long? = null,
) {
    init {
        require(kind == "album" || kind == "artist" || kind == "playlist" || kind == "derived")
    }
}

/** Catalog row identity: entry/derived occurrence fields must be passed unchanged. */
@Serializable
data class PlaybackTrackReference(
    val id: String,
    val entryId: String? = null,
    val targetId: String? = null,
    val occurrenceId: String? = null,
) {
    /** A specified occurrence field is a constraint; an omitted field is unrestricted. */
    fun matches(track: PlaybackTrack): Boolean =
        id == track.id && (entryId == null || entryId == track.entryId) &&
            (targetId == null || targetId == track.targetId) &&
            (occurrenceId == null || occurrenceId == track.occurrenceId)
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class PlaybackTrack(
    val id: String,
    val name: String,
    val artists: List<PlaybackArtist>,
    val albumName: String,
    val albumId: String,
    val duration: Double,
    val key: Long,
    val order: Long,
    val intent: String,
    val entryId: String? = null,
    val targetId: String? = null,
    val occurrenceId: String? = null,
    val playbackContext: PlaybackContext? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @Serializable(with = OptionalAlbumArtistSerializer::class) val albumArtist: AlbumArtist? = null,
)

@Serializable
data class PlaybackOccurrence(
    val key: Long,
    val trackId: String,
    val eventId: String,
    val progress: Double,
    val reported: Boolean,
)

@Serializable
data class PlaybackQueueState(
    val version: Int = 1,
    val queue: List<PlaybackTrack> = emptyList(),
    val position: Int = -1,
    val context: PlaybackContext? = null,
    val shuffle: Boolean = false,
    val repeat: String = "off",
    val desiredPlaying: Boolean = false,
    val highKeys: List<Long> = emptyList(),
    val elapsed: Double = 0.0,
    val duration: Double = 0.0,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val isLoading: Boolean = false,
    val error: String = "",
    val truncated: Boolean = false,
    val notice: String = "",
    val occurrence: PlaybackOccurrence? = null,
) {
    val current: PlaybackTrack? get() = queue.getOrNull(position)
}

@Serializable
data class PlaybackStatus(
    val outputVersion: Long,
    val stateVersion: Long,
    val playbackSequence: Long,
    val eventId: String,
    val hasReportedPlayback: Boolean,
    val elapsed: Double,
    val duration: Double,
    val isPlaying: Boolean,
    val isBuffering: Boolean,
    val isLoading: Boolean,
    val error: String,
)

@Serializable
enum class PlaybackDeviceKind { DESKTOP, MOBILE, NEUTRAL }

@Serializable
data class PlaybackDevice(
    val deviceId: String, val name: String, val available: Boolean, val canPlay: Boolean,
    val kind: PlaybackDeviceKind = PlaybackDeviceKind.NEUTRAL,
)

@Serializable
data class PlaybackTransfer(
    val sourceDeviceId: String,
    val targetDeviceId: String,
    val sourceConnectionId: String,
    val targetConnectionId: String,
    val phase: String,
)

@Serializable
data class PlaybackSnapshot(
    val sessionId: String,
    val stateVersion: Long,
    val outputVersion: Long,
    val state: PlaybackQueueState,
    val playback: PlaybackStatus,
    val devices: List<PlaybackDevice>,
    val selectedDeviceId: String,
    val selectedConnectionId: String,
    val transfer: PlaybackTransfer?,
    val drainUntilMs: Long,
)

enum class PlaybackConnectionState { DISCONNECTED, CONNECTING, READY, CLOSED }

/** Last identified source for rendering one local visit. Never grants playback or a seek. */
data class LocalMediaDisplay(val recording: MusicRecording?, val duration: Double?, val elapsed: Double?)

data class PlaybackView(
    val connection: PlaybackConnectionState = PlaybackConnectionState.DISCONNECTED,
    val sessionId: String = "",
    val connectionId: String = "",
    val deviceId: String = "",
    val snapshot: PlaybackSnapshot? = null,
    val playback: PlaybackStatus? = null,
    val error: String? = null,
    /** Actual execution authority on this device, online or isolated. */
    val localOutput: Boolean = false,
    /** Independent local playback is available even during admission. */
    val offline: Boolean = false,
    val superseded: Boolean = false,
    /** Increases on each completed handshake, even if READY and loss coalesce for observers. */
    val established: Long = 0,
    val transferPending: Boolean = false,
    /** An existing on-device visit remains private after transport recovery. */
    val isolatedOutput: Boolean = false,
    /** Decoded duration of the exact current local prepared binding, never populated by the v3 wire. */
    val localDecodedDurationSeconds: Double? = null,
    /** Position on the same prepared decoder timeline, before shared catalog clamping. */
    val localDecodedElapsedSeconds: Double? = null,
    val localRecording: MusicRecording? = null,
    val localContentReady: Boolean = false,
    /** Manual mode or a failed connection. Local playback alone also works during startup. */
    val offlineConfirmed: Boolean = false,
    val localDisplay: LocalMediaDisplay? = null,
    /** A local visit is preparing. This grants no decoder or seek authority. */
    val preparingDownload: Boolean = false,
    /** A local execution failed, but its canonical report is not yet queued for this binding. */
    val failureReportPending: Boolean = false,
    /** Last compatible measurement or command position. Never extrapolate it from the display clock. */
    private val sharedPreviousPositionMs: Long? = null,
    /** A projected queue entry may be published before its new visit can receive commands. */
    val speculativeVisit: Boolean = false,
) {
    val current: PlaybackTrack? get() = snapshot?.state?.current

    /** Manual transport targets. Returning the current queue entry means restart, not a duplicate song. */
    fun previousTarget(atStart: Boolean = false): PlaybackTrack? {
        val state = snapshot?.state?.takeIf { it.current != null } ?: return null
        val elapsed = if (atStart) 0.0 else sharedPreviousPositionMs?.seconds() ?: localDecodedElapsedSeconds ?: state.elapsed
        return state.queue[LocalPlaybackQueue.predecessor(state, elapsed)]
    }

    val nextTarget: PlaybackTrack? get() = snapshot?.state?.let { state ->
        LocalPlaybackQueue.successor(state, naturalEnd = false)?.let(state.queue::get)
    }

    val queue: List<PlaybackTrack> get() = snapshot?.state?.queue.orEmpty()
    val desiredPlaying: Boolean get() = snapshot?.state?.desiredPlaying == true
    /** Loading is cancellable, but a detached remote output can only be resumed. */
    val wantsPause: Boolean get() = desiredPlaying && playback?.error.isNullOrEmpty() &&
        (localOutput || snapshot?.let { s -> s.devices.any { it.deviceId == s.selectedDeviceId && it.available && it.canPlay } } == true)
    val devices: List<PlaybackDevice> get() = snapshot?.devices.orEmpty()
    // Never use desiredPlaying, acceptance or an ACK as evidence of sound.
    val isPlaying: Boolean get() = playback?.hasReportedPlayback == true && playback.isPlaying
}
