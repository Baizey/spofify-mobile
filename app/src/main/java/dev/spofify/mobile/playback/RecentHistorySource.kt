package dev.spofify.mobile.playback

import android.util.Log
import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.AuthFailure
import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.auth.SessionRepository
import dev.spofify.mobile.core.personal.AccountPersonalReplica
import dev.spofify.mobile.core.personal.PersonalHistoryEntry
import dev.spofify.mobile.core.personal.RecentHistoryCache
import dev.spofify.mobile.core.personal.RecentHistoryClient
import dev.spofify.mobile.core.personal.RecentHistorySnapshot
import dev.spofify.mobile.core.personal.RecentHistoryUnavailable
import dev.spofify.mobile.core.personal.recentHistoryRows
import java.io.File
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
    root: File, private val identity: AccountIdentity, private val sessions: SessionRepository,
    replica: AccountPersonalReplica, scope: CoroutineScope, io: CoroutineDispatcher,
    private val fetch: suspend (OnlineGrant) -> RecentHistorySnapshot? = RecentHistoryClient(sessions, identity)::read,
) {
    private val cache = RecentHistoryCache(root, identity)
    private class Saved(val snapshot: RecentHistorySnapshot?)
    private val saved = MutableStateFlow<Saved?>(null)
    private val watches = MutableStateFlow(0)
    private val refreshes = MutableStateFlow(0L)
    private val clears = MutableStateFlow(0L)
    private val availability = MutableStateFlow(false to emptySet<String>())
    private data class LegacyStatus(val ready: Boolean, val connected: Boolean, val unavailable: Boolean)
    private data class ReadScope(val grant: OnlineGrant, val clearGeneration: Long)

    private val legacy = replica.snapshots.distinctUntilChanged { a, b ->
        a.recent == b.recent && a.localPlays == b.localPlays && (a.recentAt == null) == (b.recentAt == null)
    }
    val view = combine(saved, legacy,
        replica.view.map { LegacyStatus(it.ready, it.connected, it.personalUnavailable) }.distinctUntilChanged(),
        availability) { full, legacy, status, (online, ids) ->
        RecentHistoryView(recentHistoryRows(full?.snapshot, legacy, status.connected, online, ids),
            full != null && status.ready, status.unavailable)
    }.distinctUntilChanged()

    init {
        scope.launch {
            val restored = Saved(withContext(io) { cache.read() })
            if (!sessions.isCurrent(identity)) return@launch
            // A live clear can arrive while the independent read is in progress.
            if (saved.value == null) saved.value = restored
            var onDisk = restored.snapshot
            saved.filterNotNull().collect { update ->
                if (update.snapshot == onDisk) return@collect
                try {
                    withContext(io) {
                        cache.write(update.snapshot) { replace ->
                            sessions.commitLocalIfCurrent(identity) {
                                if (saved.value === update) {
                                    replace()
                                    onDisk = update.snapshot
                                }
                            }
                        }
                    }
                } catch (_: IOException) { Log.w("SpofifyRecent", "Could not persist history") }
                catch (_: IllegalArgumentException) { Log.w("SpofifyRecent", "History exceeds storage bounds") }
            }
        }
        scope.launch {
            combine(watches, sessions.onlineGrant, saved.map { it != null }.distinctUntilChanged(), clears) { count, grant, loaded, clear ->
                grant?.takeIf { it.identity == identity && count > 0 && loaded }?.let { ReadScope(it, clear) }
            }.distinctUntilChanged().collectLatest { access ->
                if (access == null) return@collectLatest
                var consumed: Long? = null
                while (currentCoroutineContext().isActive) {
                    refreshes.first { it != consumed }
                    delay(COALESCE_MS)
                    consumed = refreshes.value
                    if (watches.value == 0) break
                    // Mode/identity retirement cancels the entire operation, including the bounded retry.
                    sessions.withOnlineGrant(access.grant) {
                        val snapshot = withContext(io) { read(access.grant) } ?: return@withOnlineGrant
                        sessions.publishIfCurrent(access.grant) {
                            if (clears.value == access.clearGeneration && watches.value > 0 && saved.value?.snapshot != snapshot) {
                                saved.value = Saved(snapshot)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun read(grant: OnlineGrant): RecentHistorySnapshot? {
        repeat(2) { attempt ->
            try {
                return fetch(grant)
            } catch (_: IllegalArgumentException) {
                return null // Invalid representation; don't replace the last complete snapshot.
            } catch (failure: IOException) {
                if (failure is ProtocolException || failure is AuthFailure && !failure.transient) return null
                val wait = maxOf(RETRY_MS, (failure as? RecentHistoryUnavailable)?.retryAfterMs ?: 0L)
                if (attempt != 0 || wait > MAX_RETRY_MS) return null
                delay(wait)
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

    fun clear() {
        clears.value++
        saved.value = Saved(null)
    }

    private companion object {
        const val COALESCE_MS = 500L
        const val RETRY_MS = 1_000L
        const val MAX_RETRY_MS = 2_000L
    }
}
