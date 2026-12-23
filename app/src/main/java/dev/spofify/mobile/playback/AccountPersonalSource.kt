package dev.spofify.mobile.playback

import android.util.Log
import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.offline.*
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.core.playback.AccountChannel
import dev.spofify.mobile.core.playback.PlaybackContext
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.core.playback.QualifiedPlay
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement

internal interface LivePersonal {
    val replica: AccountPersonalReplica
    val recent: Flow<RecentHistoryView>
    val rules: RulePlaylistApi? get() = null
    fun watchRecent(): AutoCloseable
    fun command(intent: PersonalIntent): Boolean
    fun watch(id: String): AutoCloseable
    fun refreshAccount()

    /** A true result means sent. Only an observed playlist change can confirm the edit. */
    fun saveRules(definition: RuleDefinition, name: String, description: String,
        playlistId: String? = null, revision: Long? = null): Boolean {
        val view = replica.view.value
        if (!view.connected || !definition.isValid()) return false
        if (playlistId == null) {
            val title = name.trim()
            if (revision != null || title.isEmpty() || title.codePointCount(0, title.length) > 100 ||
                title.any(Char::isISOControl) || description.codePointCount(0, description.length) > 500 ||
                description.any { it.isISOControl() && it != '\n' && it != '\t' }) return false
            return command(PersonalIntent("createPlaylist", name = title, description = description, definition = definition))
        }
        val current = view.playlists.firstOrNull { it.id == playlistId } ?: return false
        if (current.revision != revision || current.kind != PersonalPlaylistKind.DERIVED ||
            !current.capabilities.editDefinition || playlistId !in view.definitions) return false
        return command(PersonalIntent("setPlaylistRules", playlistId = playlistId, definition = definition))
    }
}

