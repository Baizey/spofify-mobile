package dev.spofify.mobile.feature.library

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import dev.spofify.mobile.core.library.*
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.feature.personal.OfflineHistoryPlayback
import dev.spofify.mobile.feature.personal.SongActionSource
import dev.spofify.mobile.feature.personal.captureSettledWindow
import dev.spofify.mobile.core.search.SearchApi
import dev.spofify.mobile.core.search.SearchPage
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.playback.*
import dev.spofify.mobile.runBeforeContent
import java.io.File
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class QuickAddTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var player: OfflineHistoryPlayback? = null
    @After fun finish() {
        compose.runOnIdle { player?.close(); scope.cancel() }
    }

    @Test fun miniDraftKeepsTheOriginalRecordingWhenPlaybackAdvancesAndTheDockLeavesComposition() {
        val source = SongActionSource()
        val quick = PlaylistQuickAdd(source, scope)
        var local by mutableStateOf(false)
        val playback = compose.runBeforeContent {
            OfflineHistoryPlayback(setOf("Lakeside", "Crossfade")).also { player = it }.playback.apply {
                check(playTrack(PlaybackTrackReference("Lakeside")))
                check(queueTrack(PlaybackTrackReference("Crossfade")))
            }
        }
        val loader = ImageLoader(compose.activity)
        var showDock by mutableStateOf(true)
        compose.setContent {
            SpofifyTheme {
                val mini = rememberMiniPlaylistAdd(quick, "search")
                if (showDock) MiniPlayer(playback, loader, {}, {}, {}, quickAdd = mini.takeUnless { local })
                MiniAddPicker(mini, enabled = !local)
            }
        }
        compose.onNodeWithContentDescription("Add Lakeside to playlist").performClick()
        compose.onNodeWithText("New playlist").performClick()
        val field = compose.onNodeWithContentDescription("Playlist name")
        field.performTextInput("At dusk")
        compose.runOnIdle { playback.next() }
        field.assertTextContains("At dusk")
        compose.runOnIdle { showDock = false; source.replica.disconnected() }
        compose.onNodeWithText("Create").assertIsNotEnabled()
        field.performImeAction()
        compose.runOnIdle {
            assertTrue(source.commands.isEmpty())
            local = true // The grant retires while the same account stays open.
            showDock = true
        }
        field.assertTextContains("At dusk")
        compose.onNodeWithContentDescription("Add Crossfade to playlist").assertDoesNotExist()
        compose.runOnIdle { source.replica.receiveSnapshot(source.snapshot) }
        compose.onNodeWithText("Create").assertIsNotEnabled()
        field.performImeAction()
        compose.runOnIdle { assertTrue(source.commands.isEmpty()); local = false }
        field.assertTextContains("At dusk")
        compose.onNodeWithText("Create").performClick()
        compose.onNodeWithText("Lakeside").assertExists()
        compose.onNodeWithText(source.list.name).performClick()
        compose.onNodeWithContentDescription("Add Crossfade to playlist").assertIsEnabled()
        compose.runOnIdle {
            assertEquals(listOf(PersonalIntent("createPlaylist", name = "At dusk", description = ""),
                PersonalIntent("addEntry", playlistId = source.list.id, trackId = "Lakeside")), source.commands)
        }
    }

    @Test fun replacingTheAccountOwnerCannotCarryAnOpenDraftToTheSameSongAndPlaylistIds() {
        val first = SongActionSource()
        val second = SongActionSource()
        var quick by mutableStateOf(PlaylistQuickAdd(first, scope))
        var entry by mutableStateOf("first")
        val playback = compose.runBeforeContent {
            OfflineHistoryPlayback(setOf("Lakeside")).also { player = it }.playback.apply {
                check(playTrack(PlaybackTrackReference("Lakeside")))
            }
        }
        val loader = ImageLoader(compose.activity)
        compose.setContent {
            SpofifyTheme {
                val mini = rememberMiniPlaylistAdd(quick, entry)
                MiniPlayer(playback, loader, {}, {}, {}, quickAdd = mini)
                MiniAddPicker(mini)
            }
        }
        fun begin() {
            compose.onNodeWithContentDescription("Add Lakeside to playlist").performClick()
            compose.onNodeWithText("New playlist").performClick()
        }
        begin()
        val field = compose.onNodeWithContentDescription("Playlist name")
        field.performTextInput("Old account")
        compose.runOnIdle { quick = PlaylistQuickAdd(second, scope) }
        field.assertDoesNotExist()
        begin()
        compose.onNodeWithText("Create").assertIsNotEnabled()
        field.performTextInput("New account")
        field.assertTextContains("New account")
        compose.runOnIdle { entry = "second" }
        field.assertDoesNotExist()
        compose.runOnIdle { assertTrue(first.commands.isEmpty() && second.commands.isEmpty()) }
    }

    @Test fun pinAddAndDoneLeaveTheSongAndMoreTargetsIntact() {
        val list = PersonalPlaylistSummary("list", "Night drive", "", PersonalPlaylistKind.MANUAL,
            PersonalCountState.EXACT, 1, 1, PersonalPlaylistCapabilities(true, true, false, true, false, true, true), 1, "", "")
        val other = list.copy(id = "other", name = "Long walks", trackCount = 0, availableCount = 0)
        val member = PersonalTrack("track", "1", "Blue hour", true, PersonalCoverage(1, 1, 1))
        val commands = mutableListOf<PersonalIntent>()
        val quick = PlaylistQuickAdd(object : LivePersonal {
            override val replica = AccountPersonalReplica().apply {
                restore(PersonalCacheSnapshot())
                availability(true, emptySet())
                receiveSnapshot(PersonalSnapshot(listOf(list, other), emptyList()))
                replaceDetail(version(list.id), list, listOf(PersonalManualEntry("entry", 0, member)))
            }
            override val recent = MutableStateFlow(RecentHistoryView())
            override fun watchRecent() = AutoCloseable {}
            override fun refreshAccount() = Unit
            override fun watch(id: String) = AutoCloseable {}
            override fun command(intent: PersonalIntent) = commands.add(intent)
        }, scope)
        val titles = listOf("Glasshouse", "Blue hour", "Signals", "Days like these", "The northern line", "Halcyon", "Crossfade")
        val results = titles.mapIndexed { i, title -> MusicItem(MusicKind.TRACK, i.toString(), title,
            listOf(Artist("", "Vera North")), "", "", "", 123000L + i * 1000, 1, true, 1, 1) }
        val model = SearchViewModel(object : SearchApi {
            override suspend fun search(query: String, kind: MusicKind?, limit: Int): SearchPage {
                val matches = results.filter { kind == null || it.kind == kind }
                return SearchPage(matches, matches.size, null, Instant.now().plusSeconds(120))
            }
            override suspend fun next(cursor: String): SearchPage = error("No next page")
        }, initialQuery = "Vera North")
        val loader = ImageLoader(compose.activity)
        val playback = compose.runBeforeContent {
            OfflineHistoryPlayback(setOf("Lakeside")).also { player = it }.playback.apply {
                check(playTrack(PlaybackTrackReference("Lakeside")))
            }
        }
        val mini = MiniPlaylistAdd(quick)
        var opened = 0
        var more = 0
        compose.setContent {
            SpofifyTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column {
                        Box(Modifier.weight(1f)) {
                            SearchScreen(model, loader, 0, onOpen = { opened++ }, onMore = { more++ },
                                onNavigate = {}, quickAdd = quick)
                        }
                        MiniPlayer(playback, loader, {}, {}, {}, quickAdd = mini)
                        MiniAddPicker(mini)
                        MusicNavigationBar(MusicTab.SEARCH) {}
                    }
                }
            }
        }
        val duration = compose.onNodeWithText("2:03")
        duration.assertIsDisplayed()
        compose.onNodeWithText("Quick add").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search music").requestFocus().assertIsFocused()
        compose.onNodeWithText("Quick add").assertDoesNotExist()
        compose.onNodeWithContentDescription("Pin a playlist").assertIsDisplayed().performClick()
        compose.onNodeWithText("Night drive").performClick()
        val add = "Add Glasshouse to Night drive"
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription(add).fetchSemanticsNodes().isNotEmpty() }
        duration.assertDoesNotExist()
        val pin = compose.onNodeWithText("Night drive").fetchSemanticsNode().boundsInRoot
        val filters = compose.onNodeWithText("Tracks").assertIsNotSelected().fetchSemanticsNode().boundsInRoot
        assertNull(model.state.value.filter)
        val field = compose.onNodeWithContentDescription("Search music").fetchSemanticsNode().boundsInRoot
        assertTrue(filters.bottom <= pin.top && pin.bottom <= field.top)
        val button = compose.onNodeWithContentDescription(add).assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
        val actions = compose.onNodeWithContentDescription("More actions for Glasshouse")
        val left = button.fetchSemanticsNode().boundsInRoot
        val right = actions.fetchSemanticsNode().boundsInRoot
        assertTrue(left.right <= right.left)
        assertEquals(left.center.y, right.center.y, 1f)
        compose.onNodeWithContentDescription("Blue hour is in Night drive").assertIsNotEnabled()
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, "quick-add.png").outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        button.performTouchInput { click() }
        compose.onNodeWithContentDescription("Adding Glasshouse to Night drive").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(0, opened)
            assertEquals(0, more)
            assertEquals(PersonalIntent("addEntry", playlistId = list.id, trackId = "0"), commands.single())
            quick.source.replica.receiveChange(PersonalChange(playlist = list.copy(revision = 2, trackCount = 2, availableCount = 2),
                entries = EntryChange(added = PersonalManualEntry("added", 1, member.copy(id = "0", name = "Glasshouse")))))
        }
        val added = compose.onNodeWithContentDescription("Glasshouse is in Night drive")
        added.assertIsNotEnabled().performTouchInput { click() }
        actions.performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(1, commands.size)
            assertEquals(0, opened)
            assertEquals(1, more)
        }
        compose.onNodeWithContentDescription("Add Lakeside to playlist").assertWidthIsEqualTo(48.dp)
            .assertHeightIsEqualTo(48.dp).performClick()
        compose.onNodeWithText("Add to playlist").assertIsDisplayed()
        val picker = captureSettledWindow()
        File(compose.activity.cacheDir, "quick-add-picker.png").outputStream().use {
            check(picker.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        compose.onNodeWithText("Long walks").performClick()
        compose.waitUntil(5_000) { commands.size == 2 }
        compose.runOnIdle {
            assertEquals(PersonalIntent("addEntry", playlistId = other.id, trackId = "Lakeside"), commands.last())
            assertEquals(list.id, quick.state.value.pin?.id)
        }
        compose.onNodeWithText("Artists").performClick().assertIsSelected()
        compose.waitUntil(5_000) { model.state.value.empty }
        compose.onNodeWithText("Night drive").assertIsDisplayed()
        added.assertDoesNotExist()
        compose.onNodeWithText("Artists").performClick().assertIsNotSelected()
        assertNull(model.state.value.filter)
        added.assertIsNotEnabled()
        compose.onNodeWithText("Done").performClick()
        added.assertDoesNotExist()
        duration.assertIsDisplayed()
        compose.onNodeWithText("Glasshouse").performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }
}
