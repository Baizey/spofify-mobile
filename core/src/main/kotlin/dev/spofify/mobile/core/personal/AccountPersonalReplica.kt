package dev.spofify.mobile.core.personal

import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class PersonalIntent(
    val type: String,
    val playlistId: String? = null,
    val trackId: String? = null,
    val entryId: String? = null,
    val after: String? = null,
    val name: String? = null,
    val description: String? = null,
    val known: String? = null,
    val offset: Int? = null,
    val definition: RuleDefinition? = null,
    val layout: PlaylistLayout? = null,
)

@Serializable
data class PersonalUpdate(
    val snapshot: PersonalSnapshot? = null, val change: PersonalChange? = null, val part: PlaylistPart? = null,
    val missing: PlaylistMissing? = null,
    val unavailable: PersonalUnavailable? = null,
) {
    init { require(listOf(snapshot, change, part, missing, unavailable).count { it != null } == 1) }
}

@Serializable
data class PersonalUnavailable(val code: String) {
    init { require(code == "PERSONAL_UNAVAILABLE") }
}

@Serializable
data class PlaylistMissing(val playlistId: String) {
    init { require(playlistId.isNotBlank()) }
}

@Serializable
data class PlaylistPart(
    val summary: PersonalPlaylistSummary,
    val definition: JsonObject? = null,
    val token: String,
    val offset: Int,
    val rows: List<PersonalManualEntry>,
    val more: Boolean,
)

@Serializable
data class PersonalSnapshot(
    val playlists: List<PersonalPlaylistSummary>,
    val recent: List<PersonalHistoryEntry>,
    val layout: PlaylistLayout? = null,
    val playlistPlayedAt: Map<String, Long> = emptyMap(),
)

@Serializable
data class PersonalChange(
    val playlist: PersonalPlaylistSummary? = null, val deleted: String? = null,
    val entries: EntryChange? = null, val recent: RecentChange? = null, val rowsInvalid: Boolean = false,
    val layout: PlaylistLayout? = null,
    val playlistPlayedAt: Map<String, Long>? = null,
)

@Serializable
data class EntryChange(val added: PersonalManualEntry? = null, val removed: String? = null,
    val moved: String? = null, val after: String? = null)

@Serializable
data class RecentChange(val removed: List<RecentKey> = emptyList(), val inserted: List<RecentInsertion> = emptyList())

@Serializable
data class RecentKey(val id: String, val origin: String = "")

@Serializable
data class RecentInsertion(val index: Int, val item: PersonalHistoryEntry)

@Serializable
data class ReplicaPlaylist(
    val revision: Long,
    val rows: List<PersonalManualEntry>,
    val refreshedAt: Long? = null,
    val invalidated: Boolean = false,
) {
    /** A saved projection remains readable after invalidation but no longer conveys continuity. */
    val hasContinuity get() = refreshedAt != null && !invalidated
}

@Serializable
data class PersonalCacheSnapshot(
    val playlists: List<PersonalPlaylistSummary> = emptyList(),
    val recent: List<PersonalHistoryEntry> = emptyList(),
    val localPlays: List<PersonalHistoryEntry> = emptyList(),
    val details: Map<String, ReplicaPlaylist> = emptyMap(),
    val listsAt: Long? = null,
    val recentAt: Long? = null,
    val listsComplete: Boolean = false,
    val deletedPlaylists: Set<String> = emptySet(),
    val recentV1: RecentHistorySnapshot? = null,
    val historyReset: Long = 0,
    val layout: PlaylistLayout = PlaylistLayout(),
    val playlistPlayedAt: Map<String, Long> = emptyMap(),
)

enum class PersonalSyncIssue { RETRYING, UNAVAILABLE }

