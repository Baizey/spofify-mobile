package dev.spofify.mobile.playback

import androidx.media3.common.Player
import dev.spofify.mobile.core.playback.AudioBinding
import dev.spofify.mobile.core.playback.AudioResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select

/** One pending native setup; a later generation must never complete its predecessor. */
internal class NativePreparation(
    val generation: Long,
    val binding: AudioBinding,
    val trackId: String,
    val positionMs: Long,
    val playRequested: Boolean,
    val result: CompletableDeferred<AudioResult> = CompletableDeferred(),
) {
    fun matches(currentGeneration: Long, currentBinding: AudioBinding?, currentTrackId: String?): Boolean =
        generation == currentGeneration && binding == currentBinding && trackId == currentTrackId

    fun outcome(state: Int, hasError: Boolean, durationMs: Long): AudioResult? = when {
        hasError -> AudioResult.MEDIA
        state == Player.STATE_READY -> AudioResult.OK
        state == Player.STATE_ENDED -> {
            // A stopped EOF reload need not visit READY. Allow only a known EOF;
            // the 2 ms margin covers seconds-to-milliseconds floor/float rounding.
            if (durationMs > 0 && positionMs >= durationMs - 2) AudioResult.OK else AudioResult.MEDIA
        }
        else -> null
    }

    private val terminal = CompletableDeferred<AudioResult>()

    fun observe(state: Int, hasError: Boolean, durationMs: Long): AudioResult? = outcome(state, hasError, durationMs)?.also {
        // READY is not terminal. Media may reach EOF while a service bind is still in flight.
        if (hasError || state == Player.STATE_ENDED) terminal.complete(it)
        result.complete(it)
    }

    suspend fun awaitWithAdmission(awaitPrepared: suspend () -> AudioResult, admit: suspend () -> AudioResult): AudioResult =
        coroutineScope {
            if (!playRequested) return@coroutineScope awaitPrepared()
            if (terminal.isCompleted) return@coroutineScope terminal.await()
            // Request foreground before READY. A real terminal state wins over a delayed bind;
            // cancel and join its exact admission so it cannot promote after this load finishes.
            val admission = async(start = CoroutineStart.UNDISPATCHED) { admit() }
            try {
                val admitted = select {
                    terminal.onAwait { it }
                    admission.onAwait { it }
                }
                if (terminal.isCompleted) terminal.await()
                else if (admitted == AudioResult.OK) awaitPrepared() else admitted
            } finally {
                admission.cancel()
            }
        }

    fun reportsNativeEnd(state: Int, hasError: Boolean, durationMs: Long): Boolean =
        playRequested && state == Player.STATE_ENDED && outcome(state, hasError, durationMs) == AudioResult.OK
}
