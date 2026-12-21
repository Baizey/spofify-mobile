package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.AuthFailure
import dev.spofify.mobile.core.cache.InsufficientMusicSpace
import dev.spofify.mobile.core.offline.OfflineException
import dev.spofify.mobile.core.offline.OfflineFailure
import java.io.IOException
import java.nio.file.AccessDeniedException
import javax.net.ssl.SSLException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/** Account-local deadlines, not jobs or grants. A new process must still observe a server cooldown. */
@Serializable
internal data class PlaylistRetry(val at: Long, val notBefore: Long, val nextDelay: Long) {
    val stopped get() = at == Long.MAX_VALUE

    companion object {
        private const val FIRST_DELAY = 30_000L
        private const val MAX_DELAY = 15 * 60_000L
        val Stopped = PlaylistRetry(Long.MAX_VALUE, Long.MAX_VALUE, 0)

        fun after(error: Exception, previous: PlaylistRetry?, now: Long): PlaylistRetry {
            if (!error.recoverablePlaylistFailure()) return Stopped
            val delay = previous?.nextDelay?.coerceIn(FIRST_DELAY, MAX_DELAY) ?: FIRST_DELAY
            val floor = error.cooldownMs()
            if (floor >= Long.MAX_VALUE - now) return Stopped
            val notBefore = if (floor > 0) now + floor else 0L
            return PlaylistRetry(maxOf(now + delay, notBefore), notBefore, minOf(MAX_DELAY, delay * 2))
        }
    }
}

private fun Exception.cooldownMs(): Long = when (this) {
    is OfflineException -> retryAfterMs ?: 0L
    is AuthFailure -> retryAfterMs
    else -> 0L
}

internal fun Exception.recoverablePlaylistFailure(): Boolean = when (this) {
    is OfflineException -> when (failure) {
        OfflineFailure.UNAVAILABLE -> status in setOf(0, 408, 421, 429, 500, 502, 503, 504)
        OfflineFailure.BUSY, OfflineFailure.TIMEOUT, OfflineFailure.SOURCE_UNAVAILABLE, OfflineFailure.STALE_MANIFEST,
        OfflineFailure.CONFLICT_REPREPARE, OfflineFailure.MEDIA_CHANGED, OfflineFailure.INVALID_CURSOR -> true
        else -> false
    }
    is AuthFailure -> kind == AuthFailure.Kind.UNAVAILABLE && transient
    is InsufficientMusicSpace, is SSLException, is AccessDeniedException -> false
    is IOException -> true
    else -> false
}

internal fun Exception.deferPlaylistFailure() = cooldownMs() > 0 ||
    this is OfflineException && (isBackpressure || failure == OfflineFailure.SOURCE_UNAVAILABLE)

/** A scheduling hint only. The worker always checks the current account, grant, link and pin. */
internal sealed interface PlaylistWork {
    data object Idle : PlaylistWork
    data class Needed(val at: Long, val unmetered: Boolean, val eligible: Boolean) : PlaylistWork
}

/** Do not hold a JobService over a cooldown or over session validation with no end in sight.
 * null is startup; Android owns rescheduling if the network or grant is not ready. */
internal suspend fun StateFlow<PlaylistWork?>.awaitPlaylistJobEnd(now: () -> Long): Boolean {
    fun PlaylistWork?.running() = this is PlaylistWork.Needed && eligible && at <= now()
    val admitted = withTimeoutOrNull(30_000) {
        first { it == PlaylistWork.Idle || it is PlaylistWork.Needed && (it.eligible || it.at > now()) }
    } ?: return true
    // Lease expiry releases background execution only; an activity can keep the worker alive.
    val end = if (admitted.running()) withTimeoutOrNull(10 * 60_000L) { first { !it.running() } } else admitted
    return end == null || end is PlaylistWork.Needed && end.at <= now()
}
