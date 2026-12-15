package dev.spofify.mobile.core.playback

import dev.spofify.mobile.core.cache.MusicRecording
import java.io.Closeable
import kotlinx.coroutines.flow.Flow

/** Only the cursor is offered. The shared queue remains on the server. */
class PlaybackReturn internal constructor(internal val basis: AccountBasis, internal val cursor: AccountCursor)

/** Admission (including the credential-private hello) belongs to the transport. */
fun interface PlaybackTransport {
    suspend fun connect(name: String, deviceId: String, offer: PlaybackReturn?): PlaybackConnection
    suspend fun connect(name: String, deviceId: String) = connect(name, deviceId, null)
}

/** messages completes or fails immediately on socket/auth loss. Never replay frames. */
interface PlaybackConnection : Closeable {
    val messages: Flow<String>
    val isOpen: Boolean
    /** True only when the server retired this exact binding in favor of the same device. */
    val superseded: Boolean get() = false
    fun send(text: String): Boolean
    /** Flush a final exact-output relinquish before normal close. Never wait for a receipt. */
    fun finish() = close()
}

/** Every callback and sampled fact must identify the native operation it observes. */
data class AudioBinding(
    val instructionId: String,
    val outputVersion: Long,
    val eventId: String,
    val trackId: String?,
)

data class AudioFacts(
    val binding: AudioBinding? = null,
    val elapsed: Double = 0.0,
    val duration: Double = 0.0,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val isLoading: Boolean = false,
    val error: String = "",
    val ended: Boolean = false,
    /** The executor has already revoked pending starts and synchronously paused this binding. */
    val stoppedByRefusal: Boolean = false,
    /** Exact store pin opened by the installed period; never from catalog metadata. */
    val localRecording: MusicRecording? = null,
)

/** ended=true is emitted only for an actual native media-ended callback, not a timer. */
data class AudioObservation(
    val binding: AudioBinding,
    val facts: AudioFacts,
    val seekCompleted: Boolean = false,
)

enum class AudioResult { OK, BLOCKED, MEDIA, REJECTED }

interface AudioExecutor {
    val observations: Flow<AudioObservation>
    suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double): AudioResult
    /** Check isAuthorized before play AND after every suspended preparation step. */
    suspend fun execute(
        binding: AudioBinding,
        track: PlaybackTrack?,
        elapsed: Double,
        desiredPlaying: Boolean,
        isAuthorized: () -> Boolean,
    ): AudioResult
    /** Speculative local start: never open a network source, even if the cached file disappears. */
    val supportsLocalStart: Boolean get() = false
    suspend fun executeLocal(binding: AudioBinding, track: PlaybackTrack, isAuthorized: () -> Boolean,
        onlineCacheAllowed: () -> Boolean): AudioResult = AudioResult.REJECTED

    /** Update display metadata for the same prepared source without seeking or preparing. */
    fun updateMetadata(binding: AudioBinding, track: PlaybackTrack) {}

    /** Synchronously cancel pending starts and stop sound; preserve prepared media. */
    fun pause()
    fun facts(): AudioFacts

    /** Optional native preview. Resolve the live natural successor on the player looper, never by track ID. */
    fun armCrossfade(binding: AudioBinding, successor: () -> PlaybackTrack?) {}

    /** Revoke a preview of a removed/reordered occurrence before returning from a queue mutation. */
    fun recheckCrossfade() {}

    /** Called synchronously only after the outgoing native EOF and controller traversal decision.
     * A successful promotion replaces the outgoing authority with the new binding. */
    fun promoteCrossfade(from: AudioBinding, next: AudioBinding, track: PlaybackTrack, authorized: () -> Boolean): Boolean = false
}

interface PlaybackClock {
    fun monotonicMs(): Long
    fun wallTimeMs(): Long
}

object SystemPlaybackClock : PlaybackClock {
    override fun monotonicMs(): Long = System.nanoTime() / 1_000_000
    override fun wallTimeMs(): Long = System.currentTimeMillis()
}
