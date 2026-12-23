package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.http.OkHttpAuthApiFactory
import dev.spofify.mobile.core.personal.PersonalTrack
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.feature.personal.daybookPlaybackIds
import dev.spofify.mobile.feature.personal.playHistoryTrack
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Opt-in literal-wire test. The supplied synthetic Go fixture is the only network peer. */
class HistoryRowPlayGoFixtureTest {
    @get:Rule val folder = TemporaryFolder()

    @Test(timeout = 90_000)
    fun orderedPlayUsesAuthoritativeQueueForBothReadersAndFencesLateNext() = runBlocking {
        fixture("SPOFIFY_GO_HISTORY_ROW_PLAY_FIXTURE", "--history-row-play") { ready ->
            val scenario = ready.obj("historyRowPlay")
            val expected = scenario.ids("expectedTrackIds")
            val queue = scenario.ids("expectedQueueTrackIds").reversed()
            val selected = scenario.text("selectedTrackId")
            val unavailable = scenario.text("unavailableTrackId")
            assertEquals(listOf(queue.last(), unavailable, selected, queue.first()), expected)
            assertEquals(selected, queue[1])
            assertEquals("/api/me/history/v1/recent", scenario.text("path"))

            val owner = phone(ready, "same-device")
            val controller = phone(ready, "initiator", owner = "same-device")
            val outside = phone(ready.obj("otherAccount"), "same-device")
            assertNotEquals(owner.channel.state.value.sessionId, outside.channel.state.value.sessionId)
            assertEquals(owner.channel.state.value.sessionId, controller.channel.state.value.sessionId)
            assertTrue(listOf(owner, controller, outside).all { it.trace.incoming.first()["orderedTrackPlay"] == JsonPrimitive(true) })
            val history = history(ready, controller, expected)
            val visibleOrder = daybookPlaybackIds(history) { it.id }
            assertEquals(expected.reversed(), visibleOrder)
            val otherIds = scenario.ids("otherExpectedTrackIds")
            history(ready.obj("otherAccount"), outside, otherIds)
            assertFalse(history.single { it.id == unavailable }.hasAudio)

            playHistoryTrack(history.single { it.id == selected }, visibleOrder, AppPlayback(controller.channel) { true },
                openDetails = { fail("Playable History row opened details") }, notice = { assertNull(it) })
            val play = controller.trace.command("play")
            val input = play.obj("action").obj("selection")
            val compatible = buildJsonObject {
                put("kind", "track")
                put("track", buildJsonObject { put("id", selected) })
            }
            assertEquals(compatible, JsonObject(input - "orderedTrackIds"))
            assertEquals(visibleOrder, input.ids("orderedTrackIds"))
            for (reader in listOf(owner, controller)) {
                val state = reader.trace.awaitIncoming("ordered Play echo", "state") { it["command"]?.jsonObject?.text("id") == play.text("id") }
                val echo = state.obj("command")
                assertEquals(play.obj("basis"), echo.obj("basis"))
                assertEquals(compatible, echo.obj("action").obj("selection"))
                val edit = state.obj("delta").obj("queue")
                assertEquals("replace", edit.text("kind"))
                assertEquals(0L, edit["collectionFirst"]?.jsonPrimitive?.long ?: 0L)
                reader.await("selected track playing in place") {
                    it.isPlaying && it.current?.id == selected && it.snapshot?.state?.position == 1 &&
                        it.queue.map(PlaybackTrack::id) == queue
                }
            }
            assertEquals("applied", controller.trace.terminal(play).text("status"))
            assertEquals(listOf(selected), owner.audio.starts)
            assertTrue(controller.audio.starts.isEmpty())
            val initial = controller.channel.state.value
            val visit = requireNotNull(initial.snapshot!!.state.occurrence).eventId
            assertTrue(initial.queue.all { isPublishedQueueKey(it.key) && it.playbackContext == null &&
                it.entryId == null && it.targetId == null && it.occurrenceId == null })

            assertTrue(controller.channel.playOrderedTrack(unavailable, visibleOrder))
            val rejected = controller.trace.terminal(controller.trace.command("play"))
            assertEquals("failed", rejected.text("status"))
            controller.await("unavailable selection leaves queue unchanged") { it.current?.key == initial.current?.key && it.queue == initial.queue }
            assertEquals(initial.snapshot!!.stateVersion, rejected.getValue("revision").jsonPrimitive.long)
            assertEquals(listOf(selected), owner.audio.starts)

            // Delay only the incoming execute; the real owner can send actual EOF while that Next waits.
            val gate = CompletableDeferred<Unit>()
            owner.trace.delayExecute = gate
            try {
                assertTrue(controller.channel.next())
                val next = controller.trace.command("next")
                owner.trace.awaitIncoming("owner Next held at gate", "execute") { it.obj("command").text("id") == next.text("id") }
                owner.audio.finish()
                // The blocked owner stream cannot publish the successor’s audio until it reads the new visit.
                val advancedFrame = controller.trace.awaitIncoming("authoritative advance while Next is held", "state") {
                    val cursor = it.obj("delta")["cursor"]?.jsonObject ?: return@awaitIncoming false
                    cursor["key"]?.jsonPrimitive?.longOrNull == initial.queue.last().key &&
                        cursor["occurrence"]?.jsonPrimitive?.contentOrNull?.let { occurrence -> occurrence != visit } == true
                }
                val authoritativeVisit = advancedFrame.obj("delta").obj("cursor").text("occurrence")
                val advancedRevision = advancedFrame.getValue("revision").jsonPrimitive.long
                controller.await("controller reflects authoritative new visit") {
                    it.current?.id == queue.last() && it.snapshot?.state?.occurrence?.eventId == authoritativeVisit &&
                        (it.snapshot?.stateVersion ?: -1L) >= advancedRevision
                }
                gate.complete(Unit)
                controller.await("advanced track playing after gate release") { it.isPlaying && it.current?.id == queue.last() }
                assertEquals("stale", controller.trace.terminal(next).text("status"))
                assertEquals(listOf(selected, queue.last()), owner.audio.starts)
                assertEquals(authoritativeVisit, controller.channel.state.value.snapshot?.state?.occurrence?.eventId)
            } finally { gate.complete(Unit) }

            assertTrue(outside.channel.state.value.queue.isEmpty())
            assertTrue(outside.channel.playOrderedTrack(otherIds.last(), otherIds))
            outside.await("other account playing its own ordered queue") {
                it.isPlaying && it.queue.map(PlaybackTrack::id) == otherIds && it.current?.id == otherIds.last()
            }
            assertEquals(queue, controller.channel.state.value.queue.map(PlaybackTrack::id))
            assertEquals(queue.last(), controller.channel.state.value.current?.id)
            assertTrue(controller.channel.selectDevice("initiator"))
            controller.await("initiator owns playback after transfer") { it.localOutput && it.isPlaying && it.current?.id == queue.last() }
            owner.await("old owner releases playback after transfer") { !it.localOutput && it.snapshot?.selectedDeviceId == "initiator" }
            assertEquals(listOf(queue.last()), controller.audio.starts)

            // The new owner must stop at the tail. Only Repeat All may return to the first row.
            controller.audio.finish()
            owner.await("tail stopped with repeat off") {
                it.current?.id == queue.last() && it.snapshot?.state?.desiredPlaying == false
            }
            assertEquals(listOf(queue.last()), controller.audio.starts)
            assertTrue(controller.channel.setRepeat("all"))
            owner.await("repeat all confirmed") { it.snapshot?.state?.repeat == "all" }
            assertTrue(controller.channel.resume())
            controller.await("tail resumed") { it.isPlaying && it.current?.id == queue.last() }
            controller.audio.finish()
            owner.await("repeat all wrapped to the first row") {
                it.isPlaying && it.current?.id == queue.first() && it.queue.map(PlaybackTrack::id) == queue
            }
        }
    }

