package dev.spofify.mobile.feature.personal

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import coil3.ImageLoader
import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.cache.*
import dev.spofify.mobile.core.offline.OfflineMediaDescriptor
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.playback.*
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class PlaylistStorageRenderingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun playlistHeaderAndMenusKeepStorageStatusWithoutBadgingRows() {
        val activity = compose.activity
        val files = File(activity.cacheDir, "playlist-storage-fixture-${UUID.randomUUID()}")
        val app = object : Application() {
            init { attachBaseContext(activity.applicationContext) }
            override fun getNoBackupFilesDir() = files
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val identity = AccountIdentity("https://fixture.invalid", UUID.randomUUID().toString(), "Listener", 1)
        val sessions = SessionRepository(object : SessionStore {
            override fun read(): StoredSession? = null
            override fun write(value: StoredSession?) = error("Unexpected session write")
        }, object : LoginStore {
            override fun read(): RememberedLogin? = null
            override fun write(value: RememberedLogin) = error("Unexpected login write")
        }, AuthApiFactory { error("Fixture must not use a network") }, scope)
        val track = PersonalTrack("track", "available", "First song", true, PersonalCoverage(1, 1, 0),
            artists = listOf(PersonalArtist("aster", "Aster")))
        val waiting = track.copy(id = "waiting", name = "Second song")
        val summary = PersonalPlaylistSummary("fixture", "Road songs", "", PersonalPlaylistKind.MANUAL,
            PersonalCountState.EXACT, 3, 3, PersonalPlaylistCapabilities(false, false, false, true, false, false, false),
            1, "", "")
        val rows = listOf(PersonalManualEntry("first", 0, track), PersonalManualEntry("second", 2, waiting),
            PersonalManualEntry("duplicate", 4, track))
        val source = object : LivePersonal {
            override val replica = AccountPersonalReplica().apply {
                restore(PersonalCacheSnapshot(playlists = listOf(summary),
                    details = mapOf(summary.id to ReplicaPlaylist(1, rows)), listsComplete = true))
                // No live Personal snapshot is needed to show the restored occurrences.
                availability(online = true, ids = emptySet())
            }
            override val recent = MutableStateFlow(RecentHistoryView())
            override fun watchRecent() = AutoCloseable {}
            override fun command(intent: PersonalIntent) = false
            override fun watch(id: String) = AutoCloseable {}
            override fun refreshAccount() = Unit
        }
        val loader = ImageLoader.Builder(activity).build()
        try {
            val audio = "synthetic audio".toByteArray()
            runBlocking(Dispatchers.IO) {
                val sha = MessageDigest.getInstance("SHA-256").digest(audio).joinToString("") { "%02x".format(it) }
                val media = OfflineMediaDescriptor(track.id, "sha256:$sha", sha, audio.size.toLong(), "mp3", "audio/mpeg", "unused")
                MusicBlobStore(File(files, "music-blobs-v2")).download(
                    SongKey(MusicOwner(identity.origin, identity.accountId), track.id), track.name, 10,
                    { true }, { media }, { it(); true }) { _, consume -> consume(audio.inputStream()) }
            }
            val (cache, music) = compose.runOnIdle {
                val storage = MusicStorage(app, scope)
                val cache = AutomaticMusicCache(app, sessions, identity, storage, scope)
                cache to AccountMusic(app, identity, sessions, storage, cache, scope)
                    .also { it.trackDownloads.value = setOf(waiting.id) }
            }
            compose.waitUntil(5_000) {
                music.offlinePlaylists.wanted.value != null && track.id in music.directDownloads.value &&
                    cache.usage.value is MusicStorageStatus.Ready
            }
            compose.runOnIdle {
                // A fresh cache facade reads the persisted app preference before storage opens.
                val closed = CoroutineScope(Job().apply { cancel() })
                val reopened = AutomaticMusicCache(app, sessions, identity, MusicStorage(app, closed), scope)
                assertEquals(MusicStorageStatus.Estimating(audio.size.toLong()), reopened.usage.value)
                music.offlinePlaylists.set(summary.id, true)
            }
            compose.setContent {
                SpofifyTheme {
                    Surface(Modifier.fillMaxSize()) {
                        PlaylistDetailScreen(source, summary.id, loader, playback = null, music = music, onBack = {}, onNavigate = {})
                    }
                }
            }
            val header = hasContentDescription("Offline download pending")
            compose.waitUntilAtLeastOneExists(header)
            val playlistMenu = compose.onNodeWithContentDescription("More actions for Road songs").assertIsDisplayed()
            val headerBounds = compose.onNode(header).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals(playlistMenu.fetchSemanticsNode().boundsInRoot.center.y, headerBounds.center.y, 1f)
            compose.onAllNodesWithContentDescription("More actions for First song").assertCountEquals(2)
            val first = compose.onAllNodesWithContentDescription("More actions for First song")[0].assertIsDisplayed()
            val second = compose.onNodeWithContentDescription("More actions for Second song").assertIsDisplayed()
            assertEquals(first.fetchSemanticsNode().boundsInRoot.center.x, second.fetchSemanticsNode().boundsInRoot.center.x, 1f)
            compose.onNodeWithText("Downloaded", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithText("Downloading", useUnmergedTree = true).assertDoesNotExist()
            File(activity.cacheDir, "playlist-storage-rows.png").outputStream().use {
                assertTrue(compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            first.performClick()
            compose.onNodeWithText("Remove download").assertIsDisplayed().assertIsEnabled()
            // Verify that the in-progress status belongs in the operation sheet, not on the row.
            compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            second.performClick()
            compose.onNodeWithText("Downloading…").assertIsDisplayed()
        } finally {
            scope.cancel()
            loader.shutdown()
            files.deleteRecursively()
        }
    }
}
