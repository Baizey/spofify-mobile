package dev.spofify.mobile.playback

import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.os.SystemClock
import android.view.ViewTreeObserver
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.spofify.mobile.MainActivity
import dev.spofify.mobile.SpofifyApplication
import dev.spofify.mobile.core.auth.AuthState
import dev.spofify.mobile.core.cache.MusicOwner
import dev.spofify.mobile.core.cache.SongKey
import dev.spofify.mobile.core.offline.LocalTrackMetadata
import dev.spofify.mobile.core.offline.OfflineClient
import dev.spofify.mobile.core.playback.PlaybackArtist
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import java.io.File
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Only run on the isolated hosted emulator. The loopback server stops before the first play. */
@OptIn(ExperimentalTestApi::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class OfflineSkipTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun skipDownloadedRecordingsInOpenPlayer() {
        val app = compose.activity.application as SpofifyApplication
        val songs = listOf(Tone("Rise", 0), Tone("Pulse", 1), Tone("Fall", 2), Tone("Unmeasured", 3))
        val ids = songs.map { it.id }
        compose.waitUntil(10_000) { app.sessions.state.value is AuthState.SignedOut && app.sessions.offlinePolicyLoaded.value }
        MockWebServer().use { server ->
            server.dispatcher = Origin(songs)
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            compose.runOnIdle { app.sessions.signIn("http://127.0.0.1:${server.port}", "synthetic", "synthetic") }
            compose.waitUntil(10_000) { app.playback.current != null && app.sessions.onlineGrant.value != null }
            val phone = requireNotNull(app.playback.current)
            val account = phone.identity
            val owner = MusicOwner(account.origin, account.accountId)
            val api = OfflineClient(app.sessions, account)
            runBlocking(Dispatchers.IO) {
                val store = requireNotNull(app.playback.storage.initialized.await())
                phone.music.catalog.rememberTracks(songs.map {
                    LocalTrackMetadata.Cached(it.id, it.title, "tones", "Tones", listOf(PlaybackArtist("Signal", "signal")), 16_000)
                })
                for (song in songs) {
                    store.download(SongKey(owner, song.id), song.title, 10, { true }, { api.prepareBundle(song.id) },
                        { it(); true }) { media, consume ->
                        app.sessions.versionedAudio(account, media).use { consume(it.input) }
                    }
                }
                app.playback.switch(account, true)
            }
        }
        val phone = requireNotNull(app.playback.current)
        val music = phone.music
        val network = app.getSystemService(ConnectivityManager::class.java)
        compose.waitUntil(10_000) {
            app.sessions.manualOffline.value && app.sessions.onlineGrant.value == null && network.activeNetwork == null &&
                phone.view?.offline == true && music.directDownloads.value.containsAll(ids) &&
                ids.all { music.library.resolve(PlaybackTrackReference(it), null) != null }
        }
        val target = requireNotNull(phone.target.value)
        compose.runOnIdle { assertTrue(target.controller.playOrderedTrack(ids.first(), ids)) }
        val open = hasContentDescription("Open player for Rise")
        compose.waitUntilAtLeastOneExists(open, 10_000)
        compose.onNode(open).performClick()
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        // Compose test actions normally wait for idle. Watch every actual draw between
        // actions too, so even a single missing waveform fails on devices without video.
        val waveform = hasContentDescription("Waveform seek")
        compose.waitUntilAtLeastOneExists(waveform, 8_000)
        val root = compose.onNode(waveform).fetchSemanticsNode().root as ViewRootForTest
        var frames = 0
        var missing = 0
        val observer = ViewTreeObserver.OnDrawListener {
            val nodes = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
            frames++
            if (nodes.none { "Waveform seek" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }) missing++
        }
        compose.runOnIdle { root.view.viewTreeObserver.addOnDrawListener(observer) }
        val sequence = listOf(0, 1, 2, 1, 0, 1, 2)
        for ((visit, index) in sequence.withIndex()) {
            val song = songs[index]
            if (visit > 0) {
                val button = if (index > sequence[visit - 1]) "Next song" else "Previous song"
                compose.onNodeWithContentDescription(button).assertIsDisplayed().performClick()
            }
            compose.waitUntil(8_000) {
                val view = phone.view
                view?.current?.id == song.id && view.localRecording?.sha256 == song.sha && view.playback?.isPlaying == true
            }
            compose.waitUntilAtLeastOneExists(waveform, 5_000)
            compose.onNode(hasText(song.title) and hasAnyAncestor(isDialog())).assertIsDisplayed()
            compose.runOnIdle {
                assertTrue(phone.audio.player.isPlaying)
                assertTrue(phone.view?.offline == true && app.sessions.manualOffline.value)
                assertNull(network.activeNetwork)
            }
            // Leave a short segment of the settled track on either side of every transition.
            SystemClock.sleep(450)
            val image = checkNotNull(automation.takeScreenshot())
            File(app.cacheDir, "skip-$visit.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            image.recycle()
        }
        compose.runOnIdle {
            root.view.viewTreeObserver.removeOnDrawListener(observer)
            assertTrue("Expected draws for all skips", frames >= sequence.size - 1)
            assertEquals("Missing waveform in $missing of $frames draws", 0, missing)
        }
        compose.onNodeWithContentDescription("Next song").performClick()
        compose.waitUntil(8_000) { phone.view?.let { it.current?.id == songs.last().id && it.localRecording != null && it.isPlaying } == true }
        compose.onNodeWithContentDescription("Playback position").assertIsDisplayed().assertIsEnabled()
        val plain = checkNotNull(automation.takeScreenshot())
        File(app.cacheDir, "skip-missing.png").outputStream().use { check(plain.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        plain.recycle()
        compose.runOnIdle { target.pause() }
    }

    private class Origin(private val songs: List<Tone>) : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path?.substringBefore('?')
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            if (path == "/api/auth/login" || path == "/api/auth/session") {
                return json("""{"accountId":"tones","username":"synthetic","role":"user","csrfToken":"synthetic"}""")
                    .setHeader("Set-Cookie", "spofify_session=synthetic; Path=/; HttpOnly; Max-Age=3600; Expires=Tue, 01 Jan 2030 00:00:00 GMT")
            }
            for (song in songs) when (path) {
                "${song.path}/bundle" -> return json(song.bundle)
                "${song.path}/audio" -> return MockResponse().setHeader("Content-Type", "audio/wav")
                    .setHeader("ETag", "\"sha256:${song.sha}\"").setBody(Buffer().write(song.wav))
            }
            return MockResponse().setResponseCode(404)
        }
    }

    // Each 128-sample square-wave window has identical RMS and peak amplitude.
    private class Tone(val title: String, kind: Int) {
        val id = title.lowercase()
        val path = "/api/me/offline/v1/tracks/$id"
        private val amplitudes = List(2048) { i ->
            when (kind) {
                0 -> 30 + i / 10
                1 -> if (i / 256 % 2 == 0) 220 else 44
                else -> 234 - i / 10
            }
        }.map { it * 32768 / 255 }
        // All windows are active. The server maps the 95th percentile to 224.
        private val reference = amplitudes.sorted()[(95 * amplitudes.size - 1) / 100]
        private val levels = amplitudes.map { (224 * it + reference / 2) / reference }
        val wav = ByteBuffer.allocate(44 + 524288).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(524288 + 36); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(1); putInt(16384); putInt(32768); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(524288)
            for (a in amplitudes) repeat(128) { putShort((if (it % 32 < 16) a else -a).toShort()) }
        }.array()
        val sha = MessageDigest.getInstance("SHA-256").digest(wav).joinToString("") { "%02x".format(it) }
        private val content = if (kind == 3) "{}" else """{"waveform":{"version":1,"trackId":"$id","state":"ready",
            "sourceGeneration":"$sha","productVersion":"test","algorithmVersion":"energy-u8-v1","frames":262144,
            "sampleRate":16384,"channels":1,"durationSeconds":16,"bins":$levels}}"""
        val bundle = """{"media":{"version":1,"trackId":"$id","mediaVersion":"sha256:$sha","sha256":"$sha",
            "byteLength":${wav.size},"format":"wav","contentType":"audio/wav","downloadUrl":"$path/audio?version=sha256%3A$sha"},
            "content":$content}"""
    }
}
