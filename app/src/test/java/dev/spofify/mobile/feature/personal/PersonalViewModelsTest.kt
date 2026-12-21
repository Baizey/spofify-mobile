package dev.spofify.mobile.feature.personal

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.playback.RecentHistoryView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*

@OptIn(ExperimentalCoroutinesApi::class)
class PersonalViewModelsTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun cleanUp() { store.clear(); Dispatchers.resetMain() }
    private fun <T : ViewModel> keep(model: T) = model.also { store.put("model", it) }
    private val track = PersonalTrack("track", "track", "Song", true, PersonalCoverage(1, 1, 1))
    private val summary = PersonalPlaylistSummary("list", "Mix 2", "", PersonalPlaylistKind.MANUAL,
        PersonalCountState.EXACT, 2, 2, PersonalPlaylistCapabilities(true, true, false, true, false, true, true), 1, "", "")

    @Test fun interruptedSyncKeepsSavedListsReadableUntilEditsAreConfirmedAgain() = runTest(dispatcher) {
        val source = Source()
        val model = keep(PlaylistsViewModel(source))
        val snapshot = PersonalSnapshot(listOf(summary), emptyList())
        source.replica.receiveSnapshot(snapshot)
        source.replica.receiveUnavailable()
        runCurrent()
        assertTrue(model.state.value.syncing)
        assertFalse(model.state.value.canCreate)
        assertNull(model.state.value.message)
        assertEquals(summary.name, model.state.value.items.single().name)
        source.replica.receiveUnavailable(PersonalSyncIssue.UNAVAILABLE)
        runCurrent()
        assertFalse(model.state.value.syncing)
        assertFalse(model.state.value.canCreate)
        assertEquals("Playlists are read-only.", model.state.value.message)
        assertEquals(summary.name, model.state.value.items.single().name)
        source.replica.receiveSnapshot(snapshot)
        runCurrent()
        assertTrue(model.state.value.canCreate)
        assertFalse(model.state.value.syncing)
    }

    @Test fun selectionSurvivesRemoteRenameButNotARemovedOrReplacedDuplicate() = runTest(dispatcher) {
        val source = Source()
        val model = keep(PlaylistDetailViewModel(source, summary.id))
        val rows = listOf(PersonalManualEntry("first", 3, track), PersonalManualEntry("second", 8, track))
        source.replica.availability(true, emptySet())
        source.replica.receiveSnapshot(PersonalSnapshot(listOf(summary), emptyList()))
        assertTrue(source.replica.replaceDetail(source.replica.version(summary.id), summary, rows))
        runCurrent()
        val original = model.state.value
        val row = original.rows.last()
        val selection = PlaylistSongSelection(row.identity, row.track.id)
        val renamed = summary.copy(name = "New name", revision = 2)
        source.replica.receiveChange(PersonalChange(playlist = renamed))
        runCurrent()
        val current = model.state.value
        assertNotEquals(original.context, current.context)
        assertEquals(playlistContext(renamed), current.context)
        assertEquals("second", selection.resolve(current.rows)?.reference(current.context)?.entryId)
        assertNull(selection.resolve(current.rows.take(1)))
        assertNull(selection.resolve(listOf(row.copy(track = track.copy(id = "replacement")))))
    }

    @Test fun sheetsCannotSendAgainstRetiredAuthorityOrAnOlderRevision() = runTest(dispatcher) {
        val source = Source()
        val model = keep(PlaylistDetailViewModel(source, summary.id))
        val snapshot = PersonalSnapshot(listOf(summary), emptyList())
        val rows = listOf(PersonalManualEntry("first", 3, track), PersonalManualEntry("second", 8, track))
        source.replica.receiveSnapshot(snapshot)
        source.replica.replaceDetail(source.replica.version(summary.id), summary, rows)
        runCurrent()
        val original = requireNotNull(model.state.value.summary)
        val oldRow = model.state.value.rows.first()
        source.replica.receiveUnavailable()
        assertFalse(model.rename(original, "Old", "Description"))
        assertFalse(model.delete(original))
        assertFalse(model.remove(oldRow))
        val fresh = summary.copy(name = "Later", revision = 2)
        source.replica.receiveSnapshot(snapshot.copy(playlists = listOf(fresh)))
        runCurrent()
        assertFalse(model.state.value.canRename(original))
        assertFalse(model.state.value.canDelete(original))
        assertFalse(model.state.value.canRemoveEntries)
        assertFalse(model.rename(original, "Old", "Description"))
        assertFalse(model.delete(original))
        assertFalse(model.remove(oldRow))
        assertTrue(source.commands.isEmpty())
        assertTrue(model.rename(fresh, "New", ""))
        source.replica.replaceDetail(source.replica.version(summary.id), fresh, rows)
        assertTrue(model.remove(oldRow))
        assertEquals(listOf("renamePlaylist", "removeEntry"), source.commands.map { it.type })
    }

    @Test fun listUsesOnlyTheReplicaAndDoesNotInventUnconfirmedEdits() = runTest(dispatcher) {
        val source = Source()
        source.replica.receiveSnapshot(PersonalSnapshot(listOf(summary.copy(id = "other", name = "Mix 10"), summary), emptyList()))
        val model = keep(PlaylistsViewModel(source, manualOnly = true))
        model.refresh()
        model.create("Not yet saved", "")
        runCurrent()
        assertEquals(1, source.accountRefreshes)
        assertEquals(listOf("Mix 2", "Mix 10"), model.state.value.items.map { it.name })
        assertEquals(PersonalIntent("createPlaylist", name = "Not yet saved", description = ""), source.commands.single())
        model.add(track.id, summary)
        assertEquals(PersonalIntent("addEntry", playlistId = summary.id, trackId = track.id), source.commands.last())
    }

    @Test fun stalePickerCannotAddAfterAccessLossOrDisconnect() = runTest(dispatcher) {
        val source = Source()
        val snapshot = PersonalSnapshot(listOf(summary), emptyList())
        source.replica.receiveSnapshot(snapshot)
        val model = keep(PlaylistsViewModel(source, manualOnly = true))
        runCurrent()
        val shown = model.state.value.items.single()
        source.replica.receiveSnapshot(PersonalSnapshot(listOf(summary.copy(
            capabilities = summary.capabilities.copy(addTracks = false))), emptyList()))
        model.add(track.id, shown)
        source.replica.receiveSnapshot(snapshot)
        source.replica.disconnected()
        model.add(track.id, shown)
        assertTrue(source.commands.isEmpty())
    }

    @Test fun onlyAcceptedDetailBecomesLoadedAndTheExactDerivedDuplicateHasPlaybackIdentity() = runTest(dispatcher) {
        val source = Source()
        val model = keep(PlaylistDetailViewModel(source, summary.id))
        model.watch().use {
            assertEquals(summary.id, source.watched)
            val derived = summary.copy(kind = PersonalPlaylistKind.DERIVED, evaluationState = PersonalEvaluationState.READY)
            source.replica.receiveSnapshot(PersonalSnapshot(listOf(derived), emptyList()))
            runCurrent()
            assertFalse(model.state.value.loaded)
            source.replica.availability(true, emptySet())
            val rows = listOf(PersonalManualEntry("first", 3, track), PersonalManualEntry("second", 8, track))
            source.replica.replaceDetail(source.replica.version(summary.id), derived, rows)
            runCurrent()
            val state = model.state.value
            assertEquals(listOf("first", "second"), state.rows.map { it.identity })
            assertEquals("second", state.rows.last().reference(state.context)?.occurrenceId)
            source.replica.receiveChange(PersonalChange(deleted = summary.id))
            runCurrent()
            assertTrue(model.state.value.deleted)
            assertNull(model.state.value.context)
        }
        assertNull(source.watched)
    }

    @Test fun pendingRulesAreNotPresentedAsAnEmptyPlaylistAndStoredRowsAreNotOnlineActions() = runTest(dispatcher) {
        val source = Source()
        source.replica.availability(true, emptySet())
        val model = keep(PlaylistDetailViewModel(source, summary.id))
        val pending = summary.copy(kind = PersonalPlaylistKind.DERIVED, countState = PersonalCountState.PENDING,
            evaluationState = PersonalEvaluationState.PENDING, trackCount = null, availableCount = null)
        source.replica.receiveSnapshot(PersonalSnapshot(listOf(pending), emptyList()))
        source.replica.replaceDetail(source.replica.version(summary.id), pending, emptyList())
        runCurrent()
        assertFalse(model.state.value.loaded)
        assertFalse(model.state.value.showEmpty)
        assertNull(model.state.value.context)
        val stale = pending.copy(countState = PersonalCountState.STALE, evaluationState = PersonalEvaluationState.ERROR,
            trackCount = 1, availableCount = 1)
        source.replica.replaceDetail(source.replica.version(summary.id), stale, listOf(PersonalManualEntry("stored", 0, track)))
        runCurrent()
        assertEquals(listOf("stored"), model.state.value.rows.map { it.identity })
        assertFalse(model.state.value.showEmpty)
        assertFalse(model.state.value.canSaveOnline)
        assertEquals(false, model.state.value.summary?.capabilities?.play)
        val ready = stale.copy(countState = PersonalCountState.EXACT, evaluationState = PersonalEvaluationState.READY,
            trackCount = 0, availableCount = 0)
        source.replica.replaceDetail(source.replica.version(summary.id), ready, emptyList())
        runCurrent()
        assertTrue(model.state.value.showEmpty)
        assertTrue(model.state.value.canSaveOnline)
        val acceptedAt = source.replica.snapshots.value.details.getValue(summary.id).refreshedAt
        source.replica.receiveSnapshot(PersonalSnapshot(listOf(pending), emptyList()))
        runCurrent()
        assertFalse(model.state.value.showEmpty)
        assertFalse(model.state.value.canSaveOnline)
        assertEquals(acceptedAt, source.replica.snapshots.value.details.getValue(summary.id).refreshedAt)
    }

    @Test fun onlyConfirmedAudioAndVerifiedOfflineMissesBadgePlaylistRows() = runTest(dispatcher) {
        val source = Source()
        val replica = source.replica
        val model = keep(PlaylistDetailViewModel(source, summary.id))
        val list = summary.copy(availableCount = 1)
        val rows = listOf(PersonalManualEntry("first", 0, track),
            PersonalManualEntry("second", 1, track.copy(id = "silent", hasAudio = false)))
        fun labels(offline: Boolean = false, downloaded: Boolean? = false): List<String?> {
            runCurrent()
            val state = model.state.value
            return state.rows.map { state.availability(it, offline, downloaded) }
        }
        val clear = listOf(null, null)
        val snapshot = PersonalSnapshot(listOf(list), emptyList())
        replica.receiveSnapshot(snapshot)
        assertTrue(replica.replaceDetail(replica.version(list.id), list, rows))
        // Account data can arrive before playback connects or storage finishes opening.
        assertEquals(clear, labels())
        assertEquals(clear, labels(offline = true, downloaded = null))
        assertEquals(clear, labels(offline = true, downloaded = true))
        assertEquals(listOf("Not downloaded", "Not downloaded"), labels(offline = true))
        replica.availability(true, emptySet())
        assertEquals(clear, labels(downloaded = null))
        assertEquals(listOf(null, "Unavailable"), labels())
        replica.availability(true, setOf("silent"))
        assertEquals(clear, labels())
        replica.availability(true, emptySet())
        replica.receiveUnavailable()
        assertEquals(clear, labels())
        assertTrue(model.state.value.rows.none { it.track.hasAudio })
        replica.receiveSnapshot(snapshot)
        assertEquals(listOf(null, "Unavailable"), labels())
        replica.receiveSnapshot(PersonalSnapshot(listOf(list.copy(revision = 2)), emptyList()))
        assertEquals(clear, labels())
    }

    @Test fun recentUsesItsDedicatedReadAndDistinguishesUnknownFromEmpty() = runTest(dispatcher) {
        val source = Source()
        val model = keep(RecentViewModel(source))
        runCurrent()
        assertNull(model.state.value.items)
        assertFalse(source.recentWatched)
        model.watch().use {
            assertTrue(source.recentWatched)
            val play = PersonalHistoryEntry("one", "2026-01-01T00:00:00Z", track)
            source.recent.value = RecentHistoryView(listOf(play), ready = true, syncIssue = PersonalSyncIssue.RETRYING)
            runCurrent()
            assertEquals(listOf(play), model.state.value.items)
            assertNull(model.state.value.error)
            source.recent.value = RecentHistoryView(listOf(play), ready = true, updateFailed = true)
            runCurrent()
            assertEquals(listOf(play), model.state.value.items)
            assertEquals("Couldn’t update Recent.", model.state.value.error)
            source.recent.value = RecentHistoryView(ready = true, syncIssue = PersonalSyncIssue.UNAVAILABLE)
            runCurrent()
            assertEquals("Recent unavailable.", model.state.value.error)
            source.recent.value = RecentHistoryView(emptyList(), ready = true)
            runCurrent()
            assertEquals(emptyList<PersonalHistoryEntry>(), model.state.value.items)
        }
        assertFalse(source.recentWatched)
    }

    private class Source : LivePersonal {
        override val replica = AccountPersonalReplica().apply { restore(PersonalCacheSnapshot()) }
        override val recent = MutableStateFlow(RecentHistoryView())
        var recentWatched = false
        override fun watchRecent(): AutoCloseable { recentWatched = true; return AutoCloseable { recentWatched = false } }
        var accountRefreshes = 0
        var watched: String? = null
        val commands = mutableListOf<PersonalIntent>()
        override fun refreshAccount() { accountRefreshes++ }
        override fun command(intent: PersonalIntent) = commands.add(intent)
        override fun watch(id: String): AutoCloseable { watched = id; return AutoCloseable { watched = null } }
    }
}
