package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.http.OkHttpAuthApiFactory
import dev.spofify.mobile.core.personal.PersonalCacheFile
import dev.spofify.mobile.core.playback.*
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Opt-in contract test against the exact, synthetic Go fixture, not an installed app or live data. */
class HistoryRecentGoFixtureTest {
    @get:Rule val folder = TemporaryFolder()

    @Test(timeout = 90_000)
    fun exactGoFeedKeepsBothAccountsSeparateAndReopensWithoutAnOnlineClient() = runBlocking {
        val executable = System.getenv("SPOFIFY_GO_HISTORY_FIXTURE_BIN")
        assumeTrue("Set SPOFIFY_GO_HISTORY_FIXTURE_BIN to the pinned Go --history-recent fixture", !executable.isNullOrEmpty())
        val revision = requireNotNull(System.getenv("SPOFIFY_GO_HISTORY_FIXTURE_REVISION"))
        require(revision.matches(Regex("[0-9a-f]{40}")))
        val port = (System.getenv("SPOFIFY_GO_FIXTURE_PORT") ?: "0").toInt().also { require(it in 0..65535) }
        val root = Files.createDirectory(folder.root.toPath().resolve("go"),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))).toRealPath()
        val errors = File(folder.root, "go-stderr")
        val process = ProcessBuilder(executable!!, "--history-recent", "--root", root.toString(), "--listen", "127.0.0.1:$port")
            .redirectError(errors).start()
        var verified = false
        try {
            val ready = Json.parseToJsonElement(checkNotNull(process.inputStream.bufferedReader().readLine()) {
                "Go fixture exited before the ready descriptor: ${errors.readText().trim().takeLast(2048)}"
            }).jsonObject
            assertEquals("ready", ready.string("event"))
            assertEquals(revision, ready.string("sourceRevision"))
            val origin = ready.string("origin")
            URI(origin).apply {
                require(scheme == "http" && host == "127.0.0.1" && this.port in 1..65535 &&
                    userInfo == null && path.isEmpty() && query == null && fragment == null)
            }
            val descriptor = ready.getValue("historyRecent").jsonObject
            assertEquals("/api/me/history/v1/recent", descriptor.string("path"))
            val expected = descriptor.ids("expectedTrackIds")
            val otherExpected = descriptor.ids("otherExpectedTrackIds")
            assertEquals(100, expected.size)
            assertEquals(100, expected.toSet().size)
            assertFalse(descriptor.string("excludedTrackId") in expected)
            assertTrue(otherExpected.isNotEmpty())
            assertNotEquals(expected, otherExpected)

            val cache = folder.newFolder("mobile")
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { looper ->
                val scope = CoroutineScope(SupervisorJob() + looper)
                try {
                    withContext(looper) {
                        withTimeout(35_000) {
                            val primaryStore = MemorySession()
                            val primary = signedIn(scope, origin, ready, primaryStore)
                            val source = AccountPersonalSource(cache, primary.identity, primary.sessions, scope,
                                monotonicMs = { System.nanoTime() / 1_000_000 })
                            val channel = AccountChannel(primary.sessions.playbackTransport(primary.identity), SilentAudio, scope)
                            source.attach(channel)
                            channel.connect("Recent mobile fixture", "history-mobile", primary.grant)
                            source.replica.view.first { it.connected }
                            val rawTail = source.replica.snapshots.value.recent
                            assertEquals(40, rawTail.size)
                            source.availability(true, emptySet())
                            source.watchRecent().use {
                                val live = source.recent.first { it.items?.size == 100 }.items!!
                                assertEquals(expected, live.map { it.track.id })
                                assertEquals("recent-fractional", live[0].id)
                                assertEquals(500_000, Instant.parse(live[0].playedAt).nano)
                                assertNull(live[0].origin)
                                assertTrue(live[0].track.hasAudio)
                                assertTrue(live[1].metadataMissing)
                                assertEquals("offline", live[1].origin)
                                assertNotNull(live[1].receivedAt)
                                assertFalse(live[1].track.hasAudio)
                                assertEquals(ready.string("metadataOnlyTrackId"), live[2].track.id)
                                assertFalse(live[2].metadataMissing)
                                assertFalse(live[2].track.hasAudio)
                                assertEquals(rawTail, source.replica.snapshots.value.recent)
                                val disk = PersonalCacheFile(cache, primary.identity)
                                while (disk.read().recentV1 == null) delay(20)
                                assertEquals(expected, disk.read().recentV1!!.items.map { it.track.id })
                            }

                            val other = signedIn(scope, origin, ready.getValue("otherAccount").jsonObject, MemorySession())
                            assertNotEquals(primary.identity.accountId, other.identity.accountId)
                            val otherSource = AccountPersonalSource(cache, other.identity, other.sessions, scope,
                                monotonicMs = { System.nanoTime() / 1_000_000 })
                            assertNull(otherSource.recent.first { it.ready }.items)
                            otherSource.watchRecent().use {
                                assertEquals(otherExpected, otherSource.recent.first { it.items != null }.items!!.map { it.track.id })
                            }

                            primary.sessions.setManualOffline(true)
                            source.attach(null)
                            channel.close()
                            var transportsCreated = 0
                            val reopened = SessionRepository(primaryStore, NoRememberedLogin, AuthApiFactory {
                                transportsCreated++; error("Offline restart must not construct an online client")
                            }, scope, manualOfflineStore = MemoryOffline(true))
                            reopened.start()
                            val restored = (reopened.state.first { it is AuthState.Authenticated } as AuthState.Authenticated).identity
                            val restoredSource = AccountPersonalSource(cache, restored, reopened, scope)
                            restoredSource.watchRecent().use {
                                val saved = restoredSource.recent.first { it.items != null }.items!!
                                assertEquals(expected, saved.map { it.track.id })
                                assertTrue(saved.none { it.track.hasAudio })
                                assertNull(reopened.onlineGrant.value)
                                assertEquals(0, transportsCreated)
                            }
                        }
                    }
                } finally { scope.cancel(); scope.coroutineContext.job.join() }
            }
            verified = true
        } finally {
            process.outputStream.close() // EOF requests the fixture's joined, graceful shutdown.
            val graceful = process.waitFor(20, TimeUnit.SECONDS)
            if (!graceful) {
                process.destroy()
                if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            }
            if (verified) {
                assertTrue("Go fixture did not shut down after EOF", graceful)
                assertEquals(0, process.exitValue())
                val stopped = errors.readLines().mapNotNull { line ->
                    runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull()
                }.single { it["event"]?.jsonPrimitive?.content == "stopped" }
                assertEquals(revision, stopped.string("sourceRevision"))
                assertEquals(root.resolve("offline-fixture").toString(), stopped.string("stateRoot"))
                assertTrue(stopped.getValue("stopped").jsonPrimitive.boolean)
                assertTrue(stopped.getValue("clean").jsonPrimitive.boolean)
                assertTrue(stopped.getValue("stateRetained").jsonPrimitive.boolean)
            }
        }
        Unit
    }

    private data class SignedIn(val sessions: SessionRepository, val grant: OnlineGrant) {
        val identity get() = grant.identity
    }

    private suspend fun signedIn(scope: CoroutineScope, origin: String, account: JsonObject, store: MemorySession): SignedIn {
        val sessions = SessionRepository(store, NoRememberedLogin, OkHttpAuthApiFactory(), scope, manualOfflineStore = MemoryOffline(false))
        sessions.start()
        sessions.state.first { it is AuthState.SignedOut }
        sessions.signIn(origin, account.string("username"), account.string("password"))
        val grant = requireNotNull(sessions.onlineGrant.first { it != null })
        assertEquals(account.string("userId"), grant.identity.accountId)
        while (store.read() == null) delay(20)
        return SignedIn(sessions, grant)
    }

    private class MemorySession : SessionStore {
        @Volatile private var stored: StoredSession? = null
        override fun read() = stored
        override fun write(value: StoredSession?) { stored = value }
    }

    private class MemoryOffline(@Volatile private var enabled: Boolean) : ManualOfflineStore {
        override fun read() = enabled
        override fun write(enabled: Boolean) { this.enabled = enabled }
    }

    private object NoRememberedLogin : LoginStore {
        override fun read(): RememberedLogin? = null
        override fun write(value: RememberedLogin) = Unit
    }

    private object SilentAudio : AudioExecutor {
        override val observations = emptyFlow<AudioObservation>()
        override fun facts() = AudioFacts()
        override fun pause() = Unit
        override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double) = AudioResult.OK
        override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double, desiredPlaying: Boolean,
            isAuthorized: () -> Boolean) = AudioResult.OK
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.ids(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.content }
}
