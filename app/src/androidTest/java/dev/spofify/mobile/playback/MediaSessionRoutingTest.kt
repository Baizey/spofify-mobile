package dev.spofify.mobile.playback

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.session.MediaController as PlatformController
import android.media.session.PlaybackState
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import androidx.core.content.IntentCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.PlaybackPendingIntentBuilder
import androidx.test.platform.app.InstrumentationRegistry
import dev.spofify.mobile.MainActivity
import dev.spofify.mobile.SpofifyApplication
import dev.spofify.mobile.core.playback.*
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test

/** Framework dispatch to an exact session token: no global media-key arbitration or headset assumed. */
@androidx.annotation.OptIn(UnstableApi::class)
class MediaSessionRoutingTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as SpofifyApplication

    @Test fun frameworkKeysAndControllersOperateOnTheAppQueueExactlyOnce() {
        val fixture = main { Fixture(app, withQueue = true) }
        var releaseController: () -> Unit = {}
        try {
            fixture.expect("first", false, starts = 0)
            val connection = main { MediaController.Builder(app, fixture.session.token).buildAsync() }
            releaseController = { MediaController.releaseFuture(connection) }
            val controller = connection.get(10, TimeUnit.SECONDS)
            val legacy = main { PlatformController(app, fixture.session.platformToken) }
            await("paused controller mirror", details = { "controller=${describe(controller)}; ${fixture.describe()}" }) {
                controller.currentMediaItem?.mediaId == "first" && controller.playbackState == Player.STATE_READY &&
                    !controller.playWhenReady
            }
            main {
                assertEquals(1, controller.currentTimeline.windowCount) // fake native deck has no neighbors
                for (command in listOf(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)) assertTrue(controller.isCommandAvailable(command))
                assertFalse(controller.isCommandAvailable(Player.COMMAND_SEEK_TO_DEFAULT_POSITION))
            }

            key(legacy, KeyEvent.KEYCODE_MEDIA_PLAY)
            fixture.expect("first", true, starts = 1)
            main { fixture.session.player.pause() } // The production adapter must drop unscoped calls.
            fixture.expect("first", true, starts = 1)

            // The framework fallback checks the published ACTION_PAUSE, not the native deck or
            // the modern Media3 command list. Observe that handoff before sending the key.
            val legacyAtReady = main { legacy.playbackState?.actions }
            val pauseDetails = {
                "legacyAtReady=$legacyAtReady, legacyNow=${legacy.playbackState}, " +
                    "controller=${describe(controller)}; ${fixture.describe()}"
            }
            await("platform PAUSE action after Play", details = pauseDetails) {
                (legacy.playbackState?.actions ?: 0L) and PlaybackState.ACTION_PAUSE != 0L
            }
            key(legacy, KeyEvent.KEYCODE_MEDIA_PAUSE)
            fixture.expect("first", false, starts = 1, details = pauseDetails)
            key(legacy, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            fixture.expect("first", true, starts = 2)
            key(legacy, KeyEvent.KEYCODE_MEDIA_NEXT)
            fixture.expect("middle", true, starts = 3)
            key(legacy, KeyEvent.KEYCODE_MEDIA_NEXT)
            fixture.expect("tail", true, starts = 4)
            key(legacy, KeyEvent.KEYCODE_MEDIA_NEXT)
            fixture.expect("tail", false, starts = 4) // tail Next pauses, it is not blocked by native navigation

            main { legacy.transportControls.play() }
            fixture.expect("tail", true, starts = 5)
            key(legacy, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            fixture.expect("middle", true, starts = 6)
            main { controller.seekToPreviousMediaItem() }
            fixture.expect("first", true, starts = 7)
            main { controller.pause() }
            fixture.expect("first", false, starts = 7)
            key(legacy, KeyEvent.KEYCODE_HEADSETHOOK)
            fixture.expect("first", true, starts = 8)
            main {
                tap(legacy, KeyEvent.KEYCODE_HEADSETHOOK)
                tap(legacy, KeyEvent.KEYCODE_HEADSETHOOK)
            }
            fixture.expect("middle", true, starts = 9)
            await("legacy callback received every key down", details = fixture::describe) {
                fixture.keys == listOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_NEXT,
                    KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                    KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_HEADSETHOOK)
            }
            await("Media3 controller converges after transitions") {
                controller.currentMediaItem?.mediaId == "middle" && controller.playWhenReady
            }
        } finally {
            main { releaseController(); fixture.close() }
        }
    }

    @Test fun coldAndBoundUnownedServiceRejectUntokenedMediaButtonStarts() {
        val activity = instrumentation.startActivitySync(Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val fixture = main { Fixture(app, withQueue = false) }
        val serviceFuture = CompletableFuture<PlaybackService>()
        val serviceConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                serviceFuture.complete((binder as PlaybackService.LocalBinder).service)
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        var bound = false
        try {
            main { assertNull("requires a fresh CI app profile", app.playback.current) }
            await("service initially absent") { serviceInfo() == null }
            val intent = PlaybackPendingIntentBuilder.createMediaButtonIntent(app, Player.COMMAND_PLAY_PAUSE,
                android.os.Bundle.EMPTY, fixture.session.id, PlaybackService::class.java)
            val serviceComponent = ComponentName(app, PlaybackService::class.java)
            assertEquals(serviceComponent, main { app.startService(intent) })
            await("unowned cold start stops") { serviceInfo() == null }

            bound = main { app.bindService(Intent(app, PlaybackService::class.java)
                .setAction(PlaybackService.ATTACH_LOCAL), serviceConnection, Context.BIND_AUTO_CREATE) }
            assertTrue(bound)
            val service = serviceFuture.get(10, TimeUnit.SECONDS)
            main { service.addSession(fixture.session) } // real live URI, but deliberately no owner or attachment token
            try {
                assertEquals(serviceComponent, main { app.startService(intent) })
                await("unowned start ends without destroying the bound instance") { serviceInfo()?.started == false }
                main {
                    assertTrue(service.isSessionAdded(fixture.session))
                    assertFalse(service.hasMediaForeground())
                    assertTrue("untokened start must not reach the live URI's callback", fixture.keys.isEmpty())
                }
                val legacy = main { PlatformController(app, fixture.session.platformToken) }
                key(legacy, KeyEvent.KEYCODE_MEDIA_PLAY)
                await("an actual empty-session platform key does reach the callback") {
                    fixture.keys == listOf(KeyEvent.KEYCODE_MEDIA_PLAY)
                }
                fixture.expect(null, false, starts = 0)
            } finally {
                main { service.removeSession(fixture.session) }
            }
        } finally {
            main {
                if (bound) app.unbindService(serviceConnection)
                fixture.close()
                activity.finish()
            }
        }
        await("unbinding ends the same-process unowned service") { serviceInfo() == null }
    }

    private fun key(controller: PlatformController, code: Int) = main { tap(controller, code) }

    private fun tap(controller: PlatformController, code: Int) {
        assertTrue("framework did not accept key down $code", controller.dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
        controller.dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    @Suppress("DEPRECATION") // Android still exposes running services for the caller's own app.
    private fun serviceInfo(): ActivityManager.RunningServiceInfo? = app.getSystemService(ActivityManager::class.java)
        .getRunningServices(Int.MAX_VALUE).firstOrNull { it.service == ComponentName(app, PlaybackService::class.java) }

    private fun <T> main(block: () -> T): T = FutureTask<T> { block() }.also {
        instrumentation.runOnMainSync(it)
    }.get()

    private fun await(label: String, details: () -> String = { "no details" }, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 8_000
        do {
            if (main(condition)) return
            SystemClock.sleep(20)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("Timed out waiting for $label (${main(details)})")
    }

    private fun describe(player: Player) = "item=${player.currentMediaItem?.mediaId}, state=${player.playbackState}, " +
        "playWhenReady=${player.playWhenReady}, windows=${player.currentTimeline.windowCount}"

    private inner class Fixture(private val context: Context, withQueue: Boolean) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private var starts = 0
        val keys = mutableListOf<Int>()
        private val requestedCommands = mutableListOf<Int>()
        private val routingScopes = mutableListOf<Boolean>()
        private val audio = object : AudioExecutor {
            private var facts = AudioFacts()
            override val observations = emptyFlow<AudioObservation>()
            override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double) = AudioResult.OK
            override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double,
                desiredPlaying: Boolean, isAuthorized: () -> Boolean): AudioResult {
                if (!isAuthorized()) return AudioResult.REJECTED
                if (desiredPlaying) starts++
                facts = AudioFacts(binding, elapsed, track?.duration ?: 0.0)
                return AudioResult.OK
            }
            override fun pause() = Unit
            override fun facts() = facts
        }
        private val library = object : LocalPlaybackLibrary {
            override fun resolve(track: PlaybackTrackReference?, context: PlaybackContext?): LocalPlaybackRows? {
                val id = track?.id?.takeIf { it in setOf("first", "middle", "tail") } ?: return null
                return LocalPlaybackRows(listOf(PlaybackTrack(id, id, emptyList(), "Synthetic", "album", 120.0, 1, 1, "low")))
            }
            override suspend fun hasAudio(track: PlaybackTrack, isAuthorized: () -> Boolean) = isAuthorized()
        }
        private val account = AccountChannel(PlaybackTransport { _, _ -> error("fixture has no network") },
            audio, scope, object : PlaybackClock {
                override fun monotonicMs() = SystemClock.elapsedRealtime()
                override fun wallTimeMs() = 1_700_000_000_000 + monotonicMs()
            }, library = library)
        private val target = AppPlayback(account) { scope.coroutineContext[kotlinx.coroutines.Job]?.isActive == true }
        private val deck = TestDeck()
        private var sessionRef: MediaSession? = null
        val session: MediaSession get() = sessionRef ?: createSession().also { sessionRef = it }

        init {
            account.setOffline(manual = true)
            if (withQueue) {
                assertTrue(target.playTrack(PlaybackTrackReference("first")))
                target.pause()
                assertTrue(target.queueTrack(PlaybackTrackReference("middle")))
                assertTrue(target.queueTrack(PlaybackTrackReference("tail")))
                starts = 0 // Seed the already-paused queue before either controller connects.
            }
            scope.launch {
                account.state.collect { view -> deck.mirror(view.snapshot?.state?.current?.id, view.desiredPlaying) }
            }
        }

        private fun createSession(): MediaSession {
            val player = RoutingPlayer(deck, target) {
                // Production RoutingPlayer with the NativePlayer request-scope check.
                // This fixture never swaps its one deck or AppPlayback target.
                (sessionRef?.controllerForCurrentRequest != null).also { routingScopes += it }
            }
            return MediaSession.Builder(context, player).setId("routing-probe-${UUID.randomUUID()}")
                .setCallback(object : MediaSession.Callback {
                    @Deprecated("Observe the pinned Media3 command admission hook without altering it")
                    override fun onPlayerCommandRequest(session: MediaSession, controller: MediaSession.ControllerInfo,
                        playerCommand: Int): Int {
                        requestedCommands += playerCommand
                        return super.onPlayerCommandRequest(session, controller, playerCommand)
                    }

                    override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo,
                        intent: Intent): Boolean {
                        val event = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                        if (event?.action == KeyEvent.ACTION_DOWN) keys += event.keyCode
                        return false // Observe the legacy callback; do not map keys in the fixture.
                    }
                }).build()
        }

        fun describe() = "queue=${target.presentation.queue?.current?.id}, intent=${target.presentation.view.desiredPlaying}, " +
            "starts=$starts, keys=$keys, requested=$requestedCommands, routingScopes=$routingScopes, " +
            "deck=${this@MediaSessionRoutingTest.describe(deck)}"

        fun expect(id: String?, playing: Boolean, starts: Int, details: () -> String = ::describe) {
            await("queue ${id ?: "empty"}, desiredPlaying=$playing, $starts start(s)", details = details) {
                target.presentation.queue?.current?.id == id && target.presentation.view.desiredPlaying == playing &&
                    this.starts == starts && deck.currentMediaItem?.mediaId == id && deck.playWhenReady == playing
            }
        }

        fun close() { sessionRef?.release(); account.close(); scope.cancel(); deck.release() }
    }

    private class TestDeck : SimpleBasePlayer(Looper.getMainLooper()) {
        private val commands = Player.Commands.Builder().add(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
            .add(Player.COMMAND_GET_TIMELINE).add(Player.COMMAND_GET_METADATA).build()
        private var snapshot = State.Builder().setAvailableCommands(commands).build()
        override fun getState() = snapshot
        fun mirror(id: String?, play: Boolean) {
            snapshot = State.Builder().setAvailableCommands(commands).apply {
                if (id != null) {
                    setPlaylist(listOf(MediaItemData.Builder(id).setMediaItem(MediaItem.Builder().setMediaId(id).build()).build()))
                    setCurrentMediaItemIndex(0)
                    setPlaybackState(Player.STATE_READY)
                }
            }.setPlayWhenReady(play, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST).build()
            invalidateState()
        }
    }
}
