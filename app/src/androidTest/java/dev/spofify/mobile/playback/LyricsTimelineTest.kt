package dev.spofify.mobile.playback

import android.graphics.Bitmap
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.test.platform.app.InstrumentationRegistry
import coil3.ImageLoader
import dev.spofify.mobile.core.content.*
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.feature.library.MusicDestination
import dev.spofify.mobile.feature.personal.captureSettledWindow
import java.io.File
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
    private val viewport get() = compose.onNode(hasScrollToIndexAction())
    private val heading get() = compose.onNodeWithText("Night Drive")
    private val active get() = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Current lyric"))
    private val status get() = compose.onNodeWithText("Following")
    private val recenter get() = compose.onNodeWithText("Current line")

    @After fun closeChannel() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(fixture::close)
    }

    @Test fun defaultAt320dpGuardsNativeGesturesAndPreservesPause() {
        show(expectedScale = 1f)
        status.assertIsDisplayed().assert(hasClickAction().not())
        active.assert(hasText(lines[5].text)).assertIsDisplayed()
        listOf("Night Drive", "Halcyon Avenue", lines[5].text, "Following").forEach(::assertLyricFont)
        save("lyrics-compact-320dp.png")
        val headerBounds = heading.fetchSemanticsNode().boundsInWindow
        val viewportBounds = viewport.fetchSemanticsNode().boundsInWindow
        val row = compose.onNode(hasText(lines[5].text) and hasClickAction())
        row.performTouchInput {
            down(center)
            moveTo(center - Offset(0f, 35f), delayMillis = 100)
            up()
        }
        recenter.assertIsDisplayed().assertHasClickAction()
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
        val invalid = timedLyrics.copy(lines = listOf(LyricLine(600_000, "Unusable timing")))
        changeContent(invalid)
        compose.onNodeWithText("Unusable timing").assert(hasClickAction().not()).performTouchInput { click() }
        status.assertDoesNotExist()
        compose.onNodeWithText("10:00").assertDoesNotExist()
        assertNoCommands()

        changeContent(timedLyrics)
        // Tap the timestamp gutter, not the text; the whole row must be the one target.
        row.performTouchInput { click(Offset(width * .03f, center.y)) }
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
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        heading.assertDoesNotExist()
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
        updatePosition(lines[6].startMs, revision = 3)
        active.assert(hasText(lines[6].text))
        assertFullyInViewport(lines[6].text)
        assertWrapped(lines[6].text)
        updatePosition(lines.last().startMs, revision = 4)
        active.assert(hasText(lines.last().text))
        assertFullyInViewport(lines.last().text)
        status.assertIsDisplayed()
        assertEquals(headerBounds, heading.fetchSemanticsNode().boundsInWindow)
        assertEquals(viewportBounds, viewport.fetchSemanticsNode().boundsInWindow)
        assertNoCommands()
        compose.onNodeWithContentDescription("Close lyrics").performClick()
        heading.assertDoesNotExist()
    }

    @Test fun artistAndSystemBackRestoreOnlyTheExactFullPlayerOccurrence() {
        startPlayback(expectedScale = 1f)
        val loader = ImageLoader.Builder(compose.activity).build()
        val api = object : TrackContentApi {
            override val active = MutableStateFlow(true)
            override val isCurrent get() = active.value
            override suspend fun waveform(trackId: String) = TrackWaveform(trackId, WaveformState.UNAVAILABLE, "", null, "")
            override suspend fun lyrics(trackId: String) = timedLyrics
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
        fun back() = InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        opener.performClick()
        artistTap()
        compose.onNodeWithText("Artist destination").assertIsDisplayed()
        compose.runOnIdle { assertEquals("visit-1", anchor?.occurrenceId); assertEquals(1, creditActivations) }
        back()
        close.assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Close lyrics").assertCountEquals(1)
        save("lyrics-credit-return.png")
        back()
        close.assertDoesNotExist()
        opener.assertIsDisplayed()
        opener.performClick()
        artistTap()
        compose.onNodeWithText("Artist destination").assertIsDisplayed()
        compose.runOnIdle { fixture.snapshot(lines[5].startMs, revision = 2, occurrence = "visit-2") }
        compose.waitUntil(5_000) { fixture.playback.presentation.queue?.occurrence?.eventId == "visit-2" }
        back()
        close.assertDoesNotExist()
        opener.assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, creditActivations); assertEquals(0, playerDismissals) }
        assertNoCommands()
    }

    @Test fun integratedLoudnessAt320dpTracksOnlyTheCurrentFullPlayerOccurrence() {
        startPlayback(expectedScale = 1f)
        val loader = ImageLoader.Builder(compose.activity).build()
        val lateStarted = CompletableDeferred<Unit>()
        val lateReply = CompletableDeferred<Unit>()
        val lateFinished = CompletableDeferred<Unit>()
        val api = object : TrackContentApi {
            override val active = MutableStateFlow(true)
            override val isCurrent get() = active.value
            private var reads = 0

            override suspend fun waveform(trackId: String): TrackWaveform {
                val read = ++reads
                val level = when (read) {
                    1, 4 -> null // A ready waveform from an older server or unmeasured recording.
                    2 -> -21.1
                    3 -> try {
                        withContext(NonCancellable) {
                            lateStarted.complete(Unit)
                            lateReply.await()
                            -31.4
                        }
                    } finally { lateFinished.complete(Unit) }
                    5 -> -15.0
                    else -> error("Unexpected waveform read $read")
                }
                return TrackWaveform(trackId, WaveformState.READY, "wave-$read", "synthetic-product",
                    "peak-u8-two-pass-v1-half-up", frames = 12_000_000, sampleRate = 48_000,
                    channels = 1, durationSeconds = 250.0, bins = List(2048) { 16 + it % 48 },
                    integratedLoudnessLufs = level)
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

        fun visit(revision: Long) {
            val id = "visit-$revision"
            compose.runOnIdle { fixture.snapshot(lines[5].startMs, revision, id) }
            compose.waitUntil(5_000) { fixture.playback.presentation.queue?.occurrence?.eventId == id }
        }
        fun label(text: String) = compose.onNodeWithText(text, useUnmergedTree = true)
        fun assertNoLevel() = compose.onNode(hasText("LUFS", substring = true), useUnmergedTree = true)
            .assertDoesNotExist()
        val waveform = hasContentDescription("Waveform seek")
        val seek = compose.onNode(waveform)
        val play = compose.onNodeWithContentDescription("Play")
        val output = compose.onNodeWithContentDescription("Playback devices:", substring = true)
        val queue = compose.onNodeWithContentDescription("See queue")
        fun controlBounds() = listOf(seek, play, output, queue).map { it.getUnclippedBoundsInRoot() }

        try {
            compose.waitUntilExactlyOneExists(waveform, 5_000)
            assertNoLevel()
            val unmeasuredOpening = controlBounds()
            visit(2)
            val first = "−21.1 LUFS"
            compose.waitUntilExactlyOneExists(hasText(first), 5_000)
            val measuredOpening = controlBounds()
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("loudness_opening_controls_dp",
                    "seek, Play, output, queue: unmeasured=$unmeasuredOpening; measured=$measuredOpening")
            })
            assertEquals("LUFS changed the initial seek, Play, output, or queue bounds",
                unmeasuredOpening, measuredOpening)

            // Ancillary metadata may be below the fold. Reveal the entire existing button row.
            queue.performScrollTo().assertIsDisplayed()
            save("loudness-compact-320dp-measured.png")
            val level = label(first).assertIsDisplayed().assert(hasClickAction().not())
            assertEquals("Play must be fully visible with the revealed control row",
                play.getUnclippedBoundsInRoot(), play.getBoundsInRoot())
            val outputBounds = output.assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val queueBounds = queue.fetchSemanticsNode().boundsInWindow
            val levelBounds = level.fetchSemanticsNode().boundsInWindow
            assertTrue(outputBounds.right <= levelBounds.left && levelBounds.right <= queueBounds.left)
            assertEquals((outputBounds.center.x + queueBounds.center.x) / 2f, levelBounds.center.x, 1f)
            assertEquals(outputBounds.center.y, levelBounds.center.y, 1f)
            assertEquals(queueBounds.center.y, levelBounds.center.y, 1f)
            assertLoudnessFits(level, first)

            visit(3)
            compose.waitUntil(5_000) { lateStarted.isCompleted }
            assertNoLevel() // The previous occurrence's value must not stick while this one loads.
            visit(4)
            compose.waitUntilExactlyOneExists(waveform, 5_000)
            assertNoLevel() // Missing loudness doesn't discard the ready waveform.
            lateReply.complete(Unit)
            compose.waitUntil(5_000) { lateFinished.isCompleted }
            assertNoLevel() // The late measurement belongs to the previous occurrence.
            save("loudness-compact-320dp-unmeasured.png")

            visit(5)
            compose.waitUntilExactlyOneExists(hasText("−15.0 LUFS"), 5_000)
            assertLoudnessFits(label("−15.0 LUFS").assertIsDisplayed(), "−15.0 LUFS")
            label(first).assertDoesNotExist()
            label("−31.4 LUFS").assertDoesNotExist()
            assertNoCommands()
        } finally {
            lateReply.complete(Unit)
        }
    }

    private fun assertLoudnessFits(label: SemanticsNodeInteraction, text: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        label.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val glyphs = text.indices.map(layout::getBoundingBox)
        val lineLeft = layout.getLineLeft(0)
        val lineRight = layout.getLineRight(0)
        val clipped = label.getBoundsInRoot()
        val full = label.getUnclippedBoundsInRoot()
        val diagnostics = "text=$text, didOverflowWidth=${layout.didOverflowWidth}, " +
            "didOverflowHeight=${layout.didOverflowHeight}, size=${layout.size}px, constraints=${layout.layoutInput.constraints}, " +
            "paragraph=${layout.multiParagraph.width}x${layout.multiParagraph.height}px, " +
            "lineX=[$lineLeft,$lineRight]px, firstGlyph=${glyphs.first()}, lastGlyph=${glyphs.last()}, " +
            "viewportDp=$clipped, fullNodeDp=$full"
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("loudness_layout", diagnostics)
        })
        assertEquals(diagnostics, 1, layout.lineCount)
        assertEquals(diagnostics, text.length, layout.getLineEnd(0, visibleEnd = true))
        assertFalse(diagnostics, layout.didOverflowHeight)
        // Plain Text semantics rebuild a MultiParagraph at the parent's max width
        // but retain the actual shrink-wrapped size. Compare laid-out text, not that width.
        val tolerance = 0.5f // Pixel rounding only.
        assertTrue(diagnostics, lineLeft >= -tolerance && lineRight <= layout.size.width + tolerance)
        assertTrue(diagnostics, glyphs.all {
            it.left >= -tolerance && it.top >= -tolerance &&
                it.right <= layout.size.width + tolerance && it.bottom <= layout.size.height + tolerance
        })
        assertEquals(diagnostics, full, clipped)
    }

    private fun startPlayback(expectedScale: Float) {
        assumeTrue("Hosted lyrics fixture must run at its explicit display configuration",
            InstrumentationRegistry.getArguments().getString("lyricsHosted") == "true")
        assertEquals(320, compose.activity.resources.configuration.screenWidthDp)
        assertEquals(expectedScale, compose.activity.resources.configuration.fontScale, .02f)
        compose.runOnUiThread {
            fixture.channel.connect("Phone", "phone")
            fixture.snapshot(lines[5].startMs, revision = 1)
        }
        compose.waitUntil(5_000) { fixture.playback.presentation.lyricClock()?.elapsedMs == lines[5].startMs }
    }

    private fun show(expectedScale: Float) {
        startPlayback(expectedScale)
        changeContent(timedLyrics)
        compose.setContent {
            SpofifyTheme {
                val themeFont = requireNotNull(MaterialTheme.typography.bodyLarge.fontFamily)
                SideEffect { expectedLyricFont = themeFont }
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

    private fun save(name: String) {
        compose.waitForIdle()
        File(compose.activity.cacheDir, name).outputStream().use { output ->
            check(captureSettledWindow().compress(Bitmap.CompressFormat.PNG, 100, output))
        }
    }

    private class Fixture {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val socket = Socket()
        var contentGranted = true
        var live = TrackContentState()
        val track = PlaybackTrack("night", "Night Drive", listOf(PlaybackArtist("Halcyon Avenue", "artist")),
            "Midnight", "album", 250.0, 1, 1, "low")
        val channel = AccountChannel(PlaybackTransport { _, _ -> socket }, object : AudioExecutor {
            override val observations = emptyFlow<AudioObservation>()
            override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double) = error("Remote output only")
            override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double,
                desiredPlaying: Boolean, isAuthorized: () -> Boolean) = error("Remote output only")
            override fun pause() = Unit
            override fun facts() = AudioFacts()
        }, scope)
        val playback = AppPlayback(channel) { true }

        fun snapshot(ms: Long, revision: Long, occurrence: String = "visit-1") {
            val now = System.currentTimeMillis()
            socket.frames.trySend("""{
                "type":"snapshot","sessionId":"room","connectionId":"socket","revision":$revision,
                "owner":{"generation":1,"deviceId":"remote"},
                "devices":[{"deviceId":"phone","name":"Phone","canPlay":true},{"deviceId":"remote","name":"Remote","canPlay":true}],
                "player":{"queue":[{"id":"night","name":"Night Drive","artists":[{"name":"Halcyon Avenue","id":"artist"}],
                  "albumId":"album","albumName":"Midnight","duration":250,"key":1,"order":1,"intent":"low"}],
                  "cursor":{"key":1,"occurrence":"$occurrence","positionMs":$ms,"desiredPlaying":false},"repeat":"off","shuffle":false},
                "observation":{"key":1,"occurrence":"$occurrence","positionMs":$ms,"sampledAtMs":$now,"status":"paused"},"serverTimeMs":$now
            }""").getOrThrow()
        }
        fun close() { channel.close(); scope.cancel() }
    }

    private class Socket : PlaybackConnection {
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
