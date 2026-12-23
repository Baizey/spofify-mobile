package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.auth.SessionRepository
import dev.spofify.mobile.core.personal.AccountPersonalReplica
import dev.spofify.mobile.core.personal.PersonalHistoryEntry
import dev.spofify.mobile.core.personal.PersonalReadRecovery
import dev.spofify.mobile.core.personal.PersonalSyncIssue
import dev.spofify.mobile.core.personal.RecentHistoryClient
import dev.spofify.mobile.core.personal.RecentHistorySnapshot
import dev.spofify.mobile.core.personal.recentHistoryRows
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal data class RecentHistoryView(
    val items: List<PersonalHistoryEntry>? = null,
    val ready: Boolean = false,
    val syncIssue: PersonalSyncIssue? = null,
    val updateFailed: Boolean = false,
)

/** Account looper owns signals and publication; HTTP owns no socket or mutation authority. */
internal class RecentHistorySource(
    private val identity: AccountIdentity, private val sessions: SessionRepository,
    replica: AccountPersonalReplica, scope: CoroutineScope, io: CoroutineDispatcher,
    monotonicMs: () -> Long, pending: StateFlow<List<PersonalHistoryEntry>>,
    private val observed: (List<PersonalHistoryEntry>) -> Unit,
    private val fetch: suspend (OnlineGrant) -> RecentHistorySnapshot? = RecentHistoryClient(sessions, identity)::read,
) {
    private val watches = MutableStateFlow(0)
    private val refreshes = MutableStateFlow(0L)
    private val availability = MutableStateFlow(false to emptySet<String>())
    private data class LegacyStatus(val ready: Boolean, val connected: Boolean, val issue: PersonalSyncIssue?)
    private data class ReadScope(val grant: OnlineGrant, val clearGeneration: Long, val refresh: Long)
    private val recovery = PersonalReadRecovery(monotonicMs)
    private data class Failure(val grant: OnlineGrant, val temporary: Boolean)
    private val failed = MutableStateFlow<Failure?>(null)

    private val recent = replica.snapshots.distinctUntilChanged { a, b ->
        a.recent == b.recent && a.localPlays == b.localPlays && a.recentV1 == b.recentV1 &&
            a.historyReset == b.historyReset && (a.recentAt == null) == (b.recentAt == null)
    }
    // Do not write an outbox overlay to the browse cache: it could outlive an ACK after restart.
    private val rows = combine(recent, pending) { data, plays -> data.copy(localPlays = plays + data.localPlays) }
    val view = combine(rows,
        replica.view.map { LegacyStatus(it.ready, it.connected, it.syncIssue) }.distinctUntilChanged(),
        availability, failed, sessions.onlineGrant) { data, status, (online, ids), failure, grant ->
        val items = if (status.ready) recentHistoryRows(data.recentV1, data, online, ids,
            legacyCurrent = status.connected && online) else null
        RecentHistoryView(items, status.ready, status.issue, failure != null && failure.grant === grant)
    }.distinctUntilChanged()

    init {
        scope.launch {
            val ready = replica.view.map { it.ready }.distinctUntilChanged()
            val clears = replica.snapshots.map { it.historyReset }.distinctUntilChanged()
            combine(watches, sessions.onlineGrant, ready, clears, refreshes) { count, grant, loaded, clear, refresh ->
                grant?.takeIf { it.identity == identity && count > 0 && loaded }?.let { ReadScope(it, clear, refresh) }
            }.distinctUntilChanged().collectLatest { access ->
                if (access == null) return@collectLatest
                val last = failed.value
                if (last?.grant === access.grant && !last.temporary) return@collectLatest
                // New events, retiring the grant and closing the last view cancel the whole read.
                delay(COALESCE_MS)
                sessions.withOnlineGrant(access.grant) {
                    val read = recovery.readHistory(access.grant) {
                        withContext(io) { fetch(access.grant) }
                    }
                    currentCoroutineContext().ensureActive()
                    sessions.publishIfCurrent(access.grant) {
                        if (refreshes.value == access.refresh && replica.snapshots.value.historyReset == access.clearGeneration &&
                            watches.value > 0) {
                            failed.value = if (read.value == null) Failure(access.grant, read.temporaryFailure) else null
                            read.value?.let { snapshot ->
                                observed(snapshot.items)
                                replica.receiveRecentHistory(snapshot)
                            }
                        }
                    }
                }
            }
        }
    }

    fun watch(): AutoCloseable {
        if (watches.value == 0) {
            failed.value = null
            refreshes.value++ // A close and immediate reopen can coalesce in the watch count.
        }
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