data class PersonalReplicaView(
    val connected: Boolean = false,
    val playlists: List<PersonalPlaylistSummary> = emptyList(),
    val recent: List<PersonalHistoryEntry> = emptyList(),
    val details: Map<String, ReplicaPlaylist> = emptyMap(),
    val ready: Boolean = false,
    val historyKnown: Boolean = false,
    val listsKnown: Boolean = false,
    val listsComplete: Boolean = false,
    val deletedPlaylists: Set<String> = emptySet(),
    val sharedPlayablePlaylistIds: Set<String> = emptySet(),
    val syncIssue: PersonalSyncIssue? = null,
    val failedDetails: Set<String> = emptySet(),
    val revalidatableManualPlaylistIds: Set<String> = emptySet(),
    val definitions: Map<String, RuleDefinition> = emptyMap(),
    /** Whether the row projection could use remote audio, independent of account sync. */
    val playbackOnline: Boolean = false,
    val layout: PlaylistLayout = PlaylistLayout(),
    val playlistPlayedAt: Map<String, Long> = emptyMap(),
) {
    val personalUnavailable get() = syncIssue != null
}

/** Player-looper reducer. Only complete scoped reads replace accepted rows; versions fence
 * transfers against intervening confirmed changes. Recent deltas target the sole server window. */
class AccountPersonalReplica(private val clock: Clock = Clock.systemUTC(), private val freshnessMs: Long = 300_000) {
    private val mutable = MutableStateFlow(PersonalReplicaView())
    val view = mutable.asStateFlow()
    private val durable = MutableStateFlow(PersonalCacheSnapshot())
    val snapshots = durable.asStateFlow()
    private var connected = false
    private var syncIssue: PersonalSyncIssue? = null
    private val failedDetails = mutableSetOf<String>()
    private var confirmed = emptySet<String>()
    private var online = false
    private var ready = false
    private var available = emptySet<String>()
    private sealed interface OfflineMembership {
        data object Pending : OfflineMembership
        data object Unavailable : OfflineMembership
        data class Ready(val playlists: Map<String, Pair<PersonalPlaylistSummary, ReplicaPlaylist>>) : OfflineMembership
    }
    private var offlineMembership: OfflineMembership = OfflineMembership.Pending
    private val versions = mutableMapOf<String, Long>()
    // Definitions belong to completed live transfers. Retained playback rows, especially
    // while reevaluating a playlist, can belong to a different revision.
    private val definitions = mutableMapOf<String, RuleDefinition>()
    private val historyOrder = compareByDescending<PersonalHistoryEntry> { Instant.parse(it.playedAt) }
        .thenBy { it.id }.thenBy { it.origin.orEmpty() }
    fun version(id: String) = versions[id] ?: 0L
    private fun changed(id: String) {
        versions[id] = version(id) + 1
        failedDetails.remove(id)
        definitions.remove(id)
    }

    fun restore(data: PersonalCacheSnapshot) {
        check(!ready)
        ready = true
        val ids = data.playlists.mapTo(hashSetOf()) { it.id }
        publish(data.copy(layout = if (data.layout.validConfirmation()) data.layout.restrictTo(ids) else PlaylistLayout(),
            playlistPlayedAt = data.playlistPlayedAt.filterKeys { it in ids }))
    }

    fun availability(online: Boolean, ids: Set<String>) {
        this.online = online
        available = ids
        publish(durable.value)
    }

    fun disconnected() {
        failedDetails.clear()
        withdrawPersonalAuthority(null)
    }

    /** Keep saved rows for local reading, but retire all live commands and pulls. */
    fun receiveUnavailable(issue: PersonalSyncIssue = PersonalSyncIssue.RETRYING) = withdrawPersonalAuthority(issue)

    /** Invalid parts cannot be repaired by reading the same representation again. */
    fun detailFailed(id: String) {
        if (confirmsPlaylist(id) && failedDetails.add(id)) publish(durable.value)
    }

    private fun withdrawPersonalAuthority(issue: PersonalSyncIssue?) {
        connected = false
        syncIssue = issue
        confirmed = emptySet()
        definitions.clear()
        publish(durable.value)
    }

