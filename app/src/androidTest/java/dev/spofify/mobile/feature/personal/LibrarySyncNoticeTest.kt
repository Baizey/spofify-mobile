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
                            val loader = remember { ImageLoader.Builder(compose.activity).build() }
                            DisposableEffect(loader) { onDispose { loader.shutdown() } }
                            PlaylistsScreen(source, null, null, loader, onRules = {}) {}
                            val account by source.replica.view.collectAsState()
                            MusicNotices(account.syncIssue, null, action, { action = null },
                                bottomAnchoredList = true, playlistLibrary = true)
                        }
                        MusicNavigationBar(MusicTab.PLAYLISTS) {}
                    }
                }
            }
        }
        val create = compose.onNodeWithContentDescription("New playlist or folder").assertIsEnabled()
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

    @Test fun openingAndScrollingCachedRowsWaitsForConfirmedAvailability() {
        val list = summary.copy(kind = PersonalPlaylistKind.DERIVED, evaluationState = PersonalEvaluationState.READY,
            trackCount = 40, availableCount = 40)
        val songs = listOf("Long way home", "Evening light", "Low tide", "Northern skies", "Last train", "Daybreak",
            "Open water", "After hours", "From here to the coast", "Quiet streets", "Sleepwalker", "Riverbed",
            "Early train", "Below the surface", "Half awake", "Under the bridge", "Back roads", "Golden hour",
            "Blue morning", "Northbound")
        val rows = List(40) { index ->
            val track = PersonalTrack("track", "song-$index", songs[index % songs.size], true, PersonalCoverage(1, 1, 0),
                artists = listOf(PersonalArtist("artist", "Aster")))
            PersonalManualEntry("entry-$index", index.toLong(), track)
        }
        source.replica.restore(PersonalCacheSnapshot(playlists = listOf(list),
            details = mapOf(list.id to ReplicaPlaylist(list.revision, rows, refreshedAt = 1))))
        var offline by mutableStateOf(false)
        var downloads by mutableStateOf<Set<String>?>(emptySet())
        val loader = ImageLoader.Builder(compose.activity).build()
        try {
            compose.setContent {
                SpofifyTheme {
                    Surface(Modifier.fillMaxSize()) {
                        PlaylistDetailScreen(source, list.id, loader, null, null, onBack = {}, onNavigate = {},
                            offline = offline, verifiedDownloads = downloads)
                    }
                }
            }
            fun assertClear() {
                compose.onAllNodesWithText("Unavailable", useUnmergedTree = true).assertCountEquals(0)
                compose.onAllNodesWithText("Not downloaded", useUnmergedTree = true).assertCountEquals(0)
            }
            val scroll = compose.onNode(hasScrollToIndexAction())
            compose.onNodeWithText("Northbound").assertIsDisplayed()
            assertClear()
            compose.runOnIdle { source.replica.availability(true, emptySet()) }
            scroll.performScrollToIndex(18)
            compose.onNodeWithText("Evening light").assertIsDisplayed()
            assertClear()
            capture("playlist-availability-pending")
            val snapshot = PersonalSnapshot(listOf(list), emptyList())
            compose.runOnIdle { source.replica.receiveSnapshot(snapshot) }
            assertClear()
            compose.runOnIdle { source.replica.receiveUnavailable() }
            scroll.performScrollToIndex(0)
            compose.onNodeWithText("Northbound").assertIsDisplayed()
            assertClear()
            compose.runOnIdle {
                source.replica.receiveSnapshot(snapshot)
                val silent = rows.last().copy(track = rows.last().track.copy(hasAudio = false))
                assertTrue(source.replica.replaceDetail(source.replica.version(list.id), list.copy(availableCount = 39),
                    rows.dropLast(1) + silent))
            }
            compose.onNodeWithText("Unavailable", useUnmergedTree = true).assertIsDisplayed()
            capture("playlist-availability-confirmed")
            compose.runOnIdle {
                offline = true
                downloads = null
                source.replica.availability(false, emptySet())
            }
            assertClear()
            compose.runOnIdle { downloads = rows.dropLast(1).mapTo(hashSetOf()) { it.track.id } }
            compose.onNodeWithText("Not downloaded", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("Unavailable", useUnmergedTree = true).assertDoesNotExist()
            capture("playlist-availability-offline")
        } finally { loader.shutdown() }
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
            val renamed = list.copy(name = "Moonlight", revision = list.revision + 1)
            compose.runOnIdle { source.replica.receiveChange(PersonalChange(playlist = renamed)) }
            field.assertTextContains("Late walks")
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
            compose.runOnIdle { source.replica.receiveSnapshot(snapshot.copy(playlists = listOf(renamed))) }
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
