package dev.spofify.mobile.feature.personal

import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.playback.RecentHistoryView
import dev.spofify.mobile.playback.accountSnapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistListenTest {
    private val saved = PersonalPlaylistSummary("saved", "Saved", "", PersonalPlaylistKind.MANUAL,
        PersonalCountState.EXACT, 1, 1, PersonalPlaylistCapabilities(true, true, false, true, false, true, true), 1, "", "")
    private val rules = saved.copy(id = "rules", name = "Rules", kind = PersonalPlaylistKind.DERIVED,
        evaluationState = PersonalEvaluationState.READY)
    private val more = rules.copy(id = "more", name = "More")

    @Test fun standaloneSearchSongInOfflinePlaylistQueueDoesNotToggleTheOldPlaylist() = runTest {
        Fixture(this).use { f ->
            f.controller.setOffline(manual = true)
            f.install(saved)
            f.replica.disconnected()
            f.replica.availability(false, setOf("song"))
            f.actions.listen(saved, queue = false)
            runCurrent()
            assertEquals(saved.id, f.playback.presentation.currentPlaylistId())
            assertTrue(f.playback.queueTrack(PlaybackTrackReference("search")))
            f.playback.next()
            runCurrent()
            assertEquals("search", f.playback.presentation.view.current?.id)
            assertNull(f.playback.presentation.currentPlaylistId())
            f.actions.listen(saved, queue = false)
            runCurrent()
            assertEquals(saved.id, f.playback.presentation.currentPlaylistId())
            assertTrue(f.playback.presentation.wantsPause)
            f.actions.listen(saved, queue = false)
            runCurrent()
            assertFalse(f.playback.presentation.wantsPause)
        }
    }

    @Test fun readyAndRepeatedSwipesWaitForTheFirstRuleReadAndAppendInOrder() = runTest {
        Fixture(this).use { f ->
            f.connect()
            f.actions.listen(rules, queue = true)
            f.actions.listen(saved, queue = true)
            f.actions.listen(rules, queue = true)
            runCurrent()
            assertTrue(f.actions.isLoading(rules.id))
            assertTrue(f.actions.isLoading(saved.id))
            assertTrue(f.commands.isEmpty())
            f.install(rules)
            runCurrent()
            assertEquals(listOf("rules", "saved", "rules"), f.queuedIds)
            assertEquals(listOf("Queued Rules", "Queued Saved", "Queued Rules"), f.notices)
            assertFalse(f.actions.isLoading(rules.id))
            assertFalse(f.actions.isLoading(saved.id))
        }
    }

    @Test fun firstAddConfirmationDuringAnotherDetailReadDoesNotInvalidateTheSecondAppend() = runTest {
        for (empty in listOf(false, true)) Fixture(this).use { f ->
            f.connect(empty)
            f.actions.listen(rules, queue = true)
            f.actions.listen(more, queue = true)
            f.install(rules)
            runCurrent()
            assertEquals(listOf("rules"), f.queuedIds)
            val row = PlaybackTrack("song", "Song", emptyList(), "", "", 100.0, 2, 2, "low", playbackContext = playlistContext(rules))
            val revision = if (empty) 3L else 2L
            val cursor = if (empty) ""","cursor":{"key":2,"occurrence":"new","positionMs":0,"desiredPlaying":false}""" else ""
            f.frames.send("""{"type":"state","generation":1,"revision":$revision,"command":${f.commands.single()},
                "delta":{"queue":{"kind":"insert","rows":[${Json.encodeToString(row)}]}$cursor}}""")
            runCurrent()
            assertEquals(revision, f.playback.presentation.view.snapshot?.stateVersion)
            f.install(more)
            runCurrent()
            assertEquals(listOf("rules", "more"), f.queuedIds)
        }
    }

    @Test fun waitingSwipesDoNotFollowAReplacementVisit() = runTest {
        for (empty in listOf(false, true)) Fixture(this).use { f ->
            f.connect(empty)
            f.actions.listen(rules, queue = true)
            f.actions.listen(saved, queue = true)
            f.frames.send(accountSnapshot("socket", local = false, revision = 3, occurrence = "replacement"))
            runCurrent()
            f.install(rules)
            runCurrent()
            assertTrue(f.commands.isEmpty())
            assertEquals(listOf("Playlist unavailable.", "Playlist unavailable."), f.notices)
        }
    }

    @Test fun failedDetailReportsFailureAndReleasesTheNextSwipe() = runTest {
        Fixture(this).use { f ->
            f.connect()
            f.actions.listen(rules, queue = true)
            f.actions.listen(saved, queue = true)
            f.replica.detailFailed(rules.id)
            runCurrent()
            assertEquals(listOf("saved"), f.queuedIds)
            assertEquals(listOf("Playlist unavailable.", "Queued Saved"), f.notices)
        }
    }

    private inner class Fixture(private val scope: TestScope) : LivePersonal, AutoCloseable {
        override val replica = AccountPersonalReplica().apply {
            restore(PersonalCacheSnapshot())
            receiveSnapshot(PersonalSnapshot(listOf(saved, this@PlaylistListenTest.rules, more), emptyList()))
        }
        override val recent = MutableStateFlow(RecentHistoryView())
        override fun watchRecent() = AutoCloseable {}
        override fun watch(id: String) = AutoCloseable {}
        override fun command(intent: PersonalIntent) = false
        override fun refreshAccount() = Unit

        fun install(summary: PersonalPlaylistSummary) {
            val song = PersonalTrack("track", "song", "Song", true, PersonalCoverage(1, 1, 1))
            assertTrue(replica.replaceDetail(replica.version(summary.id), summary, listOf(PersonalManualEntry("row", 0, song))))
        }

        val frames = Channel<String>(Channel.UNLIMITED)
        val commands = mutableListOf<JsonObject>()
        val queuedIds get() = commands.map {
            val action = it.getValue("action").jsonObject
            assertEquals("add", action.getValue("type").jsonPrimitive.content)
            action.getValue("selection").jsonObject.getValue("context").jsonObject.getValue("id").jsonPrimitive.content
        }
        private val socket = object : PlaybackConnection {
            override val messages = frames.receiveAsFlow()
            override val isOpen = true
            override fun send(text: String): Boolean {
                val frame = Json.parseToJsonElement(text).jsonObject
                if (frame["type"] == JsonPrimitive("command")) commands.add(frame)
                return true
            }
            override fun close() { frames.close() }
        }
        val controller = AccountChannel(PlaybackTransport { _, _, _ -> socket }, Audio, scope.backgroundScope, library = Library)
        val playback = AppPlayback(controller) { true }
        val notices = mutableListOf<String?>()
        val actions = PlaylistListen(scope, this, playback) { notices.add(it) }

        suspend fun connect(empty: Boolean = false) {
            replica.availability(true, emptySet())
            controller.connect("Phone", "phone")
            frames.send(accountSnapshot("socket", local = false))
            scope.runCurrent()
            assertTrue(playback.presentation.onlineReady)
            if (empty) {
                frames.send("""{"type":"state","generation":1,"revision":2,"delta":{"queue":{"kind":"replace"},
                    "cursor":{"key":0,"positionMs":0,"desiredPlaying":false}}}""")
                scope.runCurrent()
                assertNull(playback.presentation.view.current)
            }
        }
        override fun close() = controller.close()
    }

    private object Library : LocalPlaybackLibrary {
        override fun resolve(track: PlaybackTrackReference?, context: PlaybackContext?) = LocalPlaybackRows(listOf(
            PlaybackTrack(track?.id ?: "song", "Song", emptyList(), "", "", 100.0, 0, 0, "low")))
        override suspend fun hasAudio(track: PlaybackTrack, isAuthorized: () -> Boolean) = isAuthorized()
    }

    private object Audio : AudioExecutor {
        override val observations = emptyFlow<AudioObservation>()
        override fun facts() = AudioFacts()
        override fun pause() = Unit
        override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double) = AudioResult.OK
        override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double,
            desiredPlaying: Boolean, isAuthorized: () -> Boolean) = AudioResult.OK
    }
}
