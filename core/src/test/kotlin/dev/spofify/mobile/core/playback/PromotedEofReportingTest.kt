package dev.spofify.mobile.core.playback

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PromotedEofReportingTest {
    @Test fun promotedDeckEofCannotPutItsSuccessorsFactOnThePreviousOnlineAdvance() = runTest {
        for (signalPromotedEnd in listOf(false, true)) {
            val socket = TestSocket()
            val audio = PromotionAudio(signalPromotedEnd)
            val clock = object : PlaybackClock {
                override fun monotonicMs() = testScheduler.currentTime
                override fun wallTimeMs() = 1_700_000_000_000L + monotonicMs()
            }
            val channel = AccountChannel(PlaybackTransport { _, _, _ -> socket }, audio, backgroundScope, clock)
            val rows = listOf("a", "b", "c").mapIndexed { index, id ->
                val key = index + 1L
                PlaybackTrack(id, id, emptyList(), "", "", 48.0, key, key, "low")
            }
            val first = AccountCursor(1, "first-visit", 0, true)
            try {
                channel.connect("Phone", "self"); runCurrent()
                socket.frame("type" to "snapshot", "sessionId" to "room", "connectionId" to "fixture-socket",
                    "revision" to 1L, "owner" to encode(AccountOwner(1, "self")),
                    "devices" to encode(listOf(AccountDevice("self", "Phone", true))),
                    "player" to encode(AccountState(rows, first, "off", false)), "serverTimeMs" to clock.wallTimeMs())
                runCurrent()
                val a = requireNotNull(audio.current.binding)
                audio.observeEnd(audio.current.copy(elapsed = 47.5, isPlaying = false, ended = true))
                runCurrent()
                val (firstAdvance, bFact) = socket.advances().single()
                assertEquals(1L, firstAdvance.fromKey)
                assertEquals(a.eventId, firstAdvance.fromOccurrence)
                assertEquals(47_500L, firstAdvance.endedPositionMs)
                assertEquals(2L, firstAdvance.toKey)
                assertEquals(2L, bFact.key)
                assertEquals(firstAdvance.toOccurrence, bFact.occurrence)
                if (!signalPromotedEnd) assertEquals("b", audio.current.binding?.trackId)
                advanceTimeBy(251); runCurrent()
                // B's EOF may already have advanced natively, but B→C waits for the A→B echo.
                assertEquals(1, socket.advances().size)
                assertEquals(listOf("b", "c"), audio.promoted.map { it.trackId })
                val b = requireNotNull(audio.bEnd)
                assertEquals(firstAdvance.toOccurrence, b.binding?.eventId)
                socket.delta(2L, AccountCursor(2, firstAdvance.toOccurrence, 0, true)); runCurrent()
                val (secondAdvance, cFact) = socket.advances()[1]
                assertEquals(2L, secondAdvance.fromKey)
                assertEquals(firstAdvance.toOccurrence, secondAdvance.fromOccurrence)
                assertEquals(48_000L, secondAdvance.endedPositionMs)
                assertEquals(3L, secondAdvance.toKey)
                assertEquals(3L, cFact.key)
                assertEquals(secondAdvance.toOccurrence, cFact.occurrence)
                assertEquals(audio.current.binding?.eventId, cFact.occurrence)
                assertEquals(1_750L, cFact.positionMs)
                assertEquals("playing", cFact.status)
                socket.delta(3L, AccountCursor(3, secondAdvance.toOccurrence, 0, true)); runCurrent()
                audio.observeEnd(b); advanceTimeBy(500); runCurrent()
                assertEquals(2, socket.advances().size)
                assertEquals(listOf("b", "c"), audio.promoted.map { it.trackId })
                assertTrue(channel.state.value.isPlaying)
            } finally {
                channel.close()
            }
        }
    }

    private class PromotionAudio(private val signalBEnd: Boolean) : AudioExecutor {
        override val observations = MutableSharedFlow<AudioObservation>(extraBufferCapacity = 8)
        var current = AudioFacts()
        var bEnd: AudioFacts? = null
        val promoted = mutableListOf<AudioBinding>()
        override fun facts() = current
        override fun pause() { current = current.copy(isPlaying = false) }
        override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double) = error("unused")
        override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double, desiredPlaying: Boolean,
            isAuthorized: () -> Boolean): AudioResult {
            check(isAuthorized())
            current = AudioFacts(binding, elapsed, 48.0, isPlaying = desiredPlaying)
            return AudioResult.OK
        }
        override fun promoteCrossfade(from: AudioBinding, next: AudioBinding, track: PlaybackTrack,
            authorized: () -> Boolean): Boolean {
            check(current.binding == from && current.ended && authorized())
            promoted += next
            current = if (track.id == "b") AudioFacts(next, 48.0, 48.0, ended = true) else
                AudioFacts(next, 1.75, 48.0, isPlaying = true)
            if (track.id == "b") {
                bEnd = current
                if (signalBEnd) observeEnd(current)
            }
            return true
        }
        fun observeEnd(facts: AudioFacts) {
            val binding = requireNotNull(facts.binding)
            if (current.binding == binding) current = facts
            check(observations.tryEmit(AudioObservation(binding, facts)))
        }
    }

    private class TestSocket : PlaybackConnection {
        private val inbox = Channel<String>(Channel.UNLIMITED)
        private val sent = mutableListOf<JsonObject>()
        override var isOpen = true
            private set
        override val messages = inbox.receiveAsFlow()
        override fun send(text: String): Boolean {
            if (!isOpen) return false
            sent += playbackJson.parseToJsonElement(text).jsonObject
            return true
        }
        override fun close() { isOpen = false; inbox.close() }
        fun frame(vararg values: Pair<String, Any?>) { check(inbox.trySend(fields(*values).toString()).isSuccess) }
        fun delta(revision: Long, cursor: AccountCursor) = frame("type" to "state", "generation" to 1L,
            "revision" to revision, "delta" to encode(AccountDelta(cursor = cursor)))
        fun advances() = sent.mapNotNull { frame -> frame["advance"]?.let {
            playbackJson.decodeFromJsonElement<AccountAdvance>(it) to
                playbackJson.decodeFromJsonElement<AccountObservation>(frame.getValue("observation"))
        } }
    }

    private companion object {
        inline fun <reified T> encode(value: T) = playbackJson.encodeToJsonElement(value)
    }
}
