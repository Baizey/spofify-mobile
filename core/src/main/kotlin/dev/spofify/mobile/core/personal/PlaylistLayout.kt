package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.playback.MAX_SAFE_INTEGER
import java.util.UUID
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable

@Serializable
data class PlaylistLayoutRow(val key: String, val depth: Int, val name: String? = null) {
    val isFolder get() = key.startsWith("f:")
    val playlistId get() = if (key.startsWith("p:")) key.substring(2) else null
}

private val folderKey = Regex("f:[0-9a-f]{32}")

private fun String.validLayoutText() = isNotEmpty() && this == trim() &&
    codePoints().noneMatch { Character.isISOControl(it) || it in 0xd800..0xdfff }

fun validFolderName(name: String): Boolean = name.codePointCount(0, name.length) <= 60 && name.validLayoutText()

// Trim surrounding spaces without silently accepting a control character such as a newline.
private fun String.folderTitle() = trim { it.isWhitespace() && !it.isISOControl() }

/** Preorder of the account's custom order. Edits keep the expected revision; only Go advances it. */
@Serializable
data class PlaylistLayout(
    @Required val revision: Long = 0,
    @Required val rows: List<PlaylistLayoutRow> = emptyList(),
) {
    fun isValid(): Boolean {
        if (revision !in 0..MAX_SAFE_INTEGER || rows.size > MAX_FOLDERS + AccountPersonalReplica.PLAYLIST_QUOTA) return false
        val keys = hashSetOf<String>()
        var folders = 0
        var nextMax = 0
        for (row in rows) {
            if (!keys.add(row.key) || row.depth !in 0..minOf(nextMax, MAX_DEPTH)) return false
            if (row.isFolder) {
                if (!folderKey.matches(row.key) || row.name == null || !validFolderName(row.name)) return false
                folders++
            } else {
                val id = row.playlistId ?: return false
                if (row.name != null || !id.validLayoutText() || id.encodeToByteArray().size > 512) return false
            }
            nextMax = row.depth + if (row.isFolder) 1 else 0
        }
        return folders <= MAX_FOLDERS && rows.size - folders <= AccountPersonalReplica.PLAYLIST_QUOTA
    }

    // A first proposal may have rows at revision zero; a confirmed order never does.
    internal fun validConfirmation() = isValid() && (revision > 0 || rows.isEmpty())

    internal fun restrictTo(ids: Set<String>) = copy(rows = rows.filter { it.isFolder || it.playlistId in ids })

    /** Materialize the editable custom order from account membership, never from a filtered/sorted view. */
    fun arranged(playlists: List<PersonalPlaylistSummary>): PlaylistLayout {
        val missing = playlists.associateByTo(mutableMapOf()) { it.id }
        val arranged = rows.filterTo(mutableListOf()) { it.isFolder || missing.remove(it.playlistId) != null }
        // Match the desktop custom tail, independent of the device locale and the Name projection.
        missing.values.sortedWith(compareBy({ it.name.lowercase() }, { it.id }))
            .mapTo(arranged) { PlaylistLayoutRow("p:${it.id}", 0) }
        return copy(rows = arranged)
    }

    /** Move a whole subtree. A null parent is root; a null target appends among the parent's children. */
    fun move(key: String, parentKey: String?, targetKey: String? = null, after: Boolean = false): PlaylistLayout? {
        val start = rows.indexOfFirst { it.key == key }
        if (start < 0) return null
        val end = rows.subtreeEnd(start)
        val remaining = rows.toMutableList().apply { subList(start, end).clear() }
        // Resolving both keys after removal also rejects dropping on or inside the moved subtree.
        return insert(remaining, rows.subList(start, end), parentKey, targetKey, after)
    }

    fun createFolder(name: String, parentKey: String? = null): PlaylistLayout? {
        val key = "f:" + UUID.randomUUID().toString().replace("-", "")
        return insert(rows.toMutableList(), listOf(PlaylistLayoutRow(key, 0, name.folderTitle())), parentKey, null, false)
    }

    fun renameFolder(key: String, name: String): PlaylistLayout? = edited(rows.map {
        if (it.key == key && it.isFolder) it.copy(name = name.folderTitle()) else it
    })

    fun dissolveFolder(key: String): PlaylistLayout? {
        val start = rows.indexOfFirst { it.key == key && it.isFolder }
        if (start < 0) return null
        val end = rows.subtreeEnd(start)
        return edited(rows.toMutableList().apply {
            for (i in start + 1 until end) this[i] = this[i].copy(depth = this[i].depth - 1)
            removeAt(start)
        })
    }

    private fun insert(remaining: MutableList<PlaylistLayoutRow>, subtree: List<PlaylistLayoutRow>,
        parentKey: String?, targetKey: String?, after: Boolean): PlaylistLayout? {
        val parent = remaining.indexOfFirst { it.key == parentKey && it.isFolder }
        if (parentKey != null && parent < 0) return null
        val depth = if (parent < 0) 0 else remaining[parent].depth + 1
        val end = if (parent < 0) remaining.size else remaining.subtreeEnd(parent)
        val slot = if (targetKey == null) end else {
            val target = remaining.indexOfFirst { it.key == targetKey }
            if (target !in parent + 1 until end || remaining[target].depth != depth) return null
            if (after) remaining.subtreeEnd(target) else target
        }
        val shift = depth - subtree.first().depth
        remaining.addAll(slot, subtree.map { it.copy(depth = it.depth + shift) })
        return edited(remaining)
    }

    private fun edited(next: List<PlaylistLayoutRow>) = copy(rows = next).takeIf { it != this && it.isValid() }

    private fun List<PlaylistLayoutRow>.subtreeEnd(start: Int): Int {
        var end = start + 1
        while (end < size && this[end].depth > this[start].depth) end++
        return end
    }

    companion object {
        const val MAX_DEPTH = 32
        const val MAX_FOLDERS = 100
    }
}
