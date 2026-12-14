package dev.spofify.mobile.feature.personal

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
import coil3.ImageLoader
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.designsystem.MusicNotices
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.feature.library.MusicNavigationBar
import dev.spofify.mobile.feature.library.MusicTab
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.playback.RecentHistoryView
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class LibrarySyncNoticeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val source = object : LivePersonal {
        val sent = mutableListOf<PersonalIntent>()
        override val replica = AccountPersonalReplica()
        override val recent = MutableStateFlow(RecentHistoryView())
        override fun watchRecent() = AutoCloseable {}
        override fun command(intent: PersonalIntent): Boolean { sent.add(intent); return false }
        override fun watch(id: String) = AutoCloseable {}
        override fun refreshAccount() = Unit
    }
    private val summary = PersonalPlaylistSummary("night", "Night drive", "", PersonalPlaylistKind.MANUAL,
        PersonalCountState.EXACT, 8, 8, PersonalPlaylistCapabilities(true, true, false, true, false, true, true),
        1, "", "")

    @Test fun dismissingDoesNotRestoreWritesAndRecoveryDoesNotMoveSavedRows() {
        val snapshot = PersonalSnapshot(listOf(summary, summary.copy(id = "walks", name = "Long walks",
            trackCount = 24, availableCount = 24)), emptyList())
        source.replica.restore(PersonalCacheSnapshot())
        source.replica.receiveSnapshot(snapshot)
        var action by mutableStateOf<String?>(null)
        compose.setContent {
            SpofifyTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column {
                        Box(Modifier.weight(1f)) {
                            PlaylistsScreen(source, null, null, onRules = {}) {}
                            val account by source.replica.view.collectAsState()
                            MusicNotices(account.syncIssue, null, action, { action = null },
                                bottomAnchoredList = true)
                        }
                        MusicNavigationBar(MusicTab.PLAYLISTS) {}
                    }
                }
            }
        }
        val create = compose.onNodeWithContentDescription("Create playlist").assertIsEnabled()
        val dismiss = compose.onNodeWithContentDescription("Dismiss")
        val row = compose.onNodeWithText("Night drive", useUnmergedTree = true)
        val original = row.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        // The first scheduled repair succeeds before the notice would appear.
        compose.runOnIdle { source.replica.receiveUnavailable() }
        create.assertIsNotEnabled()
        compose.mainClock.advanceTimeBy(2_200)
        dismiss.assertDoesNotExist()
        compose.runOnIdle { source.replica.receiveSnapshot(snapshot) }
        create.assertIsEnabled()
        compose.mainClock.advanceTimeBy(1_500)
        dismiss.assertDoesNotExist()

        compose.runOnIdle { source.replica.receiveUnavailable() }
        create.assertIsNotEnabled()
        dismiss.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(3_500)
        dismiss.assertIsDisplayed()
        compose.onNodeWithText("Retrying playlist and history sync…").assertIsDisplayed()
        assertEquals(original, row.fetchSemanticsNode().boundsInRoot)
        capture("library-sync-notice")
        dismiss.performClick()
        compose.runOnIdle { source.replica.receiveUnavailable() }
        compose.mainClock.advanceTimeBy(3_500)
        dismiss.assertDoesNotExist()
        create.assertIsNotEnabled()
        compose.runOnIdle { source.replica.receiveUnavailable(PersonalSyncIssue.UNAVAILABLE) }
        val terminal = compose.onNodeWithText("Playlist and history sync unavailable.").assertIsDisplayed()
        val status = compose.onNodeWithText("Playlists are read-only.").assertIsDisplayed()
        assertTrue(status.fetchSemanticsNode().boundsInRoot.bottom < terminal.fetchSemanticsNode().boundsInRoot.top)
        create.assertIsNotEnabled()
        assertEquals(original, row.fetchSemanticsNode().boundsInRoot)
        capture("library-sync-unavailable")
        dismiss.performClick()
        status.assertIsDisplayed()
        create.assertIsNotEnabled()
        compose.runOnIdle { source.replica.receiveSnapshot(snapshot) }
        create.assertIsEnabled()
        compose.onNodeWithText("Playlists are read-only.").assertDoesNotExist()
        assertEquals(original, row.fetchSemanticsNode().boundsInRoot)
        capture("library-sync-restored")
        compose.runOnIdle { action = "Playback action unavailable" }
        dismiss.assertIsDisplayed()
        compose.mainClock.advanceTimeBy(6_000)
        dismiss.assertDoesNotExist()
        compose.runOnIdle { assertNull(action) }
    }

    @Test fun interruptedEditKeepsItsDraftAndBlocksBothSubmitPaths() {
        val list = summary.copy(trackCount = 1, availableCount = 1)
        val track = PersonalTrack("track", "song", "Evening", true, PersonalCoverage(1, 1, 0))
        val snapshot = PersonalSnapshot(listOf(list), emptyList())
        source.replica.apply {
            restore(PersonalCacheSnapshot())
            availability(true, emptySet())
            receiveSnapshot(snapshot)
            replaceDetail(version(list.id), list, listOf(PersonalManualEntry("entry", 0, track)))
        }
        val loader = ImageLoader.Builder(compose.activity).build()
        try {
            compose.setContent {
                SpofifyTheme {
                    Surface(Modifier.fillMaxSize()) {
                        PlaylistDetailScreen(source, list.id, loader, null, null, onBack = {}, onNavigate = {})
                    }
                }
            }
            compose.onNodeWithContentDescription("More actions for Evening").performClick()
            compose.onNodeWithText("Add to playlist").performScrollTo().performClick()
            compose.onNodeWithText("New playlist").performClick()
            val field = compose.onNodeWithContentDescription("Playlist name")
            field.performTextInput("Late walks")
            compose.runOnIdle { source.replica.receiveUnavailable() }
            val create = compose.onNodeWithText("Create")
            create.assertIsNotEnabled()
            field.performImeAction()
            compose.onNodeWithText("Playlist editing unavailable.").assertIsDisplayed()
            compose.runOnIdle { assertTrue(source.sent.isEmpty()) }
            val screen = captureSettledWindow()
            File(compose.activity.cacheDir, "library-sync-draft.png").outputStream().use {
                check(screen.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            compose.runOnIdle { source.replica.receiveSnapshot(snapshot) }
            create.assertIsEnabled().performClick()
            compose.onNodeWithText("Playlist couldn’t be sent.").assertIsDisplayed()
            compose.runOnIdle { assertEquals("Late walks", source.sent.single().name) }
        } finally { loader.shutdown() }
    }

    private fun capture(name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, "$name.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }
}
