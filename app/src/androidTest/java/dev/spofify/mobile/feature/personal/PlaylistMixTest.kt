package dev.spofify.mobile.feature.personal

import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.feature.library.MusicNavigationBar
import dev.spofify.mobile.feature.library.MusicTab
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.playback.RecentHistoryView
import dev.spofify.mobile.runBeforeContent
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class PlaylistMixTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val focus = "f:" + "a".repeat(32)
    private val after = playlist("after-hours-9", "After Hours", 9, 37)
    private val weekend = playlist("weekend-mix-5", "Weekend Mix", 21, 86, rule = true)
    private val layout = PlaylistLayout(1, listOf(PlaylistLayoutRow("p:${after.id}", 0),
        PlaylistLayoutRow(focus, 0, "Focus"), PlaylistLayoutRow("p:${weekend.id}", 1)))
    private val items = listOf(after, playlist("ambient-rotation-1", "Ambient Rotation", 16, 60, rule = true),
        playlist("city-lights-0", "City Lights", 23, 94), playlist("electronic-favourites-0", "Electronic Favourites", 44, 175),
        playlist("fresh-finds-3", "Fresh Finds", 51, 196, rule = true),
        playlist("road-trips-4", "Road Trips", 24, 88), weekend)
    private val snapshot = PersonalSnapshot(items, emptyList(), layout = layout, playlistPlayedAt = mapOf(weekend.id to 3000L))
    private val commands = mutableListOf<PersonalIntent>()
    private val opened = mutableListOf<String>()
    private val source = object : LivePersonal {
        override val replica = AccountPersonalReplica().apply {
            restore(PersonalCacheSnapshot())
            availability(true, emptySet())
            receiveSnapshot(snapshot)
            items.forEach { summary ->
                val rows = List(requireNotNull(summary.trackCount).toInt()) { index ->
                    PersonalManualEntry("r$index", index.toLong(),
                        PersonalTrack("track", "t$index", "Song $index", true, PersonalCoverage(1, 1, 0)))
                }
                check(replaceDetail(version(summary.id), summary, rows))
            }
        }
        override val recent = MutableStateFlow(RecentHistoryView())
        override fun watchRecent() = AutoCloseable {}
        override fun watch(id: String) = AutoCloseable {}
        override fun refreshAccount() = Unit
        override fun command(intent: PersonalIntent): Boolean {
            commands.add(intent)
            val proposed = requireNotNull(intent.layout)
            assertEquals("setPlaylistLayout", intent.type)
            assertEquals(replica.view.value.layout.revision, proposed.revision)
            replica.receiveChange(PersonalChange(layout = proposed.copy(revision = proposed.revision + 1)))
            return true
        }
    }

    private fun playlist(id: String, name: String, size: Long, minutes: Long, rule: Boolean = false) =
        PersonalPlaylistSummary(id, name, "", if (rule) PersonalPlaylistKind.DERIVED else PersonalPlaylistKind.MANUAL,
            PersonalCountState.EXACT, size, size, PersonalPlaylistCapabilities(!rule, !rule, rule, true, true, true, !rule),
            1, "", "", evaluationState = PersonalEvaluationState.READY.takeIf { rule }, durationMs = minutes * 60_000)

    private fun render(fixture: OfflineHistoryPlayback? = null, preferences: PlaylistSortPreferences? = null,
        keyboard: Boolean = false, viewport: Modifier = Modifier) {
        compose.setContent {
            if (keyboard) {
                val input = LocalInputModeManager.current
                SideEffect { input.requestInputMode(InputMode.Keyboard) }
            }
            SpofifyTheme {
                val loader = remember { ImageLoader.Builder(compose.activity).build() }
                DisposableEffect(loader) { onDispose { loader.shutdown() } }
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column(viewport) {
                        Box(Modifier.weight(1f)) {
                            PlaylistsScreen(source, fixture?.playback, null, loader, onRules = {}, preferences = preferences) { opened += it }
                        }
                        MusicNavigationBar(MusicTab.PLAYLISTS) {}
                    }
                }
            }
        }
    }

    private fun text(label: String) = compose.onNodeWithText(label)
    private fun icon(label: String) = compose.onNodeWithContentDescription(label)
    private fun sort(current: String, next: String) {
        icon("Sort by: $current").performClick()
        text(next).performClick()
        icon("Sort by: $next").assertIsDisplayed()
    }
    private fun capture(name: String, sheet: Boolean = false) {
        val image = if (sheet) captureSettledWindow() else compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, "playlist-mix-$name.png").outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun panoramaPlaysAndQueuesWithoutOpeningAndKeepsCachedNavigationOffline() {
        val fixture = compose.runBeforeContent {
            OfflineHistoryPlayback(setOf("t0"), listOf(PlaybackTrackReference("t0", entryId = "r0")))
        }
        try {
            render(fixture)
            val afterBox = text("After Hours").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val other = text("Ambient Rotation").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals(afterBox.left, other.left, 1f)
            assertTrue(afterBox.top > other.bottom)
            text("9 songs · 37m").assertIsDisplayed()
            val play = icon("Play After Hours").assertIsEnabled()
            val more = icon("More actions for After Hours").assertIsDisplayed()
            assertEquals(play.fetchSemanticsNode().boundsInRoot.center.y, more.fetchSemanticsNode().boundsInRoot.center.y, 1f)
            capture("gallery")
            play.performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(180)
            capture("pressed")
            play.performTouchInput { up() }
            icon("Pause After Hours").assertIsDisplayed().performClick()
            compose.runOnIdle {
                assertEquals(after.id, fixture.resolved.single().second?.id)
                assertTrue(opened.isEmpty())
            }
            text("After Hours").performTouchInput { swipeRight() }
            compose.waitUntil(5_000) { fixture.resolved.size == 2 }
            compose.runOnIdle {
                assertTrue(opened.isEmpty())
                source.replica.disconnected()
                source.replica.availability(false, setOf("t0"))
            }
            icon("New playlist or folder").assertIsNotEnabled()
            text("After Hours").performClick()
            compose.runOnIdle { assertEquals(listOf(after.id), opened) }
            sort("Name", "Custom order")
            text("Edit order").assertIsNotEnabled()
            text("Focus").performClick()
            text("Weekend Mix").assertIsDisplayed()
        } finally { compose.runOnIdle { fixture.close() } }
    }

    @Test fun searchAndSortAreLocalAndBackRestoresTheParentProjection() {
        val store = "playlist-test-${UUID.randomUUID()}"
        val context = object : ContextWrapper(compose.activity) {
            override fun getSharedPreferences(name: String?, mode: Int) = baseContext.getSharedPreferences(store, mode)
        }
        val account = AccountIdentity("https://fixture.invalid", "a", "Listener", 1)
        try {
            render(preferences = PlaylistSortPreferences(context, account))
            sort("Name", "Recently played")
            assertEquals(PlaylistSort.RECENT, PlaylistSortPreferences(context, account.copy(incarnation = 2)).read())
            assertEquals(PlaylistSort.NAME, PlaylistSortPreferences(context, account.copy(accountId = "b")).read())
            assertTrue(text("Focus").fetchSemanticsNode().boundsInRoot.top > text("After Hours").fetchSemanticsNode().boundsInRoot.bottom)
            text("All").assertDoesNotExist()
            text("Saved").assertIsNotSelected()
            text("Rules").assertIsNotSelected().performClick().assertIsSelected()
            text("After Hours").assertDoesNotExist()
            capture("rules")
            icon("Filter playlists").performClick()
            icon("Filter playlists").performTextInput("week")
            icon("Filter playlists").performImeAction()
            text("Focus").assertIsDisplayed().performClick()
            text("Weekend Mix").assertIsDisplayed()
            capture("folder")
            icon("Back").performClick()
            text("Rules").assertIsSelected()
            icon("Filter playlists").assertTextContains("week")
            icon("Close filter").performClick()
            text("Saved").performClick().assertIsSelected()
            text("Rules").assertIsNotSelected()
            text("No matches").assertIsDisplayed()
            text("Saved").performClick().assertIsNotSelected()
            text("After Hours").assertIsDisplayed()
            icon("Sort by: Recently played").assertIsDisplayed()
            compose.runOnIdle { assertTrue(commands.isEmpty()) }
        } finally { compose.activity.deleteSharedPreferences(store) }
    }

    @Test fun dragWholeRowsIntoFolderAndBackToParentThenUndoOnlyAfterConfirmation() {
        render()
        sort("Name", "Custom order")
        text("Edit order").performClick()
        icon("Play After Hours").assertDoesNotExist()
        icon("More actions for Focus").assertDoesNotExist()
        capture("edit")
        fun drop(on: String) {
            val from = text("After Hours").fetchSemanticsNode().boundsInRoot.center
            val target = if (on == "Playlists") compose.onNode(hasText(on) and !hasClickAction()) else text(on)
            val to = target.fetchSemanticsNode().boundsInRoot.center
            compose.onRoot().performTouchInput { swipe(from, to, durationMillis = 350) }
        }
        drop("Focus")
        text("Moved to Focus").assertIsDisplayed()
        text("After Hours").assertDoesNotExist()
        text("Undo").performClick()
        text("After Hours").assertIsDisplayed()
        icon("Dismiss").performClick()
        drop("Focus")
        text("Focus").performClick()
        text("After Hours").assertIsDisplayed()
        drop("Playlists")
        text("Moved to Playlists").assertIsDisplayed()
        text("After Hours").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(1, 0, 1, 0), commands.map { cmd -> cmd.layout!!.rows.single { it.playlistId == after.id }.depth })
            assertTrue(opened.isEmpty())
        }
    }

    @Test fun cancelLeavesTheLibraryUntouchedEvenWhenEditingBecomesUnavailable() {
        render()
        icon("New playlist or folder").performClick()
        text("Manual playlist").performClick()
        icon("Playlist name").performTextReplacement("Night drive")
        text("Create").assertIsEnabled()
        capture("new-playlist", sheet = true)
        text("Cancel").performClick()
        icon("Playlist name").assertDoesNotExist()

        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Focus"))
        icon("More actions for Focus").performClick()
        text("Dissolve folder").performClick()
        text("Dissolve").assertIsEnabled()
        capture("dissolve", sheet = true)
        compose.runOnIdle { source.replica.disconnected() }
        text("Dissolve").assertIsNotEnabled().performTouchInput { click() }
        text("Folder editing unavailable.").assertIsDisplayed()
        text("Cancel").assertIsEnabled().performClick()
        text("Dissolve").assertDoesNotExist()
        text("Focus").assertIsDisplayed()
        compose.runOnIdle { assertTrue(commands.isEmpty()) }
    }

    @Test fun folderActionsCreateTrimRenameAndDissolveWithoutDeletingChildren() {
        render(viewport = Modifier.wrapContentHeight().height(720.dp))
        icon("New playlist or folder").performClick()
        text("Folder").performClick()
        icon("Folder name").performTextReplacement("  A trip  ")
        text("Create").performClick()
        text("Folder created").assertIsDisplayed()
        icon("Dismiss").performClick()
        text("A trip").assertIsDisplayed()
        icon("More actions for A trip").assertIsDisplayed().assertIsEnabled().performClick()
        text("Rename folder").performClick()
        icon("Folder name").performTextReplacement("A walk")
        text("Save").performClick()
        text("Folder renamed").assertIsDisplayed()
        icon("Dismiss").performClick()
        text("A walk").assertIsDisplayed()
        text("A trip").assertDoesNotExist()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Focus"))
        icon("More actions for Focus").performClick()
        text("Dissolve folder").performClick()
        text("Dissolve").performClick()
        compose.runOnIdle {
            assertEquals(3, commands.size)
            val rows = commands.last().layout!!.rows
            assertEquals(0, rows.single { it.playlistId == weekend.id }.depth)
            assertFalse(rows.any { it.key == focus })
        }
    }

    @Test fun keyboardAndAccessibilityLiftAimCancelAndPlaceWithoutAMoveSheet() {
        render(keyboard = true)
        sort("Name", "Custom order")
        val rules = text("Rules").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        rules.requestFocus().performKeyInput { pressKey(Key.Enter) }
        rules.assertIsFocused().assertIsSelected()
        text("Edit order").assertDoesNotExist()
        rules.performKeyInput { pressKey(Key.Enter) }
        rules.assertIsFocused().assertIsNotSelected()
        text("Edit order").performClick()
        fun lift() = text("After Hours").requestFocus().assertIsFocused().performKeyInput { pressKey(Key.Spacebar) }
        lift()
        text("Cancel").assertIsDisplayed()
        compose.onRoot().performKeyInput { pressKey(Key.DirectionUp) }
        text("Into Focus").assertIsDisplayed()
        capture("keyboard")
        compose.onRoot().performKeyInput { pressKey(Key.Escape) }
        compose.runOnIdle { assertTrue(commands.isEmpty()) }
        lift()
        compose.onRoot().performKeyInput { pressKey(Key.DirectionUp) }
        compose.onRoot().performKeyInput { pressKey(Key.Enter) }
        text("Undo").performClick()
        text("After Hours").performCustomAccessibilityActionWithLabel("Lift After Hours")
        icon("Aim up").performClick()
        text("Place").performClick()
        compose.runOnIdle { assertEquals(3, commands.size) }
        text("After Hours").assertDoesNotExist()
    }
}
