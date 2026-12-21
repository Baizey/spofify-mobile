package dev.spofify.mobile.feature.personal

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.feature.library.MusicNavigationBar
import dev.spofify.mobile.feature.library.MusicTab
import dev.spofify.mobile.playback.*
import dev.spofify.mobile.runBeforeContent
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class PlaylistHorizonTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val songs = listOf("First light", "High tide", "Awake", "September", "Daybreak", "Violet", "Receiver",
        "Glass Coast", "Flicker", "Twilight", "Silver lines", "Wake up", "Cove", "Spiral", "Compass", "Deep blue",
        "Azure", "Shape of Things", "Out of Frame", "Night Ferry", "Echo", "Refraction", "Slow Motion")
    private var backs = 0
    private val viewport = mutableStateOf(Dp.Infinity)

    private fun render(count: Int, scale: Float = 1f, test: (OfflineHistoryPlayback) -> Unit) {
        val id = "row-14"
        val name = if (scale > 1f) "Electronic Favourites" else "Night Drive"
        val summary = PersonalPlaylistSummary(id, name, "", PersonalPlaylistKind.MANUAL, PersonalCountState.EXACT,
            count.toLong(), count.toLong(), PersonalPlaylistCapabilities(false, false, false, true, false, false, false),
            1, "", "")
        val rows = songs.take(count).mapIndexed { i, song ->
            PersonalManualEntry("r$i", i.toLong(), PersonalTrack("track", song, song, true, PersonalCoverage(1, 1, 0),
                artists = listOf(PersonalArtist("vera", "Vera North")), durationMs = 180_000L + i * 1000))
        }
        val ids = rows.mapTo(mutableSetOf()) { it.track.id }
        val source = object : LivePersonal {
            override val replica = AccountPersonalReplica().apply {
                restore(PersonalCacheSnapshot(playlists = listOf(summary),
                    details = mapOf(id to ReplicaPlaylist(1, rows, refreshedAt = 1)), listsComplete = true))
                availability(false, ids)
            }
            override val recent = MutableStateFlow(RecentHistoryView())
            override fun watchRecent() = AutoCloseable {}
            override fun command(intent: PersonalIntent) = false
            override fun watch(id: String) = AutoCloseable {}
            override fun refreshAccount() = Unit
        }
        val fixture = compose.runBeforeContent {
            OfflineHistoryPlayback(ids, rows.map { PlaybackTrackReference(it.track.id, entryId = it.id) })
        }
        val loader = ImageLoader.Builder(compose.activity).build()
        try {
            compose.setContent {
                SpofifyTheme {
                    CompositionLocalProvider(LocalCurrentTrackCue provides fixture.playback.observe().currentTrackCue,
                        LocalDensity provides Density(LocalDensity.current.density, scale)) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            Column {
                                Box(Modifier.weight(1f, fill = false).heightIn(max = viewport.value)) {
                                    PlaylistDetailScreen(source, id, loader, fixture.playback, null, { backs++ }, {},
                                        offline = true, verifiedDownloads = ids)
                                }
                                MiniPlayer(fixture.playback, loader, {}, {}, {})
                                MusicNavigationBar(MusicTab.PLAYLISTS) {}
                            }
                        }
                    }
                }
            }
            test(fixture)
        } finally {
            compose.runOnIdle { fixture.close() }
            loader.shutdown()
        }
    }

    private fun capture(state: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, "playlist-horizon-$state.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private fun icon(label: String) = compose.onNodeWithContentDescription(label)
    private fun list() = compose.onNode(hasScrollToIndexAction())

    private fun assertSystemBack() {
        icon("Back").assertDoesNotExist()
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertEquals(1, backs) }
    }

    @Test fun collapseAndFilterPreserveOccurrenceAndListeningPosition() = render(songs.size) { fixture ->
        val filter = icon("Filter songs")
        val more = icon("More actions for Night Drive")
        val title = compose.onNodeWithText("Night Drive")
        val anchor = icon("More actions for Azure")
        fun bottom() = anchor.fetchSemanticsNode().boundsInRoot.bottom
        icon("Play Night Drive").performClick()
        icon("Pause Night Drive").assertIsDisplayed().performClick()
        icon("Play Night Drive").performClick()
        compose.runOnIdle { assertEquals(1, fixture.resolved.size) }
        compose.onNodeWithText("23 songs · 1h 13m").assertIsDisplayed()
        compose.onNodeWithText("Night Ferry").performClick()
        icon("Pause Night Drive").assertIsDisplayed()
        val titleStart = title.fetchSemanticsNode().boundsInRoot.left
        capture("expanded")
        val before = filter.fetchSemanticsNode().boundsInRoot.top
        list().performScrollToIndex(6)
        more.assertDoesNotExist()
        icon("Shuffle").assertDoesNotExist()
        assertTrue(filter.fetchSemanticsNode().boundsInRoot.top < before)
        val y = bottom()
        assertEquals(titleStart, title.fetchSemanticsNode().boundsInRoot.left, 1f)
        icon("Back").assertDoesNotExist()
        capture("compact")
        filter.performTextInput("refraction")
        filter.performImeAction()
        compose.onNodeWithText("Refraction").assertIsDisplayed()
        icon("Clear filter").performClick()
        assertEquals(y, bottom(), 1f)
        title.performClick()
        more.assertIsDisplayed()
        assertEquals(y, bottom(), 1f)
        list().performTouchInput { swipeDown() }
        more.assertDoesNotExist()
        list().performScrollToIndex(0)
        more.assertIsDisplayed()
        compose.onNodeWithText("Slow Motion").performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { fixture.resolved.size == 3 }
        compose.runOnIdle {
            assertEquals("r22", fixture.resolved.last().first.entryId)
            assertEquals("r19", fixture.playback.presentation.queue?.current?.entryId)
        }
        assertSystemBack()
    }

    @Test fun shortViewportCanCloseControlsAndRestoresScrollObservation() = render(songs.size) {
        val more = icon("More actions for Night Drive")
        more.assertIsDisplayed()
        compose.runOnIdle { viewport.value = 160.dp }
        more.assertDoesNotExist()
        compose.onNodeWithText("Night Drive").performClick()
        more.assertIsDisplayed()
        icon("Collapse playlist controls").performClick()
        icon("Filter songs").assertIsDisplayed()
        compose.onNodeWithText("Slow Motion").assertIsDisplayed()
        compose.runOnIdle { viewport.value = Dp.Infinity }
        more.assertIsDisplayed()
        list().performScrollToIndex(5)
        more.assertDoesNotExist()
        assertSystemBack()
        list().performScrollToIndex(0)
        more.assertIsDisplayed()
    }

    @Test fun shortReversePlaylistReturnsWithAnUpwardPullWhenFoldingRemovesTheScrollRange() {
        viewport.value = 420.dp
        render(4) {
            val more = icon("More actions for Night Drive")
            more.assertIsDisplayed()
            list().performTouchInput { swipeDown() }
            more.assertDoesNotExist()
            compose.onNodeWithText("First light").assertIsDisplayed()
            compose.onNodeWithText("September").assertIsDisplayed()
            list().performTouchInput { swipeDown() }
            more.assertDoesNotExist()
            list().performTouchInput { swipeUp() }
            more.assertIsDisplayed()
            compose.onNodeWithText("September").assertIsDisplayed()
        }
    }

    @Test fun shortPlaylistKeepsControlsAtLargeText() = render(2, 1.55f) {
        list().performTouchInput { swipeDown() }
        icon("More actions for Electronic Favourites").assertIsDisplayed()
        icon("Filter songs").assertIsDisplayed()
        compose.onNodeWithText("First light").assertIsDisplayed()
        compose.onNodeWithText("High tide").assertIsDisplayed()
        capture("large")
    }
}
