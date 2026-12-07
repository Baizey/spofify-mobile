package dev.spofify.mobile.playback

import dev.spofify.mobile.core.network.ReconnectBackoff
import dev.spofify.mobile.core.playback.PlaybackConnectionState
import dev.spofify.mobile.core.playback.PlaybackView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** One grant-owned loop. Hints wake only the backoff, not an active handshake or socket. */
internal class PlaybackReconnect(
    private val scope: CoroutineScope,
    private val views: StateFlow<PlaybackView>,
    private val allowed: () -> Boolean,
    private val connectFresh: () -> Job,
    private val checkReachability: suspend (stillCurrent: () -> Boolean) -> Unit,
) {
    private var batch: Job? = null
    private var backoff: ReconnectBackoff? = null
    private var epoch = 0L
    private var closed = false

    fun start() {
        if (closed || !allowed() || batch != null) return
        val retry = ReconnectBackoff().also { backoff = it }
        val currentEpoch = epoch
        fun current() = !closed && epoch == currentEpoch && allowed()
        batch = scope.launch {
            var failures = 0
            while (current()) {
                val state = views.value
                if (state.connection == PlaybackConnectionState.CLOSED || state.superseded) return@launch
                if (state.connection == PlaybackConnectionState.READY) {
                    failures = 0
                    retry.reset()
                    views.first { it.connection != PlaybackConnectionState.READY || it.superseded }
                    continue
                }
                try {
                    val attempt = connectFresh()
                    try { attempt.join() } catch (cancelled: CancellationException) {
                        attempt.cancel()
                        throw cancelled
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) { /* Synchronous admission refusal is also one failed attempt. */ }
                val latest = views.value
                if (!current() || latest.superseded || latest.connection == PlaybackConnectionState.CLOSED) return@launch
                if (latest.established != state.established) {
                    failures = 0 // Successful READY may have coalesced with immediate loss.
                    retry.reset()
                    continue
                }
                if (failures < ReconnectBackoff.FAST_RETRIES && ++failures == ReconnectBackoff.FAST_RETRIES) {
                    checkReachability { current() && !views.value.superseded }
                }
                if (retry.waitAfterFailure()) failures = 0
            }
        }
    }

    fun networkImproved() { waitingBackoff()?.networkImproved() }

    fun foregroundReturned() { waitingBackoff()?.foregroundReturned() }

    private fun waitingBackoff(): ReconnectBackoff? {
        val view = views.value
        return backoff?.takeIf { !closed && allowed() && !view.superseded &&
            view.connection != PlaybackConnectionState.CLOSED && view.connection != PlaybackConnectionState.READY }
    }

    fun stop() {
        epoch++
        batch?.cancel()
        batch = null
        backoff = null
    }

    fun close() { closed = true; stop() }
}