    private fun stale(at: Long?) = at == null || clock.millis() - at !in 0 until freshnessMs
    fun accountStale() = durable.value.let { stale(it.listsAt) || stale(it.recentAt) }
    fun detailStale(id: String) = stale(durable.value.details[id]?.takeIf { it.hasContinuity }?.refreshedAt)
    fun needsRuleDefinition(id: String) = id !in definitions && durable.value.playlists.any {
        it.id == id && it.kind == PersonalPlaylistKind.DERIVED && it.capabilities.editDefinition && !it.invalidRecipe
    }
    fun confirmsPlaylist(id: String) = id in confirmed

    fun canPlaySharedPlaylist(id: String): Boolean {
        val data = durable.value
        val summary = data.playlists.firstOrNull { it.id == id } ?: return false
        return sharedPlayable(summary, data.details[id])
    }

    /** Before the first personal snapshot, Go can resolve an exact cached manual entry
     * on the authenticated playback socket. This is not authority for collection actions. */
    fun canRevalidateManualOccurrence(id: String, entryId: String?, trackId: String): Boolean {
        if (entryId == null) return false
        val data = durable.value
        val summary = data.playlists.firstOrNull { it.id == id } ?: return false
        val detail = data.details[id] ?: return false
        return canRevalidateManualRows(data, summary) && detail.rows.any {
            it.id == entryId && it.track.id == trackId && it.track.hasAudio
        }
    }

    private fun canRevalidateManualRows(data: PersonalCacheSnapshot, summary: PersonalPlaylistSummary) =
        online && ready && !connected && syncIssue == null && summary.kind == PersonalPlaylistKind.MANUAL &&
            summary.capabilities.play && summary.id !in data.deletedPlaylists && summary.id in data.details

    private fun sharedPlayable(summary: PersonalPlaylistSummary, detail: ReplicaPlaylist?): Boolean =
        confirmsPlaylist(summary.id) && summary.capabilities.play && (summary.kind == PersonalPlaylistKind.MANUAL ||
            summary.projection() == PlaylistProjection.CURRENT && detail?.revision == summary.revision && detail.hasContinuity)

    /** Temporary evaluation failures may retain continuity rows; invalid rules may not. */
    fun replaceDetail(version: Long, summary: PersonalPlaylistSummary, rows: List<PersonalManualEntry>,
        definition: JsonObject? = null): Boolean {
        val id = summary.id
        if (!confirmsPlaylist(id) || version != version(id)) return false
        val data = durable.value
        val prior = data.playlists.firstOrNull { it.id == id } ?: return false
        if (summary.revision < prior.revision || summary.kind != prior.kind) return false
        val projection = summary.projection() ?: return false
        if (rows.size.toLong() != (summary.trackCount ?: 0L)) return false
        failedDetails.remove(id)
        definitions.remove(id)
        if (summary.kind == PersonalPlaylistKind.DERIVED && !summary.invalidRecipe && definition != null) {
            readRuleDefinition(definition)?.let { definitions[id] = it }
        }
        val old = data.details[id]
        val detail = when (projection) {
            PlaylistProjection.CURRENT -> ReplicaPlaylist(summary.revision, rows, clock.millis())
            PlaylistProjection.STORED -> old?.copy(invalidated = true) ?: ReplicaPlaylist(summary.revision, rows)
            PlaylistProjection.UNMATERIALIZED -> old?.copy(invalidated = true)
        }
        // A live artwork change can overtake a scoped read without retiring its rows.
        publish(data.copy(playlists = replace(data.playlists, summary.withLatestArtwork(prior)), details =
            if (summary.invalidRecipe) data.details - id else if (detail != null) data.details + (id to detail) else data.details))
        return true
    }

    fun offlineMembershipUnavailable() {
        offlineMembership = OfflineMembership.Unavailable
        publish(durable.value)
    }

