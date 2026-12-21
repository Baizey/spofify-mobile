package dev.spofify.mobile.feature.library

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.core.personal.PersonalCoverage
import dev.spofify.mobile.core.personal.PersonalTrack
import dev.spofify.mobile.feature.personal.PersonalSongRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import coil3.ImageLoader
import dev.spofify.mobile.core.library.Artist
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.designsystem.TrackRowCue
import dev.spofify.mobile.playback.CurrentTrackCue
import dev.spofify.mobile.playback.LocalCurrentTrackCue
import dev.spofify.mobile.playback.miniPlayerDirectionKeys
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class MusicCreditsInteractionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun albumCreditOnlyAccentsTheTextDuringAPress() {
        var accent = 0
        var background = 0
        val destinations = mutableListOf<MusicDestination>()
        compose.setContent {
            SpofifyTheme {
                val input = LocalInputModeManager.current
                SideEffect { input.requestInputMode(InputMode.Keyboard) }
                accent = MaterialTheme.colorScheme.primary.toArgb()
                background = MaterialTheme.colorScheme.background.toArgb()
                Surface(color = MaterialTheme.colorScheme.background) {
                    MusicCreditLabel(requireNotNull(albumCredit("Midnight", "album")),
                        { destinations += it }, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        val link = compose.onNodeWithText("Midnight").requestFocus().assertIsFocused().assertHasClickAction()
        fun checkInk(pressed: Boolean) {
            val image = link.captureToImage().asAndroidBitmap()
            assertEquals(background, image.getPixel(image.width - 3, image.height / 2))
            val pixels = IntArray(image.width * image.height)
            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            assertEquals(pressed, accent in pixels)
        }
        checkInk(false)
        link.performTouchInput { down(center) }
        checkInk(true)
        link.performTouchInput { up() }
        checkInk(false)
        assertEquals(listOf(MusicDestination.Detail(MusicKind.ALBUM, "album")), destinations)
    }

    @Test fun subtitleAndTitlePlayOncePerTapWhileSwipeAndMoreRemainSeparate() {
        val loader = ImageLoader.Builder(compose.activity).build()
        val destinations = mutableListOf<MusicDestination>()
        var plays = 0
        var queues = 0
        var menus = 0
        compose.setContent {
            SpofifyTheme {
                Surface(Modifier.fillMaxWidth()) {
                    MusicRow(track, loader, onNavigate = { destinations += it },
                        onMore = { menus++ }, onQueue = { queues++ }) { plays++ }
                }
            }
        }
        saveScreenshot("track-credit-rows.png")
        val artists = compose.onNodeWithText("Aster, Guest", useUnmergedTree = true)
        artists.assert(hasClickAction().not())
        tapText(artists, 1)
        compose.runOnIdle { assertEquals(1, plays) }
        tapText(artists, 8)
        compose.runOnIdle { assertEquals(2, plays) }
        val title = compose.onNodeWithText(track.name, useUnmergedTree = true)
        tapText(title, 1)
        compose.onNodeWithContentDescription("More actions for ${track.name}").performTouchInput { click() }
        compose.runOnIdle {
            assertTrue(destinations.isEmpty())
            assertEquals(3, plays)
            assertEquals(0, queues)
            assertEquals(1, menus)
        }
        // Swiping from the subtitle must queue, not play.
        val start = textLayout(artists).getBoundingBox(1).center
        val travel = compose.onRoot().fetchSemanticsNode().boundsInRoot.width * .42f
        artists.performTouchInput { swipe(start, start + Offset(travel, 0f), durationMillis = 300) }
        compose.runOnIdle {
            assertEquals(1, queues)
            assertTrue(destinations.isEmpty())
            assertEquals(3, plays)
            assertEquals(1, menus)
        }
    }

    @Test fun largeTextKeepsRowEllipsisAndArtistEntityRowsStillOpenAsOneTarget() {
        val loader = ImageLoader.Builder(compose.activity).build()
        val destinations = mutableListOf<MusicDestination>()
        val longName = "An extremely long guest name ".repeat(4).trimEnd()
        compose.setContent {
            SpofifyTheme {
                val density = LocalDensity.current.density
                CompositionLocalProvider(LocalDensity provides Density(density, 1.65f)) {
                    Surface(Modifier.fillMaxWidth()) {
                        Column {
                            MusicRow(track, loader, onNavigate = { destinations += it }, onMore = {}) {}
                            MusicRow(track.copy(id = "long", name = "A longer track title", artists = listOf(Artist("", longName))),
                                loader, trackNumber = 2, onNavigate = {}, onMore = {}) {}
                            val entity = track.copy(kind = MusicKind.ARTIST, id = "aster-id", name = "Aster", artists = emptyList())
                            MusicRow(entity, loader, onNavigate = { destinations += it }) {
                                destinations += MusicDestination.Detail(entity.kind, entity.id)
                            }
                        }
                    }
                }
            }
        }
        val artists = compose.onNodeWithText("Aster, Guest", useUnmergedTree = true)
        artists.assert(hasClickAction().not())
        compose.onNode(hasText("Aster") and hasText("Artist") and hasClickAction()).assertIsDisplayed()
        tapText(compose.onNodeWithText("Artist", useUnmergedTree = true), 1)
        compose.runOnIdle { assertEquals(listOf(MusicDestination.Detail(MusicKind.ARTIST, "aster-id")), destinations) }
        val layout = textLayout(compose.onNodeWithText(longName, useUnmergedTree = true))
        assertEquals(1, layout.lineCount)
        assertTrue(layout.isLineEllipsized(0))
        saveScreenshot("track-credit-rows-large-text.png")
    }

    @Test fun offlineStatusLeavesRoomForPlaylistTitlesAtDoubleTextSize() {
        val loader = ImageLoader.Builder(compose.activity).build()
        compose.setContent {
            SpofifyTheme {
                CompositionLocalProvider(LocalDensity provides Density(2f, 2f)) {
                    Column(Modifier.width(320.dp)) {
                        PersonalSongRow(PersonalTrack("track", "id", "Night Ferry", true, PersonalCoverage(1, 1, 0)),
                            loader, onNavigate = {}, onPlay = {}, onMore = {}, availability = "Not downloaded", showTiming = true)
                    }
                }
            }
        }
        fun bounds(label: String) = compose.onNodeWithText(label, useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val title = bounds("Night Ferry")
        val status = bounds("Not downloaded")
        assertTrue(title.width > 100 && title.bottom <= status.top)
        assertEquals(title.left, status.left, 1f)
        compose.onNodeWithContentDescription("More actions for Night Ferry").assertIsDisplayed()
    }

    @Test fun numberedTracksReplaceTheOrdinalButRanksAndDurationsStayPut() {
        val loader = ImageLoader.Builder(compose.activity).build()
        val item = track.copy(durationMs = 225_000)
        val current = androidx.compose.runtime.mutableStateOf<CurrentTrackCue?>(null)
        compose.setContent {
            SpofifyTheme {
                CompositionLocalProvider(LocalCurrentTrackCue provides current.value) {
                    Column {
                        MusicRow(item, loader, trackNumber = 12, onNavigate = {}, onMore = {}) {}
                        MusicRow(item, loader, rank = 100, availability = "5 plays", onNavigate = {}, onMore = {}) {}
                        MusicRow(item, loader, timing = RowTiming.Duration, onNavigate = {}, onMore = {}) {}
                    }
                }
            }
        }
        val rank = compose.onNodeWithContentDescription("Rank 100", useUnmergedTree = true)
        val times = compose.onAllNodesWithText("3:45", useUnmergedTree = true)
        val names = compose.onAllNodesWithText(item.name, useUnmergedTree = true)
        fun bounds() = names.fetchSemanticsNodes().map { it.boundsInRoot }
        val before = bounds()
        assertTrue(before[0].left < before[2].left)
        val originalRank = rank.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("12").assertIsDisplayed()
        times.assertCountEquals(2)
        compose.runOnIdle { current.value = CurrentTrackCue(item.id, TrackRowCue.PLAYING) }
        compose.onAllNodes(hasStateDescription("Playing")).assertCountEquals(3)
        compose.onNodeWithText("12").assertDoesNotExist()
        times.assertCountEquals(2)
        assertEquals(originalRank, rank.fetchSemanticsNode().boundsInRoot)
        assertEquals(before, bounds())
    }

    @Test fun miniPlayerArrowsDoNotDispatchTransportWhenACreditOwnsFocus() {
        var previous = 0
        var next = 0
        var credited = 0
        compose.setContent {
            SpofifyTheme {
                val input = LocalInputModeManager.current
                SideEffect { input.requestInputMode(InputMode.Keyboard) }
                Column(Modifier.fillMaxWidth().testTag("mini-identity")
                    .miniPlayerDirectionKeys(previous = { previous++ }, next = { next++ })
                    .combinedClickable(onClick = {})) {
                    MusicCredits(track.artists.map(Artist::musicCredit), { credited++ })
                }
            }
        }
        val identity = compose.onNodeWithTag("mini-identity")
        identity.requestFocus().assertIsFocused().performKeyInput {
            pressKey(Key.DirectionRight)
            pressKey(Key.DirectionLeft)
        }
        val artist = compose.onAllNodes(hasClickAction() and hasAnyAncestor(hasText("Aster, Guest")), useUnmergedTree = true)[0]
        artist.requestFocus().assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
        artist.requestFocus().assertIsFocused().performKeyInput { pressKey(Key.DirectionLeft) }
        artist.requestFocus().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        compose.runOnIdle {
            assertEquals(1, previous)
            assertEquals(1, next)
            assertEquals(1, credited)
        }
    }

    private fun saveScreenshot(name: String) {
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, name).outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private fun tapText(node: SemanticsNodeInteraction, index: Int) {
        val position = textLayout(node).getBoundingBox(index).center
        node.performTouchInput { click(position) }
    }

    private fun textLayout(node: SemanticsNodeInteraction): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    private val track = MusicItem(MusicKind.TRACK, "song", "Open water", listOf(Artist("aster-id", "Aster"), Artist("", "Guest")),
        "", "", "", 0, 0, true, 0, 0)
}
