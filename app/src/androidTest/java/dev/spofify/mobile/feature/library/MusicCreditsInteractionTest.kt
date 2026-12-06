package dev.spofify.mobile.feature.library

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import coil3.ImageLoader
import dev.spofify.mobile.core.library.Artist
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.designsystem.SpofifyTheme
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class MusicCreditsInteractionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun creditTapsDoNotPlayQueueOrOpenMoreAndAdjacentTargetsStillWork() {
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
        val artists = compose.onNodeWithText("Aster, Guest", useUnmergedTree = true)
        tapText(artists, 1)
        tapText(artists, 8)
        val title = compose.onNodeWithText(track.name, useUnmergedTree = true)
        tapText(title, 1)
        compose.onNodeWithContentDescription("More actions for ${track.name}").performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(listOf(MusicDestination.Detail(MusicKind.ARTIST, "aster-id"),
                MusicDestination.ArtistSearch("Guest")), destinations)
            assertEquals(1, plays)
            assertEquals(0, queues)
            assertEquals(1, menus)
        }
        // A gesture starting on the credit still belongs to the row once it becomes a swipe.
        val start = textLayout(artists).getBoundingBox(1).center
        val travel = compose.onRoot().fetchSemanticsNode().boundsInRoot.width * .42f
        artists.performTouchInput { swipe(start, start + Offset(travel, 0f), durationMillis = 300) }
        compose.runOnIdle {
            assertEquals(1, queues)
            assertEquals(2, destinations.size)
            assertEquals(1, plays)
        }
    }

    @Test fun nameOnlyAndKnownLinksHaveIndependentSemanticsAndLargeTextKeepsRowEllipsis() {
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
                        }
                    }
                }
            }
        }
        val artists = compose.onNodeWithText("Aster, Guest", useUnmergedTree = true)
        artists.performFirstLinkClick { (it as? LinkAnnotation.Clickable)?.tag == "credit-1" }
        compose.runOnIdle { assertEquals(listOf(MusicDestination.ArtistSearch("Guest")), destinations) }
        val layout = textLayout(compose.onNodeWithText(longName, useUnmergedTree = true))
        assertEquals(1, layout.lineCount)
        assertTrue(layout.isLineEllipsized(0))
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, "track-credit-rows.png").outputStream().use {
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
