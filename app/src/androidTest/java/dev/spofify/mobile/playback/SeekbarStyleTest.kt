package dev.spofify.mobile.playback

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.platform.app.InstrumentationRegistry
import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.cache.MusicRecording
import dev.spofify.mobile.core.content.TrackWaveform
import dev.spofify.mobile.core.content.WaveformState
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.feature.personal.captureSettledWindow
import dev.spofify.mobile.feature.settings.SeekbarStyleSetting
import dev.spofify.mobile.feature.settings.SettingsScreen
import dev.spofify.mobile.storage.SeekbarPreferences
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** A transient every 32 bins outside the silent gap would pin 48 of the 56 bars at full height under max pooling. */
internal fun syntheticEnergyBins() = List(2048) { i ->
    val phase = i / 2048.0
    val cycle = (i % 512) / 512.0
    val level = (1 - kotlin.math.abs(2 * cycle - 1)).coerceAtLeast(.08)
    when {
        phase in 0.29..0.43 -> 0
        i % 32 == 0 -> 255
        else -> (255 * level * level * (1 - phase / 3)).toInt()
    }
}

@OptIn(ExperimentalTestApi::class)
class SeekbarStyleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun settingsApplyLiveWithoutChangingThePlaybackTarget() {
        val activity = compose.activity
        val screenWidth = requireNotNull(InstrumentationRegistry.getArguments().getString("seekbarWidth")).toInt()
        assertEquals(screenWidth, activity.resources.configuration.screenWidthDp)
        val disk = activity.getSharedPreferences("appearance", Context.MODE_PRIVATE)
        disk.edit(commit = true) { remove("seekbar_style") }
        val preferences = SeekbarPreferences(activity)
        assertEquals(SeekbarStyle.CAPSULE_BARS, preferences.style.value)
        val duration = 100.0
        val track = PlaybackTrack("test", "Synthetic test track", emptyList(), "", "", duration, 1, 0, "")
        val queue = PlaybackQueueState(queue = listOf(track), position = 0, elapsed = 45.0, duration = duration)
        val status = PlaybackStatus(1, 1, 0, "", false, queue.elapsed, duration, false, false, false, "")
        val view = PlaybackView(connection = PlaybackConnectionState.READY, snapshot = PlaybackSnapshot(
            "fixture", 1, 1, queue, status, emptyList(), "", "", null, 0,
        ))
        val playback = mutableStateOf(PlayerPresentation(view))
        val waveform = TrackWaveform(track.id, WaveformState.READY, "fixture", "synthetic", "energy-u8-v1",
            frames = 4_800_000, sampleRate = 48_000, channels = 1, durationSeconds = duration,
            bins = syntheticEnergyBins())
        val readyContent = TrackContentState(trackId = track.id, waveform = waveform)
        val content = mutableStateOf(readyContent)
        val calls = mutableListOf<Double>()
        val storage = MutableStateFlow<MusicStorageStatus>(MusicStorageStatus.Estimating(null))
        var playedInk = 0
        var focusInk = 0
        lateinit var inputMode: InputModeManager
        compose.setContent {
            SpofifyTheme {
                val style by preferences.style.collectAsStateWithLifecycle()
                playedInk = MaterialTheme.colorScheme.primary.toArgb()
                focusInk = MaterialTheme.colorScheme.tertiary.toArgb()
                inputMode = LocalInputModeManager.current
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column {
                        Column(Modifier.padding(horizontal = 20.dp)) {
                            PlaybackSeek(playback, playback.value.gestureContext, content, style) { seconds, _ -> calls.add(seconds) }
                        }
                        SettingsScreen(AccountIdentity("https://fixture.invalid", "fixture", "Listener", 1),
                            storage, modeSetting = {},
                            onCache = {}, onAccount = {}, onCredits = {}, onTokens = {}, appearanceSetting = { SeekbarStyleSetting(preferences) })
                    }
                }
            }
        }
        val setProgress = SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)
        val seek = compose.onNode(setProgress)
        val bounds = seek.assertIsDisplayed().getUnclippedBoundsInRoot()
        // Material exposes the measured 48 dp track inside the unchanged 56 dp layout slot.
        assertEquals(48.dp, bounds.bottom - bounds.top)
        assertTrue(bounds.right - bounds.left in (screenWidth - 40).dp..screenWidth.dp)
        val position = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "0:45 of 1:40")
        // Only a thumb can extend the played color 3 dp past the 45% progress boundary.
        fun Bitmap.hasThumb(ink: Int): Boolean {
            val x = (width * .45f + 3 * activity.resources.displayMetrics.density).toInt()
            return getPixel(x, height / 2) == ink
        }
        val setting = compose.onNodeWithText("Seekbar style")
        val labels = listOf("Plain", "Capsule bars", "Ribbon", "Threaded ribbon", "Intensity", "Sparse peaks")
        fun option(label: String) = hasText(label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
        val rendered = mutableSetOf<Int>()
        compose.onNodeWithText("Appearance").assertIsDisplayed()
        try {
            labels.forEachIndexed { index, label ->
                val style = SeekbarStyle.entries[index]
                setting.performClick()
                if (index == 0) {
                    compose.onNode(option("Capsule bars") and isSelected()).assertIsDisplayed()
                    labels.forEach { compose.onNode(option(it)).assertIsDisplayed() }
                    save("seekbar-picker-${screenWidth}dp.png", captureSettledWindow())
                }
                compose.onNode(option(label)).performClick()
                setting.assert(hasText(label))
                compose.onAllNodes(setProgress).assertCountEquals(1)
                seek.assert(position).assertContentDescriptionEquals(if (index == 0) "Playback position" else "Waveform seek")
                assertEquals(bounds, seek.getUnclippedBoundsInRoot())
                assertEquals(style, SeekbarPreferences(activity).style.value)
                val image = seek.captureToImage().asAndroidBitmap()
                assertEquals(label, style == SeekbarStyle.PLAIN, image.hasThumb(playedInk))
                assertTrue("$label must render differently", rendered.add(image.fingerprint()))
                save("seekbar-$index-${screenWidth}dp.png", image)
            }
            // Only a live request can show the level version of the chosen design.
            compose.runOnIdle { content.value = TrackContentState(trackId = track.id, loadingWaveform = true) }
            val waiting = mutableSetOf<Int>()
            SeekbarStyle.entries.forEachIndexed { index, style ->
                compose.runOnIdle { preferences.select(style) }
                seek.assertContentDescriptionEquals("Playback position").assert(position)
                assertEquals(bounds, seek.getUnclippedBoundsInRoot())
                val image = seek.captureToImage().asAndroidBitmap()
                assertEquals(style.label, style == SeekbarStyle.PLAIN, image.hasThumb(playedInk))
                assertTrue("$style lost its form during download", waiting.add(image.fingerprint()))
                if (style == SeekbarStyle.PLAIN) assertEquals(rendered.first(), image.fingerprint())
                save("seekbar-loading-$index-${screenWidth}dp.png", image)
            }
            compose.runOnIdle {
                preferences.select(SeekbarStyle.RIBBON)
                content.value = content.value.copy(recording = MusicRecording("digest", "instance"))
            }
            val local = seek.captureToImage().asAndroidBitmap()
            assertFalse(local.hasThumb(playedInk))
            assertFalse("A local read showed a download placeholder", local.fingerprint() in waiting)
            save("seekbar-local-${screenWidth}dp.png", local)
            compose.runOnIdle {
                content.value = readyContent.copy(waveform = waveform.copy(durationSeconds = 120.0))
            }
            assertEquals("Mismatched durations must draw Plain", rendered.first(), seek.captureToImage().asAndroidBitmap().fingerprint())
            compose.runOnIdle {
                content.value = readyContent.copy(waveform = waveform.copy(state = WaveformState.MISSING, bins = emptyList()))
            }
            seek.assertContentDescriptionEquals("Playback position").assert(position).assertIsEnabled()
            assertEquals(bounds, seek.getUnclippedBoundsInRoot())
            val missing = seek.captureToImage().asAndroidBitmap()
            assertEquals(rendered.first(), missing.fingerprint())
            assertEquals(SeekbarStyle.RIBBON, SeekbarPreferences(activity).style.value)
            save("seekbar-missing-${screenWidth}dp.png", missing)
            if (screenWidth == 320) {
                val absent = content.value
                val loading = TrackContentState(trackId = track.id, loadingWaveform = true)
                fun show(next: TrackContentState) = compose.runOnIdle { content.value = next }
                compose.mainClock.capturePlaybackFrames(activity.cacheDir, "wave", seek,
                    "loading" to { show(loading) }, "missing" to { show(absent) },
                    "loading-again" to { show(loading) }, "ready" to { show(readyContent) })
                seek.assertContentDescriptionEquals("Waveform seek").assert(position)
                assertEquals(bounds, seek.getUnclippedBoundsInRoot())
            }
            compose.runOnIdle {
                content.value = readyContent.copy(waveform = waveform.copy(state = WaveformState.QUEUED, bins = emptyList()))
            }
            assertEquals(local.fingerprint(), seek.captureToImage().asAndroidBitmap().fingerprint())
            compose.runOnIdle { content.value = readyContent.copy(waveform = waveform.copy(bins = List(2048) { 0 })) }
            seek.assertContentDescriptionEquals("Waveform seek")
            assertNotEquals(missing.fingerprint(), seek.captureToImage().asAndroidBitmap().fingerprint())
            compose.runOnIdle { content.value = readyContent.copy(loadingWaveform = true) }
            seek.assertContentDescriptionEquals("Waveform seek")
            assertEquals("A refresh replaced the real waveform", rendered.elementAt(SeekbarStyle.RIBBON.ordinal),
                seek.captureToImage().asAndroidBitmap().fingerprint())
            compose.runOnIdle { content.value = readyContent }

            seek.performTouchInput {
                down(Offset(width * .32f, centerY))
                moveTo(Offset(width * .76f, centerY))
            }
            val preview = seek.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            assertNotEquals("0:45 of 1:40", preview)
            compose.runOnIdle {
                assertTrue(calls.isEmpty())
                preferences.select(SeekbarStyle.THREADED_RIBBON)
            }
            seek.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, preview))
            seek.performTouchInput { up() }.assert(position)
            compose.runOnIdle { assertTrue(calls.single() in 74.0..78.0) }
            seek.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(20f)) }
            compose.runOnIdle { assertEquals(20.0, calls.last(), .01); assertEquals(2, calls.size) }

            compose.runOnIdle { inputMode.requestInputMode(InputMode.Keyboard) }
            seek.requestFocus().assertIsFocused()
            val focused = seek.captureToImage().asAndroidBitmap()
            assertFalse(focused.hasThumb(focusInk))
            val left = focused.width / 6
            assertTrue("focus colors the played envelope", (0 until focused.height).any { focused.getPixel(left, it) == focusInk })
            save("seekbar-focus-${screenWidth}dp.png", focused)

            compose.runOnIdle { playback.value = PlayerPresentation(view.copy(offline = true)) }
            seek.assertIsNotEnabled().performTouchInput { click(center) }
            compose.runOnIdle { assertEquals(2, calls.size); playback.value = PlayerPresentation(view.copy(offline = true, localOutput = true)) }
            seek.assertIsEnabled()
            disk.edit(commit = true) { putString("seekbar_style", "unknown-style") }
            assertEquals(SeekbarStyle.CAPSULE_BARS, SeekbarPreferences(activity).style.value)
        } finally {
            disk.edit(commit = true) { remove("seekbar_style") }
        }
    }

    private fun Bitmap.fingerprint(): Int = IntArray(width * height).also {
        getPixels(it, 0, width, 0, 0, width, height)
    }.contentHashCode()

    private fun save(name: String, image: Bitmap) {
        File(compose.activity.cacheDir, name).outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}
