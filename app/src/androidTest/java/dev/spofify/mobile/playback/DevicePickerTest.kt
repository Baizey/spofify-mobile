package dev.spofify.mobile.playback

import android.graphics.Bitmap
import android.graphics.Color
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import coil3.ImageLoader
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.feature.personal.captureSettledWindow
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Real picker and socket-frame projection; no authentication, server, media, or network. */
@OptIn(ExperimentalTestApi::class)
class DevicePickerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val socket = RosterSocket()
    private val starts = mutableListOf<AudioBinding>()
    private val channel = AccountChannel(PlaybackTransport { _, _, _ -> socket }, object : AudioExecutor {
        private var facts = AudioFacts()
        override val observations = emptyFlow<AudioObservation>()
        override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double) = error("No media")
        override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double,
            desiredPlaying: Boolean, isAuthorized: () -> Boolean): AudioResult {
            check(isAuthorized() && desiredPlaying && elapsed == 25.0)
            starts += binding
            facts = AudioFacts(binding, elapsed, 100.0, isPlaying = true)
            return AudioResult.OK
        }
        override fun pause() { facts = facts.copy(isPlaying = false) }
        override fun facts() = facts
    }, scope)
    private val playback = AppPlayback(channel) { true }

    @After fun closeChannel() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { channel.close(); scope.cancel() }
    }

    @Test fun swappedLabelsRenderKindsAndKeepRenameSeparateFromSelect() {
        val loader = ImageLoader(compose.activity)
        compose.setContent {
            var picker by remember { mutableStateOf(false) }
            SpofifyTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    MiniPlayer(playback, loader, onExpand = {}, onDevices = { picker = true }, onNavigate = { _ -> })
                    if (picker) DevicesSheet(channel) { picker = false }
                }
            }
        }
        compose.runOnIdle {
            channel.connect("Fixture phone", MOBILE_ID)
            socket.snapshot()
        }
        compose.waitUntil(5_000) { playback.presentation.onlineReady }

        val trigger = compose.onNodeWithContentDescription("Playback devices: paused on Phone")
        trigger.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        val triggerImage = trigger.captureToImage().asAndroidBitmap()
        val triggerInk = glyphInk(triggerImage, leading = false)
        assertTrue("Selected remote computer should paint the computer outline: $triggerInk", triggerInk.first > triggerInk.second)
        save("device-picker-trigger.png", triggerImage)
        trigger.performTouchInput { click() }
        compose.onNodeWithText("Playback devices").assertIsDisplayed()

        // The labels deliberately lie about form factor. Inspect the glyphs
        // actually painted at the leading edge of each real selection target.
        val pc = row("Phone").assertIsDisplayed().assertIsSelected()
        val phone = row("Desktop").assertIsDisplayed().assertIsNotSelected()
        val controllerOnly = compose.onNodeWithText("Receiver").assertIsDisplayed().assertIsNotEnabled()
        val pcInk = glyphInk(pc.captureToImage().asAndroidBitmap(), leading = true)
        val phoneInk = glyphInk(phone.captureToImage().asAndroidBitmap(), leading = true)
        val receiverInk = glyphInk(controllerOnly.captureToImage().asAndroidBitmap(), leading = true)
        assertTrue("Computer glyph should be wider than tall: $pcInk", pcInk.first > pcInk.second)
        assertTrue("Phone glyph should be taller than wide: $phoneInk", phoneInk.first < phoneInk.second)
        assertSameGlyphBounds(pcInk, triggerInk)
        assertTrue("Neutral speaker glyph should be square: $receiverInk", abs(receiverInk.first - receiverInk.second) <= 1.5 * density)
        save("device-picker-swapped-labels.png", captureSettledWindow())

        controllerOnly.performTouchInput { click() }
        compose.runOnIdle { assertTrue(socket.writes.isEmpty()) }
        renameFor(phone).performTouchInput { click() }
        compose.onNodeWithText("Rename device").assertIsDisplayed()
        val editor = compose.onNode(hasSetTextAction())
        editor.assertTextEquals("Desktop")
        val saveButton = compose.onNodeWithText("Save")
        saveButton.assertIsNotEnabled()
        save("device-picker-rename.png", captureSettledWindow())
        editor.performTextReplacement(" ")
        compose.onNodeWithText("Enter a device name").assertIsDisplayed()
        saveButton.assertIsNotEnabled()
        editor.performTextReplacement("x".repeat(65))
        saveButton.assertIsNotEnabled()
        compose.runOnIdle { assertTrue(socket.writes.isEmpty()) }
        editor.performTextReplacement("Studio")
        saveButton.assertIsEnabled().performClick()
        compose.runOnIdle {
            val rename = socket.writes.single()
            assertEquals(setOf("type", "name", "deviceId"), rename.keys().asSequence().toSet())
            assertEquals("rename", rename.getString("type"))
            assertEquals(MOBILE_ID, rename.getString("deviceId"))
            assertEquals("Studio", rename.getString("name"))
            socket.renamed("Studio")
        }
        compose.waitUntil(5_000) { channel.state.value.devices.any { it.name == "Studio" } }
        row("Phone").assertIsSelected()
        row("Studio").assertIsDisplayed().assertIsNotSelected().performTouchInput { click() }
        compose.runOnIdle {
            val writes = socket.writes
            assertEquals(2, writes.size)
            val select = writes.last()
            assertEquals("command", select.getString("type"))
            val action = select.getJSONObject("action")
            assertEquals(setOf("type", "deviceId"), action.keys().asSequence().toSet())
            assertEquals("select", action.getString("type"))
            assertEquals(MOBILE_ID, action.getString("deviceId"))
            assertEquals("fixture-room", select.getJSONObject("basis").getString("sessionId"))
            assertEquals(1L, select.getJSONObject("basis").getLong("generation"))
            assertEquals(PC_ID, channel.state.value.snapshot!!.selectedDeviceId)
        }

        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithText("Playback devices").assertDoesNotExist()
        compose.runOnIdle { socket.snapshot(owner = RECEIVER_ID, generation = 2, receiverCanPlay = true, mobileName = "Studio") }
        compose.waitUntil(5_000) { channel.state.value.snapshot?.selectedDeviceId == RECEIVER_ID }
        val unknown = compose.onNodeWithContentDescription("Playback devices: paused on Receiver").assertIsEnabled()
            .captureToImage().asAndroidBitmap()
        assertSameGlyphBounds(receiverInk, glyphInk(unknown, leading = false))
        save("device-picker-trigger-unknown.png", unknown)

        compose.runOnIdle { socket.withdrawReceiver() }
        compose.waitUntil(5_000) { channel.state.value.snapshot?.selectedDeviceId == "" }
        compose.onNodeWithContentDescription("Playback devices: no output selected").assertIsEnabled().performClick()
        row("Phone").assertIsNotSelected()
        row("Studio").assertIsNotSelected()
        compose.onNodeWithText("Receiver").assertIsNotEnabled().assertIsNotSelected()
        save("device-picker-unselected.png", captureSettledWindow())
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithText("Playback devices").assertDoesNotExist()
        compose.runOnIdle { channel.setOffline(true) }
        val offline = compose.onNodeWithContentDescription("Playback devices: paused on this phone").assertIsNotEnabled()
            .captureToImage().asAndroidBitmap()
        assertSameGlyphBounds(receiverInk, glyphInk(offline, leading = false))
        save("device-picker-trigger-offline.png", offline)
        compose.runOnIdle { assertEquals(2, socket.writes.size) }
    }

    @Test fun detachedLeaseNeedsExplicitResumeAndAConfirmedLocalGrant() {
        val loader = ImageLoader(compose.activity)
        compose.setContent {
            SpofifyTheme {
                Box(Modifier.testTag("transport")) {
                    MiniPlayer(playback, loader, onExpand = {}, onDevices = {}, onNavigate = { _ -> })
                }
            }
        }
        compose.runOnIdle {
            channel.connect("Fixture phone", MOBILE_ID)
            socket.playingSnapshot(granted = false)
        }
        compose.onNodeWithContentDescription("Playback devices: playing on Studio PC").assertIsDisplayed()
        compose.onNodeWithContentDescription("Pause").assertIsDisplayed()
        val bar = compose.onNodeWithTag("transport")
        val bounds = bar.getUnclippedBoundsInRoot()
        compose.mainClock.capturePlaybackFrames(compose.activity.cacheDir, "resume", bar,
            "remote-playing" to { },
            "owner-detached" to { compose.runOnIdle { socket.detachComputer() } },
            "tap-resume" to {
                compose.onNodeWithContentDescription("Playback devices: no output selected").assertIsDisplayed()
                compose.runOnIdle { assertTrue(socket.writes.isEmpty() && starts.isEmpty()) }
                compose.onNodeWithContentDescription("Play").assertIsEnabled().performClick()
                Unit
            },
            "local-grant" to {
                compose.runOnIdle {
                    val request = socket.writes.single()
                    assertEquals("resume", request.getJSONObject("action").getString("type"))
                    assertTrue(starts.isEmpty())
                    assertFalse(channel.state.value.isPlaying)
                    socket.playingSnapshot(granted = true)
                }
            })
        compose.onNodeWithContentDescription("Playback devices: playing on Fixture phone").assertIsDisplayed()
        compose.onNodeWithContentDescription("Pause").assertIsDisplayed()
        assertEquals(bounds, bar.getUnclippedBoundsInRoot())
        compose.runOnIdle { assertEquals("visit", starts.single().eventId) }
    }

    private fun row(name: String) = compose.onNode(hasText(name) and hasClickAction())

    private fun renameFor(row: SemanticsNodeInteraction): SemanticsNodeInteraction {
        val bounds = row.fetchSemanticsNode().boundsInWindow
        val actions = compose.onAllNodes(hasText("Rename") and hasClickAction())
        val index = actions.fetchSemanticsNodes().withIndex().single { (_, action) ->
            val button = action.boundsInWindow
            button.center.y in bounds.top..bounds.bottom && button.left >= bounds.right - 1f
        }.index
        return actions[index].assertIsDisplayed().assertIsEnabled()
    }

    private val density get() = compose.activity.resources.displayMetrics.density

    private fun assertSameGlyphBounds(expected: Pair<Int, Int>, actual: Pair<Int, Int>) {
        assertTrue("Glyph bounds changed from $expected to $actual",
            abs(expected.first - actual.first) <= 1.5 * density && abs(expected.second - actual.second) <= 1.5 * density)
    }

    private fun glyphInk(image: Bitmap, leading: Boolean): Pair<Int, Int> {
        val size = (24 * density).roundToInt()
        val left = if (leading) 0 else (image.width - size) / 2
        val top = (image.height - size) / 2
        val bg = image.getPixel(left, top)
        var minX = size
        var minY = size
        var maxX = -1
        var maxY = -1
        for (y in 0 until size) for (x in 0 until size) {
            val filled = image.getPixel(left + x, top + y)
            val contrast = maxOf(abs(Color.red(filled) - Color.red(bg)), abs(Color.green(filled) - Color.green(bg)),
                abs(Color.blue(filled) - Color.blue(bg)))
            if (contrast > 55) {
                minX = minOf(x, minX)
                maxX = maxOf(x, maxX)
                minY = minOf(y, minY)
                maxY = maxOf(y, maxY)
            }
        }
        assertTrue("Expected a visible output outline", maxX - minX > 8 * density && maxY - minY > 8 * density)
        return (maxX - minX + 1) to (maxY - minY + 1)
    }

    private fun save(name: String, image: Bitmap) {
        File(compose.activity.cacheDir, name).outputStream().use { output ->
            check(image.compress(Bitmap.CompressFormat.PNG, 100, output))
        }
    }

    private class RosterSocket : PlaybackConnection {
        val writes = mutableListOf<JSONObject>()
        private val frames = Channel<String>(Channel.UNLIMITED)
        override val messages = frames.receiveAsFlow()
        override var isOpen = true
            private set
        override fun send(text: String): Boolean {
            if (!isOpen) return false
            val frame = JSONObject(text)
            if (frame.getString("type") in setOf("command", "rename")) writes += frame
            return true
        }
        override fun close() { isOpen = false; frames.close() }

        fun snapshot(owner: String = PC_ID, generation: Int = 1, receiverCanPlay: Boolean = false, mobileName: String = "Desktop") =
            frames.trySend("""{
            "type":"snapshot","sessionId":"fixture-room","connectionId":"fixture-binding","revision":1,
            "owner":${ownerFrame(owner, generation)},"devices":${devices(mobileName, receiverCanPlay)},
            "player":{"queue":[],"cursor":{"key":0,"positionMs":0,"desiredPlaying":false},"repeat":"off","shuffle":false},
            "serverTimeMs":${System.currentTimeMillis()}
        }""").getOrThrow()

        private val mobile = """{"deviceId":"$MOBILE_ID","name":"Fixture phone","canPlay":true,"deviceKind":"mobile"}"""
        private val computer = """{"deviceId":"$PC_ID","name":"Studio PC","canPlay":true,"deviceKind":"desktop"}"""

        fun detachComputer() = frames.trySend("""{"type":"ownership","owner":${ownerFrame(PC_ID, 1)},"devices":[$mobile]}""").getOrThrow()

        fun playingSnapshot(granted: Boolean) {
            val now = System.currentTimeMillis()
            val observation = if (granted) "" else """, "observation":{"key":1,"occurrence":"visit","positionMs":25000,"sampledAtMs":$now,"status":"playing"}"""
            frames.trySend("""{
                "type":"snapshot","sessionId":"fixture-room","connectionId":"fixture-binding","revision":1,
                "owner":${if (granted) ownerFrame(MOBILE_ID, 2) else ownerFrame(PC_ID, 1)},
                "devices":${if (granted) "[$mobile]" else "[$mobile,$computer]"},
                "player":{"queue":[{"id":"fixture","name":"Night Drive","artists":[{"name":"Test Artist"}],
                    "albumName":"","albumId":"","duration":100,"key":1,"order":1,"intent":"low"}],
                    "cursor":{"key":1,"occurrence":"visit","positionMs":25000,"desiredPlaying":true},"repeat":"off","shuffle":false},
                "serverTimeMs":$now$observation
            }""").getOrThrow()
        }

        fun renamed(name: String) = frames.trySend("""{"type":"ownership","owner":${ownerFrame(PC_ID, 1)},"devices":${devices(name, false)}}""")
            .getOrThrow()

        fun withdrawReceiver() = frames.trySend("""{"type":"ownership","owner":${ownerFrame(RECEIVER_ID, 2)},"devices":${devices("Studio", false)}}""")
            .getOrThrow()

        private fun ownerFrame(owner: String, generation: Int) = """{"generation":$generation,"deviceId":"$owner"}"""

        private fun devices(mobileName: String, receiverCanPlay: Boolean) = """[
            {"deviceId":"$PC_ID","name":"Phone","canPlay":true,"deviceKind":"desktop"},
            {"deviceId":"$MOBILE_ID","name":${JSONObject.quote(mobileName)},"canPlay":true,"deviceKind":"mobile"},
            {"deviceId":"$RECEIVER_ID","name":"Receiver","canPlay":$receiverCanPlay}
        ]"""
    }

    private companion object {
        const val PC_ID = "fixture-id-a"
        const val MOBILE_ID = "fixture-id-b"
        const val RECEIVER_ID = "fixture-id-c"
    }
}
