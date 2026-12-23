package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.auth.SessionRepository
import dev.spofify.mobile.core.offline.*
import dev.spofify.mobile.core.personal.PersonalHistoryEntry
import dev.spofify.mobile.core.personal.PlayReceiptStore
import dev.spofify.mobile.core.personal.personalRetryDelayMs
import dev.spofify.mobile.core.playback.QualifiedPlay
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import java.time.Instant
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
        show(listOf(play.entry) + visible.value)
        persist.value++
    }

    fun reconnect() {
        deferred.clear()
        persist.value++
        wake.value++
    }

    private suspend fun restore() {
        val plays = disk { store.read() } ?: return
        if (!sessions.isCurrent(identity)) return
        for (play in plays) pending[play.receipt.eventId] = play.receipt
        staged.keys.removeAll(pending.keys)
        val newest = plays.asReversed().asSequence().distinctBy { it.track.id }.take(100).map { it.entry }
        show(visible.value.filterNot { it.id in pending } + newest)
    }

    private fun show(rows: List<PersonalHistoryEntry>) {
        visible.value = rows.sortedByDescending { Instant.parse(it.playedAt) }.distinctBy { it.track.id }.take(100)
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
            val finished = disk { store.finish(receipt, acknowledged) { sessions.publishIfCurrent(grant, it) } }
            if (finished != true) continue
            sessions.publishIfCurrent(grant) {
                pending.remove(receipt.eventId)
                visible.value = visible.value.filterNot { it.id == receipt.eventId }
                if (acknowledged) historyChanged()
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
