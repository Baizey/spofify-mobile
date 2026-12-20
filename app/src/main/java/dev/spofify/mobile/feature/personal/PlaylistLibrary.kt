package dev.spofify.mobile.feature.personal

import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.playback.PlaylistOfflineStatus

internal enum class PlaylistSort(val label: String) {
    NAME("Name"), RECENT("Recently played"), CUSTOM("Custom order"),
}

internal enum class PlaylistFilter(val label: String) { ALL("All"), SAVED("Saved"), RULES("Rules") }

internal data class PlaylistNode(
    val key: String,
    val parent: String?,
    val name: String,
    val summary: PersonalPlaylistSummary?,
    val playlistCount: Int,
    val playedAt: Long,
    val duration: String?,
) {
    val folder get() = summary == null
}

/** Retain the complete custom preorder for edits. Never save a projection or a partial folder. */
internal class PlaylistLibrary(view: PersonalReplicaView) {
    val layout = view.layout.arranged(view.playlists)
    val nodes: Map<String, PlaylistNode>

    init {
        val lists = view.playlists.associateBy { it.id }
        val parents = mutableListOf<String>()
        val entries = linkedMapOf<String, PlaylistNode>()
        for (row in layout.rows) {
            while (parents.size > row.depth) parents.removeAt(parents.lastIndex)
            val summary = lists[row.playlistId]
            entries[row.key] = PlaylistNode(row.key, parents.lastOrNull(), row.name ?: requireNotNull(summary).name,
                summary, if (row.isFolder) 0 else 1, view.playlistPlayedAt[row.playlistId] ?: 0L,
                summary?.let { playlistDuration(it, view.details[it.id]) })
            if (row.isFolder) parents.add(row.key)
        }
        // Accumulate once, before filtering: a folder has one count and play time in every projection.
        for (row in layout.rows.asReversed()) {
            val child = entries.getValue(row.key)
            val parent = entries[child.parent] ?: continue
            entries[parent.key] = parent.copy(playlistCount = parent.playlistCount + child.playlistCount,
                playedAt = maxOf(parent.playedAt, child.playedAt))
        }
        nodes = entries
    }

    fun canAddFolder(parent: String?) = layout.rows.count { it.isFolder } < PlaylistLayout.MAX_FOLDERS &&
        (parent == null || layout.rows.any { it.key == parent && it.isFolder && it.depth < PlaylistLayout.MAX_DEPTH })

    fun children(parent: String?, sort: PlaylistSort, filter: PlaylistFilter, query: String,
        statuses: Map<String, PlaylistOfflineStatus>): List<PlaylistNode> {
        val needle = query.trim()
        val matches = mutableSetOf<String>()
        for (row in layout.rows.asReversed()) {
            val node = nodes.getValue(row.key)
            val included = when (filter) {
                PlaylistFilter.ALL -> true
                PlaylistFilter.SAVED -> statuses[node.summary?.id] == PlaylistOfflineStatus.Saved
                PlaylistFilter.RULES -> node.summary?.kind == PersonalPlaylistKind.DERIVED
            }
            if (node.key in matches || included && node.name.contains(needle, ignoreCase = true)) {
                matches += node.key
                node.parent?.let(matches::add)
            }
        }
        val siblings = nodes.values.filter { it.parent == parent && it.key in matches }
        if (sort == PlaylistSort.CUSTOM) return siblings
        val byName = naturalPlaylistOrder(siblings, PlaylistNode::name, PlaylistNode::key)
        return if (sort == PlaylistSort.NAME) byName else byName.sortedByDescending { it.playedAt }
    }
}

/** No detail fetch for list metadata. Repeated occurrences each contribute to the total. */
internal fun playlistDuration(summary: PersonalPlaylistSummary, detail: ReplicaPlaylist?): String? {
    if (summary.countState != PersonalCountState.EXACT || (summary.trackCount ?: 0L) <= 0) return null
    var ms = summary.durationMs
    if (ms <= 0) {
        if (detail == null || detail.invalidated || detail.revision != summary.revision ||
            summary.trackCount != detail.rows.size.toLong()) return null
        ms = 0L
        for (row in detail.rows) {
            val duration = row.track.durationMs
            if (duration <= 0 || duration > Long.MAX_VALUE - ms) return null
            ms += duration
        }
    }
    val minutes = ms / 60_000 + if (ms % 60_000 >= 30_000) 1 else 0
    return when {
        minutes == 0L -> "<1m"
        minutes < 60 -> "${minutes}m"
        else -> "${minutes / 60}h ${(minutes % 60).toString().padStart(2, '0')}m"
    }
}
