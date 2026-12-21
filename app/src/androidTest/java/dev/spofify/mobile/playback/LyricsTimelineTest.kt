package dev.spofify.mobile.playback

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.test.platform.app.InstrumentationRegistry
import coil3.ImageLoader
import dev.spofify.mobile.core.content.*
import dev.spofify.mobile.core.library.LibraryApi
import dev.spofify.mobile.core.library.Artist
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.feature.library.MusicDestination
import dev.spofify.mobile.feature.library.artworkLoader
import dev.spofify.mobile.feature.personal.captureSettledWindow
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Hosted-only screen configuration; actual dialog and pointer input against the real AccountChannel. */
@OptIn(ExperimentalTestApi::class)
class LyricsTimelineTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val fixture = Fixture()
    private val visible = mutableStateOf(true)
    private val content = mutableStateOf(TrackContentState())
    private lateinit var expectedLyricFont: FontFamily
    private var primary = 0
    private var tertiary = 0
    private var muted = 0
    private val viewport get() = compose.onNode(hasScrollToIndexAction())
    private val heading get() = compose.onNodeWithText("Night Drive")
    private val active get() = compose.onNode(SemanticsMatcher("Current lyric with time") {
        it.config.getOrNull(SemanticsProperties.StateDescription)?.startsWith("Current lyric, ") == true
    })
    private val status get() = compose.onNodeWithText("Following")
    private val recenter get() = compose.onNodeWithText("Current line")

    @After fun closeChannel() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(fixture::close)
    }

    @Test fun defaultAt320dpGuardsNativeGesturesAndPreservesPause() {
        show(expectedScale = 1f)
        status.assertIsDisplayed().assert(hasClickAction().not())
        active.assert(hasText(lines[5].text)).assertIsDisplayed()
        active.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Current lyric, 0:59"))
        assertEquals("Seek to 0:59", active.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
        compose.onNodeWithText("0:59", useUnmergedTree = true).assertDoesNotExist()
        listOf("Night Drive", "Halcyon Avenue", lines[5].text, "Following").forEach(::assertLyricFont)
        assertThumb(lines[5].text, primary)
        assertContinuousTrack(lines[4].text, lines[6].text)
        save("lyrics-compact-320dp.png")
        val headerBounds = heading.fetchSemanticsNode().boundsInWindow
        val viewportBounds = viewport.fetchSemanticsNode().boundsInWindow
        val closeBounds = compose.onNodeWithContentDescription("Close lyrics").fetchSemanticsNode().boundsInWindow
        assertTrue("Collapse belongs at the trailing edge", closeBounds.left >= headerBounds.right)
        assertTrue(closeBounds.bottom <= viewportBounds.top)
        val row = compose.onNode(hasText(lines[5].text) and hasClickAction())
        row.performTouchInput {
            down(center)
            moveTo(center - Offset(0f, 35f), delayMillis = 100)
            up()
        }
        recenter.assertIsDisplayed().assertHasClickAction()
        assertThumb(lines[5].text, primary) // Browsing moves the cue on screen, not the playback position.
        assertEquals(viewportBounds, viewport.fetchSemanticsNode().boundsInWindow)
        assertEquals(headerBounds, heading.fetchSemanticsNode().boundsInWindow)
        assertTrue(recenter.fetchSemanticsNode().boundsInRoot.height >=
            48 * compose.activity.resources.displayMetrics.density - 1f)
        recenter.performTouchInput { click() }
        status.assertIsDisplayed()
        assertNoCommands()

        // The displayed composition intentionally stays stale between down and up.
        row.performTouchInput { down(center) }
        compose.runOnIdle {
            fixture.live = content.value.copy(lyrics = timedLyrics.copy(sourceGeneration = "replacement"), lyricsRead = 2)
        }
        row.performTouchInput { up() }
        assertNoCommands()
        compose.runOnIdle { fixture.live = content.value }
        row.performTouchInput { down(center) }
        compose.runOnIdle {
            assertTrue(fixture.playback.presentation.onlineReady)
            fixture.contentGranted = false // Independently revoke only the content grant while the transport stays ready.
        }
        row.performTouchInput { up() }
        assertNoCommands()
        compose.runOnIdle { fixture.contentGranted = true }

        val plain = timedLyrics.copy(state = LyricsState.PLAIN, lines = emptyList(), plainText = "Read-only lyrics")
        changeContent(plain)
        assertLyricFont("Read-only lyrics")
        compose.onNodeWithText("Read-only lyrics").assert(hasClickAction().not()).performTouchInput { click() }
        status.assertDoesNotExist()
        recenter.assertDoesNotExist()
        save("lyrics-plain-320dp.png")
        changeContent(timedLyrics.copy(state = LyricsState.NOT_FOUND, lines = emptyList()))
        compose.onNodeWithText("Lyrics unavailable").assertIsDisplayed().assert(hasClickAction().not())
        viewport.assertDoesNotExist()
        save("lyrics-missing-320dp.png")
        val invalid = timedLyrics.copy(lines = listOf(LyricLine(600_000, "Unusable timing")))
        changeContent(invalid)
        compose.onNodeWithText("Unusable timing").assert(hasClickAction().not()).performTouchInput { click() }
        status.assertDoesNotExist()
        compose.onNodeWithText("10:00").assertDoesNotExist()
        assertNoCommands()

        changeContent(timedLyrics)
        // Tap off the ink, outside the rail lane, to seek to this exact row.
        row.performTouchInput { click(Offset(width - 2f, center.y)) }
        compose.runOnIdle {
            val command = fixture.socket.commands.single()
            val action = command.getJSONObject("action")
            assertEquals(setOf("type", "positionMs"), action.keys().asSequence().toSet())
            assertEquals("seek", action.getString("type"))
            assertEquals(lines[5].startMs, action.getLong("positionMs"))
            val basis = command.getJSONObject("basis")
            assertEquals("room", basis.getString("sessionId"))
            assertEquals(1L, basis.getLong("generation"))
            assertEquals(1L, basis.getLong("revision"))
            assertEquals("visit-1", basis.getString("occurrence"))
            assertEquals(1L, basis.getLong("key"))
            assertFalse(fixture.playback.presentation.queue!!.desiredPlaying)
        }
        status.assertIsDisplayed() // Pending seek has no report; the verified rail does not flash away.
        active.assert(hasText(lines[5].text)).assert(hasClickAction().not())
        compose.backFrom(hasText("Night Drive"))
    }

    @Test fun largeAt320dpKeepsHeaderAndRailFixedAndRecoversWrappedFirstAndLast() {
        show(expectedScale = 1.65f)
        val headerBounds = heading.fetchSemanticsNode().boundsInWindow
        val viewportBounds = viewport.fetchSemanticsNode().boundsInWindow
        viewport.performScrollToIndex(14) // Native accessibility browse path must stop following as well.
        recenter.assertIsDisplayed()
        assertEquals(headerBounds, heading.fetchSemanticsNode().boundsInWindow)
        assertEquals(viewportBounds, viewport.fetchSemanticsNode().boundsInWindow)
        assertWrapped(lines[14].text)
        save("lyrics-compact-320dp-large.png")

        // While browsing, advancing the real reported position must not recenter.
        updatePosition(lines.first().startMs, revision = 2)
        recenter.assertIsDisplayed()
        compose.onNodeWithText(lines[14].text).assertIsDisplayed()
        recenter.performClick()
        active.assert(hasText(lines.first().text))
        assertFullyInViewport(lines.first().text)
        assertWrapped(lines.first().text)
        assertThumb(lines.first().text, primary, railStartsHere = true)
        save("lyrics-compact-320dp-large-first.png")
        updatePosition(lines[6].startMs, revision = 3)
        active.assert(hasText(lines[6].text))
        assertFullyInViewport(lines[6].text)
        assertWrapped(lines[6].text)
        updatePosition(lines.last().startMs, revision = 4)
        active.assert(hasText(lines.last().text))
        assertFullyInViewport(lines.last().text)
        assertWrapped(lines.last().text)
        assertThumb(lines.last().text, primary, railEndsHere = true)
        save("lyrics-compact-320dp-large-last.png")
        status.assertIsDisplayed()
        assertEquals(headerBounds, heading.fetchSemanticsNode().boundsInWindow)
        assertEquals(viewportBounds, viewport.fetchSemanticsNode().boundsInWindow)
        assertNoCommands()
        compose.onNodeWithContentDescription("Close lyrics").performClick()
        heading.assertDoesNotExist()
    }

    @Test fun wideRailUsesCueCentersAndGuardsDragCommit() {
        show(expectedScale = 1f, expectedWidth = 600)
        assertThumb(lines[5].text, primary)
        save("lyrics-wide-600dp.png")
        val gapped = timedLyrics.copy(lines = lines.mapIndexed { i, line ->
            if (i == 6) line.copy(text = "") else line
        } + LyricLine(250_000, "At the exact end") + LyricLine(251_000, "Past the end"))
        changeContent(gapped)
        updatePosition(gapped.lines[6].startMs, revision = 2)
        active.assertDoesNotExist()
        assertNoThumb(lines[5].text)
        val start = railPoint(lines[5].text)
        val end = railPoint(lines[7].text) - Offset(0f, 4f) // Within the nearest cue's center interval.
        viewport.performTouchInput { down(start); moveTo(end, delayMillis = 200) }
        assertNoCommands()
        compose.runOnIdle { fixture.contentGranted = false }
        viewport.performTouchInput { up() }
        assertNoCommands()
        status.assertIsDisplayed() // The lane drag is not a browse gesture.
        compose.runOnIdle { fixture.contentGranted = true }
        viewport.performTouchInput { down(start); moveTo(end, delayMillis = 200) }
        compose.runOnIdle { fixture.live = content.value.copy(lyricsRead = content.value.lyricsRead + 1) }
        viewport.performTouchInput { up() }
        assertNoCommands()
        compose.runOnIdle { fixture.live = content.value }

        updatePosition(250_000, revision = 3)
        val eof = compose.onNodeWithText("At the exact end")
        eof.assertIsDisplayed().assert(hasClickAction().not())
        compose.onNodeWithText("Past the end").assertIsDisplayed().assert(hasClickAction().not())
        assertNoThumb("At the exact end")
        assertNoThumb(lines.last().text)
        val eofPoint = railPoint("At the exact end")
        viewport.performTouchInput { click(eofPoint) }
        assertNoCommands()

        updatePosition(lines[5].startMs, revision = 4)
        changeContent(gapped.copy(sourceGeneration = ""))
        active.assert(hasClickAction().not())
        assertThumb(lines[5].text, muted)
        save("lyrics-wide-600dp-read-only.png")
        val readOnly = railPoint(lines[5].text)
        viewport.performTouchInput { click(readOnly) }
        assertNoCommands()

        changeContent(gapped)
        val stale = railPoint(lines[5].text)
        viewport.performTouchInput { down(stale) }
        compose.runOnIdle { fixture.snapshot(lines[5].startMs, revision = 5, occurrence = "visit-2") }
        compose.waitUntil(5_000) { fixture.playback.presentation.queue?.occurrence?.eventId == "visit-2" }
        viewport.performTouchInput { up() }
        assertNoCommands()
        changeContent(gapped)
        val from = railPoint(lines[5].text)
        // Preview inside the blank row, on the next cue's side of the midpoint.
        val to = (from + railPoint(lines[7].text)) / 2f + Offset(0f, 5f)
        viewport.performTouchInput { down(from); moveTo(to, delayMillis = 200) }
        assertNoCommands()
        active.assert(hasText(lines[5].text))
        assertThumb(lines[7].text, tertiary)
        assertNoThumb(lines[5].text)
        assertEquals("Preview fill extends beyond the verified playback cue", tertiary,
            viewport.captureToImage().asAndroidBitmap().getPixel(to.x.roundToInt(), to.y.roundToInt()))
        save("lyrics-wide-600dp-drag-preview.png")
        viewport.performTouchInput { cancel() } // Android ACTION_CANCEL must never submit a seek.
        assertNoCommands()
        assertThumb(lines[5].text, primary)

        viewport.performTouchInput {
            down(from); moveTo(to); moveTo(to.copy(x = width + 4f)); up()
        }
        assertNoCommands()
        assertThumb(lines[5].text, primary)
        viewport.performTouchInput {
            down(from); moveTo(to); moveTo(to.copy(y = height + 12f)); up()
        }
        assertNoCommands()
        assertThumb(lines[5].text, primary)
        status.assertIsDisplayed()

        viewport.performTouchInput { down(from); moveTo(to.copy(y = -4f)) }
        assertThumb(lines[5].text, primary) // Leaving temporarily restores the playback thumb.
        viewport.performTouchInput { moveTo(to, delayMillis = 200) }
        assertThumb(lines[7].text, tertiary) // Returning to the viewport can resume this drag.
        assertNoCommands()
        viewport.performTouchInput { up() }
        assertSeek(lines[7].startMs)
    }

    @Test fun keyboardFocusColorsThePlaybackThumbAndTrackWithoutMovingPlayback() {
        show(expectedScale = 1f, keyboard = true)
        val next = compose.onNode(hasText(lines[6].text) and hasClickAction())
        val before = railPixels(lines[5].text).first
        val played = railPoint(lines[4].text)
        next.requestFocus().assertIsFocused().assertIsDisplayed()
        assertThumb(lines[5].text, tertiary)
        assertNoThumb(lines[6].text)
        val focused = railPixels(lines[5].text).first
        assertNotEquals(before.getPixel(played.x.roundToInt(), played.y.roundToInt()),
            focused.getPixel(played.x.roundToInt(), played.y.roundToInt()))
        save("lyrics-compact-320dp-keyboard.png")
        next.performKeyInput { keyDown(Key.Enter) }
        assertNoCommands()
        next.performKeyInput { keyUp(Key.Enter) }
        assertSeek(lines[6].startMs)
    }

    @Test fun artistAndSystemBackRestoreOnlyTheExactFullPlayerOccurrence() {
        startPlayback(expectedScale = 1f)
        val loader = ImageLoader.Builder(compose.activity).build()
        var lyricReads = 0
        val api = object : TrackContentApi {
            override val active = MutableStateFlow(true)
            override val isCurrent get() = active.value
            override suspend fun waveform(trackId: String) = TrackWaveform(trackId, WaveformState.UNAVAILABLE, "", null, "energy-u8-v1")
            override suspend fun lyrics(trackId: String) = timedLyrics.also { lyricReads++ }
        }
        var artist by mutableStateOf(false)
        var anchor by mutableStateOf<PlayerCreditReturn?>(null)
        var creditActivations = 0
        var playerDismissals = 0
        compose.setContent {
            SpofifyTheme {
                BackHandler(enabled = artist) { artist = false }
                if (artist) Text("Artist destination")
                else FullPlayer(fixture.playback, loader, api, localContent = false, creditReturn = anchor,
                    onCreditReturnUsed = { anchor = null }, onNavigate = { destination, back ->
                        assertEquals(MusicDestination.Detail(MusicKind.ARTIST, "artist"), destination)
                        assertEquals(PlayerCreditPlace.LYRICS, back?.place)
                        creditActivations++
                        anchor = back
                        artist = true
                    }, onDismiss = { playerDismissals++ })
            }
        }
        val close = compose.onNodeWithContentDescription("Close lyrics")
        val opener = compose.onNode(hasText(lines[5].text) and hasClickAction())
        fun artistTap() {
            close.assertIsDisplayed()
            // Identify the text in the lyrics dialog rather than the underlying player's credit.
            val link = compose.onNode(hasText("Halcyon Avenue") and
                hasAnyAncestor(hasAnyDescendant(hasContentDescription("Close lyrics"))), useUnmergedTree = true)
            val layouts = mutableListOf<TextLayoutResult>()
            link.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            link.performTouchInput { click(layouts.single().getBoundingBox(1).center) }
        }
        opener.performClick()
        artistTap()
        compose.onNodeWithText("Artist destination").assertIsDisplayed()
        compose.runOnIdle { assertEquals("visit-1", anchor?.occurrenceId); assertEquals(1, creditActivations) }
        compose.backFrom(hasText("Artist destination"))
        close.assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Close lyrics").assertCountEquals(1)
        save("lyrics-credit-return.png")
        compose.backFrom(hasContentDescription("Close lyrics"))
        opener.assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, lyricReads) }
        opener.performClick()
        artistTap()
        compose.onNodeWithText("Artist destination").assertIsDisplayed()
        compose.runOnIdle { fixture.snapshot(lines[5].startMs, revision = 2, occurrence = "visit-2") }
        compose.waitUntil(5_000) { fixture.playback.presentation.queue?.occurrence?.eventId == "visit-2" }
        compose.backFrom(hasText("Artist destination"))
        close.assertDoesNotExist()
        opener.assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, creditActivations); assertEquals(0, playerDismissals); assertEquals(2, lyricReads) }
        val collapse = compose.onNodeWithContentDescription("Collapse player")
        collapse.performScrollTo().assertIsDisplayed().assertHasClickAction()
        val albumBounds = compose.onNodeWithText("Midnight").fetchSemanticsNode().boundsInWindow
        val collapseBounds = collapse.fetchSemanticsNode().boundsInWindow
        assertTrue(albumBounds.right <= collapseBounds.left)
        assertEquals(albumBounds.center.y, collapseBounds.center.y, 1f)
        collapse.performClick()
        compose.runOnIdle { assertEquals(1, playerDismissals) }
        assertNoCommands()
    }

    @Test fun measuredWaveformAt320dpKeepsControlsAlignedWithoutReadout() {
        startPlayback(expectedScale = 1f)
        val loader = ImageLoader.Builder(compose.activity).build()
        val releaseMeasured = CompletableDeferred<Unit>()
        val api = object : TrackContentApi {
            override val active = MutableStateFlow(true)
            override val isCurrent get() = active.value
            private var reads = 0

            override suspend fun waveform(trackId: String): TrackWaveform {
                val read = ++reads
                if (read == 2) releaseMeasured.await()
                return TrackWaveform(trackId, WaveformState.READY, "wave-$read", "synthetic-product",
                    "energy-u8-v1", frames = 12_000_000, sampleRate = 48_000,
                    channels = 1, durationSeconds = 250.0, bins = syntheticEnergyBins(),
                    integratedLoudnessLufs = if (read == 2) -21.1 else null)
            }

            override suspend fun lyrics(trackId: String) = timedLyrics
        }
        compose.setContent {
            SpofifyTheme {
                FullPlayer(fixture.playback, loader, api, localContent = false, creditReturn = null,
                    onCreditReturnUsed = {}, onNavigate = { _, _ -> error("Unexpected navigation") },
                    onDismiss = { error("Unexpected dismissal") })
            }
        }

        val waveform = hasContentDescription("Waveform seek")
        val seek = compose.onNode(waveform)
        val play = compose.onNodeWithContentDescription("Play")
        val output = compose.onNodeWithContentDescription("Playback devices:", substring = true)
        val queue = compose.onNodeWithContentDescription("See queue")
        fun controlBounds() = listOf(seek, play, output, queue).map { it.getUnclippedBoundsInRoot() }

        compose.waitUntilExactlyOneExists(waveform, 5_000)
        val unmeasured = controlBounds()
        compose.runOnIdle { fixture.snapshot(lines[5].startMs, revision = 2, occurrence = "visit-2") }
        // Wait for the new visit to discard the previous analysis before releasing the reply.
        compose.waitUntilExactlyOneExists(hasContentDescription("Playback position"), 5_000)
        val waiting = compose.onNodeWithContentDescription("Playback position")
        val bounds = waiting.assertIsDisplayed().getUnclippedBoundsInRoot()
        save("full-player-waiting-320dp.png")
        releaseMeasured.complete(Unit)
        compose.waitUntilExactlyOneExists(waveform, 5_000)
        assertEquals(bounds, seek.getUnclippedBoundsInRoot())
        compose.onNode(hasText("LUFS", substring = true), useUnmergedTree = true).assertDoesNotExist()
        assertEquals("Measured metadata moved seek, Play, output, or queue", unmeasured, controlBounds())

        queue.performScrollTo().assertIsDisplayed()
        save("full-player-measured-waveform-320dp.png")
        assertEquals("Play must be fully visible with the revealed control row",
            play.getUnclippedBoundsInRoot(), play.getBoundsInRoot())
        fun center(node: SemanticsNodeInteraction) = node.assertIsDisplayed().fetchSemanticsNode().boundsInWindow.center
        val outputCenter = center(output)
        val queueCenter = center(queue)
        val playCenter = center(play)
        assertEquals(outputCenter.y, queueCenter.y, 1f)
        // The captioned footer aligns to the edges of the seek area, not to the icon-only slots.
        // Material widens Slider semantics beyond the visible track. Compare the
        // actual layout to the footer, without shrinking its accessibility target.
        val slider = seek.fetchSemanticsNode()
        val seekBounds = compose.runOnIdle { slider.layoutInfo.coordinates.boundsInWindow() }
        assertTrue(slider.boundsInWindow.left <= seekBounds.left && slider.boundsInWindow.right >= seekBounds.right)
        val outputBounds = output.fetchSemanticsNode().boundsInWindow
        val queueBounds = queue.fetchSemanticsNode().boundsInWindow
        assertEquals(seekBounds.left, outputBounds.left, 1f)
        assertEquals(seekBounds.right, queueBounds.right, 1f)
        assertTrue(outputBounds.right <= queueBounds.left)
        assertEquals(seekBounds.center.x, playCenter.x, 1f)
        assertEquals(center(compose.onNodeWithContentDescription("Shuffle")).x, center(compose.onNodeWithText("0:59")).x, 1f)
        assertEquals(center(compose.onNodeWithContentDescription("Repeat off")).x, center(compose.onNodeWithText("4:10")).x, 1f)

        assertNoCommands()
        seek.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(20f)) }
        assertSeek(20_000)
    }

    @Test fun newSelectionShowsItsTitleBeforeTheDeviceResponds() {
        startPlayback(expectedScale = 1f)
        val selected = MusicItem(MusicKind.TRACK, "7hMAc1FU4KcTdeV8H9a2LR", "Sea of Light",
            listOf(Artist("artist", "Aria Vale")), "album", "Horizon", "", 185_000, 1, true, 0, 0)
        val loader = ImageLoader.Builder(compose.activity).build()
        val content = object : TrackContentApi {
            override val active = MutableStateFlow(true)
            override val isCurrent get() = active.value
            override suspend fun waveform(trackId: String): TrackWaveform = awaitCancellation()
            override suspend fun lyrics(trackId: String): TrackLyrics = awaitCancellation()
        }
        try {
            var expanded by mutableStateOf(false)
            compose.setContent {
                SpofifyTheme {
                    if (expanded) FullPlayer(fixture.playback, loader, content, localContent = false, creditReturn = null,
                        onCreditReturnUsed = {}, onNavigate = { _, _ -> error("Navigation") }, onDismiss = {})
                    else MiniPlayer(fixture.playback, loader, onExpand = { expanded = true }, onDevices = {},
                        onNavigate = { error("Navigation") })
                }
            }
            compose.runOnIdle {
                assertTrue(fixture.playback.playOrderedTrack(selected, listOf("night", selected.id)))
                val selection = fixture.socket.commands.single().getJSONObject("action").getJSONObject("selection")
                assertEquals(selected.id, selection.getJSONObject("track").getString("id"))
                assertFalse(selection.toString().contains(selected.name))
            }
            compose.onNodeWithContentDescription("Open player for Sea of Light").assertIsDisplayed()
            compose.runOnIdle { expanded = true }
            compose.onNodeWithText("Sea of Light").assertIsDisplayed()
            compose.onNodeWithText("Aria Vale", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText(selected.id).assertDoesNotExist()
            save("pending-track-title.png")
        } finally { loader.shutdown() }
    }

    @Test fun transportKeepsTheCurrentLineAndWaveformWhileWaitingForTheDevice() {
        startPlayback(expectedScale = 1f, cursorMs = 0)
        val cover = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xff174154.toInt())
            val canvas = android.graphics.Canvas(this)
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            paint.color = 0xffffb278.toInt()
            canvas.drawCircle(48f, 44f, 27f, paint)
            paint.color = 0xff0f212d.toInt()
            canvas.drawRect(0f, 52f, 96f, 96f, paint)
            paint.color = 0xffffb278.toInt()
            repeat(6) { i -> canvas.drawRect(26f + 3*i, 55f + 5*i, 70f - 3*i, 57f + 5*i, paint) }
        }
        val bytes = java.io.ByteArrayOutputStream().also { cover.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val loader = artworkLoader(compose.activity, object : LibraryApi {
            override suspend fun artistAlbums(id: String, offset: Int) = error("No browsing")
            override suspend fun albumTracks(id: String, offset: Int) = error("No browsing")
            override suspend fun detail(kind: MusicKind, id: String) = error("No browsing")
            override suspend fun artwork(kind: MusicKind, id: String) = bytes
        })
        var expanded by mutableStateOf(false)
        var waveformReads = 0
        val api = object : TrackContentApi {
            override val active = MutableStateFlow(true)
            override val isCurrent get() = active.value
            override suspend fun waveform(trackId: String): TrackWaveform {
                waveformReads++
                return TrackWaveform(trackId, WaveformState.READY, "wave", "product",
                    "energy-u8-v1", frames = 12_000_000, sampleRate = 48_000, channels = 1,
                    durationSeconds = 250.0, bins = List(2048) { 40 + (it / 48 * 89) % 192 })
            }
            override suspend fun lyrics(trackId: String) = timedLyrics
        }
        try {
            compose.setContent {
                SpofifyTheme {
                    FullPlayer(fixture.playback, loader, api, localContent = false, creditReturn = null, expanded = expanded,
                        onCreditReturnUsed = {}, onNavigate = { _, _ -> error("Navigation") }, onDismiss = {})
                }
            }
            // The mini player has already selected this visit. Opening the dialog must
            // paint its measured envelope immediately without starting a second read.
            compose.runOnIdle { assertEquals(1, waveformReads); expanded = true }
            val seek = compose.onNodeWithContentDescription("Waveform seek")
            seek.assertIsDisplayed()
            compose.runOnIdle { assertEquals(1, waveformReads) }
            val line = compose.onNodeWithText(lines[5].text)
            line.assertIsDisplayed()
            save("transport-paused.png")
            compose.onNodeWithContentDescription("Play").performClick()
            compose.onNodeWithContentDescription("Pause").assertIsDisplayed()
            save("transport-pending.png")
            line.assertIsDisplayed()
            seek.assertIsDisplayed()
            compose.onNodeWithText("0:59").assertIsDisplayed()
            compose.runOnIdle {
                val command = fixture.socket.commands.single()
                assertEquals("resume", command.getJSONObject("action").getString("type"))
                fixture.snapshot(lines[5].startMs, revision = 2, playing = true)
                fixture.socket.frames.trySend("""{"type":"result","status":"applied","revision":2,"id":"${command.getString("id")}"}""").getOrThrow()
            }
            compose.waitUntil(5_000) { fixture.playback.presentation.isPlaying }
            line.assertIsDisplayed()
            // The accessibility clock keeps ticking. Capture this window without
            // waiting for an accessibility event-free interval.
            File(compose.activity.cacheDir, "transport-playing.png").outputStream().use { output ->
                val screen = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
                check(screen.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
            seek.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(74f)) }
            compose.onNodeWithText(lines[8].text).assertIsDisplayed()
            save("transport-seek.png")
        } finally { loader.shutdown() }
    }

    private fun startPlayback(expectedScale: Float, expectedWidth: Int = 320, cursorMs: Long = lines[5].startMs) {
        assumeTrue("Hosted lyrics fixture must run at its explicit display configuration",
            InstrumentationRegistry.getArguments().getString("lyricsHosted") == "true")
        assertEquals(expectedWidth, compose.activity.resources.configuration.screenWidthDp)
        assertEquals(expectedScale, compose.activity.resources.configuration.fontScale, .02f)
        compose.runOnUiThread {
            fixture.channel.connect("Phone", "phone")
            fixture.snapshot(lines[5].startMs, revision = 1, cursorMs = cursorMs)
        }
        compose.waitUntil(5_000) { fixture.playback.presentation.lyricClock()?.elapsedMs == lines[5].startMs }
    }

    private fun show(expectedScale: Float, expectedWidth: Int = 320, keyboard: Boolean = false) {
        startPlayback(expectedScale, expectedWidth)
        changeContent(timedLyrics)
        compose.setContent {
            SpofifyTheme {
                val themeFont = requireNotNull(MaterialTheme.typography.bodyLarge.fontFamily)
                val colors = MaterialTheme.colorScheme
                val input = LocalInputModeManager.current
                SideEffect {
                    expectedLyricFont = themeFont
                    primary = colors.primary.toArgb()
                    tertiary = colors.tertiary.toArgb()
                    muted = colors.onSurfaceVariant.toArgb()
                    if (keyboard) input.requestInputMode(InputMode.Keyboard)
                }
                val playback = fixture.playback.observeState()
                if (visible.value) PlayerLyricsSheet(fixture.track, content, playback, fixture.playback,
                    { fixture.live.takeIf { fixture.contentGranted } }, { error("No music destination needed for this fixture") }) {
                    visible.value = false
                }
            }
        }
        compose.waitForIdle()
        heading.assertIsDisplayed()
        compose.onNodeWithText("Halcyon Avenue", useUnmergedTree = true).assertIsDisplayed()
    }

    private fun updatePosition(ms: Long, revision: Long) {
        compose.runOnIdle { fixture.snapshot(ms, revision) }
        compose.waitUntil(5_000) { fixture.playback.presentation.lyricClock()?.elapsedMs == ms }
        compose.waitForIdle()
    }

    private fun textLayout(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    private fun assertLyricFont(text: String) {
        assertEquals("Lyric sheet font for $text", expectedLyricFont, textLayout(text).layoutInput.style.fontFamily)
    }

    private fun assertWrapped(text: String) {
        val layout = textLayout(text)
        assertTrue("Expected wrapping: $text", layout.lineCount > 1)
        assertFalse("Lyric must not be clipped: $text", layout.hasVisualOverflow)
    }

    private fun assertFullyInViewport(text: String) {
        val list = viewport.getUnclippedBoundsInRoot()
        val row = compose.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("$text: $row must be within $list", row.top >= list.top && row.bottom <= list.bottom)
    }

    private fun changeContent(lyrics: TrackLyrics) = compose.runOnUiThread {
        val binding = requireNotNull(fixture.playback.presentation.lyricVisit()).binding
        val next = TrackContentState("night", binding, lyrics = lyrics, lyricsRead = content.value.lyricsRead + 1)
        fixture.live = next
        content.value = next
    }

    private fun assertNoCommands() = compose.runOnIdle { assertTrue(fixture.socket.commands.toString(), fixture.socket.commands.isEmpty()) }

    private val density get() = compose.activity.resources.displayMetrics.density

    private fun railPoint(text: String): Offset {
        val top = viewport.fetchSemanticsNode().boundsInRoot.top
        val center = compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.center.y
        // The text is centered in its row, and the 48dp hit lane starts after the 4dp content inset.
        return Offset(28 * density, center - top)
    }

    private fun railPixels(text: String): Pair<Bitmap, Offset> = viewport.captureToImage().asAndroidBitmap() to railPoint(text)

    private fun assertThumb(text: String, color: Int, railStartsHere: Boolean = false, railEndsHere: Boolean = false) {
        val (image, point) = railPixels(text)
        val x = point.x.roundToInt()
        val y = point.y.roundToInt()
        val wing = (4 * density).roundToInt()
        assertEquals("Thumb isn't centered on '$text'", color, image.getPixel(x, y))
        assertEquals("Center was only a narrow track at '$text'", color, image.getPixel(x + wing, y))
        val beyondThumb = (9 * density).roundToInt()
        if (railStartsHere) assertEquals(image.getPixel(x + wing, y - beyondThumb), image.getPixel(x, y - beyondThumb))
        if (railEndsHere) assertEquals(image.getPixel(x + wing, y + beyondThumb), image.getPixel(x, y + beyondThumb))
    }

    private fun assertContinuousTrack(from: String, to: String) {
        val (image, first) = railPixels(from)
        val last = railPoint(to)
        val x = first.x.roundToInt()
        val outside = (7 * density).roundToInt()
        assertNotEquals(image.getPixel(x, first.y.roundToInt()), image.getPixel(x, last.y.roundToInt()))
        for (y in first.y.roundToInt()..last.y.roundToInt()) {
            assertNotEquals("Gap in rail at y=$y", image.getPixel(x + outside, y), image.getPixel(x, y))
        }
        assertNoThumb(from)
        assertNoThumb(to)
    }

    private fun assertNoThumb(text: String) {
        val (image, point) = railPixels(text)
        val pixel = image.getPixel((point.x + 4 * density).roundToInt(), point.y.roundToInt())
        assertFalse("Unexpected thumb on '$text'", pixel in listOf(primary, tertiary, muted))
    }

    private fun assertSeek(ms: Long) = compose.runOnIdle {
        val action = fixture.socket.commands.single().getJSONObject("action")
        assertEquals("seek", action.getString("type"))
        assertEquals(ms, action.getLong("positionMs"))
        assertFalse(fixture.playback.presentation.queue!!.desiredPlaying)
    }

    private fun save(name: String) {
        compose.waitForIdle()
        File(compose.activity.cacheDir, name).outputStream().use { output ->
            check(captureSettledWindow().compress(Bitmap.CompressFormat.PNG, 100, output))
        }
    }

    internal class Fixture {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val socket = Socket()
        var contentGranted = true
        var live = TrackContentState()
        val track = PlaybackTrack("night", "Night Drive", listOf(PlaybackArtist("Halcyon Avenue", "artist")),
            "Midnight", "album", 250.0, 1, 1, "low")
        val channel = AccountChannel(PlaybackTransport { _, _, _ -> socket }, object : AudioExecutor {
            override val observations = emptyFlow<AudioObservation>()
            override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double) = error("Remote output only")
            override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double,
                desiredPlaying: Boolean, isAuthorized: () -> Boolean) = error("Remote output only")
            override fun pause() = Unit
            override fun facts() = AudioFacts()
        }, scope)
        val playback = AppPlayback(channel) { true }

        fun snapshot(ms: Long, revision: Long, occurrence: String = "visit-1", cursorMs: Long = ms, playing: Boolean = false) {
            val now = System.currentTimeMillis()
            socket.frames.trySend("""{
                "type":"snapshot","sessionId":"room","connectionId":"socket","revision":$revision,
                "owner":{"generation":1,"deviceId":"remote"},
                "devices":[{"deviceId":"phone","name":"Phone","canPlay":true},{"deviceId":"remote","name":"Remote","canPlay":true}],
                "player":{"queue":[{"id":"night","name":"Night Drive","artists":[{"name":"Halcyon Avenue","id":"artist"}],
                  "albumId":"album","albumName":"Midnight","duration":250,"key":1,"order":1,"intent":"low"}],
                  "cursor":{"key":1,"occurrence":"$occurrence","positionMs":$cursorMs,"desiredPlaying":$playing},"repeat":"off","shuffle":false},
                "observation":{"key":1,"occurrence":"$occurrence","positionMs":$ms,"sampledAtMs":$now,"status":"${if (playing) "playing" else "paused"}"},"serverTimeMs":$now
            }""").getOrThrow()
        }
        fun close() { channel.close(); scope.cancel() }
    }

    internal class Socket : PlaybackConnection {
        val frames = Channel<String>(Channel.UNLIMITED)
        override val messages = frames.receiveAsFlow()
        override var isOpen = true
            private set
        val commands = mutableListOf<JSONObject>()
        override fun send(text: String): Boolean {
            if (!isOpen) return false
            val message = JSONObject(text)
            if (message.getString("type") == "command") commands += message
            return true
        }
        override fun close() { isOpen = false; frames.close() }
    }

    private companion object {
        val lines = listOf(
            LyricLine(33_000, "We started out before the morning, with every window open and the radio turned low"),
            LyricLine(40_000, "Let the windows catch the rain"),
            LyricLine(44_000, "Take the long way out of town"),
            LyricLine(51_000, "The streetlights fade behind us"),
            LyricLine(55_000, "We leave the city in the rain"),
            LyricLine(59_125, "And let the night carry us home"),
            LyricLine(64_000, "The wheels keep time under the bridges, past the station and across the valley where the river bends"),
            LyricLine(69_000, "Before the morning comes again"),
            LyricLine(74_000, "The road is quiet now"),
            LyricLine(80_000, "There is nothing left to say"),
            LyricLine(84_000, "The lights begin to blur"),
            LyricLine(90_000, "No sign of morning yet"),
            LyricLine(95_000, "Still another mile to go"),
            LyricLine(100_000, "Under the blue and silver sky"),
            LyricLine(104_000, "The sky breaks open in the east"),
            LyricLine(109_000, "We cross another empty mile"),
            LyricLine(113_000, "Hold on to what the dark has left"),
            LyricLine(117_000, "And listen for the morning"),
            LyricLine(122_000, "The road is quiet now"),
            LyricLine(127_000, "We leave the city in the rain"),
            LyricLine(132_000, "Until the colors come back"),
            LyricLine(138_000, "Beyond the last turn, the lights of home shine in the long and quiet morning"),
        )
        val timedLyrics = TrackLyrics("night", LyricsState.TIMED, "recording", "source", lines = lines)
    }
}
