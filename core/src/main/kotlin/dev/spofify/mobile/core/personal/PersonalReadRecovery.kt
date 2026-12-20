package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.AuthFailure
import dev.spofify.mobile.core.auth.OnlineGrant
import java.io.IOException
import java.net.ProtocolException
import java.nio.charset.CharacterCodingException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val retryDelays = listOf(2_000L, 4_000L, 8_000L)
fun personalRetryDelayMs(retries: Int): Long? = retryDelays.getOrNull(retries)

/** Only transient reads may be rearmed by a later account refresh. */
fun Throwable.isTransientPersonalRead(): Boolean = when (this) {
    is HistoryCalendarHttpFailure -> temporary
    is RulePlaylistFailure -> temporary
    is AuthFailure -> transient
    is ProtocolException, is CharacterCodingException, is SSLHandshakeException, is SSLPeerUnverifiedException -> false
    else -> this is IOException
}

/** One per read endpoint. Each read has a fresh budget, but even the last failure can impose
 * a Retry-After on another view or draft. The grant owns cancellation. Never used for writes. */
class PersonalReadRecovery(private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private data class Cooldown(val grant: OnlineGrant, val untilMs: Long)
    private var cooldown: Cooldown? = null
    private val calls = Mutex()

    suspend fun <T> read(grant: OnlineGrant, fetch: suspend () -> T): T {
        for (attempt in 0..retryDelays.size) {
            if (attempt > 0) delay(retryDelays[attempt - 1])
            // Serialize admission and recording Retry-After, not the backoff between attempts.
            calls.withLock {
                currentCoroutineContext().ensureActive()
                cooldown?.takeIf { it.grant === grant }?.let {
                    val remaining = it.untilMs - monotonicMs()
                    // Respect long cooldowns without leaving the screen loading indefinitely.
                    if (remaining > MAX_INLINE_WAIT_MS) throw IOException("Personal read deferred")
                    delay(remaining)
                }
                try {
                    return fetch()
                } catch (failure: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (!failure.isTransientPersonalRead()) throw failure
                    val wait = when (failure) {
                        is AuthFailure -> failure.retryAfterMs
                        is HistoryCalendarHttpFailure -> failure.retryAfterMs
                        is RecentHistoryUnavailable -> failure.retryAfterMs
                        is PlaylistArtworkUnavailable -> failure.retryAfterMs
                        is RulePlaylistFailure -> failure.retryAfterMs
                        else -> null
                    } ?: 0L
                    if (wait > 0) {
                        val now = monotonicMs()
                        if (wait == Long.MAX_VALUE || now > Long.MAX_VALUE - wait) throw failure
                        cooldown = Cooldown(grant, now + wait)
                    }
                    if (attempt == retryDelays.size || wait > MAX_INLINE_WAIT_MS) throw failure
                }
            }
        }
        error("Unreachable")
    }

    private companion object {
        const val MAX_INLINE_WAIT_MS = 60_000L
    }
}
