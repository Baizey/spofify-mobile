package dev.spofify.mobile.playback

import android.graphics.Bitmap
import android.graphics.Color
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import coil3.ImageLoader
import dev.spofify.mobile.core.cache.MusicOwner
import dev.spofify.mobile.core.cache.MusicRecording
import dev.spofify.mobile.core.cache.SongKey
import dev.spofify.mobile.core.cache.StoredSong
import dev.spofify.mobile.core.content.TrackContentApi
import dev.spofify.mobile.core.library.LibraryApi
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.feature.library.LocalRetainedTrackCovers
import dev.spofify.mobile.feature.library.MusicArtwork
import dev.spofify.mobile.feature.library.TrackCoverPreference
import dev.spofify.mobile.feature.library.artworkLoader
import dev.spofify.mobile.feature.personal.OfflineHistoryPlayback
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Real offline transport, Coil artwork, separate dialog window and queue. No network or audio. */
@OptIn(ExperimentalTestApi::class)
class BloomPlayerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(object : MotionDurationScale {
        override val scaleFactor = 1f
    })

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

    @Test fun miniPlayerTracksRestartDuringADragAndRevalidatesBothWrappedEdges() {
        val fixture = compose.runOnIdle { OfflineHistoryPlayback(setOf("Fire", "Water")) }
        val controller = fixture.playback
        val covers = mapOf("Fire" to cover(Color.RED), "Water" to cover(Color.BLUE))
        val loader = artworkLoader(compose.activity, NoNetwork, local = true,
            offlineArtwork = { kind, id -> if (kind == MusicKind.TRACK) covers[id] else null })
        try {
            val before = compose.runOnIdle {
                assertTrue(controller.playTrack(PlaybackTrackReference("Fire")))
                assertTrue(controller.queueTrack(PlaybackTrackReference("Water")))
                controller.next()
                controller.pause()
                controller.seek(3.0)
                controller.presentation.gestureContext
            }
            compose.setContent {
                SpofifyTheme {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Box(Modifier.fillMaxWidth().testTag("dock").padding(horizontal = 8.dp)) {
                            MiniPlayer(controller, loader, { error("Unexpected tap") }, {}, {})
                        }
                    }
                }
            }
            val dock = compose.onNodeWithTag("dock")
            val water = compose.onNodeWithContentDescription("Open player for Water")
            val fire = compose.onNodeWithContentDescription("Open player for Fire")
            val face = water.fetchSemanticsNode().boundsInRoot
            val left = face.center - dock.fetchSemanticsNode().boundsInRoot.topLeft - Offset(face.width * .42f, 0f)
            val right = left + Offset(face.width * .84f, 0f)
            fun capture(name: String) {
                val image = dock.captureToImage().asAndroidBitmap()
                File(compose.activity.cacheDir, "mini-$name.png").outputStream().use {
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }
            dock.performTouchInput { down(left); moveTo(right, delayMillis = 100) }
            capture("previous")
            compose.runOnIdle { controller.seek(3.001) }
            capture("restart")
            compose.runOnIdle { assertEquals(before, controller.presentation.gestureContext) }
            dock.performTouchInput { up() }
            compose.runOnIdle {
                assertNotEquals(before, controller.presentation.gestureContext)
                assertEquals("Water", controller.presentation.queue?.current?.id)
                assertEquals(0.0, controller.presentation.elapsed, .001)
            }
            water.performTouchInput { longClick() }
            compose.onNodeWithText("Next").assertIsNotEnabled()
            compose.onNodeWithText("Previous").performClick()
            fire.assertIsDisplayed()
            compose.runOnIdle { controller.setRepeat("all") }
            dock.performTouchInput { down(left); moveTo(right, delayMillis = 100) }
            capture("wrap-previous")
            dock.performTouchInput { up() }
            water.assertIsDisplayed()
            // Revoke the wrap before release. A stale Next must not even pause the last song.
            dock.performTouchInput { down(right); moveTo(left, delayMillis = 100) }
            capture("wrap-next")
            compose.runOnIdle { controller.setRepeat("off") }
            dock.performTouchInput { up() }
            compose.runOnIdle {
                assertTrue(controller.presentation.wantsPause)
                assertEquals("Water", controller.presentation.queue?.current?.id)
                controller.setRepeat("all")
            }
            water.performTouchInput { swipeLeft() }
            fire.assertIsDisplayed()
            compose.runOnIdle { controller.seek(8.0) }
            fire.performTouchInput { longClick() }
            compose.onNodeWithText("Restart").performClick()
            compose.runOnIdle {
                assertEquals("Fire", controller.presentation.queue?.current?.id)
                assertEquals(0.0, controller.presentation.elapsed, .001)
                assertEquals(listOf("Fire", "Water"), fixture.order())
            }
        } finally {
            compose.runOnIdle { fixture.close() }
            loader.shutdown()
        }
    }

    @Test fun revealTapsAndSeekReleaseAfterBackSendNoCommands() = remotePlayer { fixture ->
        val open = compose.onNodeWithContentDescription("Open player for Night Drive")
        val dialog = compose.onNode(isDialog())
        open.performClick()
        fun center(label: String) = compose.onNode(hasContentDescription(label) and hasAnyAncestor(isDialog()))
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center - dialog.fetchSemanticsNode().boundsInRoot.topLeft
        // Measure the actual hit targets while settled; the opening frame must not expose them.
        val play = center("Play")
        val next = center("Next song")
        compose.onNodeWithContentDescription("Collapse player").performClick()
        dialog.assertDoesNotExist()
        compose.mainClock.autoAdvance = false
        open.performClick()
        compose.mainClock.advanceTimeBy(80)
        dialog.assertExists()
        compose.onNodeWithContentDescription("Next song").assertDoesNotExist()
        dialog.performTouchInput { click(next); click(play) }
        compose.mainClock.advanceTimeBy(400)
        compose.onNodeWithContentDescription("Next song").assertIsDisplayed()
        compose.runOnIdle { assertTrue(fixture.socket.commands.isEmpty()) }

        val seek = compose.onNodeWithContentDescription("Playback position")
        val track = seek.fetchSemanticsNode().boundsInRoot
        val start = track.center - dialog.fetchSemanticsNode().boundsInRoot.topLeft
        val before = seek.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        dialog.performTouchInput { down(start); moveTo(start + Offset(track.width * .3f, 0f), delayMillis = 80) }
        compose.mainClock.advanceTimeBy(32)
        assertNotEquals("A real seek drag must be held", before, seek.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        systemBack()
        compose.mainClock.advanceTimeBy(64)
        dialog.assertExists() // Still drawing the shrinking player, with the old gesture revoked.
        seek.assertDoesNotExist()
        dialog.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(300)
        dialog.assertDoesNotExist()
        compose.runOnIdle { assertTrue(fixture.socket.commands.toString(), fixture.socket.commands.isEmpty()) }
    }

    @Test fun creditNavigationReleasesTheModalBeforeTheNextBack() = remotePlayer { fixture ->
        compose.onNodeWithContentDescription("Open player for Night Drive").performClick()
        val album = compose.onNodeWithText("Midnight").assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        album.performClick()
        compose.mainClock.advanceTimeBy(48)
        compose.onNodeWithText("Album destination").assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        // WindowManager returns focus and dispatches Back on Android's clock, not the
        // frozen Compose clock. Do not spend any more exit frames waiting for either.
        val activity = compose.activity
        compose.waitUntil(5_000) { compose.runOnUiThread { activity.hasWindowFocus() } }
        systemBack()
        compose.waitUntil(5_000) { !albumDestination }
        compose.mainClock.advanceTimeBy(400)
        compose.onNodeWithText("Album destination").assertDoesNotExist()
        compose.onNodeWithContentDescription("Collapse player").assertIsDisplayed()
        compose.runOnIdle { assertTrue(fixture.socket.commands.isEmpty()) }
    }

    private var albumDestination by mutableStateOf(false)

    private fun remotePlayer(test: (LyricsTimelineTest.Fixture) -> Unit) {
        val fixture = LyricsTimelineTest.Fixture()
        val loader = ImageLoader(compose.activity)
        try {
            compose.runOnUiThread {
                fixture.channel.connect("Phone", "phone")
                fixture.snapshot(15_000, revision = 1)
            }
            compose.waitUntil(5_000) { fixture.playback.presentation.lyricClock()?.elapsedMs == 15_000L }
            var expanded by mutableStateOf(false)
            var anchor by mutableStateOf<PlayerCreditReturn?>(null)
            val origin = BloomOrigin()
            compose.setContent {
                SpofifyTheme {
                    CompositionLocalProvider(LocalBloomOrigin provides origin) {
                        BackHandler(enabled = albumDestination) { albumDestination = false; expanded = true }
                        if (albumDestination) Text("Album destination")
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                            MiniPlayer(fixture.playback, loader, { expanded = true }, {}, {})
                        }
                        FullPlayer(fixture.playback, loader, NoNetwork, localContent = true,
                            creditReturn = anchor.takeIf { expanded }, onCreditReturnUsed = { anchor = null },
                            onNavigate = { _, back -> anchor = back; expanded = false; albumDestination = true }, expanded = expanded) {
                            expanded = false
                        }
                    }
                }
            }
            test(fixture)
        } finally {
            compose.mainClock.autoAdvance = true
            compose.runOnIdle { fixture.close() }
            loader.shutdown()
        }
    }

    private fun systemBack() = InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)

    @Test fun replacementRecordingDropsBothTheVisibleWashAndTheOpeningPreviewBeforeDecode() {
        val first = MusicRecording("1".repeat(64), "first")
        val second = MusicRecording("2".repeat(64), "second")
        val release = CompletableDeferred<ByteArray>()
        val loading = CompletableDeferred<Unit>()
        val loader = artworkLoader(compose.activity, NoNetwork, local = true, retained = { _, recording, _ ->
            if (recording == first) cover(Color.RED) else { loading.complete(Unit); release.await() }
        })
        try {
            val origin = BloomOrigin()
            val song = StoredSong(SongKey(MusicOwner("test", "user"), "same"), "Same", 42, auto = false,
                offline = true, contentRecording = first)
            var recording by mutableStateOf(first)
            var expanded by mutableStateOf(false)
            lateinit var mini: BloomArt
            var full: BloomArt? = null
            compose.setContent {
                SpofifyTheme {
                    CompositionLocalProvider(LocalBloomOrigin provides origin,
                        LocalRetainedTrackCovers provides mapOf("same" to song.copy(contentRecording = recording, recording = recording))) {
                        val preference = TrackCoverPreference.Installed(recording, downloadOnly = true)
                        val art = rememberBloomArt(loader, "same", preference, mini = true)
                        MusicArtwork(MusicKind.TRACK, "same", loader, cover = preference, onImage = art.onImage)
                        val player = if (expanded) rememberBloomArt(loader, "same", preference) else null
                        SideEffect { mini = art; full = player }
                    }
                }
            }
            compose.waitUntil(5_000) { origin.preview?.tint != null }
            compose.runOnIdle {
                assertEquals(first, mini.visible?.request?.recording)
                recording = second
                expanded = true
            }
            compose.waitUntil(5_000) { loading.isCompleted }
            compose.runOnIdle {
                assertNull(mini.bitmap)
                assertNull(mini.tint)
                assertNull(requireNotNull(full).bitmap)
                assertNull(requireNotNull(full).tint)
                release.complete(cover(Color.BLUE))
            }
            compose.waitUntil(5_000) { origin.preview?.tint != null }
            compose.runOnIdle {
                val request = requireNotNull(mini.visible).request
                assertEquals(second, request.recording)
                mini.onImage(request, null) // No placeholder for an otherwise identical request.
                assertNull(origin.preview?.bitmap)
                assertNull(origin.preview?.tint)
            }
        } finally { loader.shutdown() }
    }

    @Test fun queueAnchorSurvivesReopeningButNotAReplacementWithTheSameFirstRecording() {
        val names = (0..35).map { "Song $it" }
        val fixture = compose.runOnIdle { OfflineHistoryPlayback(names.toSet()) }
        val controller = fixture.playback
        val loader = ImageLoader(compose.activity)
        fun replace() = compose.runOnIdle {
            assertTrue(controller.playTrack(PlaybackTrackReference(names.first())))
            names.drop(1).forEach { assertTrue(controller.queueTrack(PlaybackTrackReference(it))) }
        }
        try {
            replace()
            var expanded by mutableStateOf(true)
            compose.setContent {
                SpofifyTheme {
                    FullPlayer(controller, loader, NoNetwork, localContent = true, creditReturn = null,
                        onCreditReturnUsed = {}, onNavigate = { _, _ -> }, expanded = expanded) { expanded = false }
                }
            }
            val queue = compose.onNodeWithContentDescription("See queue")
            val heading = compose.onNodeWithText("Current song")
            queue.performScrollTo().performClick()
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(19)
            val anchor = compose.onNodeWithText("Song 17").assertIsDisplayed().fetchSemanticsNode().boundsInWindow.top
            heading.assertDoesNotExist()
            systemBack()
            queue.performClick()
            assertEquals(anchor, compose.onNodeWithText("Song 17").assertIsDisplayed().fetchSemanticsNode().boundsInWindow.top, 1f)
            systemBack()
            compose.onNodeWithContentDescription("Collapse player").performScrollTo().performClick()
            compose.onNode(isDialog()).assertDoesNotExist()
            replace()
            compose.runOnIdle { expanded = true }
            queue.performScrollTo().performClick()
            heading.assertIsDisplayed()
            compose.onNodeWithText("Song 1").assertIsDisplayed()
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
