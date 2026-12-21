package dev.spofify.mobile.feature.library

import androidx.lifecycle.ViewModelStore
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.search.*
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SearchFilterTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val remote = Api()
    private lateinit var model: SearchViewModel

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        model = SearchViewModel(remote).also { store.put("search", it) }
    }

    @After fun tearDown() {
        store.clear()
        Dispatchers.resetMain()
    }

    @Test fun filtersSearchTheWholeCatalogAndRestoreTheirOwnPrefixAndCursor() = runTest(dispatcher) {
        remote.first = { kind ->
            if (kind == null) page(MusicKind.TRACK, "mixed", "more-all")
            else page(kind, "not-in-mixed-page", "more-artists")
        }
        remote.nextPage = { cursor ->
            if (cursor == "more-all") page(MusicKind.ALBUM, "last-album", total = 2)
            else page(MusicKind.ARTIST, "last-artist", total = 2)
        }
        model.query(" Vera ")
        advanceUntilIdle()
        model.filter(MusicKind.ARTIST)
        model.filter(MusicKind.ARTIST)
        advanceUntilIdle()
        assertEquals(" Vera ", model.state.value.query)
        assertEquals("not-in-mixed-page", model.state.value.items.single().id)
        model.more()
        advanceUntilIdle()
        val artists = model.state.value
        model.filter(null)
        assertEquals("more-all", model.state.value.nextCursor)
        model.more()
        advanceUntilIdle()
        assertEquals(listOf("mixed", "last-album"), model.state.value.items.map { it.id })
        model.filter(MusicKind.ARTIST)
        assertEquals(artists, model.state.value)
        assertEquals(listOf("Vera" to null, "Vera" to MusicKind.ARTIST), remote.calls)
        assertEquals(listOf("more-artists", "more-all"), remote.cursors)
    }

    @Test fun debouncePauseAndFreshIntentNeverReadAnObsoleteScope() = runTest(dispatcher) {
        model.query("Vera")
        advanceTimeBy(150)
        model.filter(MusicKind.ALBUM)
        advanceTimeBy(299)
        assertTrue(remote.calls.isEmpty())
        model.pause()
        model.filter(MusicKind.TRACK)
        advanceUntilIdle()
        assertTrue(remote.calls.isEmpty())
        model.resume()
        advanceUntilIdle()
        assertEquals(listOf("Vera" to MusicKind.TRACK), remote.calls)
        model.query("")
        assertEquals(MusicKind.TRACK, model.state.value.filter)
        model.query("Vera")
        model.pause()
        model.fresh()
        model.resume()
        advanceUntilIdle()
        assertNull(model.state.value.filter)
        assertTrue(model.state.value.query.isEmpty())
        assertEquals(1, remote.calls.size)
        model.query("Vera")
        advanceUntilIdle()
        assertEquals("Vera" to null, remote.calls.last())
    }

    @Test fun delayedMixedPageCannotReplaceAFilteredPageAndSourceSwitchDropsAllParkedPages() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        remote.first = { kind ->
            if (kind == null) withContext(NonCancellable) { gate.await() }
            page(kind ?: MusicKind.TRACK, "remote")
        }
        model.query("Vera")
        advanceTimeBy(301)
        model.filter(MusicKind.ALBUM)
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(MusicKind.ALBUM, model.state.value.items.single().kind)
        model.filter(MusicKind.ARTIST)
        advanceUntilIdle()
        val device = Api()
        model.bind(device, device = true)
        runCurrent()
        assertTrue(model.state.value.device)
        assertEquals(MusicKind.ARTIST, model.state.value.filter)
        model.filter(MusicKind.ALBUM)
        runCurrent()
        assertEquals("local", model.state.value.items.single().id)
        model.query("North")
        runCurrent()
        model.filter(MusicKind.ARTIST)
        runCurrent()
        assertEquals(listOf("Vera" to MusicKind.ARTIST, "Vera" to MusicKind.ALBUM,
            "North" to MusicKind.ALBUM, "North" to MusicKind.ARTIST), device.calls)
    }

    @Test fun cursorRebuildKeepsTheFilterAndRejectsAnOutOfScopeAppend() = runTest(dispatcher) {
        remote.first = { kind -> page(requireNotNull(kind), "album", if (remote.calls.size == 1) "old" else "new") }
        remote.nextPage = { cursor ->
            if (cursor == "old") throw SearchException(SearchErrorCode.SEARCH_EXPIRED)
            page(MusicKind.TRACK, "wrong-kind", total = 2)
        }
        model.filter(MusicKind.ALBUM)
        model.query("Vera")
        advanceUntilIdle()
        val prefix = model.state.value.items
        model.more()
        advanceUntilIdle()
        assertEquals(List(2) { "Vera" to MusicKind.ALBUM }, remote.calls)
        assertEquals(listOf("old", "new"), remote.cursors)
        assertEquals(prefix, model.state.value.items)
        assertEquals(SearchErrorCode.INVALID_RESPONSE, model.state.value.error)
    }

    @Test fun togglingFiltersCannotReplayAFailedContinuationOrSpendAnotherRecovery() = runTest(dispatcher) {
        remote.first = { kind -> page(kind ?: MusicKind.TRACK, "first", "cursor") }
        remote.nextPage = { throw SearchException(SearchErrorCode.CONNECTION_FAILED, transient = true) }
        model.query("Vera")
        advanceUntilIdle()
        model.more()
        runCurrent()
        model.filter(MusicKind.TRACK)
        advanceUntilIdle()
        assertEquals(1, remote.cursors.size)
        model.filter(null)
        advanceUntilIdle()
        assertEquals(SearchErrorCode.CONNECTION_FAILED, model.state.value.error)
        model.filter(MusicKind.TRACK)
        model.filter(null)
        model.more()
        advanceUntilIdle()
        assertEquals(2, remote.cursors.size)
        assertEquals(SearchErrorCode.CONNECTION_FAILED, model.state.value.error)
    }

    private class Api : SearchApi {
        val calls = mutableListOf<Pair<String, MusicKind?>>()
        val cursors = mutableListOf<String>()
        var first: suspend (MusicKind?) -> SearchPage = { page(it ?: MusicKind.TRACK, "local") }
        var nextPage: suspend (String) -> SearchPage = { error("Unexpected cursor") }
        override suspend fun search(query: String, kind: MusicKind?, limit: Int): SearchPage {
            calls += query to kind
            return first(kind)
        }
        override suspend fun next(cursor: String): SearchPage {
            cursors += cursor
            return nextPage(cursor)
        }
    }

    companion object {
        private fun page(kind: MusicKind, id: String, cursor: String? = null, total: Int = if (cursor == null) 1 else 2) =
            SearchPage(listOf(MusicItem(kind, id, id, emptyList(), "", "", "", 0, 0, kind == MusicKind.TRACK, 1, 1)),
                total, cursor, Instant.EPOCH)
    }
}
