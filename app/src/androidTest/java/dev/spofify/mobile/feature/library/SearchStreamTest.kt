package dev.spofify.mobile.feature.library

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import dev.spofify.mobile.core.library.Artist
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.core.search.*
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.feature.personal.OfflineHistoryPlayback
import dev.spofify.mobile.feature.personal.SongActionSource
import dev.spofify.mobile.playback.LocalCurrentTrackCue
import dev.spofify.mobile.playback.PLAYBACK_ACTION_UNAVAILABLE
import dev.spofify.mobile.playback.MiniPlayer
import java.io.File
import java.time.Instant
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class SearchStreamTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val artist = Artist("vera", "Vera North")
    private val track = MusicItem(MusicKind.TRACK, "Night Ferry", "Night Ferry", listOf(artist),
        "coast", "Glass Coast", "", 225_000, 1, true, 1, 1)
    private val ranked = listOf(
        track.copy(kind = MusicKind.ARTIST, id = artist.id, name = artist.name, artists = emptyList()),
        track,
        track.copy(kind = MusicKind.ALBUM, id = "coast", name = "Glass Coast"),
        track.copy(id = "In Bloom", name = "In Bloom", durationMs = 252_000),
        track.copy(id = "After Blue", name = "After Blue", durationMs = 178_000,
            artists = listOf(artist, Artist("", "Eli Moss"))),
    ) + (5..39).map { track.copy(id = "song-$it", name = "Song $it", durationMs = 240_000L + it * 1000) }
    private val calls = mutableListOf<Pair<String, MusicKind?>>()
    private val api = object : SearchApi {
        override suspend fun search(query: String, kind: MusicKind?, limit: Int): SearchPage {
            calls += query to kind
            if (query == "unavailable") throw SearchException(SearchErrorCode.SEARCH_UNAVAILABLE)
            val items = if (query == "missing") emptyList() else ranked.filter { kind == null || it.kind == kind }
            return SearchPage(items.take(limit), items.size, if (items.size > limit) kind?.name ?: "all" else null, Instant.EPOCH)
        }
        override suspend fun next(cursor: String): SearchPage {
            val items = ranked.filter { cursor == "all" || it.kind.name == cursor }
            return SearchPage(items.drop(25), items.size, null, Instant.EPOCH)
        }
    }
    private val model = SearchViewModel(api, initialQuery = "Vera North")
    private var focus by mutableIntStateOf(0)
    private var visible by mutableStateOf(true)
    private var opened: MusicItem? = null
    private var more: MusicItem? = null
    private lateinit var loader: ImageLoader
    private lateinit var player: OfflineHistoryPlayback
    private val downloads = setOf(track.id, "In Bloom")

    @After fun finish() {
        compose.runOnIdle { if (::player.isInitialized) player.close() }
        if (::loader.isInitialized) loader.shutdown()
    }

    private fun render(device: Boolean = false, large: Boolean = false) {
        loader = ImageLoader(compose.activity)
        player = compose.runOnIdle {
            if (device) model.bind(api, device = true)
            OfflineHistoryPlayback(downloads).also {
                check(it.playback.playTrack(PlaybackTrackReference(track.id)))
            }
        }
        compose.setContent {
            SpofifyTheme {
                val display = LocalDensity.current
                CompositionLocalProvider(LocalCurrentTrackCue provides player.playback.observe().currentTrackCue,
                    LocalDensity provides if (large) Density(display.density, 1.8f) else display) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Column(if (large) Modifier.wrapContentWidth().width(320.dp) else Modifier.fillMaxWidth()) {
                            val pages = rememberSaveableStateHolder()
                            Box(Modifier.weight(1f)) {
                                if (visible) pages.SaveableStateProvider("search") {
                                    SearchScreen(model, loader, focus, onOpen = { opened = it }, playback = player.playback,
                                        onMore = { more = it }, onNavigate = {}, verifiedDownloads = downloads)
                                }
                            }
                            if (!large) {
                                MiniPlayer(player.playback, loader, {}, {}, {})
                                MusicNavigationBar(MusicTab.SEARCH) { if (it == MusicTab.SEARCH) focus++ }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun action(title: String) = compose.onNodeWithContentDescription("More actions for $title")
    private fun field(label: String = "Search music") = compose.onNodeWithContentDescription(label)
    private fun chip(label: String) = compose.onNode((hasText(label) or hasContentDescription(label)) and hasClickAction())
    private fun filterButtons() = listOf("Tracks", "Albums", "Artists").map {
        chip(it).assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
    }
    private fun assertUnfiltered() {
        chip("All").assertDoesNotExist()
        filterButtons().forEach { it.assertIsNotSelected() }
        assertNull(model.state.value.filter)
    }
    private fun back() = compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
    private fun capture(state: String) {
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, "search-stream-$state.png").outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun bestMatchIsByTheFieldAndFilterBackAndDetailReturnRestoreTheScrolledPrefix() {
        render()
        val filters = filterButtons()
        val bounds = filters.map { it.assertHeightIsAtLeast(48.dp).fetchSemanticsNode().boundsInRoot }
        assertUnfiltered()
        bounds.zipWithNext().forEach { (left, right) ->
            assertTrue(left.right <= right.left)
            assertEquals(left.center.y, right.center.y, 1f)
        }
        val rows = ranked.take(3).map { action(it.name).assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
        assertTrue(rows[2].bottom <= rows[1].top && rows[1].bottom <= rows[0].top)
        assertTrue(rows.first().bottom <= bounds.first().top)
        assertTrue(bounds.first().bottom <= field().fetchSemanticsNode().boundsInRoot.top)
        compose.onNode(hasText("Night Ferry") and hasText("3:45") and hasText("Vera North"))
            .assert(hasStateDescription("Playing") or hasStateDescription("Current track"))
        capture("results")
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(19)
        compose.waitUntil(5_000) { model.state.value.items.size == ranked.size }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(26)
        val anchor = action("Song 26").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        chip("Albums").performClick().assertIsSelected()
        compose.waitUntil(5_000) { model.state.value.items.singleOrNull()?.kind == MusicKind.ALBUM }
        field("Search albums").assertTextContains("Vera North")
        assertEquals(bounds, filters.map { it.fetchSemanticsNode().boundsInRoot })
        compose.onNodeWithText("Glass Coast").performClick()
        compose.runOnIdle {
            assertEquals(ranked[2], opened)
            visible = false
        }
        field("Search albums").assertDoesNotExist()
        compose.runOnIdle { visible = true }
        chip("Albums").assertIsSelected()
        back()
        assertUnfiltered()
        assertEquals(anchor, action("Song 26").fetchSemanticsNode().boundsInRoot)
        chip("Albums").performClick().assertIsSelected().performClick()
        assertUnfiltered()
        field().assertTextContains("Vera North")
        assertEquals(ranked, model.state.value.items)
        assertEquals(listOf("Vera North" to null, "Vera North" to MusicKind.ALBUM), calls)
        back()
        compose.onNodeWithText("Search your music").assertIsDisplayed()
        capture("empty")
    }

    @Test fun explicitSearchResetsScopeAndTextWhileFilterChangesKeepTheEditingFieldFocused() {
        focus = 1
        render()
        field().assertIsFocused()
        compose.runOnIdle { assertTrue(calls.isEmpty()) }
        chip("Tracks").performClick().assertIsSelected()
        field("Search tracks").assertIsFocused().performTextInput("Vera")
        chip("Tracks").performClick()
        assertUnfiltered()
        field().assertIsFocused().assertTextContains("Vera")
        chip("Tracks").performClick().assertIsSelected()
        chip("Artists").performClick().assertIsSelected()
        chip("Tracks").assertIsNotSelected()
        field("Search artists").assertIsFocused().assertTextContains("Vera")
        compose.waitUntil(5_000) { model.state.value.items.singleOrNull()?.kind == MusicKind.ARTIST }
        capture("typing")
        field("Search artists").performImeAction()
        field("Search artists").assertIsNotFocused()
        compose.onNodeWithContentDescription("Clear search").performClick()
        field("Search artists").assertIsFocused().performTextInput("North")
        field("Search artists").assertIsFocused().assertTextContains("North")
        field("Search artists").performImeAction()
        compose.onNode(hasText("Search") and hasClickAction()).performClick()
        assertUnfiltered()
        field().assertIsFocused()
        compose.onNodeWithContentDescription("Clear search").assertDoesNotExist()
        compose.runOnIdle { assertEquals("", model.state.value.query) }
    }

    @Test fun queueActionsFollowVerifiedInventoryAndReportARejectedDispatch() {
        loader = ImageLoader(compose.activity)
        player = compose.runOnIdle { OfflineHistoryPlayback(emptySet()) }
        val source = SongActionSource()
        var verified by mutableStateOf<Set<String>?>(null)
        val notices = mutableListOf<String?>()
        compose.setContent {
            SpofifyTheme {
                if (visible) MusicActionsSheet(MusicActionSelection(track), player.playback, source, loader,
                    {}, verified, notices::add) { visible = false }
            }
        }
        compose.onNodeWithText("Add to queue").assertIsNotEnabled()
        compose.onNodeWithText("Play next").assertIsNotEnabled()
        // The resolver can still reject a download removed after the inventory snapshot.
        compose.runOnIdle { verified = downloads }
        compose.onNodeWithText("Add to queue").assertIsEnabled()
        compose.onNodeWithText("Play next").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertFalse(visible)
            assertEquals(PLAYBACK_ACTION_UNAVAILABLE, notices.single())
            assertTrue(player.order().isEmpty())
        }
    }

    @Test fun deviceQueueSwipeKeepsPlaybackAndRowActionsSeparate() {
        render(device = true)
        compose.onNodeWithContentDescription("Pin a playlist").assertDoesNotExist()
        compose.onNodeWithText("In Bloom").performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { player.order().size == 2 }
        compose.runOnIdle {
            assertEquals(listOf("Night Ferry", "In Bloom"), player.order())
            assertEquals(track.id, player.playback.presentation.queue?.current?.id)
            assertNull(opened)
            assertNull(more)
        }
        action("In Bloom").performClick()
        compose.onNodeWithText("Vera North, Eli Moss", useUnmergedTree = true)
            .assert(hasClickAction().not()).performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(ranked[3], more)
            assertEquals(ranked[4], opened)
        }
        field().performTextReplacement("missing")
        compose.onNodeWithText("No matches on this device").assertIsDisplayed()
        compose.onNodeWithContentDescription("Clear search").performClick()
        compose.onNodeWithText("Search this device").assertIsDisplayed()
    }

    @Test fun narrowLargeTextKeepsStableNamedFiltersAndAnErrorIsNotAMiss() {
        render(large = true)
        val filters = filterButtons()
        assertUnfiltered()
        val before = filters.map { it.assertIsDisplayed().assertWidthIsAtLeast(48.dp).fetchSemanticsNode().boundsInRoot }
        chip("Albums").performClick().assertIsSelected()
        assertEquals(before, filters.map { it.fetchSemanticsNode().boundsInRoot })
        field("Search albums").performTextReplacement("unavailable")
        field("Search albums").performImeAction()
        compose.waitUntil(5_000) { model.state.value.error != null }
        compose.onNodeWithText("Search is unavailable.").assertIsDisplayed()
        compose.onNodeWithText("No matches").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        capture("large")
    }
}