    @Test(timeout = 90_000)
    fun oldServerReceivesLegacySingleTrackPlayEvenFromAFullRecentList() = runBlocking {
        fixture("SPOFIFY_GO_HISTORY_ROW_PLAY_BASELINE", "--history-recent") { ready ->
            val phone = phone(ready, "legacy-server")
            assertNull(phone.trace.incoming.first()["orderedTrackPlay"])
            val expected = ready.obj("historyRecent").ids("expectedTrackIds")
            val history = history(ready, phone, expected)
            val picked = history.first { it.id != expected.first() && it.hasAudio }
            playHistoryTrack(picked, expected, AppPlayback(phone.channel) { true },
                openDetails = { fail("Playable History row opened details") }, notice = { assertNull(it) })
            val command = phone.trace.command("play")
            val selection = command.obj("action").obj("selection")
            assertEquals(setOf("kind", "track"), selection.keys)
            assertEquals("track", selection.text("kind"))
            assertEquals(picked.id, selection.obj("track").text("id"))
            phone.await("legacy server playing only the clicked track") {
                it.isPlaying && it.queue.map(PlaybackTrack::id) == listOf(picked.id) && isPublishedQueueKey(it.current!!.key)
            }
            assertEquals("applied", phone.trace.terminal(command).text("status"))
        }
    }