    /** The caller supplies the current persisted preference, not the last projected choice. */
    fun offlinePlaylistDetail(id: String, wanted: Boolean?): ReplicaPlaylist? {
        val data = durable.value
        if (!ready || !allowsOfflinePlaylist(data, id)) return null
        return when (wanted) {
            null -> null // Preferences have not loaded; do not guess whether this playlist is pinned.
            false -> data.details[id] // A durable opt-out takes effect before the replica/feed catches up.
            true -> when (val membership = offlineMembership) {
                OfflineMembership.Pending, OfflineMembership.Unavailable -> null
                is OfflineMembership.Ready -> membership.playlists[id]?.second ?: data.details[id]
            }
        }
    }

    /** Committed downloads are a local view, never persisted as browse cache or live authority. */
    fun offlineMembership(playlists: List<Pair<PersonalPlaylistSummary, ReplicaPlaylist>>) {
        offlineMembership = OfflineMembership.Ready(playlists.associateBy { it.first.id })
        publish(durable.value)
    }

    private fun allowsOfflinePlaylist(data: PersonalCacheSnapshot, id: String) =
        id !in data.deletedPlaylists && (!data.listsComplete || data.playlists.any { it.id == id })

    fun recordLocal(entry: PersonalHistoryEntry) {
        val data = durable.value
        val event = key(entry)
        if (data.recent.any { key(it) == event } || data.recentV1?.items?.any { key(it) == event } == true) return
        publish(data.copy(localPlays = (listOf(entry) + data.localPlays).distinctBy(::key).take(LOCAL_HISTORY_LIMIT)))
    }

    /** Accept only an authenticated, validated Recent v1 response. Omitted events are not acknowledged. */
    fun receiveRecentHistory(snapshot: RecentHistorySnapshot) {
        val data = durable.value
        val acknowledged = snapshot.items.mapTo(hashSetOf(), ::key)
        val next = data.copy(recentV1 = snapshot, localPlays = data.localPlays.filterNot { key(it) in acknowledged })
        if (next != data) publish(next)
    }

    fun receiveSnapshot(snap: PersonalSnapshot) {
        require(validRecent(snap.recent))
        val layout = snap.layout ?: PlaylistLayout()
        require(layout.validConfirmation())
        val ids = snap.playlists.associateBy { it.id }
        require(ids.size == snap.playlists.size && ids.size <= PLAYLIST_QUOTA && snap.playlists.all(::validPlaylistSummary))
        val data = durable.value
        // Go emits only a complete list, including at the account quota.
        val removed = data.playlists.filterNot { it.id in ids }.mapTo(hashSetOf()) { it.id }
        val prior = data.playlists.associateBy { it.id }
        require(snap.playlists.none { it.revision < (prior[it.id]?.revision ?: 0) || it.id in data.deletedPlaylists })
        val invalidated = snap.playlists.filterNot { it.sameContentAs(prior[it.id]) }.mapTo(hashSetOf()) { it.id } + removed
        invalidated.forEach(::changed)
        confirmed = ids.keys
        connected = true
        syncIssue = null
        val now = clock.millis()
        publish(mergeServerHistory(data, snap.recent).copy(
            playlists = snap.playlists.map { it.withLatestArtwork(prior[it.id]) },
            layout = layout.restrictTo(confirmed),
            playlistPlayedAt = snap.playlistPlayedAt.filterKeys { it in confirmed },
            listsAt = now, recentAt = now, listsComplete = true,
            deletedPlaylists = data.deletedPlaylists + removed,
            details = data.details.filterKeys { it !in removed && ids[it]?.invalidRecipe != true }.mapValues { (id, detail) ->
                if (id in invalidated) detail.copy(invalidated = true) else detail
            },
        ))
    }

    /** A binding-scoped missing response has the same membership effect as a confirmed delete. */
    fun receiveMissing(id: String, version: Long) {
        if (version == version(id) && confirmsPlaylist(id)) publish(delete(durable.value, id))
    }

    private fun delete(data: PersonalCacheSnapshot, id: String): PersonalCacheSnapshot {
        confirmed -= id
        changed(id)
        return data.copy(playlists = data.playlists.filterNot { it.id == id }, details = data.details - id,
            deletedPlaylists = data.deletedPlaylists + id, layout = data.layout.restrictTo(confirmed),
            playlistPlayedAt = data.playlistPlayedAt - id)
    }

