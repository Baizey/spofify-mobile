package dev.spofify.mobile.playback

import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.personal.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal enum class AddStatus { CHECKING, READY, PENDING, PRESENT, UNCONFIRMED, NOT_SENT }

/** Each selection owns its callbacks, including picking the same playlist again. */
internal class PlaylistPin(val id: String)

internal data class QuickAddState(
    val online: Boolean = false,
    val pin: PlaylistPin? = null,
    val destination: PersonalPlaylistSummary? = null,
    val members: Set<String>? = null,
    val attempts: Map<String, AddStatus> = emptyMap(),
) {
    fun status(id: String): AddStatus = when {
        members?.contains(id) == true -> AddStatus.PRESENT
        attempts.containsKey(id) -> attempts.getValue(id)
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

/**
 * One per authenticated account on the player looper. A successful send is not a receipt.
 * Retain uncertain writes across Search re-entry, destination switches and reconnections.
 * The existing song menu still supports intentionally adding another copy.
 */
internal class PlaylistQuickAdd(val source: LivePersonal, private val scope: CoroutineScope) {
    private val replica get() = source.replica.view
    private val mutable = MutableStateFlow(QuickAddState())
    val state = mutable.asStateFlow()
    private val attempts = mutableMapOf<String, MutableMap<String, AddStatus>>()
    private var selected: PlaylistPin? = null

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            replica.collect { view ->
                if (!view.connected) {
                    for (tracks in attempts.values) tracks.replaceAll { _, s ->
                        if (s == AddStatus.PENDING) AddStatus.UNCONFIRMED else s
                    }
                    // A callback that predates a disconnect cannot send on the replacement link.
                    if (mutable.value.online) selected = selected?.let { PlaylistPin(it.id) }
                }
                view.deletedPlaylists.forEach { attempts.remove(it) }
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
        val visible = selected?.let { attempts[it.id]?.toMap() }.orEmpty()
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
        val watch = source.watch(id)
        try {
            withTimeoutOrNull(30_000) {
                replica.first { snapshot ->
                    val target = snapshot.writable(id)
                    target == null || snapshot.entries(target) != null
                }
            } ?: return AddStatus.NOT_SENT
            currentCoroutineContext().ensureActive()
            val view = replica.value
            val list = view.writable(id) ?: return AddStatus.NOT_SENT
            val rows = view.entries(list) ?: return AddStatus.NOT_SENT
            if (rows.any { it.track.id == trackId }) return AddStatus.PRESENT
            return send(id, trackId)
        } finally { watch.close() }
    }

    private fun send(id: String, track: String): AddStatus {
        if (!scope.isActive || replica.value.writable(id) == null) return AddStatus.NOT_SENT
        val tracks = attempts.getOrPut(id) { mutableMapOf() }
        tracks[track]?.takeUnless { it == AddStatus.NOT_SENT }?.let { return it }
        tracks[track] = AddStatus.PENDING
        val sent = source.command(PersonalIntent("addEntry", playlistId = id, trackId = track))
        if (!sent) tracks[track] = AddStatus.NOT_SENT
        refresh()
        if (sent) scope.launch {
            delay(30_000)
            if (tracks[track] == AddStatus.PENDING) {
                tracks[track] = AddStatus.UNCONFIRMED
                refresh()
            }
        }
        return tracks.getValue(track)
    }
}
