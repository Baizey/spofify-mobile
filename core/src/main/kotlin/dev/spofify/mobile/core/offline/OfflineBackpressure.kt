package dev.spofify.mobile.core.offline

import kotlinx.coroutines.delay

internal fun isRetryableOfflineRejection(status: Int, retryAfterMs: Long?): Boolean = when (status) {
    429 -> true // MEDIA_BUSY and EVALUATION_BUSY
    408, 502, 503, 504 -> retryAfterMs != null
    else -> false
}

/** Retry exactly the rejected read, not a whole playlist or a partially read stream. */
internal suspend fun <T> retryOfflineBackpressure(read: suspend () -> T): T {
    repeat(2) { attempt ->
        try {
            return read()
        } catch (e: OfflineException) {
            if (!e.versionedAudioTimeout && !isRetryableOfflineRejection(e.status, e.retryAfterMs)) throw e
            val waitMs = maxOf(2_000L shl attempt, e.retryAfterMs ?: 0L)
            if (waitMs > MAX_WAIT_MS) throw e // Stop rather than shorten the server's cooldown.
            delay(waitMs)
        }
    }
    return read()
}

private const val MAX_WAIT_MS = 300_000L
