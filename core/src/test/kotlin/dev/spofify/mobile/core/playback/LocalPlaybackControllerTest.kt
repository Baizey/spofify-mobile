package dev.spofify.mobile.core.playback

import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.random.Random
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalPlaybackControllerTest {
    @Test fun stopDuringLocalLookupDoesNotPrepareLateCompletion() = runTest {
        val h = Harness(this)
        h.library.hold = Gate()
        assertTrue(h.controller.playCollection(playlist))
        runCurrent()
        assertTrue(h.library.hold!!.waiting)
        assertTrue(h.controller.hasPendingStart)
        assertFalse(h.state.isLoading)
        assertFalse(h.state.isPlaying)
        h.controller.stop()
        assertFalse(h.controller.hasPendingStart)
        assertFalse(h.library.authorization!!())
        h.library.hold!!.release()
        runCurrent()
        assertTrue(h.audio.attempts.isEmpty())
        assertNull(h.state.current)
        assertFalse(h.state.isBuffering)
    }

    @Test fun stopDuringNativePreparationRevokesTheCallbackBeforePause() = runTest {
        val h = Harness(this)
        h.audio.hold = Gate()
        h.controller.playCollection(playlist)
        runCurrent()
        val pending = h.audio.attempts.single()
        assertTrue(pending.authorized())
        assertTrue(h.state.desiredPlaying)
        assertFalse(h.state.isPlaying)
        h.controller.stop()
        assertFalse(h.audio.authorizedWhenPaused.single())
        h.audio.hold!!.release()
        runCurrent()
        assertTrue(h.audio.starts.isEmpty())
        assertNull(h.state.current)
    }

    @Test fun pauseAndPausedSeekUseNativePositionWithoutStartingSound() = runTest {
        val h = Harness(this)
        h.controller.playTrack(PlaybackTrackReference("a"))
        runCurrent()
        assertTrue(h.state.isPlaying)
        val visit = requireNotNull(h.state.occurrence).eventId
        h.audio.actual = h.audio.actual.copy(elapsed = 6.25)
        advanceTimeBy(251)
        assertEquals(6.25, h.state.elapsed, 0.0)
        h.controller.pause()
        assertFalse(h.state.desiredPlaying)
        assertFalse(h.state.isPlaying)
        assertEquals(6.25, h.state.elapsed, 0.0)
        h.controller.seek(12.75)
        runCurrent()
        val seek = h.audio.attempts.last()
        assertFalse(seek.play)
        assertEquals(12.75, seek.elapsed, 0.0)
        assertEquals(12.75, h.state.elapsed, 0.0)
        assertFalse(h.state.isPlaying)
        h.controller.seek(Double.NaN)
        h.controller.resume()
        runCurrent()
        assertEquals(3, h.audio.attempts.size)
        assertEquals(12.75, h.audio.attempts.last().elapsed, 0.0)
        assertTrue(h.state.isPlaying)
        assertEquals(visit, h.state.occurrence?.eventId)
    }

    @Test fun finalNativeEofStopsAtZeroAndPlayReplaysTheExactRow() = runTest {
        val h = Harness(this)
        h.library.tracks = listOf(track("a", "first"), track("a", "second").copy(duration = 0.0))
        h.audio.nativeDuration = 0.0
        h.controller.playCollection(playlist)
        h.controller.jump(h.state.queue.last().key)
        runCurrent()
        val pauseCount = h.audio.authorizedWhenPaused.size
        val rows = h.state.queue
        val outgoing = h.audio.attempts.single()
        h.audio.end(outgoing.binding, elapsed = 42.0)
        runCurrent()
        assertEquals(rows, h.state.queue)
        assertEquals(rows.last(), h.state.current)
        assertFalse(h.state.desiredPlaying)
        assertFalse(h.state.isPlaying)
        assertEquals(0.0, h.state.elapsed, 0.0)
        assertFalse(outgoing.authorized())
        assertEquals(listOf(false), h.audio.authorizedWhenPaused.drop(pauseCount))
        assertEquals(1, h.audio.attempts.size)
        assertEquals(listOf("a"), h.library.probes)

        h.controller.toggle()
        runCurrent()
        val replay = h.audio.attempts.last()
        assertEquals(2, h.audio.attempts.size)
        assertEquals(0.0, replay.elapsed, 0.0)
        assertTrue(replay.play)
        assertNotEquals(outgoing.binding, replay.binding)
        assertEquals(rows.last(), h.state.current)
        h.audio.end(outgoing.binding, elapsed = 42.0)
        runCurrent()
        assertTrue(h.state.isPlaying)
        assertTrue(replay.authorized())
    }

    @Test fun pauseAndManualNextAtTailResumeMeasuredPositionBeyondInaccurateMetadata() = runTest {
        val h = Harness(this)
        h.audio.nativeDuration = 0.0
        h.controller.playTrack(PlaybackTrackReference("a"))
        runCurrent()
        for ((elapsed, stop) in listOf(30.0 to h.controller::pause, 34.5 to h.controller::next)) {
            h.audio.actual = h.audio.actual.copy(elapsed = elapsed)
            stop()
            assertFalse(h.state.desiredPlaying)
            assertEquals(elapsed, h.state.elapsed, 0.0)
            h.controller.toggle()
            runCurrent()
            assertEquals(elapsed, h.audio.attempts.last().elapsed, 0.0)
            assertTrue(h.state.isPlaying)
        }
        h.controller.pause()
        h.controller.seek(30.0)
        runCurrent()
        assertEquals(30.0, h.state.elapsed, 0.0)
        h.controller.toggle()
        runCurrent()
        assertEquals(30.0, h.audio.attempts.last().elapsed, 0.0)
    }

    @Test fun newSeekFencesPendingStartEvenForSameTrack() = runTest {
        val h = Harness(this)
        val pending = Gate().also { h.audio.hold = it }
        h.controller.playCollection(playlist)
        runCurrent()
        val old = h.audio.attempts.single()
        h.audio.hold = null
        h.controller.seek(4.0)
        runCurrent()
        val current = h.audio.attempts.last()
        assertNotEquals(old.binding, current.binding)
        assertFalse(old.authorized())
        pending.release()
        h.audio.end(old.binding)
        runCurrent()
        assertEquals(listOf(current.binding), h.audio.starts)
        assertTrue(h.state.isPlaying)
        assertEquals(4.0, h.state.elapsed, 0.0)
        assertEquals(0, h.state.position)
    }

    @Test fun explicitlySelectedMissingOccurrenceDoesNotSubstituteAnotherSong() = runTest {
        val h = Harness(this)
        h.controller.playCollection(playlist)
        runCurrent()
        h.library.missing += "b"
        h.controller.jump(h.state.queue.first { it.id == "b" }.key)
        runCurrent()
        assertEquals(listOf("a", "b"), h.library.probes)
        assertEquals("b", h.state.current?.id)
        assertEquals("unavailable", h.state.error)
        assertFalse(h.state.isPlaying)
        assertFalse(h.state.desiredPlaying)
        assertEquals(1, h.audio.attempts.size)
    }

    @Test fun nativeRejectionAtNaturalAdvanceDoesNotSkipAPlayableRowOrClaimItsAudioIsMissing() = runTest {
        val h = Harness(this)
        h.controller.playCollection(playlist); runCurrent()
        h.audio.rejectPreparation = true
        h.audio.end(h.audio.starts.single()); runCurrent()
        assertEquals("b", h.state.current?.id)
        assertEquals("output", h.state.error)
        assertEquals(listOf("a", "b"), h.library.probes)
        assertFalse(h.state.isPlaying)
    }

    @Test fun unavailableRowsCannotEnterNewQueue() = runTest {
        val h = Harness(this)
        h.library.missing += "b"
        assertFalse(h.controller.playTrack(PlaybackTrackReference("b"), playlist))
        assertFalse(h.controller.queueTrack(PlaybackTrackReference("b")))
        assertTrue(h.controller.playCollection(playlist))
        runCurrent()
        assertEquals(listOf("a", "c"), h.state.queue.map { it.id })
        assertEquals(listOf("a"), h.library.probes)
    }

    @Test fun middleSelectionStartsAtTheRequestedRowAndOnlyRepeatAllWrapsAtTheEnd() = runTest {
        val ids = listOf("A", "B", "C", "D")
        for (repeat in listOf("off", "all", "one")) {
            val h = Harness(this)
            h.library.tracks = ids.map { track(it) }
            h.controller.setRepeat(repeat)
            assertTrue(h.controller.playTrack(PlaybackTrackReference("C"), playlist))
            runCurrent()
            assertEquals(ids, h.state.queue.map { it.id })
            assertEquals(2, h.state.position)
            assertEquals("C", h.state.current?.id)
            assertEquals(if (repeat == "one") null else "D", h.audio.successor?.invoke()?.id)
            val visit = h.state.occurrence
            h.audio.end(h.audio.starts.single()); runCurrent()
            if (repeat == "one") {
                assertNotEquals(visit, h.state.occurrence)
                assertEquals(listOf("C", "C"), h.audio.starts.map { it.trackId })
            } else {
                assertEquals("D", h.state.current?.id)
                assertEquals(if (repeat == "all") "A" else null, h.audio.successor?.invoke()?.id)
                h.audio.end(h.audio.starts.last()); runCurrent()
                val expected = if (repeat == "all") listOf("C", "D", "A") else listOf("C", "D")
                assertEquals(expected, h.audio.starts.map { it.trackId })
                assertEquals(expected.last(), h.state.current?.id)
            }
            assertEquals(repeat != "off", h.state.desiredPlaying)
            assertEquals(ids, h.state.queue.map { it.id })
            h.controller.retire()
        }
    }

    @Test fun shuffledCollectionStillStartsAtTheHeadOfTheShuffledTraversal() = runTest {
        val h = Harness(this)
        assertTrue(h.controller.playCollection(playlist, shuffle = true))
        runCurrent()
        assertEquals(h.library.tracks.shuffled(Random(19)).map { it.id }, h.state.queue.map { it.id })
        assertEquals(0, h.state.position)
        assertEquals(h.state.queue.first().id, h.audio.starts.single().trackId)
    }

    @Test fun selectedDuplicateAndQueueDuplicatesRetainIndependentKeysAndProvenance() = runTest {
        val h = Harness(this)
        h.library.tracks = listOf(track("a", "first"), track("b"), track("a", "second"))
        val ref = PlaybackTrackReference("a", entryId = "second", occurrenceId = "row-second")
        assertTrue(h.controller.playTrack(ref, playlist))
        runCurrent()
        assertEquals(listOf("first", null, "second"), h.state.queue.map { it.entryId })
        assertEquals(2, h.state.position)
        assertEquals("second", h.state.current?.entryId)
        assertTrue(h.controller.queueTrack(ref, playlist, next = true))
        val queue = h.state.queue
        assertEquals(listOf("first", null, "second", "second"), queue.map { it.entryId })
        assertEquals(4, queue.map { it.key }.toSet().size)
        assertEquals(playlist, queue.last().playbackContext)
        assertEquals(listOf(queue.last().key), h.state.highKeys)
        h.controller.jump(queue.first().key)
        runCurrent()
        assertEquals("first", h.state.current?.entryId)
        assertNotEquals(h.audio.attempts[0].binding, h.audio.attempts[1].binding)
    }

    @Test fun shuffleAndQueueEditsPreserveCurrentAndExplicitNext() = runTest {
        val h = Harness(this)
        h.controller.playCollection(playlist)
        runCurrent()
        val original = h.state.queue
        h.controller.queueTrack(PlaybackTrackReference("a"), next = true)
        val priority = h.state.queue[1]
        h.controller.setShuffle(true)
        assertEquals(original.first(), h.state.current)
        assertEquals(priority, h.state.queue[1])
        h.controller.setShuffle(false)
        assertEquals(listOf(original[0], priority, original[1], original[2]), h.state.queue)
        h.controller.moveUpcoming(original[2].key, null)
        assertEquals(listOf(original[0].key, original[2].key, priority.key, original[1].key), h.state.queue.map { it.key })
        h.controller.remove(priority.key)
        assertEquals(listOf("a", "c", "b"), h.state.queue.map { it.id })
        h.controller.clearUpcoming()
        assertEquals(listOf("a"), h.state.queue.map { it.id })
        assertEquals(1, h.audio.attempts.size)
    }

    @Test fun repeatOneIsOnlyNaturalAndElapsedAloneIsNotEof() = runTest {
        val h = Harness(this)
        h.controller.playCollection(playlist)
        runCurrent()
        val first = h.audio.attempts.single().binding
        h.controller.setRepeat("one")
        h.audio.actual = h.audio.actual.copy(elapsed = 30.0, isPlaying = false)
        advanceTimeBy(251)
        assertTrue(h.state.desiredPlaying)
        assertEquals(1, h.audio.attempts.size)
        h.audio.end(first)
        runCurrent()
        assertEquals("a", h.state.current?.id)
        assertEquals(2, h.audio.attempts.size)
        assertEquals(0.0, h.state.elapsed, 0.0)
        h.controller.next()
        runCurrent()
        assertEquals("b", h.state.current?.id)
        h.controller.next()
        runCurrent()
        h.controller.setRepeat("all")
        h.audio.end(h.audio.attempts.last().binding)
        runCurrent()
        assertEquals("a", h.state.current?.id)
    }

    @Test fun pauseAtQueuedRepeatEofLeavesTheNextPlayAtZero() = runTest {
        stopAtQueuedRepeatEof(LocalPlaybackController::pause)
    }

    @Test fun tailNextAtQueuedRepeatEofLeavesTheNextPlayAtZero() = runTest {
        stopAtQueuedRepeatEof(LocalPlaybackController::next)
    }

    private fun TestScope.stopAtQueuedRepeatEof(stop: (LocalPlaybackController) -> Unit) {
        val h = Harness(this)
        h.library.tracks = listOf(track("a"))
        h.audio.endsOnPlayAtDuration = true
        h.controller.setRepeat("one")
        h.controller.playCollection(playlist); runCurrent()
        val first = h.audio.starts.single()
        h.audio.end(first); runCurrent()
        val repeated = h.audio.starts.last()
        assertNotEquals(first.eventId, repeated.eventId)
        assertEquals(first.trackId, repeated.trackId)
        assertTrue(h.state.isPlaying)

        h.audio.end(repeated) // The native end is latched; its collector is still queued.
        stop(h.controller)
        h.controller.setRepeat("off")
        runCurrent()
        assertFalse(h.state.desiredPlaying)
        assertFalse(h.state.isPlaying)
        assertEquals(2, h.audio.attempts.size) // Neither stop should dispatch another repeat.

        h.controller.resume(); runCurrent()
        assertEquals(0.0, h.audio.attempts.last().elapsed, 0.0)
        assertTrue(h.state.desiredPlaying)
        assertTrue(h.state.isPlaying)
        assertEquals("", h.state.error)
    }

    @Test fun elapsedAtDurationWithoutNativeEofIsNotRewoundOnPause() = runTest {
        val h = Harness(this)
        h.controller.playCollection(playlist); runCurrent()
        h.audio.actual = h.audio.actual.copy(elapsed = 30.0)
        h.controller.pause()
        assertEquals(30.0, h.state.elapsed, 0.0)
        assertFalse(h.state.desiredPlaying)
    }

    @Test fun nativeErrorStopsWithoutSkippingOrExposingRawError() = runTest {
        val h = Harness(this)
        h.controller.setRepeat("one")
        h.controller.playCollection(playlist)
        runCurrent()
        val current = h.audio.attempts.single().binding
        // A genuine current error wins even if native facts also carry terminal EOF.
        h.audio.actual = h.audio.actual.copy(ended = true, error = "raw source details", isLoading = true, isBuffering = true)
        h.audio.observations.tryEmit(AudioObservation(current, h.audio.actual))
        runCurrent()
        assertEquals("output", h.state.error)
        assertFalse(h.state.isPlaying)
        assertFalse(h.state.isLoading)
        assertFalse(h.state.isBuffering)
        assertFalse(h.state.desiredPlaying)
        assertEquals("a", h.state.current?.id)
        assertEquals(1, h.audio.attempts.size)
    }

    @Test fun withdrawingPermissionWhileLookupSuspendsSuppressesItsResult() = runTest {
        val h = Harness(this)
        h.library.hold = Gate()
        h.controller.playCollection(playlist)
        runCurrent()
        h.allowed = false
        assertFalse(h.library.authorization!!())
        h.library.hold!!.release()
        runCurrent()
        assertFalse(h.state.desiredPlaying)
        assertFalse(h.state.isPlaying)
        assertTrue(h.audio.attempts.isEmpty())
        assertFalse(h.controller.playCollection(playlist))
    }

    @Test fun retireFencesOutgoingModeAndNeverTouchesIncomingExecutorOperation() = runTest {
        val h = Harness(this)
        val gate = Gate().also { h.audio.hold = it }
        h.controller.playCollection(playlist)
        runCurrent()
        val outgoing = h.audio.attempts.single()
        h.allowed = false
        h.controller.retire()
        assertFalse(outgoing.authorized())
        assertEquals(PlaybackQueueState(), h.state)

        // A different account/pass through manual-offline may use the same player and track.
        h.audio.hold = null
        val incoming = LocalPlaybackController(h.audio, h.library, backgroundScope, { true })
        incoming.playCollection(playlist)
        runCurrent()
        val live = h.audio.attempts.last()
        val pauseCount = h.audio.authorizedWhenPaused.size
        assertNotEquals(outgoing.binding, live.binding)
        h.allowed = true // A later mode change cannot revive the retired controller.
        gate.release()
        h.audio.end(outgoing.binding)
        h.controller.stop()
        h.controller.resume()
        assertFalse(h.controller.playCollection(playlist))
        runCurrent()
        assertEquals(pauseCount, h.audio.authorizedWhenPaused.size)
        assertEquals(listOf(live.binding), h.audio.starts)
        assertTrue(incoming.state.value.isPlaying)
        assertEquals("a", incoming.state.value.current?.id)
        assertEquals(PlaybackQueueState(), h.state)
    }

    @Test fun consecutiveFadePromotionsDoNotRevokeTheOutgoingLoaderEarly() = runTest {
        val h = Harness(this)
        h.controller.playCollection(playlist); runCurrent()
        val a = h.audio.starts.single()
        h.audio.readyKey = h.audio.successor?.invoke()?.key
        h.audio.end(a); runCurrent()
        assertEquals("b", h.state.current?.id)
        val b = requireNotNull(h.audio.actual.binding)
        val bAuthority = requireNotNull(h.audio.promotedAuthority)
        h.audio.readyKey = h.audio.successor?.invoke()?.key
        h.audio.end(b); runCurrent()
        assertEquals("c", h.state.current?.id)
        assertEquals(2, h.audio.promotions)
        assertEquals(1, h.audio.attempts.size)
        assertTrue(h.audio.outgoingAuthorizedDuringPromotion)
        assertFalse(bAuthority())
        assertTrue(h.audio.promotedAuthority?.invoke() == true)
    }

    @Test fun localPreviewTracksLiveQueueAndNeverPromotesOnSeekOrManualSkip() = runTest {
        val h = Harness(this)
        h.controller.playCollection(playlist); runCurrent()
        val resolve = requireNotNull(h.audio.successor)
        h.audio.readyKey = resolve()!!.key
        h.controller.remove(h.audio.readyKey!!)
        assertEquals("c", resolve()?.id)
        h.controller.setRepeat("one")
        assertNull(resolve())
        h.controller.seek(24.0); runCurrent()
        assertNull(resolve())
        h.controller.next(); runCurrent()
        assertEquals("c", h.state.current?.id)
        assertEquals(0, h.audio.promotions)
        val last = requireNotNull(h.audio.successor)
        h.controller.pause()
        assertNull(last())
    }

    @Test fun oneEntryRepeatAllDoesNotPreviewTheSameOccurrence() = runTest {
        val h = Harness(this)
        h.library.tracks = listOf(track("a"))
        h.controller.playCollection(playlist); runCurrent()
        h.controller.setRepeat("all")
        assertNull(requireNotNull(h.audio.successor).invoke())
    }

    @Test fun naturalAdvanceSkipsMissingInOrderAndRepeatStopsAfterOneTraversal() = runTest {
        val h = Harness(this)
        h.controller.playCollection(playlist); runCurrent()
        h.library.missing += "b"
        h.audio.end(h.audio.starts.last()); runCurrent()
        assertEquals(listOf("a", "b", "c"), h.library.probes)
        assertEquals("c", h.state.current?.id)
        h.library.missing += listOf("a", "c")
        h.controller.setRepeat("all")
        h.audio.end(h.audio.starts.last()); runCurrent()
        assertEquals(listOf("a", "b", "c", "a", "b", "c"), h.library.probes)
        assertFalse(h.state.desiredPlaying)
    }

    @Test fun sampledNativeEofWrapsRepeatsOrStopsAtTheExactTailVisit() = runTest {
        for (repeat in listOf("off", "one", "all")) {
            val h = Harness(this)
            h.library.tracks = listOf(track("a", "first"), track("a", "second"))
            h.controller.setRepeat(repeat)
            h.controller.playCollection(playlist)
            val rows = h.state.queue
            h.controller.jump(rows.last().key); runCurrent()
            val outgoing = h.audio.starts.single()
            val visit = h.state.occurrence
            h.audio.latchEnd(outgoing)
            advanceTimeBy(251); runCurrent()
            if (repeat == "off") {
                assertFalse(h.state.desiredPlaying)
                assertFalse(h.state.isPlaying)
                assertEquals(visit, h.state.occurrence)
                assertEquals(rows.last(), h.state.current)
            } else {
                assertTrue(h.state.isPlaying)
                assertNotEquals(visit?.eventId, h.state.occurrence?.eventId)
                assertEquals(if (repeat == "all") rows.first() else rows.last(), h.state.current)
            }
            assertEquals(0.0, h.state.elapsed, 0.0)
            val after = h.state
            h.audio.end(outgoing); runCurrent()
            assertEquals(after, h.state)
            assertEquals(if (repeat == "off") 1 else 2, h.audio.starts.size)
            h.controller.retire()
        }
    }

    @Test fun observerSamplerAndExplicitConsumerNotifyTheSameBindingExactlyOnce() = runTest {
        for (first in listOf("observer", "sampler", "explicit")) {
            val ends = mutableListOf<Pair<String?, AudioFacts>>()
            val h = Harness(this) { q, f -> ends += q.occurrence?.eventId to f }
            h.controller.playCollection(playlist); runCurrent()
            val visit = h.state.occurrence?.eventId
            val binding = h.audio.starts.single()
            h.audio.latchEnd(binding, elapsed = 29.75)
            when (first) {
                "observer" -> h.audio.end(binding, elapsed = 29.75)
                "explicit" -> h.controller.consumeNativeEnd()
            }
            advanceTimeBy(501); runCurrent()
            h.controller.consumeNativeEnd()
            h.audio.end(binding, elapsed = 29.75); runCurrent()
            assertEquals(listOf(visit to h.audio.actual), ends)
            assertEquals(29.75, h.state.elapsed, 0.0)
            h.controller.retire()
        }
    }

    @Test fun pendingStartDefersObservedEofAndRetirementDiscardsIt() = runTest {
        for (retire in listOf(false, true)) {
            val ended = mutableListOf<AudioBinding?>()
            val h = Harness(this) { _, f -> ended += f.binding }
            val hold = Gate().also { h.audio.hold = it }
            h.controller.playCollection(playlist); runCurrent()
            val pending = h.audio.attempts.single().binding
            h.audio.end(pending); runCurrent()
            advanceTimeBy(251); runCurrent()
            assertTrue(ended.isEmpty())
            if (retire) h.controller.retire()
            h.audio.hold = null
            hold.release(); runCurrent()
            assertEquals(if (retire) emptyList() else listOf(pending), ended)
            h.audio.end(pending); runCurrent()
            assertEquals(if (retire) 0 else 1, ended.size)
            h.controller.retire()
        }
    }

    @Test fun sampledEofPromotesExactSuccessorOnceDespiteLateObserverDelivery() = runTest {
        val h = Harness(this)
        h.library.tracks = listOf(track("a", "first"), track("a", "second"))
        h.controller.playCollection(playlist); runCurrent()
        val outgoing = h.audio.starts.single()
        val successor = h.state.queue.last()
        h.audio.readyKey = successor.key
        h.audio.latchEnd(outgoing)
        advanceTimeBy(251); runCurrent()
        val promoted = h.state
        assertEquals(successor, promoted.current)
        assertEquals(4.9, promoted.elapsed, 0.0)
        assertTrue(promoted.isPlaying)
        assertTrue(h.audio.outgoingAuthorizedDuringPromotion)
        assertNotEquals(outgoing.eventId, promoted.occurrence?.eventId)
        h.audio.end(outgoing); runCurrent()
        assertEquals(promoted, h.state)
        assertEquals(1, h.audio.promotions)
        assertEquals(1, h.audio.attempts.size)
    }

    @Test fun missingSuccessorFollowsLiveRemovedAndReorderedDuplicateKeys() = runTest {
        for (repeat in listOf("off", "all")) {
            val h = Harness(this)
            h.library.tracks = listOf(track("a"), track("b"), track("c", "first"), track("c", "second"), track("c", "third"))
            h.controller.setRepeat(repeat)
            h.controller.playCollection(playlist); runCurrent()
            val rows = h.state.queue
            val hold = Gate().also { h.library.hold = it }
            val outgoing = h.audio.starts.single()
            h.audio.end(outgoing); runCurrent()
            assertTrue(hold.waiting)
            assertEquals(rows[1].key, h.state.current?.key)
            val unavailableVisit = h.state.occurrence?.eventId
            h.controller.remove(rows[2].key)
            h.controller.moveUpcoming(rows[4].key, null)
            val editedKeys = h.state.queue.map { it.key }
            assertEquals(listOf(rows[0].key, rows[1].key, rows[4].key, rows[3].key), editedKeys)
            h.library.hold = null
            h.library.missing += "b"
            hold.release(); runCurrent()
            assertEquals(editedKeys, h.state.queue.map { it.key })
            assertEquals(rows[4].key, h.state.current?.key)
            assertEquals("third", h.state.current?.entryId)
            assertEquals(2, h.state.position)
            assertNotEquals(unavailableVisit, h.state.occurrence?.eventId)
            assertEquals(h.state.occurrence?.eventId, h.audio.starts.last().eventId)
            assertTrue(h.state.isPlaying)
            h.audio.end(outgoing); runCurrent()
            assertEquals(rows[4].key, h.state.current?.key)
            assertEquals(2, h.audio.starts.size)
            h.controller.retire()
        }
    }

    @Test fun typedMediaFailureDoesNotSkipASuccessorWhoseBytesAreStillReportedPresent() = runTest {
        val h = Harness(this)
        h.controller.playCollection(playlist); runCurrent()
        h.audio.failPreparation = true
        h.audio.failureEvidence = "media"
        h.audio.end(h.audio.starts.single()); runCurrent()
        assertEquals(listOf("a", "b", "b"), h.library.probes)
        assertEquals("b", h.state.current?.id)
        assertEquals("media", h.state.error)
        assertEquals(0.0, h.state.elapsed, 0.0)
        assertFalse(h.state.desiredPlaying)
        assertFalse(h.state.isPlaying)
    }

    @Test fun loadFailureWithoutNativeEvidenceIsNotAMediaFailure() = runTest {
        val h = Harness(this)
        h.audio.failPreparation = true
        assertTrue(h.controller.playTrack(PlaybackTrackReference("a"))); runCurrent()
        assertEquals("a", h.state.current?.id)
        assertEquals("output", h.state.error)
    }

    @Test fun exhaustedFallbackRestoresSurvivingPlayNextPriorityAfterLiveEdits() = runTest {
        val h = Harness(this)
        h.library.tracks = listOf("a", "b", "c", "d", "e", "f", "g").map { track(it) }
        h.controller.playTrack(PlaybackTrackReference("a")); runCurrent()
        for (id in listOf("d", "e", "c", "b")) assertTrue(h.controller.queueTrack(PlaybackTrackReference(id), next = id != "d"))
        val complete = h.state.occurrence
        val removed = h.state.queue.single { it.id == "e" }.key
        val hold = Gate().also { h.library.hold = it }
        h.audio.end(h.audio.starts.single()); runCurrent()
        assertTrue(hold.waiting)
        assertEquals("b", h.state.current?.id)
        assertTrue(h.controller.queueTrack(PlaybackTrackReference("f"), next = true))
        h.controller.remove(removed)
        assertTrue(h.controller.queueTrack(PlaybackTrackReference("g")))
        h.controller.setShuffle(true)
        val edited = h.state.queue
        assertEquals(listOf("a", "b", "f", "c"), edited.take(4).map { it.id })
        h.library.missing += edited.drop(1).map { it.id }
        h.library.hold = null
        hold.release(); runCurrent()
        assertEquals(edited, h.state.queue)
        assertEquals(complete, h.state.occurrence)
        assertEquals(0, h.state.position)
        assertEquals(0.0, h.state.elapsed, 0.0)
        assertFalse(h.state.desiredPlaying)
        assertTrue(h.state.shuffle)
        val priority = edited.subList(1, 4).map { it.key }
        assertEquals(priority, h.state.highKeys)
        h.controller.setShuffle(false)
        h.controller.setShuffle(true)
        assertEquals(priority, h.state.queue.drop(1).take(3).map { it.key })
        assertFalse(removed in h.state.highKeys)
    }

    @Test fun supersededMediaRecheckCanNeitherSkipNorFailTheNewOperation() = runTest {
        for (missing in listOf(false, true)) {
            val h = Harness(this)
            h.controller.playCollection(playlist); runCurrent()
            val hold = Gate().also { h.library.hold = it }
            h.library.holdAtProbe = 3 // Only B's check after native MEDIA, not the initial admission.
            h.audio.failPreparation = true
            h.audio.end(h.audio.starts.single()); runCurrent()
            assertEquals(listOf("a", "b", "b"), h.library.probes)
            assertTrue(hold.waiting)
            val staleAuthority = requireNotNull(h.library.authorization)
            val b = requireNotNull(h.audio.actual.binding)
            h.audio.failPreparation = false
            h.controller.next(); runCurrent()
            assertFalse(staleAuthority())
            val c = h.state
            val cBinding = h.audio.starts.last()
            assertEquals("c", c.current?.id)
            assertEquals(c.occurrence?.eventId, cBinding.eventId)
            assertTrue(c.isPlaying)
            if (missing) h.library.missing += "b"
            hold.release()
            h.audio.end(b); runCurrent()
            assertEquals(c, h.state)
            assertEquals(cBinding, h.audio.actual.binding)
            assertEquals(listOf("a", "b", "b", "c"), h.library.probes)
            h.controller.retire()
        }
    }

    @Test fun repeatOneExhaustionKeepsTheEditedQueueAndCompletedVisitAtZero() = runTest {
        val h = Harness(this)
        h.controller.setRepeat("one")
        h.controller.playCollection(playlist); runCurrent()
        val complete = h.state.occurrence
        val hold = Gate().also { h.library.hold = it }
        h.audio.end(h.audio.starts.single()); runCurrent()
        assertTrue(hold.waiting)
        assertNotEquals(complete?.eventId, h.state.occurrence?.eventId)
        h.controller.clearUpcoming()
        h.library.missing += "a"
        h.library.hold = null
        hold.release(); runCurrent()
        assertEquals(listOf("a", "a"), h.library.probes)
        assertEquals(listOf("a"), h.state.queue.map { it.id })
        assertEquals(complete, h.state.occurrence)
        assertEquals(0, h.state.position)
        assertEquals(0.0, h.state.elapsed, 0.0)
        assertFalse(h.state.desiredPlaying)
    }

    @Test fun repeatAllExhaustionCannotRestoreARemovedOriginAfterWrapping() = runTest {
        val h = Harness(this)
        h.controller.setRepeat("all")
        h.controller.playCollection(playlist)
        val origin = h.state.queue.last()
        h.controller.jump(origin.key); runCurrent()
        val hold = Gate().also { h.library.hold = it }
        h.audio.end(h.audio.starts.single()); runCurrent()
        assertTrue(hold.waiting)
        assertEquals(0, h.state.position)
        h.controller.remove(origin.key)
        h.library.missing += listOf("a", "b")
        h.library.hold = null
        hold.release(); runCurrent()
        assertEquals(listOf("c", "a", "b"), h.library.probes)
        assertEquals(listOf("a", "b"), h.state.queue.map { it.id })
        assertEquals("b", h.state.current?.id)
        assertEquals(0.0, h.state.elapsed, 0.0)
        assertFalse(h.state.desiredPlaying)
    }

    @Test fun pauseNextAndRetirementFenceAnUnavailableLookupAlreadyInFlight() = runTest {
        for (action in listOf("pause", "next", "retire")) {
            val h = Harness(this)
            h.controller.playCollection(playlist); runCurrent()
            val hold = Gate().also { h.library.hold = it }
            val from = h.audio.starts.single()
            h.audio.end(from); runCurrent()
            assertTrue(hold.waiting)
            h.library.missing += "b"
            h.library.hold = null
            when (action) {
                "pause" -> h.controller.pause()
                "next" -> h.controller.next()
                "retire" -> h.controller.retire()
            }
            runCurrent()
            val settled = h.state
            assertEquals(when (action) { "pause" -> "b"; "next" -> "c"; else -> null }, settled.current?.id)
            assertEquals(action == "next", settled.isPlaying)
            hold.release()
            h.audio.end(from); runCurrent()
            assertEquals(settled, h.state)
            assertEquals(if (action == "next") listOf("a", "c") else listOf("a"), h.audio.starts.map { it.trackId })
            h.controller.retire()
        }
    }

    private class Harness(scope: TestScope, onNaturalEnd: ((PlaybackQueueState, AudioFacts) -> Unit)? = null) {
        var allowed = true
        val audio = FakeAudio()
        val library = FakeLibrary()
        val controller = LocalPlaybackController(audio, library, scope.backgroundScope, { allowed }, Random(19), onNaturalEnd)
        val state get() = controller.state.value
    }

    /** Model an IO/native completion that cannot be prevented by coroutine cancellation alone. */
    private class Gate {
        private var continuation: Continuation<Unit>? = null
        val waiting get() = continuation != null
        suspend fun await() = suspendCoroutine { continuation = it }
        fun release() { continuation!!.resume(Unit); continuation = null }
    }

    private class FakeLibrary : LocalPlaybackLibrary {
        var tracks = listOf(track("a"), track("b"), track("c"))
        val missing = mutableSetOf<String>()
        val probes = mutableListOf<String>()
        var hold: Gate? = null
        var holdAtProbe: Int? = null
        var authorization: (() -> Boolean)? = null

        override fun resolve(track: PlaybackTrackReference?, context: PlaybackContext?): LocalPlaybackRows? {
            val eligible = tracks.filter { it.id !in missing }
            if (track == null) return LocalPlaybackRows(eligible)
            val selected = eligible.indexOfFirst {
                it.id == track.id && (track.entryId == null || it.entryId == track.entryId) &&
                    (track.occurrenceId == null || it.occurrenceId == track.occurrenceId)
            }
            if (selected < 0) return null
            return if (context == null) LocalPlaybackRows(listOf(eligible[selected])) else LocalPlaybackRows(eligible, selected)
        }

        override suspend fun hasAudio(track: PlaybackTrack, isAuthorized: () -> Boolean): Boolean {
            assertTrue(isAuthorized())
            probes += track.id
            authorization = isAuthorized
            if (holdAtProbe == null || holdAtProbe == probes.size) hold?.await()
            return track.id !in missing
        }
    }

    private class FakeAudio : AudioExecutor {
        data class Attempt(val binding: AudioBinding, val elapsed: Double, val play: Boolean, val authorized: () -> Boolean)
        override val observations = MutableSharedFlow<AudioObservation>(extraBufferCapacity = 16)
        val attempts = mutableListOf<Attempt>()
        val starts = mutableListOf<AudioBinding>()
        val authorizedWhenPaused = mutableListOf<Boolean>()
        var actual = AudioFacts()
        var nativeDuration = 30.0
        var endsOnPlayAtDuration = false
        var successor: (() -> PlaybackTrack?)? = null
        var readyKey: Long? = null
        var promotions = 0
        var outgoingAuthorizedDuringPromotion = false
        var promotedAuthority: (() -> Boolean)? = null
        override fun armCrossfade(binding: AudioBinding, successor: () -> PlaybackTrack?) { this.successor = successor }
        override fun promoteCrossfade(from: AudioBinding, next: AudioBinding, track: PlaybackTrack, authorized: () -> Boolean): Boolean {
            promotions++
            if (readyKey != track.key || actual.binding != from || !actual.ended || !authorized()) return false
            val outgoingAuthority = promotedAuthority ?: attempts.last { it.binding == from }.authorized
            outgoingAuthorizedDuringPromotion = outgoingAuthority()
            promotedAuthority = authorized
            actual = AudioFacts(next, 4.9, 30.0, isPlaying = true)
            return true
        }
        var hold: Gate? = null
        var failPreparation = false
        var failureEvidence = ""
        var rejectPreparation = false

        override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double): AudioResult =
            error("Local preparation must also check authorization")

        override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double, desiredPlaying: Boolean,
            isAuthorized: () -> Boolean): AudioResult {
            assertTrue(isAuthorized())
            attempts += Attempt(binding, elapsed, desiredPlaying, isAuthorized)
            actual = AudioFacts(binding, elapsed, nativeDuration, isLoading = true, isBuffering = true)
            hold?.await()
            if (!isAuthorized() || rejectPreparation) return AudioResult.REJECTED
            if (failPreparation) {
                actual = actual.copy(error = failureEvidence)
                return AudioResult.MEDIA
            }
            if (desiredPlaying && endsOnPlayAtDuration && elapsed >= nativeDuration) {
                end(binding, elapsed)
                return AudioResult.OK
            }
            if (desiredPlaying) starts += binding
            actual = AudioFacts(binding, elapsed, nativeDuration, isPlaying = desiredPlaying)
            return AudioResult.OK
        }

        override fun facts() = actual
        override fun pause() {
            authorizedWhenPaused += attempts.lastOrNull()?.authorized?.invoke() == true
            actual = actual.copy(isPlaying = false, isLoading = false, isBuffering = false)
        }

        fun latchEnd(binding: AudioBinding, elapsed: Double = 30.0): AudioFacts {
            val facts = AudioFacts(binding, elapsed = elapsed, duration = nativeDuration, ended = true)
            if (actual.binding == binding) actual = facts
            return facts
        }

        fun end(binding: AudioBinding, elapsed: Double = 30.0) {
            check(observations.tryEmit(AudioObservation(binding, latchEnd(binding, elapsed))))
        }
    }

    private companion object {
        val playlist = PlaybackContext("playlist", "p", "Playlist")
        fun track(id: String, entry: String? = null) = PlaybackTrack(id, id, emptyList(), "Album", "album", 30.0,
            0, 0, "", entryId = entry, occurrenceId = entry?.let { "row-$it" })
    }
}