    private suspend fun fixture(variable: String, mode: String, block: suspend Rig.(JsonObject) -> Unit) {
        val binary = System.getenv("${variable}_BIN")
        assumeTrue("Set ${variable}_BIN and ${variable}_REVISION to the pinned Go $mode fixture", !binary.isNullOrEmpty())
        val revision = requireNotNull(System.getenv("${variable}_REVISION")).also { require(it.matches(Regex("[0-9a-f]{40}"))) }
        val root = Files.createDirectory(folder.root.toPath().resolve("go"),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))).toRealPath()
        val errors = File(folder.root, "go-stderr")
        val port = (System.getenv("SPOFIFY_GO_FIXTURE_PORT") ?: "0").toInt().also { require(it in 0..65535) }
        val process = ProcessBuilder(binary!!, mode, "--root", root.toString(), "--listen", "127.0.0.1:$port")
            .redirectError(errors).start()
        var verified = false
        try {
            val ready = process.inputStream.bufferedReader().use { reader ->
                parse(checkNotNull(reader.readLine()) { "Go fixture exited before readiness (private stderr retained by the test)" })
            }
            assertEquals("ready", ready.text("event"))
            assertEquals(revision, ready.text("sourceRevision"))
            val origin = ready.text("origin")
            URI(origin).apply {
                require(scheme == "http" && host == "127.0.0.1" && port in 1..65535 &&
                    userInfo == null && path.isEmpty() && query == null && fragment == null)
            }
            // Mirror the production player looper. No Android device or real audio is needed.
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { looper ->
                withContext(looper) {
                    val rig = Rig(origin, CoroutineScope(SupervisorJob() + looper), folder.newFolder("android"))
                    try { withTimeout(35_000) { rig.block(ready) } }
                    finally { withContext(NonCancellable) { rig.close() } }
                }
            }
            verified = true
        } finally {
            process.outputStream.close()
            val exited = process.waitFor(15, TimeUnit.SECONDS)
            if (!exited) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            if (verified) {
                assertTrue("Go fixture did not shut down after EOF", exited)
                assertEquals(0, process.exitValue())
                val stopped = errors.readLines().mapNotNull { runCatching { parse(it) }.getOrNull() }
                    .single { it["event"] == JsonPrimitive("stopped") }
                assertEquals(revision, stopped.text("sourceRevision"))
                assertEquals(root.resolve("offline-fixture").toString(), stopped.text("stateRoot"))
                for (key in listOf("stopped", "clean", "stateRetained")) assertTrue(stopped.getValue(key).jsonPrimitive.boolean)
            }
        }
    }

    private class Rig(private val origin: String, private val scope: CoroutineScope, private val cache: File) {
        private val grants = mutableMapOf<String, Pair<SessionRepository, OnlineGrant>>()
        private val channels = mutableListOf<AccountChannel>()

        private suspend fun signIn(account: JsonObject): Pair<SessionRepository, OnlineGrant> = grants.getOrPut(account.text("userId")) {
            val sessions = SessionRepository(object : SessionStore {
                override fun read(): StoredSession? = null
                override fun write(value: StoredSession?) = Unit
            }, object : LoginStore {
                override fun read(): RememberedLogin? = null
                override fun write(value: RememberedLogin) = Unit
            }, OkHttpAuthApiFactory(), scope, manualOfflineStore = object : ManualOfflineStore {
                override fun read() = false
                override fun write(enabled: Boolean) = Unit
            })
            sessions.start()
            namedAwait("fixture signed-out readiness", { sessions.state.value.javaClass.simpleName }) {
                sessions.state.first { it is AuthState.SignedOut }
            }
            sessions.signIn(origin, account.text("username"), account.text("password"))
            val grant = namedAwait("fixture sign-in", { sessions.state.value.javaClass.simpleName }) {
                sessions.onlineGrant.filterNotNull().first()
            }
            assertEquals(account.text("userId"), grant.identity.accountId)
            sessions to grant
        }

        suspend fun phone(account: JsonObject, device: String, owner: String = device): Phone {
            val (sessions, grant) = signIn(account)
            val trace = Trace(sessions.playbackTransport(grant.identity))
            val audio = FixtureAudio()
            val channel = AccountChannel(trace, audio, scope).also { channels += it }
            val source = AccountPersonalSource(Files.createTempDirectory(cache.toPath(), "device-").toFile(), grant.identity, sessions, scope,
                monotonicMs = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) })
            source.attach(channel)
            channel.connect("Fixture $device", device, grant)
            return Phone(channel, audio, trace, source).also { phone ->
                phone.await("fixture channel ready with expected owner") {
                    it.connection == PlaybackConnectionState.READY && it.snapshot?.selectedDeviceId == owner
                }
            }
        }

        suspend fun history(account: JsonObject, phone: Phone, expected: List<String>): List<PersonalTrack> {
            assertEquals(account.text("userId"), phone.channel.socketGrant?.identity?.accountId)
            phone.source.availability(true, emptySet())
            return phone.source.watchRecent().use {
                val tracks = namedAwait("fixture Recent rows", { "expected count=${expected.size}" }) {
                    phone.source.recent.first { it.items?.size == expected.size }.items!!.map { it.track }
                }
                assertEquals(expected, tracks.map { it.id })
                tracks
            }
        }

        suspend fun close() {
            channels.asReversed().forEach(AccountChannel::close)
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    private data class Phone(val channel: AccountChannel, val audio: FixtureAudio, val trace: Trace, val source: AccountPersonalSource) {
        suspend fun await(stage: String, predicate: (PlaybackView) -> Boolean) = namedAwait(stage, {
            val last = channel.state.value
            "connection=${last.connection}, playing=${last.isPlaying}, localOutput=${last.localOutput}, " +
                "queue size=${last.queue.size}, revision=${last.snapshot?.stateVersion}"
        }) { channel.state.first(predicate) }
    }

    private class Trace(private val delegate: PlaybackTransport) : PlaybackTransport {
        val incoming = mutableListOf<JsonObject>()
        private val outgoing = mutableListOf<JsonObject>()
        var delayExecute: CompletableDeferred<Unit>? = null
        override suspend fun connect(name: String, deviceId: String, offer: PlaybackReturn?): PlaybackConnection {
            val live = delegate.connect(name, deviceId, offer)
            return object : PlaybackConnection by live {
                override val messages = live.messages.onEach { text ->
                    val frame = parse(text)
                    incoming += frame
                    if (frame.text("type") == "execute") delayExecute?.await()
                }
                override fun send(text: String): Boolean = live.send(text).also { if (it) outgoing += parse(text) }
            }
        }

        fun command(kind: String) = outgoing.last { it.text("type") == "command" && it.obj("action").text("type") == kind }
        suspend fun terminal(command: JsonObject) = awaitIncoming("terminal ${command.obj("action").text("type")}", "result") {
            it.text("id") == command.text("id") && it.text("status") != "accepted"
        }
        suspend fun awaitIncoming(stage: String, type: String, predicate: (JsonObject) -> Boolean): JsonObject =
            namedAwait(stage, { "expected frame=$type, recorded count=${incoming.size}" }) {
                var match = incoming.firstOrNull { it.text("type") == type && predicate(it) }
                while (match == null) {
                    delay(5)
                    match = incoming.firstOrNull { it.text("type") == type && predicate(it) }
                }
                match
            }
    }

    private class FixtureAudio : AudioExecutor {
        override val observations = MutableSharedFlow<AudioObservation>(extraBufferCapacity = 8)
        private var facts = AudioFacts()
        val starts = mutableListOf<String>()
        override fun facts() = facts
        override fun pause() { facts = facts.copy(isPlaying = false) }
        override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double) = error("Use guarded execute")
        override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double,
            desiredPlaying: Boolean, isAuthorized: () -> Boolean): AudioResult {
            if (!isAuthorized()) return AudioResult.REJECTED
            if (desiredPlaying) starts += requireNotNull(track).id
            facts = AudioFacts(binding, elapsed, duration = track?.duration ?: 0.0, isPlaying = desiredPlaying)
            return AudioResult.OK
        }
        fun finish() {
            facts = facts.copy(elapsed = facts.duration, ended = true, isPlaying = false)
            check(observations.tryEmit(AudioObservation(requireNotNull(facts.binding), facts)))
        }
    }

    private companion object {
        suspend fun <T : Any> namedAwait(stage: String, summary: () -> String, block: suspend () -> T): T =
            withTimeoutOrNull(6_000) { block() } ?: throw AssertionError("Timed out waiting for $stage (${summary()})")

        fun parse(text: String) = Json.parseToJsonElement(text).jsonObject
        fun JsonObject.obj(key: String) = getValue(key).jsonObject
        fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
        fun JsonObject.ids(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.content }
    }
}