/** The account scope serializes socket results and view changes on the player looper. */
internal class AccountPersonalSource(
    root: File, private val identity: AccountIdentity, private val sessions: SessionRepository,
    private val scope: CoroutineScope,
    override val replica: AccountPersonalReplica = AccountPersonalReplica(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val monotonicMs: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val beforePersist: suspend (PersonalCacheSnapshot) -> Unit = {},
    private val wantedOfflinePlaylists: () -> Set<String>? = { null },
    recentRead: suspend (OnlineGrant) -> RecentHistorySnapshot? = RecentHistoryClient(sessions, identity)::read,
    receiptNetwork: Flow<Boolean> = flowOf(true),
    submitReceipt: suspend (OfflinePlayReceipt, OnlineGrant) -> OfflineReceiptAck = OfflineClient(sessions, identity)::submitReceipt,
    calendar: HistoryCalendarApi = HistoryCalendarClient(sessions, identity),
) : LivePersonal {
    private val codec = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val file = PersonalCacheFile(root, identity)
    val artwork = PlaylistArtworkCache(root, identity, sessions, replica)
    private val receipts = PlayReceiptSync(root, identity, sessions, scope, io, monotonicMs, receiptNetwork,
        submitReceipt, ::historyChanged)
    private val recentHistory = RecentHistorySource(identity, sessions, replica, scope, io, monotonicMs, receipts.overlay,
        receipts::observed, recentRead)
    override val recent = recentHistory.view
    override val rules = RulePlaylistClient(sessions, identity)
    val calendarHistory = CalendarHistorySource(identity, sessions, calendar, io = io, monotonicMs = monotonicMs)
    private val persisted = MutableStateFlow(PersonalCacheSnapshot())
    private val watching = mutableMapOf<String, Int>()
    private class PendingPart(val transfer: PlaylistTransfer, val deadline: Job)
    private val transfers = mutableMapOf<String, PendingPart>()
    private val abandoned = mutableSetOf<String>()
    private val failedUntil = mutableMapOf<String, Long>()
    private val deferredReads = mutableMapOf<String, Job>()
    private var snapshotDeadline: Job? = null
    private var retry: Job? = null
    private var retries = 0
    private val stopped get() = replica.view.value.syncIssue == PersonalSyncIssue.UNAVAILABLE
    private val waitingForAccount get() = snapshotDeadline != null || retry != null
    // The socket may still request a fresh snapshot after the personal data became unavailable.
    // Only a validated snapshot enables commands on this binding.
    private var connectionGrant: OnlineGrant? = null
    private var channel: AccountChannel? = null
    private var subscription: AutoCloseable? = null
    private var connectionEpoch = 0L
    private val beforeRestore = ArrayDeque<() -> Unit>()

    init {
        scope.launch {
            val saved = withContext(io) { file.read() }
            if (!sessions.isCurrent(identity)) return@launch
            persisted.value = saved
            receipts.observed(saved.recent + saved.recentV1?.items.orEmpty())
            replica.restore(saved)
            while (beforeRestore.isNotEmpty()) beforeRestore.removeFirst().invoke()
            var last = saved
            withContext(io) { artwork.prune() }
            replica.snapshots.collect { snapshot ->
                if (snapshot == last) return@collect
                withContext(io) {
                    try {
                        beforePersist(snapshot)
                        var published = false
                        file.write(snapshot) { commit ->
                            sessions.commitLocalIfCurrent(identity) {
                                // A stopped/staged write must not replace a confirmed clear.
                                if (replica.snapshots.value.historyReset == snapshot.historyReset) {
                                    commit()
                                    published = true
                                }
                            }
                        }
                        if (published) {
                            if (last.playlists != snapshot.playlists) artwork.prune()
                            last = snapshot
                            if (sessions.isCurrent(identity)) persisted.value = snapshot
                        }
                    } catch (e: java.io.IOException) { Log.w("SpofifyPersonal", "Could not persist saved views") }
                    catch (e: IllegalArgumentException) { Log.w("SpofifyPersonal", "Saved views exceed storage bounds") }
                }
            }
        }
        scope.launch {
            sessions.onlineGrant.collect { owner ->
                if (connectionGrant != null && connectionGrant !== owner) disconnect()
            }
        }
    }

    fun availability(online: Boolean, ids: Set<String>) {
        recentHistory.availability(online, ids)
        replica.availability(online, ids)
    }

    override fun watchRecent(): AutoCloseable {
        refreshAccount()
        return recentHistory.watch()
    }

    fun attach(next: AccountChannel?) {
        if (next === channel) return
        subscription?.close()
        disconnect()
        channel = next
        subscription = next?.onPersonal(onReady = { owner ->
            if (channel === next && owner.identity == identity) sessions.publishIfCurrent(owner) {
                connectionGrant = owner
                awaitSnapshot(owner)
            }
        }, onPlaybackSync = { owner ->
            if (channel === next && connectionGrant === owner && !stopped && !waitingForAccount) {
                sessions.publishIfCurrent(owner) { awaitSnapshot(owner) }
            }
        }) { wire, owner ->
            if (channel !== next || !sessions.isCurrent(identity)) return@onPersonal
            if (wire == null) disconnect()
            else if (owner != null && connectionGrant === owner) {
                val update = runCatching { codec.decodeFromJsonElement(PersonalUpdate.serializer(), wire) }.getOrNull()
                receive(owner, update)
            }
        }
    }

    private fun disconnect() {
        connectionGrant = null
        connectionEpoch++
        stopAccountTimers()
        retries = 0
        cancelTransfers()
        replica.disconnected()
    }

    private fun stopAccountTimers() {
        snapshotDeadline?.cancel()
        snapshotDeadline = null
        retry?.cancel()
        retry = null
    }

    private fun cancelTransfers() {
        transfers.values.forEach { it.deadline.cancel() }
        transfers.clear()
        abandoned.clear()
        deferredReads.values.forEach { it.cancel() }
        deferredReads.clear()
    }

    private fun later(owner: OnlineGrant, ms: Long, action: () -> Unit): Job {
        val epoch = connectionEpoch
        return scope.launch {
            delay(ms)
            if (epoch == connectionEpoch) sessions.publishIfCurrent(owner, action)
        }
    }

    private fun awaitSnapshot(owner: OnlineGrant) {
        snapshotDeadline?.cancel()
        snapshotDeadline = later(owner, READ_TIMEOUT_MS) { recover(afterTimeout = true) }
    }

    private fun recover(afterTimeout: Boolean = false, permanent: Boolean = false) {
        val owner = connectionGrant ?: return
        if (stopped || retry != null && !permanent) return
        stopAccountTimers()
        // Scoped reads have no request ID. Wait for a full snapshot on the server's ordered
        // personal queue before restarting current watches. Never replay a mutation.
        cancelTransfers()
        val wait = if (permanent) null else personalRetryDelayMs(retries)
        if (wait == null) {
            replica.receiveUnavailable(PersonalSyncIssue.UNAVAILABLE)
            return
        }
        retries++
        retry = later(owner, wait) {
            retry = null
            requestAccount(repair = true, afterTimeout = afterTimeout)
        }
        replica.receiveUnavailable()
    }

    private fun receive(owner: OnlineGrant, update: PersonalUpdate?) {
        val epoch = connectionEpoch
        afterRestore {
            if (epoch != connectionEpoch) return@afterRestore
            sessions.publishIfCurrent(owner) {
                if (update == null || update.unavailable != null) {
                    recover(permanent = update == null)
                    return@publishIfCurrent
                }
                val snapshot = update.snapshot
                if (snapshot != null) {
                    val wasStopped = stopped
                    val reconnect = !replica.view.value.connected
                    val watchedVersions = watching.keys.associateWith(replica::version)
                    try { replica.receiveSnapshot(snapshot) } catch (_: IllegalArgumentException) {
                        recover(permanent = true)
                        return@publishIfCurrent
                    }
                    stopAccountTimers()
                    if (wasStopped) retries = 0
                    receipts.observed(snapshot.recent)
                    recentHistory.historyChanged()
                    calendarHistory.accountRefreshed()
                    if (reconnect) receipts.reconnect()
                    for ((id, version) in watchedVersions) {
                        if (replica.version(id) != version) failedUntil.remove(id)
                        requestDetail(id)
                    }
                } else if (replica.view.value.connected) {
                    update.change?.let { change ->
                        try {
                            val before = replica.snapshots.value
                            val repair = replica.receiveChange(change)
                            val after = replica.snapshots.value
                            // Even an empty edit means account history changed outside the raw tail.
                            if (change.recent != null) {
                                receipts.observed(after.recent)
                                if (before.historyReset != after.historyReset) {
                                    recentHistory.historyChanged()
                                    calendarHistory.clear()
                                } else historyChanged()
                            }
                            repair?.let { id ->
                                failedUntil.remove(id)
                                requestDetail(id)
                            }
                        } catch (_: IllegalArgumentException) { recover() }
                    }
                    update.part?.let(::receivePart)
                    update.missing?.let { reply ->
                        takeCurrentTransfer(reply.playlistId)?.let { replica.receiveMissing(reply.playlistId, it.version) }
                    }
                }
                // A healthy list can still lead to a failing watched playlist. Do not restart
                // at the shortest delay until the whole recovery has settled.
                if (!waitingForAccount && transfers.isEmpty()) retries = 0
            }
        }
    }

    private fun takeCurrentTransfer(id: String): PlaylistTransfer? {
        val pending = transfers.remove(id) ?: return null
        pending.deadline.cancel()
        val transfer = pending.transfer
        if (transfer.version == replica.version(id) && replica.confirmsPlaylist(id)) return transfer
        // Consume the obsolete reply before starting again: the wire has no request ID.
        requestDetail(id)
        return null
    }

    private fun receivePart(part: PlaylistPart) {
        val id = part.summary.id
        val transfer = takeCurrentTransfer(id) ?: return
        val rows = try { transfer.accept(part) } catch (_: IllegalArgumentException) {
            replica.detailFailed(id)
            return
        }
        if (rows != null) {
            val accepted = replica.replaceDetail(transfer.version, transfer.summary, rows, part.definition)
            if (!accepted || replica.needsRuleDefinition(id)) replica.detailFailed(id)
            // An unchanged non-ready result is not permission to loop on screen re-entry.
            else if (replica.detailStale(id)) failedUntil[id] = monotonicMs() + READ_COOLDOWN_MS
            else failedUntil.remove(id)
        } else if (id in watching && !waitingForAccount) {
            // Never send a continuation behind a pending snapshot. Its late reply could then
            // satisfy a replacement transfer started by that snapshot (there are no request IDs).
            sendTransfer(transfer)
        }
    }

    private fun afterRestore(action: () -> Unit) {
        if (replica.view.value.ready) action() else beforeRestore.addLast(action)
    }

    override fun command(intent: PersonalIntent): Boolean {
        if (intent.type == "setPlaylistLayout") {
            val layout = intent.layout ?: return false
            if (layout.revision != replica.view.value.layout.revision || !layout.isValid() ||
                layout.rows.any { it.playlistId?.let(replica::confirmsPlaylist) == false }) return false
            // Send once, with the caller's expected revision. Only a personal update can publish the edit.
            return send(PersonalIntent(intent.type, layout = layout))
        }
        if (intent.layout != null) return false
        intent.playlistId?.let { id ->
            if (!replica.confirmsPlaylist(id) || intent.type == "copyPlaylist" && !replica.canPlaySharedPlaylist(id)) return false
        }
        return send(intent)
    }

    private fun send(intent: PersonalIntent): Boolean {
        val owner = connectionGrant ?: return false
        if (!replica.view.value.connected) return false
        val command = codec.encodeToJsonElement(intent) as JsonObject
        // Reject oversize orders locally: writing an oversized frame would close the playback socket.
        if (intent.layout != null && command.toString().encodeToByteArray().size > MAX_LAYOUT_COMMAND_BYTES) return false
        var sent = false
        sessions.publishIfCurrent(owner) {
            sent = channel?.sendPersonal(command) == true
            if (!sent) recover()
        }
        return sent
    }

    fun checkFreshness() {
        refreshAccount()
        watching.keys.toList().forEach(::requestDetail)
    }

    override fun refreshAccount() = requestAccount(repair = false)

    private fun requestAccount(repair: Boolean, afterTimeout: Boolean = false) {
        val owner = connectionGrant ?: return
        if (stopped || waitingForAccount || !repair && !replica.accountStale()) return
        sessions.publishIfCurrent(owner) {
            if (channel?.syncPersonal(afterTimeout = afterTimeout) == true) awaitSnapshot(owner)
            else recover()
        }
    }

    override fun watch(id: String): AutoCloseable {
        watching[id] = (watching[id] ?: 0) + 1
        refreshAccount()
        requestDetail(id)
        return AutoCloseable {
            val count = watching[id] ?: return@AutoCloseable
            if (count == 1) {
                watching.remove(id)
                deferredReads.remove(id)?.cancel()
            } else watching[id] = count - 1
        }
    }

    private fun requestDetail(id: String) {
        if (waitingForAccount || id !in watching || id in transfers || !replica.confirmsPlaylist(id)) return
        if (id in replica.view.value.failedDetails || !replica.detailStale(id) && !replica.needsRuleDefinition(id)) return
        val owner = connectionGrant ?: return
        // A late "missing" reply is indistinguishable from one for a new request.
        // Only pay for an ordered snapshot if the abandoned read is needed again.
        if (abandoned.remove(id)) {
            requestAccount(repair = true)
            return
        }
        val remaining = (failedUntil[id] ?: 0L) - monotonicMs()
        if (remaining > 0) {
            deferredReads.getOrPut(id) {
                later(owner, remaining) {
                    deferredReads.remove(id)
                    requestDetail(id)
                }
            }
            return
        }
        deferredReads.remove(id)?.cancel()
        sendTransfer(PlaylistTransfer(id, replica.version(id)))
    }

    private fun sendTransfer(transfer: PlaylistTransfer) {
        val owner = connectionGrant ?: return
        if (send(transfer.command())) {
            val id = transfer.id
            transfers[id] = PendingPart(transfer, later(owner, READ_TIMEOUT_MS) {
                if (id in watching && replica.confirmsPlaylist(id)) recover()
                else {
                    transfers.remove(id)
                    abandoned += id
                }
            })
        }
    }

    suspend fun persistPlaylistForDownload(id: String, occurrenceId: String, trackId: String, owner: OnlineGrant) {
        fun ReplicaPlaylist.containsOccurrence() = rows.any { it.id == occurrenceId && it.track.id == trackId }
        check(sessions.onlineGrant.value === owner)
        check(replica.canPlaySharedPlaylist(id))
        val current = replica.snapshots.value
        val selected = checkNotNull(current.details[id])
        check(selected.containsOccurrence())
        val revision = maxOf(selected.revision, current.playlists.firstOrNull { it.id == id }?.revision ?: 0)
        check(withTimeoutOrNull(5_000) {
            persisted.first { snapshot ->
                snapshot.details[id]?.let { it.revision >= revision && it.containsOccurrence() } == true
            }
        } != null)
        if (sessions.onlineGrant.value !== owner || !replica.canPlaySharedPlaylist(id))
            throw CancellationException("Download authority retired")
    }

    fun offlineMembership(manifests: List<OfflineManifest>) {
        if (!sessions.isCurrent(identity)) return
        replica.offlineMembership(manifests.map { manifest ->
            val collection = manifest.collection
            val kind = if (collection.playlistKind == OfflinePlaylistKind.MANUAL) PersonalPlaylistKind.MANUAL else PersonalPlaylistKind.DERIVED
            val revision = requireNotNull(collection.revision)
            PersonalPlaylistSummary(collection.reference.id, collection.name, collection.description.orEmpty(), kind,
                PersonalCountState.EXACT, manifest.total, manifest.recordedAudioTotal,
                PersonalPlaylistCapabilities(false, false, false, true, false, false, false), revision, "", "") to
                ReplicaPlaylist(revision, manifest.items.map { PersonalManualEntry(it.occurrenceId, it.position, it.track) })
        })
    }

    fun resolveCachedPlaylist(context: PlaybackContext, selected: PlaybackTrackReference?, downloads: Set<String>,
        forOnlineProjection: Boolean = false) =
        (if (forOnlineProjection) replica.snapshots.value.details[context.id]
        else replica.offlinePlaylistDetail(context.id, wantedOfflinePlaylists()?.contains(context.id)))
            ?.let { cachedPlaylistRows(it.rows, context, selected, downloads) }

    private fun historyChanged() {
        recentHistory.historyChanged()
        calendarHistory.historyChanged()
    }

    fun recordLocal(play: QualifiedPlay) {
        receipts.record(play)
        // A live report might already have qualified before the owner detached.
        val saved = replica.snapshots.value
        receipts.observed(saved.recent + saved.recentV1?.items.orEmpty())
    }
}

private val MAX_LAYOUT_COMMAND_BYTES = 64 * 1024 - """{"type":"personal","command":}""".length
private const val READ_COOLDOWN_MS = 30_000L
private const val READ_TIMEOUT_MS = 20_000L // Server personal jobs have a 15-second deadline.
