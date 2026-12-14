package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.AuthFailure
import dev.spofify.mobile.core.auth.OnlineGrant
import java.io.IOException
import java.net.ProtocolException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

fun nextRecoveryDelayMs(previous: Long): Long =
    if (previous == 0L) 2_000L else minOf(previous * 2, 60_000L)

/** One per read endpoint. The caller owns cancellation. Keep Retry-After across view or draft
 * changes, but never let a retired account delay the next one. No mutations use this path. */
class PersonalReadRecovery(private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private data class Cooldown(val grant: OnlineGrant, val untilMs: Long)
    @Volatile private var cooldown: Cooldown? = null

    suspend fun <T> read(grant: OnlineGrant, fetch: suspend () -> T): T {
        var backoff = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val until = cooldown?.takeIf { it.grant === grant }?.untilMs
            val remaining = if (until == null) 0L else until - monotonicMs()
            delay(maxOf(backoff, remaining))
            try {
                return fetch()
            } catch (failure: IOException) {
                val wait = when (failure) {
                    is HistoryCalendarHttpFailure -> if (failure.temporary) failure.retryAfterMs else throw failure
                    is RecentHistoryUnavailable -> failure.retryAfterMs
                    is RulePlaylistFailure -> if (failure.temporary) failure.retryAfterMs else throw failure
                    is AuthFailure -> if (failure.transient) null else throw failure
                    is ProtocolException -> throw failure
                    else -> null
                } ?: 0L
                if (wait > 0) {
                    val now = monotonicMs()
                    if (wait == Long.MAX_VALUE || now > Long.MAX_VALUE - wait) throw failure
                    cooldown = Cooldown(grant, now + wait)
                }
                backoff = nextRecoveryDelayMs(backoff)
            }
        }
    }
}
