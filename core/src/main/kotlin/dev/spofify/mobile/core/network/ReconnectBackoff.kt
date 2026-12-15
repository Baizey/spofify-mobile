package dev.spofify.mobile.core.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** One loop owns the counter. Hints wake its wait, never start another attempt. */
class ReconnectBackoff {
    private val networkRestored = Channel<Unit>(Channel.CONFLATED)
    private val foregroundLock = Any()
    private var foregroundWait: CompletableDeferred<Unit>? = null
    private var foregroundUsed = false
    private var next = 0

    fun networkImproved() { networkRestored.trySend(Unit) }

    /** Not buffered. A foreground return during an attempt cannot wake the next wait. */
    fun foregroundReturned() {
        val wait = synchronized(foregroundLock) {
            if (foregroundUsed) return
            val active = foregroundWait ?: return
            foregroundUsed = true
            active
        }
        wait.complete(Unit)
    }

    fun reset() {
        next = 0
        networkRestored.tryReceive()
        synchronized(foregroundLock) { foregroundUsed = false }
    }

    /** Returns true only for a positive connectivity change, which resets the retry cadence. */
    suspend fun waitAfterFailure(minimumMs: Long = 0): Boolean {
        val shift = (next - (FAST_RETRIES - 1)).coerceAtLeast(0)
        val delayMillis = 2_000L shl shift
        // Hints may shorten local backoff, never the server's Retry-After.
        delay(minimumMs)
        val foreground = CompletableDeferred<Unit>()
        synchronized(foregroundLock) { foregroundWait = foreground }
        val improved = try {
            withTimeoutOrNull(delayMillis - minimumMs) {
                select {
                    networkRestored.onReceive { true }
                    foreground.onAwait { false }
                }
            }
        } finally {
            synchronized(foregroundLock) { foregroundWait = null }
        }
        if (improved == true || networkRestored.tryReceive().isSuccess) {
            reset()
            return true
        }
        next = (next + 1).coerceAtMost(FAST_RETRIES - 1 + MAX_SHIFT)
        // After skipping a wait, require a full scheduled wait before another foreground wake.
        if (improved == null) synchronized(foregroundLock) { foregroundUsed = false }
        return false
    }

    companion object {
        const val FAST_RETRIES = 4
        private const val MAX_SHIFT = 6
    }
}
