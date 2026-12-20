package dev.spofify.mobile.feature.personal

import androidx.lifecycle.ViewModelStore
import dev.spofify.mobile.R
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.playback.PlaylistOfflineStatus
import dev.spofify.mobile.playback.RecentHistoryView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistLibraryTest {
    private val summer = "f:" + "a".repeat(32)
    private val night = "f:" + "b".repeat(32)
    private val roots = listOf("p:beta", summer, "p:alpha")
    private val alpha = PersonalPlaylistSummary("alpha", "Mix 2", "", PersonalPlaylistKind.MANUAL, PersonalCountState.EXACT,
        2, 2, PersonalPlaylistCapabilities(true, true, false, true, false, true, true), 1, "", "")
    private val beta = alpha.copy(id = "beta", name = "Mix 10")
    private val rules = alpha.copy(id = "rules", name = "Songs", kind = PersonalPlaylistKind.DERIVED,
        evaluationState = PersonalEvaluationState.READY)
    private val items = listOf(alpha, beta, rules)
    private val layout = PlaylistLayout(7, listOf(PlaylistLayoutRow("p:beta", 0), PlaylistLayoutRow(summer, 0, "Summer"),
        PlaylistLayoutRow(night, 1, "Night"), PlaylistLayoutRow("p:rules", 2)))
    private val view = PersonalReplicaView(connected = true, playlists = items, layout = layout,
        playlistPlayedAt = mapOf("rules" to 25L, "alpha" to 15L, "beta" to 15L))

    @Test fun projectionsSortSiblingsOnlyAndKeepNestedMatchesAndEmptyFolders() {
        val library = PlaylistLibrary(view)
        fun keys(sort: PlaylistSort, filter: PlaylistFilter = PlaylistFilter.ALL, query: String = "") =
            library.children(null, sort, filter, query, mapOf("rules" to PlaylistOfflineStatus.Saved,
                "beta" to PlaylistOfflineStatus.Failed)).map { it.key }
        assertEquals(roots, keys(PlaylistSort.CUSTOM))
        assertEquals(listOf("p:alpha", "p:beta", summer), keys(PlaylistSort.NAME))
        assertEquals(listOf(summer, "p:alpha", "p:beta"), keys(PlaylistSort.RECENT))
        assertEquals(listOf(summer), keys(PlaylistSort.CUSTOM, PlaylistFilter.SAVED, "SON"))
        assertEquals(listOf(summer), keys(PlaylistSort.NAME, PlaylistFilter.RULES))
        assertEquals(emptyList<String>(), keys(PlaylistSort.RECENT, PlaylistFilter.RULES, "mix"))
        assertEquals(listOf(summer), keys(PlaylistSort.CUSTOM, query = "night"))
        assertEquals(1, library.nodes.getValue(summer).playlistCount)
        assertEquals(25L, library.nodes.getValue(summer).playedAt)
        assertEquals(layout.arranged(items), library.layout)
        val removed = PlaylistLibrary(view.copy(playlists = listOf(alpha, beta)))
        assertEquals(0, removed.nodes.getValue(summer).playlistCount)
        assertEquals(0L, removed.nodes.getValue(summer).playedAt)
        assertFalse("p:rules" in removed.nodes)
        assertEquals(listOf(night), removed.children(summer, PlaylistSort.NAME, PlaylistFilter.ALL, "", emptyMap()).map { it.key })
    }

    @Test fun exactDurationUsesSummaryThenCompleteMatchingOccurrencesWithoutGuessing() {
        val track = PersonalTrack("track", "t", "Repeated", true, PersonalCoverage(1, 1, 1), durationMs = 1_800_000)
        val rows = listOf(PersonalManualEntry("1", 1, track), PersonalManualEntry("2", 2, track))
        val detail = ReplicaPlaylist(1, rows)
        assertEquals("1h 00m", playlistDuration(alpha, detail))
        assertNull(playlistDuration(alpha, detail.copy(invalidated = true)))
        assertNull(playlistDuration(alpha, detail.copy(revision = 2)))
        assertNull(playlistDuration(alpha, detail.copy(rows = rows.take(1))))
        assertNull(playlistDuration(alpha, detail.copy(rows = listOf(rows.first(), rows.last().copy(track = track.copy(durationMs = 0))))))
        val summary = alpha.copy(durationMs = 90_000)
        assertEquals("2m", playlistDuration(summary, detail))
        assertEquals("2m", playlistDuration(summary, null))
        assertNull(playlistDuration(summary.copy(trackCount = 0), null))
        assertNull(playlistDuration(summary.copy(countState = PersonalCountState.STALE), detail))
    }

    @Test fun readyRulesMayRequestOccurrencesButFailedDisconnectedAndStaleRowsAreNotLiveActions() {
        val source = Source()
        source.replica.availability(true, emptySet())
        source.replica.receiveSnapshot(PersonalSnapshot(listOf(rules), emptyList()))
        val projected = source.replica.view.value.playlists.single()
        assertFalse(projected.capabilities.play)
        assertTrue(source.canStart(projected, offline = false))
        assertFalse(source.canStart(projected, offline = true))
        assertFalse(source.canStart(projected.copy(revision = 2), offline = false))
        source.replica.detailFailed(projected.id)
        assertFalse(source.canStart(projected, offline = false))
        source.replica.disconnected()
        assertFalse(source.canStart(projected, offline = false))
    }

    @Test fun stableArtworkMatchesDesktopFixtureSeeds() {
        assertEquals(R.drawable.playlist_waves, playlistScenery("fixture-manual"))
        assertEquals(R.drawable.playlist_shapes, playlistScenery("fixture-rules"))
    }

    @Test fun keyboardAndTouchPlacementShareBottomFirstOrderAndCancelNeverDispatches() {
        val library = PlaylistLibrary(view)
        val writes = mutableListOf<PlaylistLayout>()
        fun order(folder: PlaylistNode? = null) = PlaylistOrder(library.layout, folder, library.nodes[folder?.parent],
            library.children(folder?.key, PlaylistSort.CUSTOM, PlaylistFilter.ALL, "", emptyMap())) { next, _, _ -> writes += next }
        val editor = order()
        val row = library.nodes.getValue("p:beta")
        editor.lift(row)
        editor.aim(-1)
        assertEquals(Placement.INSIDE, editor.target?.placement)
        editor.cancel()
        assertTrue(writes.isEmpty())
        editor.lift(row)
        editor.aim(-2)
        assertEquals(Placement.ABOVE, editor.target?.placement)
        editor.place()
        assertEquals(listOf(summer, "p:beta", "p:alpha"), writes.single().rows.filter { it.depth == 0 }.map { it.key })
        editor.lift(row)
        editor.place(OrderTarget(library.nodes.getValue(summer), Placement.INSIDE))
        assertEquals(1, writes.last().rows.single { it.key == row.key }.depth)
        val child = order(library.nodes.getValue(night))
        child.lift(library.nodes.getValue("p:rules"))
        child.aim(-1)
        assertEquals(Placement.PARENT, child.target?.placement)
        child.place()
        assertEquals(1, writes.last().rows.single { it.key == "p:rules" }.depth)
    }

    @Test fun editsWaitForServerAndUndoIsFencedByTheConfirmedRevision() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val source = Source()
        val snapshot = PersonalSnapshot(items, emptyList(), layout = layout)
        try {
            source.replica.receiveSnapshot(snapshot)
            val model = PlaylistsViewModel(source).also { store.put("library", it) }
            runCurrent()
            val before = model.state.value.library.layout
            val proposal = requireNotNull(before.move("p:alpha", summer))
            assertTrue(model.editLayout(proposal, "Moved"))
            assertFalse(model.editLayout(proposal, "Moved"))
            assertEquals(PersonalIntent("setPlaylistLayout", layout = proposal), source.commands.single())
            assertTrue(model.state.value.savingLayout)
            assertEquals(before, model.state.value.library.layout)
            source.replica.receiveChange(PersonalChange(layout = proposal.copy(revision = 8)))
            runCurrent()
            assertFalse(model.state.value.savingLayout)
            val notice = requireNotNull(model.state.value.notice)
            model.undo(notice)
            assertEquals(before.copy(revision = 8), source.commands.last().layout)
            // A conflicting snapshot replaces the view but cannot be undone or replayed.
            source.replica.receiveSnapshot(snapshot.copy(layout = layout.copy(revision = 9)))
            runCurrent()
            assertNull(model.state.value.notice?.undo)
            model.undo(notice)
            assertFalse(model.editLayout(proposal, "Stale"))
            val fresh = model.state.value.library.layout
            source.replica.disconnected()
            assertFalse(model.editLayout(fresh.createFolder("Offline"), "Created"))
            runCurrent()
            assertEquals(fresh, model.state.value.library.layout)
            assertFalse(model.state.value.canEditLayout)
            source.replica.receiveSnapshot(snapshot.copy(layout = layout.copy(revision = 9)))
            runCurrent()
            assertTrue(model.editLayout(fresh.renameFolder(night, "Dusk"), "Renamed"))
            advanceUntilIdle()
            assertFalse(model.state.value.savingLayout)
            assertEquals(fresh, model.state.value.library.layout)
            assertEquals(3, source.commands.size)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    private class Source : LivePersonal {
        override val replica = AccountPersonalReplica().apply { restore(PersonalCacheSnapshot()) }
        override val recent = MutableStateFlow(RecentHistoryView())
        val commands = mutableListOf<PersonalIntent>()
        override fun command(intent: PersonalIntent) = commands.add(intent)
        override fun watch(id: String) = AutoCloseable {}
        override fun watchRecent() = AutoCloseable {}
        override fun refreshAccount() = Unit
    }
}
