package dev.spofify.mobile.core.personal

import org.junit.Assert.*
import org.junit.Test

class PlaylistLayoutTest {
    private fun folder(id: Int, depth: Int = 0) = PlaylistLayoutRow("f:" + id.toString(16).padStart(32, '0'), depth, "Folder $id")
    private fun list(id: String, depth: Int = 0) = PlaylistLayoutRow("p:$id", depth)
    private val a = folder(1)
    private val b = folder(2, 1)
    private val c = folder(3)
    private val library = PlaylistLayout(7, listOf(a, list("one", 1), b, list("two", 2), c, list("three", 1), list("four")))

    @Test fun validatesPreorderKeysRowKindsAndBothQuotas() {
        fun valid(vararg rows: PlaylistLayoutRow) = PlaylistLayout(rows = rows.toList()).isValid()
        assertTrue(PlaylistLayout().isValid())
        assertTrue(library.isValid())
        assertFalse(library.copy(revision = -1).isValid())
        assertFalse(library.copy(revision = Long.MAX_VALUE).isValid())
        assertFalse(valid(b))
        assertFalse(valid(a, list("leaf", 2)))
        assertFalse(valid(a, list("leaf", 1), list("child", 2)))
        assertFalse(valid(list("leaf", -1)))
        assertFalse(valid(list("leaf"), a, list("leaf", 1)))
        assertFalse(valid(a, a.copy(depth = 1, name = "Same key")))
        assertFalse(valid(a.copy(name = null)))
        assertFalse(valid(list("leaf").copy(name = "Never a playlist title")))
        for (key in listOf("unknown", "f:", "f:" + "a".repeat(31), "f:" + "F".repeat(32), "f:" + "z".repeat(32))) {
            assertFalse(valid(a.copy(key = key)))
        }
        assertFalse(valid(list("")))
        assertFalse(valid(list("🎵".repeat(129))))
        assertFalse(valid(list("\udc00")))
        assertFalse(valid(list(" \n")))
        val folders = List(100) { folder(it) }
        val lists = List(100) { list("$it") }
        assertTrue(PlaylistLayout(rows = folders + lists).isValid())
        assertFalse(PlaylistLayout(rows = folders + folder(101)).isValid())
        assertFalse(PlaylistLayout(rows = lists + list("extra")).isValid())
        assertNull(PlaylistLayout(rows = folders).createFolder("Too many"))
    }

    @Test fun folderNamesCountScalarsNotUtf16AndEditsNormalizeOnlyTheName() {
        val name = "🎵".repeat(60)
        assertTrue(validFolderName(name))
        for (invalid in listOf("", " ", " leading", "trailing\u00a0", "x\u0000y", "x\u0085y", "\ud800", "\udc00", name + "a")) {
            assertFalse(validFolderName(invalid))
            assertFalse(library.copy(rows = listOf(a.copy(name = invalid))).isValid())
        }
        val created = requireNotNull(library.createFolder("  $name  ", b.key))
        assertEquals(7L, created.revision)
        val row = created.rows.single { it.name == name }
        assertTrue(row.key.matches(Regex("f:[0-9a-f]{32}")))
        assertEquals(2, row.depth)
        assertEquals(c, created.rows[created.rows.indexOf(row) + 1])
        val renamed = requireNotNull(created.renameFolder(row.key, "  New  "))
        assertEquals(row.copy(name = "New"), renamed.rows.single { it.key == row.key })
        assertEquals(library, renamed.dissolveFolder(row.key))
        assertNull(library.createFolder("    "))
        assertNull(library.createFolder("Trailing control\n"))
        assertNull(library.createFolder("New", "p:one"))
        assertNull(library.renameFolder(a.key, requireNotNull(a.name)))
        assertNull(library.renameFolder("p:one", "No"))
        assertNull(library.dissolveFolder("p:one"))
    }

    @Test fun materializationPrunesUnknownLeavesAndAppendsOnlyUnarrangedPlaylistsAtRoot() {
        fun summary(id: String, name: String) = PersonalPlaylistSummary(id, name, "", PersonalPlaylistKind.MANUAL,
            PersonalCountState.EXACT, 0, 0, PersonalPlaylistCapabilities(true, true, false, true, false, true, true), 1, "", "")
        val playlists = listOf(summary("z", "B"), summary("y", "A"), summary("one", "Z"), summary("x", "A"))
        val arranged = library.arranged(playlists)
        assertEquals(library.copy(rows = listOf(a, list("one", 1), b, c, list("x"), list("y"), list("z"))), arranged)
        assertEquals(arranged, library.arranged(playlists.reversed()))
        assertEquals(arranged, arranged.arranged(playlists))
        assertEquals(listOf(a, b, c), arranged.arranged(emptyList()).rows)
        assertEquals(7, library.rows.size)
        val mixed = listOf(summary("z", "Zulu"), summary("a", "alpha"), summary("b", "Alpha"),
            summary("music", "🎵"), summary("other", "\ue000"))
        assertEquals(listOf("a", "b", "z", "music", "other"), PlaylistLayout().arranged(mixed).rows.map { it.playlistId })
    }

    @Test fun moveReparentsWholeSubtreesRelativeToSiblingBoundariesAndDissolvePromotesInPlace() {
        val moved = requireNotNull(library.move(a.key, c.key, "p:three", after = true))
        assertEquals(library.copy(rows = listOf(c, list("three", 1), a.copy(depth = 1), list("one", 2),
            b.copy(depth = 2), list("two", 3), list("four"))), moved)
        assertEquals(library, moved.move(a.key, null, c.key))
        assertEquals(listOf(a, list("one", 1), b, list("two", 2), list("four", 1), c, list("three", 1)),
            library.move("p:four", a.key, b.key, after = true)?.rows)
        assertEquals(listOf(a, list("one", 1), c, list("three", 1), list("four"), b.copy(depth = 0), list("two", 1)),
            library.move(b.key, null)?.rows)
        assertEquals(listOf(list("one"), b.copy(depth = 0), list("two", 1), c, list("three", 1), list("four")),
            library.dissolveFolder(a.key)?.rows)
    }

    @Test fun rejectsCyclesMismatchedTargetsMissingKeysNoOpsAndExcessiveDepth() {
        assertNull(library.move(a.key, b.key))
        assertNull(library.move(a.key, a.key))
        assertNull(library.move(a.key, null, a.key))
        assertNull(library.move("p:one", c.key, "p:two"))
        assertNull(library.move("p:one", null, b.key))
        assertNull(library.move(b.key, "p:one"))
        assertNull(library.move(b.key, "absent"))
        assertNull(library.move(b.key, null, "absent"))
        assertNull(library.move("absent", null))
        assertNull(library.move(a.key, null, c.key))
        assertNull(library.move("p:four", null))
        val nested = PlaylistLayout(rows = (0..32).map { folder(it, it) } + folder(33) + list("leaf", 1))
        assertTrue(nested.isValid())
        assertFalse(nested.copy(rows = nested.rows.take(33) + list("leaf", 33)).isValid())
        assertNull(nested.createFolder("Too deep", folder(32).key))
        assertNull(nested.move(folder(33).key, folder(31).key)) // Moved folder fits; its child doesn't.
        assertNotNull(nested.move(folder(33).key, folder(30).key))
    }
}
