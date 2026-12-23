package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.auth.SessionRepository
import dev.spofify.mobile.core.offline.*
import dev.spofify.mobile.core.personal.PersonalHistoryEntry
import dev.spofify.mobile.core.personal.PlayReceiptStore
import dev.spofify.mobile.core.personal.RecentKey
import dev.spofify.mobile.core.personal.personalRetryDelayMs
import dev.spofify.mobile.core.playback.QualifiedPlay
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Account looper owns the queue. Recording is local work; only draining belongs to the online grant.
 * Neither the socket's 40 occurrences nor a successful Recent read is an outbox acknowledgement. */
internal class PlayReceiptSync(
    root: File, private val identity: AccountIdentity, private val sessions: SessionRepository,
    scope: CoroutineScope, private val io: CoroutineDispatcher, private val monotonicMs: () -> Long,
    connected: Flow<Boolean>, private val submit: suspend (OfflinePlayReceipt, OnlineGrant) -> OfflineReceiptAck,
    private val historyChanged: () -> Unit,
) {
    private val store = PlayReceiptStore(root, identity)
    private val staged = linkedMapOf<String, QualifiedPlay>()
    private val persist = MutableStateFlow(0L)
    private val pending = linkedMapOf<String, OfflinePlayReceipt>()
    private val deferred = mutableSetOf<String>()
    private var beforeRestore: MutableSet<RecentKey>? = mutableSetOf()
    private val seen = mutableSetOf<String>()
    // A confirmed live qualification can be cleared before the decoder loses its socket.
    // Keep that observation through the clear, without collecting the entire account history.
    private val recentShared = linkedSetOf<String>()
    private val markSeen = mutableSetOf<String>()
    private val visible = MutableStateFlow<List<PersonalHistoryEntry>>(emptyList())
    val overlay = visible.asStateFlow()
    private val wake = MutableStateFlow(0L)
    private var retryAt = 0L

    init {
        scope.launch {
            restore()
            launch { persist.collect { saveStaged() } }
            combine(sessions.onlineGrant, connected) { grant, online -> grant?.takeIf { online && it.identity == identity } }
                .collectLatest { grant ->
                    if (grant == null) return@collectLatest
                    sessions.withOnlineGrant(grant) {
                        deferred.clear()
                        persist.value++
                        // A new grant/link always consumes the current signal, even without an open History view.
                        wake.collect { drain(grant) }
                    }
                }
        }
    }

    fun record(play: QualifiedPlay) {
        val id = play.receipt.eventId
        if (!sessions.isCurrent(identity) || id in pending || id in staged) return
        staged[id] = play
        if (id in recentShared && play.receipt.origin == "online") observe(RecentKey(id))
        else show(listOf(play.entry) + visible.value)
        persist.value++
    }

    fun observed(rows: List<PersonalHistoryEntry>) {
        for (row in rows) {
            val key = RecentKey(row.id, row.origin.orEmpty())
            if (key.origin.ifEmpty { "online" } == "online" && key.id.startsWith("v3:")) {
                recentShared.add(key.id)
                if (recentShared.size > 200) recentShared.remove(recentShared.first())
            }
            beforeRestore?.add(key)
            observe(key)
        }
    }

    private fun observe(key: RecentKey) {
        val receipt = pending[key.id] ?: staged[key.id]?.receipt ?: return
        // The online namespace is omitted on history rows. A matching track alone proves nothing.
        if (key.origin.ifEmpty { "online" } != receipt.origin || !seen.add(key.id)) return
        visible.value = visible.value.filterNot { it.id == key.id }
        markSeen += key.id
        persist.value++
    }

    fun reconnect() {
        deferred.clear()
        persist.value++
        wake.value++
    }

    private suspend fun restore() {
        val observed = hashSetOf<String>()
        var plays = emptyList<QualifiedPlay>()
        disk {
            var incomplete = false
            plays = store.read(onUnreadable = { incomplete = true }) { observed += it }
            // Retry temporary IO failures but keep readable siblings even after exhaustion.
            if (incomplete) throw IOException("Incomplete receipt read")
        }
        if (!sessions.isCurrent(identity)) return
        for (play in plays) pending[play.receipt.eventId] = play.receipt
        staged.keys.removeAll(pending.keys)
        seen += observed
        beforeRestore?.forEach(::observe)
        beforeRestore = null
        val newest = plays.asReversed().asSequence().filterNot { it.receipt.eventId in seen }
            .distinctBy { it.track.id }.take(100).map { it.entry }
        show(visible.value.filterNot { it.id in pending } + newest)
    }

    private fun show(rows: List<PersonalHistoryEntry>) {
        visible.value = rows.sortedByDescending { (pending[it.id] ?: staged.getValue(it.id).receipt).occurredAtMs }
            .distinctBy { it.track.id }.take(100)
    }

    private suspend fun saveStaged() {
        for (play in staged.values.toList()) {
            // Exhaustion leaves the original play staged until another play or reconnect. Never
            // submit a volatile receipt: loss of an ACK must be recoverable after process death.
            val saved = disk { store.save(play) { sessions.commitLocalIfCurrent(identity, it) } } ?: continue
            if (!sessions.isCurrent(identity)) return
            val id = play.receipt.eventId
            staged.remove(id)
            if (saved) {
                pending[id] = play.receipt
                wake.value++
            } else visible.value = visible.value.filterNot { it.id == id }
        }
        for (id in markSeen.toList()) {
            if (id in pending && disk { store.markObserved(id) { sessions.commitLocalIfCurrent(identity, it) } } == true)
                markSeen.remove(id)
        }
    }

    private suspend fun <T> disk(operation: () -> T): T? {
        var retries = 0
        while (sessions.isCurrent(identity)) {
            try { return withContext(io) { operation() } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: IOException) { delay(personalRetryDelayMs(retries++) ?: return null) }
            catch (_: Exception) { return null } // A corrupt record or inaccessible directory cannot retire playback.
        }
        return null
    }

    private suspend fun drain(grant: OnlineGrant) {
        // Snapshot the keys: newly recorded plays signal a subsequent pass while this one suspends.
        for (receipt in pending.values.toList()) {
            if (receipt.eventId in deferred) continue
            val result = upload(receipt, grant)
            if (result == Result.STOP) return
            if (result == Result.DEFER) {
                deferred += receipt.eventId
                continue
            }
            val acknowledged = result == Result.ACK
            if (acknowledged) sessions.publishIfCurrent(grant) {
                // Disk cleanup can fail after acceptance. Don't keep displaying an ACKed overlay.
                visible.value = visible.value.filterNot { it.id == receipt.eventId }
                historyChanged()
            }
            val finished = disk { store.finish(receipt, acknowledged) { sessions.publishIfCurrent(grant, it) } }
            if (finished != true) {
                if (acknowledged) observe(RecentKey(receipt.eventId, receipt.origin))
                continue
            }
            sessions.publishIfCurrent(grant) {
                pending.remove(receipt.eventId)
                seen.remove(receipt.eventId)
                markSeen.remove(receipt.eventId)
                if (!acknowledged) visible.value = visible.value.filterNot { it.id == receipt.eventId }
            }
        }
    }

    private enum class Result { ACK, REJECT, DEFER, STOP }

    private suspend fun upload(receipt: OfflinePlayReceipt, grant: OnlineGrant): Result {
        var retries = 0
        while (true) {
            if (retryAt == Long.MAX_VALUE) return Result.STOP
            if (retryAt > 0) delay(retryAt - monotonicMs())
            currentCoroutineContext().ensureActive()
            try {
                val ack = submit(receipt, grant)
                return if (ack.eventId == receipt.eventId) Result.ACK else Result.DEFER
            } catch (failure: OfflineException) {
                // A future timestamp may become admissible later. Never rewrite its original date.
                if (failure.failure == OfflineFailure.CLOCK_ERROR || failure.failure == OfflineFailure.INVALID_RESPONSE)
                    return Result.DEFER
                if (failure.failure == OfflineFailure.INVALID_REQUEST || failure.failure == OfflineFailure.RECEIPT_CONFLICT)
                    return Result.REJECT
                if (!failure.isTransientRead) return Result.STOP
                val wait = failure.retryAfterMs ?: 0L
                val now = monotonicMs()
                retryAt = if (wait >= Long.MAX_VALUE - now) Long.MAX_VALUE else now + wait
                delay(personalRetryDelayMs(retries++) ?: return Result.STOP)
            }
        }
    }
}
