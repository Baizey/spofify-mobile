package dev.spofify.mobile.core.network

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/** One loop owns the counter. Connectivity changes only wake its wait, never start another attempt. */
class ReconnectBackoff {
    private val networkRestored = Channel<Unit>(Channel.CONFLATED)
    private var next = 0

    fun networkImproved() { networkRestored.trySend(Unit) }

    fun reset() {
        next = 0
        networkRestored.tryReceive()
    }

    /** Returns true when woken by a positive connectivity change rather than the timer. */
    suspend fun waitAfterFailure(): Boolean {
        val shift = (next - (FAST_RETRIES - 1)).coerceAtLeast(0)
        val delayMillis = 2_000L shl shift
        val improved = withTimeoutOrNull(delayMillis) { networkRestored.receive() } != null
        if (improved) reset()
        else next = (next + 1).coerceAtMost(FAST_RETRIES - 1 + MAX_SHIFT)
        return improved
    }

    companion object {
        const val FAST_RETRIES = 4
        private const val MAX_SHIFT = 6
    }
}
