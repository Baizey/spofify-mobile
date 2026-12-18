package dev.spofify.mobile.playback

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.session.MediaSessionManager
import android.net.ConnectivityManager
import android.os.IBinder
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.media3.common.Player
import androidx.test.platform.app.InstrumentationRegistry
import dev.spofify.mobile.MainActivity
import dev.spofify.mobile.SpofifyApplication
import dev.spofify.mobile.core.auth.AuthState
import dev.spofify.mobile.core.playback.AudioBinding
import dev.spofify.mobile.core.playback.PlaybackConnectionState
import dev.spofify.mobile.core.playback.PlaybackContext
import dev.spofify.mobile.core.playback.PlaybackTrack
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Production auth, AccountChannel, ExoPlayer and service, with a synthetic emulator-loopback origin. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class BackgroundPlaybackAdmissionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as SpofifyApplication

    @Test fun serviceProtectsRealBufferingBeforeTheActivityStops() {
        assumeTrue(Build.VERSION.SDK_INT >= 35)
        val hosted = InstrumentationRegistry.getArguments().getString("hostedTransitions") == "true"
        if (hosted) require(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE == "goldfish")
        // The same fixture can be built against the unchanged app to observe the old ordering.
        val expectEarly = InstrumentationRegistry.getArguments().getString("expectEarlyMediaForeground", "true").toBooleanStrict()
        val origin = Fixture(resumeVisit = hosted)
        MockWebServer().use { server ->
            server.dispatcher = origin
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val activity = instrumentation.startActivitySync(Intent.makeMainActivity(ComponentName(app, MainActivity::class.java))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val stopped = CountDownLatch(1)
            val observer = object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStopped(current: Activity) { if (current === activity) stopped.countDown() }
                override fun onActivityCreated(current: Activity, state: Bundle?) = Unit
                override fun onActivityStarted(current: Activity) = Unit
                override fun onActivityResumed(current: Activity) = Unit
                override fun onActivityPaused(current: Activity) = Unit
                override fun onActivitySaveInstanceState(current: Activity, state: Bundle) = Unit
                override fun onActivityDestroyed(current: Activity) = Unit
            }
            var signedIn = false
            try {
                await("fresh fixture profile") { app.sessions.state.value is AuthState.SignedOut &&
                    app.sessions.offlinePolicyLoaded.value && !app.sessions.manualOffline.value }
                main {
                    app.registerActivityLifecycleCallbacks(observer)
                    app.sessions.signIn("http://127.0.0.1:${server.port}", "synthetic", "synthetic")
                    signedIn = true
                }
                val diagnostics = { describe(origin) }
                await("synthetic authentication", diagnostics) { app.sessions.state.value is AuthState.Authenticated }
                await("synthetic playback socket READY", diagnostics) {
                    val view = app.playback.current?.view
                    view?.connection == PlaybackConnectionState.READY && view.localOutput
                }
                main {
                    assertTrue(requireNotNull(app.playback.current?.target?.value).playTrack(PlaybackTrackReference(TRACK)))
                }
                if (!origin.audioRequested.await(5, SECONDS)) fail("Actual WAV open did not arrive (${main(diagnostics)})")
                if (expectEarly) await("media foreground while source is held", diagnostics, condition = ::isMediaForeground)
                assertHeldSource()
                // Input is on the isolated hosted emulator via instrumentation, never a host device.
                shell("input keyevent KEYCODE_HOME")
                assertTrue("MainActivity must actually stop before WAV release", stopped.await(5, SECONDS))
                assertHeldSource()
                assertEquals("framework foreground while backgrounded before source release", expectEarly, isMediaForeground())
                origin.releaseAudio.countDown()
                if (expectEarly) {
                    await("real Media3 playback advances in background", diagnostics) {
                        val player = app.playback.current?.audio?.player ?: return@await false
                        player.isPlaying && player.currentPosition >= 250 && isMediaForeground()
                    }
                    val session = main { requireNotNull(app.playback.current?.mediaSession) }
                    val power = app.getSystemService(PowerManager::class.java)
                    try {
                        shell("input keyevent KEYCODE_SLEEP")
                        await("screen off", diagnostics) { !power.isInteractive }
                        if (hosted) {
                            shell("dumpsys battery unplug")
                            shell("dumpsys deviceidle force-idle deep")
                            await("framework deep idle", diagnostics) { power.isDeviceIdleMode }
                        }
                        val refreshes = origin.refreshes.get()
                        val reads = origin.audioReads()
                        val before = main {
                            val phone = requireNotNull(app.playback.current)
                            val view = requireNotNull(phone.view)
                            val snapshot = requireNotNull(view.snapshot)
                            DarkPlayback(view.connectionId, snapshot.outputVersion,
                                requireNotNull(snapshot.state.occurrence).eventId,
                                requireNotNull(phone.audio.facts().binding), phone.audio.player.currentPosition)
                        }
                        // No polling or wake input during the window.
                        val darkSince = SystemClock.elapsedRealtime()
                        SystemClock.sleep(DARK_PLAYBACK_MS)
                        val darkMs = SystemClock.elapsedRealtime() - darkSince
                        main {
                            val phone = requireNotNull(app.playback.current)
                            val view = requireNotNull(phone.view)
                            if (hosted) assertTrue("still in deep idle", power.isDeviceIdleMode)
                            assertFalse("display must still be off", power.isInteractive)
                            assertTrue("screen dark beyond the 10s owner lease", darkMs >= DARK_PLAYBACK_MS)
                            assertTrue("real Media3 and its foreground service are active", phone.audio.player.isPlaying && isMediaForeground())
                            assertTrue("audio clock advanced across lease window", phone.audio.player.currentPosition >= before.position + 9_000)
                            assertTrue(view.localOutput)
                            assertEquals(PlaybackConnectionState.READY, view.connection)
                            assertEquals(before.connectionId, view.connectionId)
                            assertEquals(before.generation, view.snapshot?.outputVersion)
                            assertEquals(before.eventId, view.snapshot?.state?.occurrence?.eventId)
                            assertEquals(before.binding, phone.audio.facts().binding)
                            assertTrue(view.playback?.error.isNullOrEmpty())
                        }
                        assertTrue("lease refreshes continued while dark", origin.refreshes.get() - refreshes >= 2)
                        assertEquals("no media reopen while dark", reads, origin.audioReads())
                        instrumentation.sendStatus(2, Bundle().apply {
                            putLong("screen_dark_playback_ms", darkMs)
                            putInt("screen_dark_refreshes", origin.refreshes.get() - refreshes)
                        })
                    } finally {
                        if (hosted) {
                            shell("dumpsys deviceidle unforce")
                            shell("dumpsys battery reset")
                        }
                        shell("input keyevent KEYCODE_WAKEUP")
                        shell("wm dismiss-keyguard")
                    }
                    if (hosted) {
                        await("awake after deep idle", diagnostics) { power.isInteractive && !power.isDeviceIdleMode }
                        checkTransitions(activity, origin, diagnostics)
                        main { assertSame(session, app.playback.current?.mediaSession) }
                    } else checkTaskRemoval(origin, diagnostics)
                }
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("background_playback_admission", if (expectEarly) "held-fgs-and-advanced" else "baseline-held-no-fgs")
                    putString("background_playback_fixture", main(diagnostics))
                })
            } finally {
                origin.releaseAudio.countDown()
                main {
                    app.unregisterActivityLifecycleCallbacks(observer)
                    if (signedIn) app.sessions.signOut()
                    activity.finish()
                }
                if (signedIn) await("fixture account retired") { app.playback.current == null && !isMediaForeground() }
            }
        }
    }

    // Only the disposable API 35 phone runs this path. Its sole network is cellular.
    private fun checkTransitions(activity: Activity, origin: Fixture, diagnostics: () -> String) {
        val network = app.getSystemService(ConnectivityManager::class.java)
        val before = main { requireNotNull(app.playback.current?.view) }
        val binding = main { requireNotNull(app.playback.current?.audio?.facts()?.binding) }
        val token = activeToken()
        val player = main { requireNotNull(app.playback.current).audio.player }
        // HTTP range requests can resume independently of the installed Media3 item.
        // recheckSourceMode installs a fresh HTTP reader at the current position on return.
        // Allow one bounded rebuffer there, but no Pause, lost progress or second start.
        val listener = object : Player.Listener {
            var paused = false
            var maxJump = 0L
            var stalls = 0
            var stallMs = 0L
            private var stoppedAt = 0L
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady) paused = true
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) {
                    stalls++
                    stoppedAt = SystemClock.elapsedRealtime()
                } else if (stoppedAt != 0L) {
                    stallMs += SystemClock.elapsedRealtime() - stoppedAt
                    stoppedAt = 0L
                }
            }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                maxJump = maxOf(maxJump, kotlin.math.abs(newPosition.positionMs - oldPosition.positionMs))
            }
        }
        main { player.addListener(listener) }
        fun position() = main { requireNotNull(app.playback.current).audio.player.currentPosition }
        fun advanced(start: Long, online: Boolean, allowedStalls: Int = 0) {
            SystemClock.sleep(2_500)
            main {
                val phone = requireNotNull(app.playback.current)
                val view = requireNotNull(phone.view)
                assertFalse("unexpected pause", listener.paused)
                assertTrue("position jumped by ${listener.maxJump} ms", listener.maxJump <= 250)
                assertTrue("stalls=${listener.stalls} duration=${listener.stallMs} ms",
                    listener.stalls <= allowedStalls && listener.stallMs <= 700)
                assertSame(player, phone.audio.player)
                assertTrue(player.isPlaying && isMediaForeground())
                assertTrue("audio advanced", phone.audio.player.currentPosition >= start + 1_800)
                assertEquals(binding, phone.audio.facts().binding)
                assertTrue(view.localOutput && !view.superseded && view.playback?.error.isNullOrEmpty())
                assertEquals(before.snapshot?.state?.occurrence?.eventId, view.snapshot?.state?.occurrence?.eventId)
                assertEquals(before.snapshot?.outputVersion, view.snapshot?.outputVersion)
                assertEquals(!online, view.offline)
                if (online) {
                    assertEquals(PlaybackConnectionState.READY, view.connection)
                    assertFalse(view.isolatedOutput)
                    assertEquals(before.deviceId, view.snapshot?.selectedDeviceId)
                    assertEquals(view.connectionId, view.snapshot?.selectedConnectionId)
                    assertNotEquals(before.connectionId, view.connectionId)
                }
            }
            assertEquals(token, activeToken())
            assertEquals(if (online) 2 else 1, origin.bindings())
            assertEquals(1, origin.play.get())
        }

        assertNotNull(network.activeNetwork)
        var start = position()
        // Loopback survives radio loss. Reject new tickets, leaving Android's network
        // callback responsible for retiring the existing connection.
        origin.blockConnect = true
        try {
            shell("svc data disable")
            await("default network and account socket gone", diagnostics) {
                network.activeNetwork == null && app.playback.current?.view?.offline == true && origin.bound.get() == null
            }
            advanced(position(), online = false)
            assertTrue(position() > start)
            start = position()
        } finally {
            shell("svc data enable")
            await("restored cellular network", diagnostics, timeoutMs = 20_000) { network.activeNetwork != null }
            origin.blockConnect = false
        }
        val refreshes = origin.refreshes.get()
        await("network and owner rebound", diagnostics, timeoutMs = 20_000) {
            network.activeNetwork != null && app.playback.current?.view?.connection == PlaybackConnectionState.READY &&
                origin.refreshes.get() > refreshes
        }
        assertTrue("no rewind", position() >= start)
        advanced(position(), online = true, allowedStalls = 1)
        val recoveryStalls = main { listener.stalls }

        val tasks = app.getSystemService(ActivityManager::class.java)
        val id = main { activity.taskId }
        fun present() = tasks.appTasks.any { it.taskInfo?.taskId == id }
        assertTrue(present())
        start = position()
        // Bring this task to the front so Overview selects it even after Home and sleep.
        shell("am start -W --activity-single-top -n ${app.packageName}/.MainActivity")
        await("original task resumed", diagnostics) { activity.hasWindowFocus() }
        shell("input keyevent KEYCODE_APP_SWITCH")
        val ui = instrumentation.uiAutomation
        ui.waitForIdle(750, 5_000)
        val root = requireNotNull(ui.rootInActiveWindow)
        val dismiss = AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS
        fun nodes(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> = buildList {
            add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let { addAll(nodes(it)) }
        }
        val overview = nodes(root)
        val card = overview.firstOrNull { dismiss in it.actionList &&
            it.contentDescription.toString().contains("spofify", ignoreCase = true) }
        instrumentation.sendStatus(2, Bundle().apply {
            putString("overview", overview.take(50).joinToString { node ->
                val rect = android.graphics.Rect()
                node.getBoundsInScreen(rect)
                "${node.className}:${node.viewIdResourceName}:${node.contentDescription}:${node.text}:$rect:${dismiss in node.actionList}"
            })
        })
        if (card != null) {
            assertTrue("launcher accepted dismissal", card.performAction(dismiss.id))
        } else {
            // Some launcher builds expose the screenshot without an accessibility action.
            val bounds = android.graphics.Rect()
            root.getBoundsInScreen(bounds)
            val x = bounds.centerX()
            shell("input swipe $x ${bounds.centerY()} $x 10 300")
            ui.waitForIdle(750, 5_000)
            if (present()) shell("input keyevent KEYCODE_DEL")
        }
        await("task absent after dismissal by ${root.packageName} (card=${card != null})", diagnostics) { !present() }
        await("removed activity destroyed", diagnostics) { activity.isDestroyed }
        assertTrue("no rewind", position() >= start)
        advanced(position(), online = true, allowedStalls = recoveryStalls)
        main { player.removeListener(listener) }
        origin.pause()
        await("removed task releases idle service and socket", diagnostics) {
            app.playback.current?.view?.connection == PlaybackConnectionState.DISCONNECTED &&
                !isMediaForeground() && origin.bound.get() == null
        }
        instrumentation.sendStatus(2, Bundle().apply {
            putLong("recovery_stall_ms", listener.stallMs)
            putLong("max_position_jump_ms", listener.maxJump)
            putString("hosted_transitions", "deep-idle-network-rebind-recents-single-session")
        })
    }

    private fun activeToken(): android.media.session.MediaSession.Token {
        val ui = instrumentation.uiAutomation
        ui.adoptShellPermissionIdentity("android.permission.MEDIA_CONTENT_CONTROL")
        try {
            return app.getSystemService(MediaSessionManager::class.java).getActiveSessions(null)
                .single { it.packageName == app.packageName }.sessionToken
        } finally { ui.dropShellPermissionIdentity() }
    }

    /** Deliver the service callback explicitly, without relying on a particular launcher gesture. */
    private fun checkTaskRemoval(origin: Fixture, diagnostics: () -> String) {
        val attached = CompletableFuture<PlaybackService>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                attached.complete((binder as PlaybackService.LocalBinder).service)
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        assertTrue(main { app.bindService(Intent(app, PlaybackService::class.java)
            .setAction(PlaybackService.ATTACH_LOCAL), connection, Context.BIND_AUTO_CREATE) })
        try {
            val service = attached.get(5, SECONDS)
            main {
                service.onTaskRemoved(null)
                assertTrue(requireNotNull(app.playback.current).audio.player.isPlaying)
                assertTrue(requireNotNull(app.playback.current?.target?.value).controller.hasOpenPlaybackConnection)
            }
            origin.pause()
            await("dismissed player released its binding after Pause", diagnostics) {
                app.playback.current?.view?.connection == PlaybackConnectionState.DISCONNECTED && !isMediaForeground()
            }
            val count = origin.refreshes.get()
            main { requireNotNull(app.playback.current).networkImproved() }
            SystemClock.sleep(2_500)
            assertEquals(count, origin.refreshes.get())
            assertEquals(1, origin.bindings())
            main { app.playback.foreground() }
            await("foreground reopens the socket, not the audio", diagnostics) {
                app.playback.current?.view?.connection == PlaybackConnectionState.READY && origin.bindings() == 2
            }
            main {
                assertFalse(app.sessions.manualOffline.value)
                assertFalse(requireNotNull(app.playback.current).audio.player.playWhenReady)
            }
            instrumentation.sendStatus(2, Bundle().apply { putString("task_removal", "active-retained-idle-released") })
        } finally { main { app.unbindService(connection) } }
    }

    @Test fun verifiedPlaylistHintStartsRealAudioBeforeQueueAndDoesNotSeekOnCommit() {
        assumeTrue(Build.VERSION.SDK_INT >= 35)
        val origin = Fixture()
        MockWebServer().use { server ->
            server.dispatcher = origin
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val activity = instrumentation.startActivitySync(Intent(app, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            var signedIn = false
            try {
                await("fresh fixture profile") { app.sessions.state.value is AuthState.SignedOut &&
                    app.sessions.offlinePolicyLoaded.value && !app.sessions.manualOffline.value }
                main {
                    app.sessions.signIn("http://127.0.0.1:${server.port}", "synthetic", "synthetic")
                    signedIn = true
                }
                val diagnostics = { describe(origin) }
                await("the active Android output", diagnostics) {
                    val view = app.playback.current?.view
                    view?.connection == PlaybackConnectionState.READY && view.localOutput
                }
                assertTrue("phone opted in on the upgrade", origin.optedIn)
                origin.releaseAudio.countDown()
                origin.sendPlaylistStart()
                await("real provisional Media3 playback with the canonical queue withheld", diagnostics) {
                    val player = app.playback.current?.audio?.player ?: return@await false
                    player.isPlaying && player.currentPosition >= 250 && isMediaForeground()
                }
                val (source, position) = main {
                    val player = requireNotNull(app.playback.current?.audio?.player)
                    requireNotNull(player.currentMediaItem?.localConfiguration?.customCacheKey) to player.currentPosition
                }
                assertEquals("unconfirmed PCM is not reported", 0, origin.playingReports.get())
                origin.commitPlaylist()
                await("full queue commits and confirms the real visit", diagnostics) {
                    app.playback.current?.view?.snapshot?.state?.occurrence?.eventId == "test-visit" &&
                        origin.playingReports.get() > 0
                }
                main {
                    val player = requireNotNull(app.playback.current?.audio?.player)
                    assertEquals("same Media3 installation", source, player.currentMediaItem?.localConfiguration?.customCacheKey)
                    assertTrue("no audible restart or seek", player.isPlaying && player.currentPosition >= position)
                }
                assertEquals("one media request", 1, origin.audioReads())
                instrumentation.sendStatus(2, Bundle().apply { putString("playlist_fast_start", "advanced-before-queue") })
            } finally {
                origin.releaseAudio.countDown()
                main {
                    if (signedIn) app.sessions.signOut()
                    activity.finish()
                }
                if (signedIn) await("fixture account retired") { app.playback.current == null && !isMediaForeground() }
            }
        }
    }

    private data class DarkPlayback(val connectionId: String, val generation: Long, val eventId: String,
        val binding: AudioBinding, val position: Long)

    private fun assertHeldSource() = main {
        val player = requireNotNull(app.playback.current?.audio?.player)
        assertEquals(Player.STATE_BUFFERING, player.playbackState)
        assertFalse(player.playWhenReady)
        assertFalse(player.isPlaying)
        assertEquals(0L, player.currentPosition)
    }

    @Suppress("DEPRECATION") // Own-app service state only; no binding that could create a service on the baseline.
    private fun isMediaForeground(): Boolean = app.getSystemService(ActivityManager::class.java)
        .getRunningServices(Int.MAX_VALUE).any { it.foreground && it.service == ComponentName(app, PlaybackService::class.java) }

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
    }

    private fun <T> main(block: () -> T): T = FutureTask<T> { block() }.also(instrumentation::runOnMainSync).get()

    private fun describe(fixture: Fixture): String {
        val auth = when (val state = app.sessions.state.value) {
            AuthState.Starting -> "starting"
            AuthState.SigningIn -> "signing-in"
            AuthState.Validating -> "validating"
            is AuthState.SignedOut -> "signed-out/${state.notice}"
            is AuthState.Unavailable -> "unavailable/${state.notice}"
            is AuthState.Authenticated -> "authenticated/${state.notice}"
        }
        val binding = app.playback.current?.view
        return "auth=$auth binding=${binding?.connection ?: "absent"} local=${binding?.localOutput} ${fixture.counts()}"
    }

    private fun await(label: String, describe: () -> String = { "no details" }, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        do {
            if (main(condition)) return
            SystemClock.sleep(20)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("Timed out waiting for $label (${main(describe)})")
    }

    private class Fixture(private val resumeVisit: Boolean = false) : Dispatcher() {
        // Report only allowlisted route counts and frame phases: no raw paths, headers, IDs, or payloads.
        private enum class Route(val path: String?) {
            LOGIN("/api/auth/login"), SESSION("/api/auth/session"), LOGOUT("/api/auth/logout"),
            CONNECT("/api/me/player/connect"), SOCKET("/api/me/player/socket"), WAV("/api/library/tracks/$TRACK/audio"), OTHER(null),
        }
        private val requests = AtomicIntegerArray(Route.entries.size)
        private val hello = AtomicInteger()
        private val snapshots = AtomicInteger()
        val play = AtomicInteger()
        @Volatile var blockConnect = false
        val bound = AtomicReference<WebSocket>()
        val refreshes = AtomicInteger()
        val playingReports = AtomicInteger()
        @Volatile var optedIn = false
            private set

        fun audioReads() = requests.get(Route.WAV.ordinal)
        fun bindings() = hello.get()
        fun pause() {
            assertTrue(requireNotNull(bound.get()).send("""{"type":"state","generation":1,"revision":3,
                "delta":{"cursor":{"key":1,"occurrence":"test-visit","positionMs":12000,"desiredPlaying":false}}}"""))
        }

        fun sendPlaylistStart() {
            assertTrue(requireNotNull(bound.get()).send("""{"type":"playStart","generation":1,"revision":1,"commandId":"remote:1","trackId":"$TRACK"}"""))
        }

        fun commitPlaylist() {
            val command = """{"type":"command","id":"remote:1","issuedAtMs":${System.currentTimeMillis()},
                "basis":{"sessionId":"room","generation":1,"revision":1},"action":{"type":"play","selection":
                {"kind":"track","track":{"id":"$TRACK","entryId":"second"},"context":$PLAYLIST_CONTEXT}}}"""
            assertTrue(requireNotNull(bound.get()).send("""{"type":"state","generation":1,"revision":2,
                "command":$command,"delta":$PLAYLIST_DELTA}"""))
        }

        fun counts(): String = Route.entries.joinToString(prefix = "requests[", postfix = "]") {
            "${it.name.lowercase()}=${requests.get(it.ordinal)}"
        } + " frames[hello=${hello.get()}, snapshot=${snapshots.get()}, play=${play.get()}]"

        val audioRequested = CountDownLatch(1)
        val releaseAudio = CountDownLatch(1)
        private val wav = syntheticWav()

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path?.substringBefore('?')
            val route = Route.entries.firstOrNull { it.path == path } ?: Route.OTHER
            requests.incrementAndGet(route.ordinal)
            return when (route) {
                Route.LOGIN -> json(SESSION).setHeader("Set-Cookie", COOKIE)
                Route.SESSION -> json(SESSION)
                Route.LOGOUT -> MockResponse().setResponseCode(204)
                Route.CONNECT -> if (blockConnect) MockResponse().setResponseCode(503) else json("""{"ticket":"synthetic"}""")
                Route.SOCKET -> {
                    optedIn = request.getHeader("Spofify-Playback-Start") == "1"
                    playbackSocket()
                }
                Route.WAV -> {
                    audioRequested.countDown()
                    if (!releaseAudio.await(12, SECONDS)) MockResponse().setResponseCode(503)
                    else wavResponse(request)
                }
                Route.OTHER -> MockResponse().setResponseCode(404)
            }
        }

        private fun playbackSocket() = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                bound.compareAndSet(webSocket, null)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                bound.compareAndSet(webSocket, null)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = Json.parseToJsonElement(text).jsonObject
                when (frame.getValue("type").jsonPrimitive.content) {
                    "hello" -> {
                        val number = hello.incrementAndGet()
                        val resuming = resumeVisit && number > 1 && play.get() > 0
                        val id = frame.getValue("deviceId")
                        val snapshot = """{"type":"snapshot","sessionId":"room","connectionId":"fixture-$number","revision":${if (resuming) 2 else 1},
                            "owner":{"generation":1,"deviceId":$id},"devices":[{"deviceId":$id,"name":"Phone","canPlay":true}],
                            "player":${if (resuming) PLAYING else EMPTY},
                            "serverTimeMs":${System.currentTimeMillis()}}"""
                        bound.set(webSocket)
                        if (webSocket.send(snapshot)) snapshots.incrementAndGet()
                    }
                    "refresh" -> refreshes.incrementAndGet()
                    "report" -> if (frame["observation"]?.jsonObject?.get("status")?.jsonPrimitive?.content == "playing") {
                        playingReports.incrementAndGet()
                    }
                    "command" -> if (frame["action"]?.jsonObject?.get("type")?.jsonPrimitive?.content == "play") {
                        play.incrementAndGet()
                        webSocket.send("""{"type":"state","generation":1,"revision":2,"command":$frame,"delta":$PLAY_DELTA}""")
                    }
                }
            }
        })

        private fun wavResponse(request: RecordedRequest): MockResponse {
            val reply = MockResponse().setHeader("Content-Type", "audio/wav").setHeader("ETag", "\"fixture-wav\"")
            val range = request.getHeader("Range") ?: return reply.setBody(Buffer().write(wav))
            val spec = Regex("bytes=([0-9]+)-([0-9]*)").matchEntire(range) ?: return MockResponse().setResponseCode(416)
            val first = spec.groupValues[1].toInt()
            val last = minOf(spec.groupValues[2].toIntOrNull() ?: wav.lastIndex, wav.lastIndex)
            if (first !in 0..last) return MockResponse().setResponseCode(416)
            return reply.setResponseCode(206).setHeader("Content-Range", "bytes $first-$last/${wav.size}")
                .setBody(Buffer().write(wav, first, last - first + 1))
        }

        private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    }

    private companion object {
        const val DARK_PLAYBACK_MS = 12_000L
        const val TRACK = "background-wave"
        // Received auth cookies need an absolute expiry (as in OkHttpAuthApiTest).
        const val COOKIE = "spofify_session=synthetic; Path=/; HttpOnly; Max-Age=3600; Expires=Tue, 01 Jan 2030 00:00:00 GMT"
        const val SESSION = """{"accountId":"background-fixture","username":"synthetic","role":"user","csrfToken":"synthetic"}"""
        const val EMPTY = """{"queue":[],"cursor":{"key":0,"positionMs":0,"desiredPlaying":false},"repeat":"off","shuffle":false}"""
        const val ROWS = """[{"id":"background-wave","name":"Synthetic WAV","artists":[],"albumId":"fixture","albumName":"Fixture","duration":90,"key":1,"order":1,"intent":"low"}]"""
        const val CURSOR = """{"key":1,"occurrence":"test-visit","positionMs":0,"desiredPlaying":true}"""
        const val PLAYING = """{"queue":$ROWS,"cursor":$CURSOR,"repeat":"off","shuffle":false}"""
        const val PLAY_DELTA = """{"queue":{"kind":"replace","rows":$ROWS},"cursor":$CURSOR}"""
        private val playlist = PlaybackContext("playlist", "fixture-playlist", "Fixture")
        val PLAYLIST_CONTEXT = Json.encodeToString(PlaybackContext.serializer(), playlist)
        private val selected = PlaybackTrack(TRACK, "Canonical second occurrence", emptyList(), "Fixture", "fixture",
            90.0, 1, 2, "low", entryId = "second", playbackContext = playlist)
        private val playlistRows = listOf(selected, selected.copy(name = "Canonical first occurrence", key = 2, order = 1,
            entryId = "first")).joinToString(",") { Json.encodeToString(PlaybackTrack.serializer(), it) }
        val PLAYLIST_DELTA = """{"queue":{"kind":"replace","collectionFirst":2,"rows":[$playlistRows]},
            "cursor":{"key":1,"occurrence":"test-visit","positionMs":0,"desiredPlaying":true}}"""

        fun syntheticWav(): ByteArray {
            val rate = 16_000
            val bytes = 90 * rate * 2
            return ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt(bytes + 36); put("WAVEfmt ".toByteArray()); putInt(16)
                putShort(1); putShort(1); putInt(rate); putInt(2 * rate); putShort(2); putShort(16)
                put("data".toByteArray()); putInt(bytes)
                repeat(bytes / 2) { putShort(if (it % 36 < 18) 700 else -700) }
            }.array()
        }
    }
}
