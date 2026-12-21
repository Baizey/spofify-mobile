package dev.spofify.mobile.feature.library

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import coil3.ImageLoader
import dev.spofify.mobile.core.library.*
import dev.spofify.mobile.core.personal.HistoryTopKey
import dev.spofify.mobile.core.personal.HistoryTopKind
import dev.spofify.mobile.core.personal.HistoryTopResult
import dev.spofify.mobile.core.personal.HistoryTopRow
import dev.spofify.mobile.core.playback.PlaybackContext
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.designsystem.TrackRowCue
import dev.spofify.mobile.feature.personal.HistoryTrackAccess
import dev.spofify.mobile.feature.personal.OfflineHistoryPlayback
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.CalendarHistoryView
import dev.spofify.mobile.playback.CurrentTrackCue
import dev.spofify.mobile.playback.LocalCurrentTrackCue
import dev.spofify.mobile.playback.TopSelection
import dev.spofify.mobile.playback.TopStatus
import java.time.Instant
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class DetailHorizonTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val store = ViewModelStore()
    private lateinit var loader: ImageLoader
    private val artist = MusicItem(MusicKind.ARTIST, "vera", "Vera North", emptyList(), "", "", "", 0, 0,
        false, 20, 20, genres = listOf("Electronic", "Dream pop"))
    private val album = MusicItem(MusicKind.ALBUM, "coast", "Glass Coast", listOf(Artist(artist.id, artist.name)),
        "", "", "2025-01-01", 0, 0, false, 20, 20, albumType = "album", relation = "release")
    private val destinations = mutableListOf<MusicDestination>()
    private var selected: Pair<MusicItem, PlaybackContext?>? = null
    private var back = 0
    private val height = mutableStateOf(650.dp)

    @Before fun initLoader() { loader = ImageLoader.Builder(compose.activity).build() }

    @After fun close() {
        compose.runOnIdle { store.clear() }
        loader.shutdown()
    }

    private fun song(n: Int) = MusicItem(MusicKind.TRACK, "track-$n", "Song $n", listOf(Artist("guest", "Guest")),
        album.id, album.name, "", 240_000L, n, true, 1, 1)

    private fun grid() = compose.onNode(hasScrollToIndexAction())
    private fun more(name: String) = compose.onNodeWithContentDescription("More actions for $name")

    private fun showAlbum(count: Int = 20, scale: Float = 1f, playback: AppPlayback? = null) {
        val api = object : LibraryApi {
            override suspend fun detail(kind: MusicKind, id: String) = album
            override suspend fun artwork(kind: MusicKind, id: String): ByteArray? = null
            override suspend fun artistAlbums(id: String, offset: Int) = error("Not an artist")
            override suspend fun albumTracks(id: String, offset: Int) =
                MusicPage(List(count) { song(it + 1) }, count.toLong(), offset, 40, 7)
        }
        val model = compose.runOnIdle { DetailViewModel(api, album.kind, album.id).also { store.put("album", it) } }
        compose.setContent {
            SpofifyTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale),
                    LocalCurrentTrackCue provides (playback?.observe()?.currentTrackCue ?: CurrentTrackCue("track-1", TrackRowCue.CURRENT))) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Box {
                            Box(Modifier.width(if (scale > 1f) 320.dp else 420.dp).height(height.value)) {
                                DetailScreen(model, loader, onBack = { back++ }, onOpen = {}, onNavigate = { destinations += it },
                                    playback = playback, onMore = { row, context -> selected = row to context })
                            }
                        }
                    }
                }
            }
        }
    }

    @Test fun albumFoldsAboveTheNumberedSequenceAndExpandsAtTheSameSong() {
        showAlbum()
        val title = compose.onNodeWithText(album.name)
        val left = title.fetchSemanticsNode().boundsInRoot.left
        compose.onNodeWithText("2025 · 20 songs · 1h 20m").assertIsDisplayed()
        compose.onNodeWithText(artist.name).performClick()
        compose.onNode(hasText("Song 1") and hasStateDescription("Current track") and hasText("4:00")).assertIsDisplayed()
        compose.onNode(hasText("Song 2") and hasText("2") and hasText("4:00")).assertIsDisplayed()
        grid().performScrollToIndex(6)
        more(album.name).assertDoesNotExist()
        title.assertHasClickAction().assertHeightIsEqualTo(48.dp)
        assertEquals(left, title.fetchSemanticsNode().boundsInRoot.left, 1f)
        val anchor = more("Song 7")
        val foldedTop = anchor.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        title.performClick()
        more(album.name).assertIsDisplayed()
        assertTrue(anchor.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top > foldedTop)
        anchor.performClick()
        compose.runOnIdle {
            assertEquals(song(7) to album.collectionContext(7), selected)
            assertEquals(listOf(MusicDestination.Detail(artist.kind, artist.id)), destinations)
        }
        grid().performScrollToIndex(5)
        more(album.name).assertIsDisplayed()
        grid().performScrollToIndex(8)
        more(album.name).assertDoesNotExist()
        grid().performScrollToIndex(0)
        more(album.name).assertIsDisplayed().performClick()
        compose.onNodeWithText("Queue").assertIsDisplayed()
        compose.onNodeWithContentDescription("Dismiss sheet").performClick()
        compose.onNodeWithText("Queue").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertEquals(1, back) }
    }

    @Test fun playingAnAlbumRowBindsPauseAndResumeToTheSameEntry() {
        val fixture = compose.runOnIdle { OfflineHistoryPlayback(setOf("track-2")) }
        try {
            showAlbum(playback = fixture.playback)
            compose.onNodeWithText("Song 2").performClick()
            compose.onNodeWithContentDescription("Pause Glass Coast").performClick()
            compose.onNodeWithContentDescription("Play Glass Coast").performClick()
            compose.onNodeWithContentDescription("Pause Glass Coast").assertIsDisplayed()
            compose.runOnIdle {
                val (track, context) = fixture.resolved.single()
                assertEquals("track-2", track.id)
                assertEquals(album.collectionContext(7), context)
                assertEquals(listOf("track-2"), fixture.order())
            }
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test fun shortAlbumStillHasAReturnGestureWhenEverySongFitsAfterFolding() {
        height.value = 495.dp
        showAlbum(count = 6)
        grid().performTouchInput { swipeUp() }
        more(album.name).assertDoesNotExist()
        compose.onNodeWithText("Song 6").assertIsDisplayed()
        grid().performTouchInput { swipeDown() }
        more(album.name).assertIsDisplayed()
        compose.onNodeWithText("Song 1").assertIsDisplayed()
    }

    @Test fun constrainedAlbumKeepsAnAccessibleWayToDismissAndRestoreControls() {
        showAlbum(scale = 1.65f)
        more(album.name).assertIsDisplayed()
        compose.runOnIdle { height.value = 180.dp }
        more(album.name).assertDoesNotExist()
        compose.onNodeWithText(album.name).performClick()
        more(album.name).assertIsDisplayed()
        compose.onNodeWithContentDescription("Collapse album controls").performClick()
        compose.onNodeWithText("Song 1").assertIsDisplayed()
        compose.runOnIdle { height.value = 650.dp }
        more(album.name).assertIsDisplayed()
        compose.onNodeWithText(artist.name).assertHasClickAction()
    }

    @Test fun artistUsesOneScrollSurfaceAndOnlyTheRealRankedPlaybackOrder() {
        val saved = setOf("track-1", "track-3", "track-4")
        val fixture = compose.runOnIdle { OfflineHistoryPlayback(saved) }
        val tracks = (1..5).map { n -> song(n).let { HistoryTopRow(it.id, it.name, 10L - n, it, false) } }
        val result = HistoryTopResult(HistoryTopKey(null, HistoryTopKind.TRACKS, "UTC", artist.id), null, null,
            Instant.EPOCH, tracks.sumOf { it.plays }, tracks)
        val ranking = CalendarHistoryView(TopSelection(artistId = artist.id), status = TopStatus.OFFLINE, result = result)
        val releases = List(25) { album.copy(id = "a-$it", name = "Album $it") } +
            album.copy(id = "single", name = "Single", albumType = "single")
        val opened = mutableListOf<MusicItem>()
        try {
            compose.setContent {
                SpofifyTheme {
                    var state by remember { mutableStateOf(DetailState(item = artist, loaded = true, rows = releases)) }
                    CompositionLocalProvider(LocalCurrentTrackCue provides fixture.playback.observe().currentTrackCue) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            Box {
                                Box(Modifier.width(420.dp).height(height.value)) {
                                    ArtistVista(state, ranking, HistoryTrackAccess(true, saved), loader, fixture.playback,
                                        onNavigate = { destinations += it }, onOpen = { opened += it },
                                        onToggleRank = { state = state.copy(rankMode = state.rankMode.next) },
                                        onPlay = {}, onMore = {}, loadState = {})
                                }
                            }
                        }
                    }
                }
            }
            val personal = compose.onNodeWithContentDescription("Top tracks: Your plays. Switch to Catalogue")
            val catalogue = compose.onNodeWithContentDescription("Top tracks: Catalogue. Switch to Your plays")
            compose.onNodeWithText("Electronic · Dream pop").assertIsDisplayed()
            val bounds = personal.assertIsSelected().assertHeightIsAtLeast(48.dp).fetchSemanticsNode().boundsInRoot
            personal.performClick()
            assertEquals(bounds, catalogue.assertIsNotSelected().fetchSemanticsNode().boundsInRoot)
            compose.onNodeWithText("Rankings unavailable offline").assertIsDisplayed()
            compose.onNodeWithText("Song 1").assertDoesNotExist()
            catalogue.performClick()
            compose.onNodeWithText("Song 3").performClick()
            compose.onNode(hasText("Song 2") and hasText("Not downloaded")).performClick()
            compose.runOnIdle {
                assertEquals(listOf("track-3", "track-4", "track-1"), fixture.order())
                assertEquals(listOf(MusicDestination.Detail(MusicKind.TRACK, "track-2")), destinations)
            }
            grid().performScrollToIndex(2)
            more(artist.name).assertDoesNotExist()
            val first = compose.onNodeWithText("Album 0").assertIsDisplayed()
            val third = compose.onNodeWithText("Album 2").assertIsDisplayed()
            assertEquals(first.fetchSemanticsNode().boundsInRoot.top, third.fetchSemanticsNode().boundsInRoot.top, 1f)
            compose.onNodeWithText(artist.name).assertHeightIsEqualTo(48.dp).performClick()
            more(artist.name).assertIsDisplayed()
            first.assertIsDisplayed().performClick()
            grid().performScrollToNode(hasText("Single"))
            compose.onNodeWithText("Single").performClick()
            compose.runOnIdle { assertEquals(listOf(releases.first(), releases.last()), opened) }
            grid().performScrollToIndex(0)
            more(artist.name).assertIsDisplayed()
            personal.assertIsSelected()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }
}
