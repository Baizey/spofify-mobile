package dev.spofify.mobile.playback

import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.personal.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal const val QUICK_ADD_TIMEOUT_MS = 30_000L

internal enum class AddStatus { CHECKING, READY, PENDING, PRESENT, UNCONFIRMED, NOT_SENT }

/** Each selection owns its callbacks, including picking the same playlist again. */
internal class PlaylistPin(val id: String)

internal data class QuickAddState(
    val online: Boolean = false,
    val pin: PlaylistPin? = null,
    val destination: PersonalPlaylistSummary? = null,
    val members: Set<String>? = null,
    val attempts: Map<String, Map<String, AddStatus>> = emptyMap(),
) {
    val pinnedAttempts get() = pin?.let { attempts[it.id] }.orEmpty()

    fun status(id: String): AddStatus = when {
        members?.contains(id) == true -> AddStatus.PRESENT
        id in pinnedAttempts -> pinnedAttempts.getValue(id)
        members == null || !online -> AddStatus.CHECKING
        else -> AddStatus.READY
    }
}

internal fun PersonalPlaylistSummary.canPin() = kind == PersonalPlaylistKind.MANUAL && capabilities.addTracks

private fun PersonalReplicaView.writable(id: String) =
    if (!connected) null else playlists.firstOrNull { it.id == id && it.canPin() }

private fun PersonalReplicaView.entries(list: PersonalPlaylistSummary): List<PersonalManualEntry>? =
    if (list.trackCount == 0L) emptyList() else details[list.id]?.takeIf {
        it.hasContinuity && it.revision == list.revision && it.rows.size.toLong() == list.trackCount
    }?.rows

/** Read known membership only. A picker must never fetch every playlist on the account. */
internal fun PersonalReplicaView.includes(id: String, trackId: String): Boolean? =
    writable(id)?.let { list -> entries(list)?.any { it.track.id == trackId } }

/**
 * One per authenticated account on the player looper. A successful send is not a receipt.
 * Retain uncertain writes across Search re-entry, destination switches and reconnections.
 * The existing song menu still supports intentionally adding another copy.
 */
internal class PlaylistQuickAdd(val source: LivePersonal, private val scope: CoroutineScope) {
    private val replica get() = source.replica.view
    private val mutable = MutableStateFlow(QuickAddState())
    val state = mutable.asStateFlow()
    private class Write(var status: AddStatus = AddStatus.PENDING)
    private val attempts = mutableMapOf<String, MutableMap<String, Write>>()
    private val checkedRevision = mutableMapOf<String, Long>()
    private var connection = 0L
    private var selected: PlaylistPin? = null

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            replica.collect { view ->
                if (!view.connected) {
                    for (tracks in attempts.values) for (write in tracks.values) {
                        if (write.status == AddStatus.PENDING) write.status = AddStatus.UNCONFIRMED
                    }
                    // A callback that predates a disconnect cannot send on the replacement link.
                    if (mutable.value.online) {
                        connection++
                        selected = selected?.let { PlaylistPin(it.id) }
                    }
                }
                view.deletedPlaylists.forEach { attempts.remove(it); checkedRevision.remove(it) }
                refresh()
            }
        }
    }

    private fun refresh(): QuickAddState {
        val view = replica.value
        val list = selected?.let { view.writable(it.id) }
        if (view.connected && list == null) selected = null
        val prior = mutable.value
        // Build one membership index for the accepted revision, never scan a playlist per row.
        val members = list?.let { target ->
            view.entries(target)?.let { rows ->
                if (prior.destination?.id == target.id && prior.destination.revision == target.revision && prior.members != null)
                    prior.members
                else rows.mapTo(hashSetOf()) { it.track.id }
            }
        }
        // Retire confirmed operations so a later removal makes the song addable again.
        // For a non-pinned list, consult only a new, complete revision with outstanding writes.
        for ((id, tracks) in attempts) {
            if (tracks.isEmpty()) continue
            if (list?.id == id && members != null) {
                tracks.keys.removeAll { it in members }
            } else {
                val target = view.writable(id) ?: continue
                if (checkedRevision[id] == target.revision) continue
                val rows = view.entries(target) ?: continue
                checkedRevision[id] = target.revision
                for (row in rows) tracks.remove(row.track.id)
            }
        }
        val visible = attempts.mapValues { (_, tracks) -> tracks.mapValues { it.value.status } }
        val next = QuickAddState(view.connected, selected, list, members, visible)
        mutable.value = next
        return next
    }

    fun pin(id: String) {
        if (replica.value.writable(id) == null) return
        selected = PlaylistPin(id)
        refresh()
    }

    fun clear() { selected = null; refresh() }

    fun add(pin: PlaylistPin, item: MusicItem) {
        if (item.kind != MusicKind.TRACK || !item.hasAudio || item.id.isBlank()) return
        val current = refresh()
        if (pin !== current.pin || current.members == null || current.status(item.id) !in
            setOf(AddStatus.READY, AddStatus.NOT_SENT)) return
        send(pin.id, item.id)
    }

    /** The mini-player never changes the Search destination. Only watch a chosen list. */
    suspend fun addOnce(id: String, trackId: String): AddStatus {
        if (trackId.isBlank() || replica.value.writable(id) == null) return AddStatus.NOT_SENT
        val start = connection
        val watch = source.watch(id)
        try {
            withTimeoutOrNull(QUICK_ADD_TIMEOUT_MS) {
                replica.first { snapshot ->
                    val target = snapshot.writable(id)
                    target == null || snapshot.entries(target) != null
                }
            } ?: return AddStatus.NOT_SENT
            currentCoroutineContext().ensureActive()
            if (connection != start) return AddStatus.NOT_SENT
            return when (replica.value.includes(id, trackId)) {
                true -> AddStatus.PRESENT
                false -> send(id, trackId)
                null -> AddStatus.NOT_SENT
            }
        } finally { watch.close() }
    }

    /** Hold a watch while the mini-player shows progress, even after its picker closes. */
    suspend fun receipt(id: String, track: String): AddStatus {
        val watch = source.watch(id)
        try {
            state.first { it.attempts[id]?.get(track) != AddStatus.PENDING }
            return if (replica.value.includes(id, track) == true) AddStatus.PRESENT else AddStatus.UNCONFIRMED
        } finally { watch.close() }
    }

    private fun send(id: String, track: String): AddStatus {
        if (!scope.isActive || replica.value.writable(id) == null) return AddStatus.NOT_SENT
        val tracks = attempts.getOrPut(id) { mutableMapOf() }
        tracks[track]?.status?.takeUnless { it == AddStatus.NOT_SENT }?.let { return it }
        val write = Write()
        tracks[track] = write
        val sent = source.command(PersonalIntent("addEntry", playlistId = id, trackId = track))
        if (!sent) write.status = AddStatus.NOT_SENT
        refresh()
        if (sent) scope.launch {
            delay(QUICK_ADD_TIMEOUT_MS)
            if (tracks[track] === write && write.status == AddStatus.PENDING) {
                write.status = AddStatus.UNCONFIRMED
                refresh()
            }
        }
        return write.status
    }
}
