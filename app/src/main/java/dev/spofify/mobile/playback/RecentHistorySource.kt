package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.AuthFailure
import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.auth.SessionRepository
import dev.spofify.mobile.core.personal.AccountPersonalReplica
import dev.spofify.mobile.core.personal.PersonalHistoryEntry
import dev.spofify.mobile.core.personal.RecentHistoryClient
import dev.spofify.mobile.core.personal.RecentHistorySnapshot
import dev.spofify.mobile.core.personal.RecentHistoryUnavailable
import dev.spofify.mobile.core.personal.recentHistoryRows
import java.io.IOException
import java.net.ProtocolException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal data class RecentHistoryView(
    val items: List<PersonalHistoryEntry>? = null,
    val ready: Boolean = false,
    val personalUnavailable: Boolean = false,
)

/** Account looper owns signals and publication; HTTP owns no socket or mutation authority. */
internal class RecentHistorySource(
    private val identity: AccountIdentity, private val sessions: SessionRepository,
    replica: AccountPersonalReplica, scope: CoroutineScope, io: CoroutineDispatcher,
    private val monotonicMs: () -> Long,
    private val fetch: suspend (OnlineGrant) -> RecentHistorySnapshot? = RecentHistoryClient(sessions, identity)::read,
) {
    private val watches = MutableStateFlow(0)
    private val refreshes = MutableStateFlow(0L)
    private val availability = MutableStateFlow(false to emptySet<String>())
    private data class LegacyStatus(val ready: Boolean, val connected: Boolean, val unavailable: Boolean)
    private data class ReadScope(val grant: OnlineGrant, val clearGeneration: Long)
    private data class Cooldown(val grant: OnlineGrant, val untilMs: Long)
    private var cooldown: Cooldown? = null

    private val recent = replica.snapshots.distinctUntilChanged { a, b ->
        a.recent == b.recent && a.localPlays == b.localPlays && a.recentV1 == b.recentV1 &&
            a.historyReset == b.historyReset && (a.recentAt == null) == (b.recentAt == null)
    }
    val view = combine(recent,
        replica.view.map { LegacyStatus(it.ready, it.connected, it.personalUnavailable) }.distinctUntilChanged(),
        availability) { data, status, (online, ids) ->
        val items = if (status.ready) recentHistoryRows(data.recentV1, data, online, ids,
            legacyCurrent = status.connected && online) else null
        RecentHistoryView(items, status.ready, status.unavailable)
    }.distinctUntilChanged()

    init {
        scope.launch {
            val ready = replica.view.map { it.ready }.distinctUntilChanged()
            val clears = replica.snapshots.map { it.historyReset }.distinctUntilChanged()
            combine(watches, sessions.onlineGrant, ready, clears) { count, grant, loaded, clear ->
                grant?.takeIf { it.identity == identity && count > 0 && loaded }?.let { ReadScope(it, clear) }
            }.distinctUntilChanged().collectLatest { access ->
                if (access == null) return@collectLatest
                var consumed: Long? = null
                while (currentCoroutineContext().isActive) {
                    refreshes.first { it != consumed }
                    delay(COALESCE_MS)
                    val generation = refreshes.value
                    consumed = generation
                    if (watches.value == 0) break
                    // Dropping the last watch or retiring the grant cancels the read and its backoff.
                    sessions.withOnlineGrant(access.grant) {
                        val snapshot = withContext(io) { read(access.grant, generation) } ?: return@withOnlineGrant
                        sessions.publishIfCurrent(access.grant) {
                            if (refreshes.value == generation && replica.snapshots.value.historyReset == access.clearGeneration &&
                                watches.value > 0) {
                                replica.receiveRecentHistory(snapshot)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun read(grant: OnlineGrant, generation: Long): RecentHistorySnapshot? {
        // Reopening Recent or clearing history cancels the previous read, not its Retry-After.
        cooldown?.takeIf { it.grant === grant }?.let { delay(it.untilMs - monotonicMs()) }
        cooldown = null
        var backoff = 0L
        while (refreshes.value == generation) {
            currentCoroutineContext().ensureActive()
            try {
                return fetch(grant)
            } catch (_: IllegalArgumentException) {
                return null // Invalid representation; don't replace the last complete snapshot.
            } catch (failure: IOException) {
                if (failure is ProtocolException || failure is AuthFailure && !failure.transient) return null
                val wait = (failure as? RecentHistoryUnavailable)?.retryAfterMs ?: 0L
                val now = monotonicMs()
                if (wait >= Long.MAX_VALUE - now) return null // Unusable Retry-After forbids automatic replay.
                if (wait > 0) cooldown = Cooldown(grant, now + wait)
                backoff = nextRecoveryDelayMs(backoff)
                withTimeoutOrNull(maxOf(wait, backoff)) {
                    refreshes.first { it != generation }
                }
            }
        }
        return null
    }

    fun watch(): AutoCloseable {
        watches.value++
        var closed = false
        return AutoCloseable {
            if (!closed) {
                closed = true
                watches.value--
            }
        }
    }

    fun availability(online: Boolean, ids: Set<String>) { availability.value = online to ids }

    fun historyChanged() { refreshes.value++ }

    private companion object {
        const val COALESCE_MS = 500L
    }
}
