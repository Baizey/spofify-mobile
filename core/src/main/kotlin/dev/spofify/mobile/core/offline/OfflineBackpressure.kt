package dev.spofify.mobile.core.offline

import dev.spofify.mobile.core.auth.AuthFailure
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay

/** Both offline metadata and versioned audio can carry a server-imposed minimum delay. */
fun Exception.offlineCooldownMs(): Long = when (this) {
    is OfflineException -> retryAfterMs ?: 0L
    is AuthFailure -> retryAfterMs
    else -> 0L
}

/** A playlist can durably defer a server cooldown and release Android's job and storage permits. */
internal class PlaylistRefresh : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PlaylistRefresh>
}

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
            if ((e.retryAfterMs ?: 0L) > 0 && currentCoroutineContext()[PlaylistRefresh] != null) throw e
            val waitMs = maxOf(2_000L shl attempt, e.retryAfterMs ?: 0L)
            if (waitMs > MAX_WAIT_MS) throw e // Stop rather than shorten the server's cooldown.
            delay(waitMs)
        }
    }
    return read()
}

private const val MAX_WAIT_MS = 300_000L
