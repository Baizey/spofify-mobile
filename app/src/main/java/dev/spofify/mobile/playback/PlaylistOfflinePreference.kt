package dev.spofify.mobile.playback

import dev.spofify.mobile.core.cache.CacheNetwork
import dev.spofify.mobile.core.offline.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The local preference owns the work, not a menu, connection, or download attempt. */
internal class PlaylistOfflinePreference(
    private val scope: CoroutineScope,
    read: suspend () -> Map<String, PlaylistRetry?>,
    private val persist: suspend (Map<String, PlaylistRetry?>) -> Unit,
    private val readComplete: suspend () -> List<OfflineManifest>,
    remove: suspend (String, () -> Boolean) -> Unit,
    readRetainedIds: suspend () -> Set<String> = { readComplete().mapTo(hashSetOf()) { it.collection.reference.id } },
    private val diagnostics: OfflineDiagnostics? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    // A remove/re-add is a different request even when StateFlow conflates the intervening removal.
    private data class Pin(val retry: PlaylistRetry? = null, val token: Any = Any(), val refreshed: Boolean = false,
        val attempting: Boolean = false)
    private val choices = Mutex()
    private val pins = MutableStateFlow<Map<String, Pin>?>(null)
    val wanted = pins.map { it?.keys }.stateIn(scope, SharingStarted.Eagerly, null)
    private val writing = MutableStateFlow<Set<String>>(emptySet())
    val pending = writing.asStateFlow()
    val failed = pins.map { requests ->
        requests.orEmpty().filterValues { !it.attempting && it.retry != null && it.retry.at != 0L }.keys
    }.stateIn(scope, SharingStarted.Eagerly, emptySet())

    init {
        scope.launch {
            retryPlaylistWork(diagnostics, diagnostics?.beginOperation(OfflineDiagnosticEvent.INTENT_LOAD)) { trace ->
                trace?.step(OfflineDiagnosticStage.PREFERENCES)
                val loaded = read().mapValues { Pin(it.value) }
                pins.value = loaded
                diagnostics?.event(OfflineDiagnosticEvent.INTENT_READY, count = loaded.size)
            }
        }
        scope.launch {
            wanted.filterNotNull().collectLatest { ids ->
                retryPlaylistWork {
                    for (id in readRetainedIds() - ids) remove(id) { pins.value?.containsKey(id) == false }
                }
            }
        }
    }

    fun set(id: String, save: Boolean) {
        if (pins.value == null || id in writing.value) return
        writing.value += id
        scope.launch {
            val operation = diagnostics?.beginOperation(OfflineDiagnosticEvent.INTENT_WRITE_WAIT) ?: 0
            try {
                choices.withLock {
                    val before = requireNotNull(pins.value)
                    if (save != (id in before)) {
                        diagnostics?.event(OfflineDiagnosticEvent.INTENT_WRITE, operation)
                        val after = if (save) before + (id to Pin()) else before - id
                        persist(after.mapValues { it.value.retry })
                        // Other pins may have started or stopped while the disk write was in flight.
                        pins.update { if (save) requireNotNull(it) + (id to after.getValue(id)) else requireNotNull(it) - id }
                        diagnostics?.event(OfflineDiagnosticEvent.INTENT_PUBLISHED, operation, count = after.size)
                    } else diagnostics?.event(OfflineDiagnosticEvent.INTENT_UNCHANGED, operation)
                }
            } catch (e: CancellationException) {
                diagnostics?.event(OfflineDiagnosticEvent.INTENT_WRITE_CANCELLED, operation)
                throw e
            } catch (e: Exception) {
                diagnostics?.event(OfflineDiagnosticEvent.INTENT_WRITE_FAILED, operation, error = e)
                /* Keep the previous durable switch state. */
            } finally { writing.value -= id }
        }
    }

    /** A genuine reconnection may wake a local backoff, never a server cooldown or permanent rejection. */
    suspend fun networkPolicyChanged() = choices.withLock {
        pins.update { requests -> requests?.mapValues { (_, pin) ->
            pin.copy(refreshed = false, retry = pin.retry?.let { it.copy(at = it.notBefore) })
        } }
    }

    suspend fun complete(): List<OfflineManifest> {
        wanted.filterNotNull().first()
        return readComplete().filter { pins.value?.containsKey(it.collection.reference.id) == true }
    }

    /** A failed refresh retains its playable copy and needs unmetered connectivity. A new
     * download must not be stranded behind that refresh on a metered network. */
    fun work(complete: Flow<Set<String>>, network: Flow<CacheNetwork?>): Flow<PlaylistWork> =
        combine(pins.filterNotNull(), complete, network) { requests, saved, link ->
            var download = Long.MAX_VALUE
            var refresh = Long.MAX_VALUE
            for ((id, pin) in requests) {
                if (id !in saved) download = minOf(download, pin.retry?.at ?: 0L)
                else if (pin.retry != null) refresh = minOf(refresh, pin.retry.at)
            }
            // Do not discard either wakeup based on today's network. Android may be the
            // only owner left to observe an unmetered link becoming available tomorrow.
            if (download == Long.MAX_VALUE && refresh == Long.MAX_VALUE) PlaylistWork.Idle
            else PlaylistWork(download.takeUnless { it == Long.MAX_VALUE }, refresh.takeUnless { it == Long.MAX_VALUE }, link)
        }.distinctUntilChanged()

    /** One child per pin within the caller's policy. Changing a sibling never restarts it. */
    suspend fun download(
        complete: Flow<Set<String>> = flowOf(emptySet()), metered: Boolean = false, authorized: () -> Boolean = { true },
        refresh: suspend (String, () -> Boolean, OfflineAttemptTrace?) -> Unit,
    ): Unit = coroutineScope {
        val jobs = mutableMapOf<String, Pair<Any, Job>>()
        combine(pins.filterNotNull(), complete) { requests, saved ->
            requests.filter { (id, pin) -> pin.retry?.stopped != true &&
                (id !in saved || pin.attempting || !metered && !pin.refreshed) }.mapValues { it.value.token }
        }.distinctUntilChanged().collect { requests ->
            for ((id, owner) in jobs.toMap()) if (requests[id] !== owner.first) jobs.remove(id)?.second?.cancel()
            for ((id, token) in requests) if (id !in jobs) jobs[id] = token to launch {
                reconcile(id, token, authorized, refresh)
            }
        }
    }

    private suspend fun reconcile(id: String, token: Any, authorized: () -> Boolean,
        refresh: suspend (String, () -> Boolean, OfflineAttemptTrace?) -> Unit) {
        val job = currentCoroutineContext().job
        fun current() = job.isActive && pins.value?.get(id)?.token === token && authorized()
        fun update(change: (Pin) -> Pin) = pins.update { all ->
            val pin = all?.get(id)
            if (pin == null || pin.token !== token) all else all + (id to change(pin))
        }
        while (current()) {
            val prior = pins.value?.get(id)?.retry
            if (prior?.stopped == true) return
            if (prior != null) {
                val wait = prior.at - now()
                if (wait > 0) { delay(wait); continue }
            }
            update { it.copy(attempting = true) }
            try {
                // The transport bounds stalled reads. Only Android's background lease has a
                // total deadline: large foreground transfers and queued pins can keep making progress.
                val failure = retryPlaylistWork(diagnostics, diagnostics?.beginOperation(OfflineDiagnosticEvent.WORKER_INTENT),
                    attempts = if (prior == null) 3 else 1) { trace ->
                    if (!current()) throw CancellationException("Playlist work retired")
                    refresh(id, ::current, trace)
                }
                if (!scope.isActive || pins.value?.get(id)?.token !== token) return
                if (!current() && (failure?.offlineCooldownMs() ?: 0L) <= 0L) return
                val next = failure?.let { PlaylistRetry.after(it, prior, now()) }
                // An observed server floor belongs to the pin, not the retiring network
                // worker. Publish before suspending; serialize its write with pin/unpin in
                // the account scope, using the latest choices rather than an old snapshot.
                update { it.copy(retry = next, refreshed = next == null) }
                if (prior != next) scope.launch {
                    choices.withLock {
                        val records = pins.value ?: return@withLock
                        if (records[id]?.token !== token) return@withLock
                        try { persist(records.mapValues { it.value.retry }) }
                        catch (_: IOException) { /* Still enforce the cooldown in this process. */ }
                    }
                }.join()
                if (next == null || next.stopped) return
            } finally { update { it.copy(attempting = false) } }
        }
    }
}

private suspend fun retryPlaylistWork(diagnostics: OfflineDiagnostics? = null, operation: Long? = null, attempts: Int = 3,
    work: suspend (OfflineAttemptTrace?) -> Unit): Exception? {
    var wait = 2_000L
    var trace: OfflineAttemptTrace? = null
    try {
        for (attempt in 1..attempts) {
            currentCoroutineContext().ensureActive()
            trace = operation?.let { diagnostics?.attempt(it, attempt) }
            try {
                work(trace)
                currentCoroutineContext().ensureActive()
                trace?.outcome(OfflineDiagnosticEvent.FINISHED)
                return null
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                trace?.outcome(OfflineDiagnosticEvent.FAILED, e)
                if (attempt == attempts || !e.recoverablePlaylistFailure() || e.deferPlaylistFailure()) return e
                trace?.backoff(wait)
                delay(wait)
                wait *= 2
            }
        }
    } catch (e: CancellationException) {
        trace?.outcome(OfflineDiagnosticEvent.CANCELLED)
        throw e
    }
    error("Playlist retry loop exited without an outcome")
}