    /** Returns the playlist to repair when a confirmed edit cannot update its rows exactly. */
    fun receiveChange(delta: PersonalChange): String? {
        if (!connected) return null
        require(delta.playlist == null || validPlaylistSummary(delta.playlist))
        require(delta.layout == null || delta.layout.validConfirmation())
        var next = durable.value
        var repair: String? = null
        delta.recent?.let { edit ->
            val removed = edit.removed.toHashSet()
            require(removed.size == edit.removed.size && next.recent.map(::key).containsAll(removed))
            val items = next.recent.filterNot { key(it) in removed }.toMutableList()
            var last = -1
            for ((index, item) in edit.inserted) {
                require(index in (last + 1)..items.size)
                items.add(index, item)
                last = index
            }
            require(validRecent(items))
            val cleared = next.recent.isNotEmpty() && removed.size == next.recent.size && items.isEmpty()
            next = mergeServerHistory(next, items)
            if (cleared) next = next.copy(recentV1 = null, historyReset = next.historyReset + 1)
        }
        delta.deleted?.let { next = delete(next, it) }
        delta.playlist?.let { summary ->
            val id = summary.id
            val prior = next.playlists.firstOrNull { it.id == id }
            if (id in next.deletedPlaylists || prior != null && prior.revision > summary.revision) return@let
            confirmed += id
            next = next.copy(playlists = replace(next.playlists, summary.withLatestArtwork(prior)))
            if (delta.entries == null && !delta.rowsInvalid && summary.sameContentAs(prior)) return@let
            changed(id)
            if (summary.invalidRecipe) {
                next = next.copy(details = next.details - id)
                return@let
            }
            val old = next.details[id]
            val rows = old?.takeIf { !delta.rowsInvalid && summary.projection() == PlaylistProjection.CURRENT &&
                it.hasContinuity && it.revision == summary.revision - 1 }
                ?.let { applyEntries(it.rows, delta.entries) }
                ?.takeIf { it.size.toLong() == summary.trackCount }
            if (rows != null) {
                next = next.copy(details = next.details + (id to old.copy(revision = summary.revision, rows = rows)))
                if (summary.kind == PersonalPlaylistKind.DERIVED && summary.capabilities.editDefinition) repair = id
            } else {
                if (old != null) next = next.copy(details = next.details + (id to old.copy(invalidated = true)))
                repair = id
            }
        }
        // These are independent account projections, not edits to a playlist or its row transfer.
        delta.layout?.let { layout ->
            if (layout.revision >= next.layout.revision) next = next.copy(layout = layout.restrictTo(confirmed))
        }
        delta.playlistPlayedAt?.let { times -> next = next.copy(playlistPlayedAt = times.filterKeys { it in confirmed }) }
        publish(next, orderOnly = delta.playlist == null && delta.deleted == null && delta.recent == null)
        return repair
    }

