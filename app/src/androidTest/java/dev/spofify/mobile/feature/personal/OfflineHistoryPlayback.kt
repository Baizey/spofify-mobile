package dev.spofify.mobile.feature.personal

import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.playback.AppPlayback
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow

/** Hosted render fixtures exercise the production local controller without a socket or device audio. */
internal class OfflineHistoryPlayback(
    available: Set<String>,
    playlistEntries: List<PlaybackTrackReference> = emptyList(),
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val resolved = mutableListOf<Pair<PlaybackTrackReference, PlaybackContext?>>()
    private val channel = AccountChannel(PlaybackTransport { _, _, _ -> error("Work Offline must not open a socket") },
        object : AudioExecutor {
            private var current = AudioFacts()
            override val observations = emptyFlow<AudioObservation>()
            override fun facts() = current
            override fun pause() { current = current.copy(isPlaying = false) }
            override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double): AudioResult =
                error("Use guarded execute")
            override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double,
                desiredPlaying: Boolean, isAuthorized: () -> Boolean): AudioResult {
                check(isAuthorized())
                current = AudioFacts(binding, elapsed, isPlaying = desiredPlaying)
                return AudioResult.OK
            }
        }, scope, library = object : LocalPlaybackLibrary {
            override fun resolve(track: PlaybackTrackReference?, context: PlaybackContext?): LocalPlaybackRows? {
                val requested = track ?: playlistEntries.firstOrNull()?.takeIf { context?.kind == "playlist" } ?: return null
                if (requested.id !in available) return null
                val entries = if (context?.kind == "playlist") playlistEntries else listOf(requested)
                val selected = entries.indexOf(requested).takeIf { it >= 0 } ?: return null
                resolved += requested to context
                return LocalPlaybackRows(entries.map { entry ->
                    PlaybackTrack(entry.id, entry.id, emptyList(), "", "", 60.0, 0, 0, "", entryId = entry.entryId)
                }, selected)
            }
            override suspend fun hasAudio(track: PlaybackTrack, isAuthorized: () -> Boolean) =
                isAuthorized() && track.id in available
        }).also { it.setOffline(true) }
    val playback = AppPlayback(channel) { true }
    fun order() = channel.state.value.queue.map { it.id }

    override fun close() {
        channel.close()
        scope.cancel()
    }
}
