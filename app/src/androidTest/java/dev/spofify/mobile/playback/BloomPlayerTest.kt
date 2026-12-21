package dev.spofify.mobile.playback

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.core.content.TrackContentApi
import dev.spofify.mobile.core.library.LibraryApi
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.feature.library.artworkLoader
import dev.spofify.mobile.feature.personal.OfflineHistoryPlayback
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Real offline transport, Coil artwork, separate dialog window and queue. No network or audio. */
@OptIn(ExperimentalTestApi::class)
class BloomPlayerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun offlineCoverAndPositionSurviveTheRoundTripThroughTheQueue() {
        val fixture = compose.runOnIdle { OfflineHistoryPlayback(setOf("Fire", "Water")) }
        val controller = fixture.playback
        val covers = mapOf("Fire" to cover(Color.RED), "Water" to cover(Color.BLUE))
        val loader = artworkLoader(compose.activity, NoNetwork, local = true,
            offlineArtwork = { kind, id -> if (kind == MusicKind.TRACK) covers[id] else null })
        try {
            val before = compose.runOnIdle {
                assertTrue(controller.playTrack(PlaybackTrackReference("Fire")))
                assertTrue(controller.queueTrack(PlaybackTrackReference("Water")))
                controller.pause()
                controller.seek(15.0)
                controller.presentation.gestureContext
            }
            var expanded by mutableStateOf(false)
            val origin = BloomOrigin()
            compose.setContent {
                SpofifyTheme {
                    CompositionLocalProvider(LocalBloomOrigin provides origin,
                        LocalCurrentTrackCue provides controller.observe().currentTrackCue) {
                        Box(Modifier.fillMaxSize().padding(horizontal = 8.dp), contentAlignment = Alignment.BottomCenter) {
                            MiniPlayer(controller, loader, { expanded = true }, { error("Offline output picker") }, {})
                        }
                        FullPlayer(controller, loader, NoNetwork, localContent = true, creditReturn = null,
                            onCreditReturnUsed = {}, onNavigate = { _, _ -> error("Unexpected navigation") },
                            expanded = expanded) { expanded = false }
                    }
                }
            }
            val open = compose.onNodeWithContentDescription("Open player for Fire")
            val output = compose.onNodeWithContentDescription("Playback devices: paused on this phone")
            val play = compose.onNodeWithContentDescription("Play")
            output.assertIsNotEnabled().assertWidthIsEqualTo(48.dp)
            play.assertIsEnabled().assertWidthIsEqualTo(48.dp)
            val identity = open.fetchSemanticsNode().boundsInWindow
            val devices = output.fetchSemanticsNode().boundsInWindow
            val toggle = play.fetchSemanticsNode().boundsInWindow
            assertEquals(identity.center.y, devices.center.y, 1f)
            assertEquals(devices.center.y, toggle.center.y, 1f)
            assertTrue(identity.right <= devices.left && devices.right <= toggle.left)
            compose.runOnIdle {
                val card = requireNotNull(origin.card)
                val cover = requireNotNull(origin.cover)
                assertTrue(card.contains(cover.center))
                assertEquals(card.center.y, cover.center.y, 1f)
            }
            // Sample the wash above the text, not the artwork tile or glyphs.
            compose.waitUntil(5_000) { open.tintPixel().let { Color.red(it) > Color.blue(it) + 10 } }
            open.performClick()
            val seek = compose.onNodeWithContentDescription("Playback position")
            seek.assertIsDisplayed().assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "0:15 of 1:00"))
            compose.onNodeWithText("Lyrics unavailable").assertHasNoClickAction()
            compose.onNodeWithContentDescription("See queue").performScrollTo().performClick()
            compose.onNodeWithText("Current song").assertIsDisplayed()
            compose.onNodeWithContentDescription("More actions for Water").assertIsDisplayed()
            compose.onNodeWithContentDescription("Close queue").performClick()
            compose.onNodeWithContentDescription("Collapse player").performScrollTo().performClick()
            compose.onNode(isDialog()).assertDoesNotExist()
            open.assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(before, controller.presentation.gestureContext)
                assertEquals(15.0, controller.presentation.elapsed, .001)
                assertFalse(controller.presentation.wantsPause)
                assertEquals(listOf("Fire", "Water"), fixture.order())
            }
            // Transport swipes are directional, not queue edits. A new track must not keep the old wash.
            open.performTouchInput { swipeLeft() }
            val water = hasContentDescription("Open player for Water")
            compose.waitUntilExactlyOneExists(water, 5_000)
            val next = compose.onNode(water)
            compose.waitUntil(5_000) { next.tintPixel().let { Color.blue(it) > Color.red(it) + 10 } }
            compose.runOnIdle { assertEquals(listOf("Fire", "Water"), fixture.order()) }
        } finally {
            compose.runOnIdle { fixture.close() }
            loader.shutdown()
        }
    }

    private fun SemanticsNodeInteraction.tintPixel(): Int {
        val bitmap = captureToImage().asAndroidBitmap()
        return bitmap.getPixel(bitmap.width * 3 / 4, bitmap.height / 12)
    }

    private fun cover(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private object NoNetwork : LibraryApi, TrackContentApi {
        override val active = MutableStateFlow(true)
        override val isCurrent get() = active.value
        override suspend fun waveform(trackId: String) = error("Offline")
        override suspend fun lyrics(trackId: String) = error("Offline")
        override suspend fun artistAlbums(id: String, offset: Int) = error("Offline")
        override suspend fun albumTracks(id: String, offset: Int) = error("Offline")
        override suspend fun detail(kind: MusicKind, id: String) = error("Offline")
        override suspend fun artwork(kind: MusicKind, id: String) = error("Offline")
    }
}