    private fun publish(data: PersonalCacheSnapshot, orderOnly: Boolean = false) {
        durable.value = data
        if (orderOnly) {
            // A play or reorder does not need to re-project every saved track on the player looper.
            mutable.value = mutable.value.copy(layout = data.layout, playlistPlayedAt = data.playlistPlayedAt)
            return
        }
        val recent = (data.recent + data.localPlays).distinctBy(::key).sortedWith(historyOrder).take(RECENT_LIMIT)
        fun PersonalTrack.visible(remote: Boolean) = copy(hasAudio = remote && hasAudio || id in available)
        val shared = data.playlists.filter { sharedPlayable(it, data.details[it.id]) }.mapTo(hashSetOf()) { it.id }
        val revalidatable = data.playlists.filter { canRevalidateManualRows(data, it) }.mapTo(hashSetOf()) { it.id }
        val saved = if (online || !ready) emptyMap() else
            (offlineMembership as? OfflineMembership.Ready)?.playlists.orEmpty().filterKeys { allowsOfflinePlaylist(data, it) }
        val details = (data.details + saved.mapValues { it.value.second }).mapValues { (id, detail) ->
            if (id in revalidatable) detail // Only recorded audio is a candidate for live revalidation.
            else detail.copy(rows = detail.rows.map { it.copy(track = it.track.visible(online && id in shared)) })
        }
        // A pin owns its membership, not its artwork. The latter follows account sync even offline.
        val lists = (data.playlists.map { saved[it.id]?.first?.copy(artworkRevision = it.artworkRevision) ?: it } +
            saved.values.map { it.first }.filter { summary -> data.playlists.none { it.id == summary.id } }).map { summary ->
            val play = if (online) summary.id in shared else summary.capabilities.play
            val capabilities = if (summary.id !in saved && confirmsPlaylist(summary.id)) summary.capabilities.copy(
                play = play, copyToManual = summary.capabilities.copyToManual && summary.id in shared)
            else PersonalPlaylistCapabilities(false, false, false, play, false, false, false)
            summary.copy(capabilities = capabilities)
        }
        mutable.value = PersonalReplicaView(connected, lists, recent.map { it.copy(track = it.track.visible(online)) }, details,
            ready, data.recentAt != null || data.localPlays.isNotEmpty(), data.listsAt != null || lists.isNotEmpty(),
            data.listsComplete, data.deletedPlaylists, shared - saved.keys, syncIssue = syncIssue, failedDetails = failedDetails.toSet(),
            revalidatableManualPlaylistIds = revalidatable, definitions = definitions.toMap(), playbackOnline = online,
            layout = data.layout, playlistPlayedAt = data.playlistPlayedAt)
    }

    private fun applyEntries(original: List<PersonalManualEntry>, edit: EntryChange?): List<PersonalManualEntry>? {
        if (edit == null) return original
        if (listOf(edit.added, edit.removed, edit.moved).count { it != null } != 1) return null
        val rows = original.toMutableList()
        edit.added?.let { row ->
            if (!validPlaylistTrack(row.track) || rows.any { it.id == row.id } || row.position <= (rows.lastOrNull()?.position ?: -1)) return null
            rows.add(row)
        }
        // Go compacts all persisted slots on removal, including occurrences not projected to
        // listeners. An ID alone is not an exact position patch; retain and repair the detail.
        if (edit.removed != null) return null
        edit.moved?.let { id ->
            val from = rows.indexOfFirst { it.id == id }
            if (from < 0) return null
            val row = rows.removeAt(from)
            val after = edit.after.orEmpty()
            val to = if (after.isEmpty()) 0 else rows.indexOfFirst { it.id == after } + 1
            if (to == 0 && after.isNotEmpty()) return null
            rows.add(to, row)
            // A move changes the occurrence at each slot; the wire only carries the changed ID.
            return rows.mapIndexed { i, item -> item.copy(position = original[i].position) }
        }
        return rows
    }

    private fun replace(rows: List<PersonalPlaylistSummary>, p: PersonalPlaylistSummary) = rows.filterNot { it.id == p.id } + p
    private fun key(entry: PersonalHistoryEntry) = RecentKey(entry.id, entry.origin.orEmpty())
    private fun validRecent(rows: List<PersonalHistoryEntry>) = rows.size <= RECENT_LIMIT &&
        rows.distinctBy(::key).size == rows.size && rows.all { it.id.isNotBlank() && validPlaylistTrack(it.track) &&
            runCatching { Instant.parse(it.playedAt) }.isSuccess }
    private fun mergeServerHistory(data: PersonalCacheSnapshot, rows: List<PersonalHistoryEntry>): PersonalCacheSnapshot {
        val keys = rows.mapTo(hashSetOf(), ::key)
        return data.copy(recent = rows, localPlays = data.localPlays.filterNot { key(it) in keys })
    }

    companion object {
        const val PLAYLIST_QUOTA = 100
        const val RECENT_LIMIT = 40
        private const val LOCAL_HISTORY_LIMIT = 10_000
    }
}
