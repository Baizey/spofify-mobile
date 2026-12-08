package dev.spofify.mobile.playback

import androidx.media3.common.Player
import dev.spofify.mobile.core.playback.AudioBinding
import dev.spofify.mobile.core.playback.AudioResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NativePreparationTest {
    private val binding = AudioBinding("instruction", 1, "event", "track")

    @Test fun authorizedLocalLoadAcquiresServiceBeforeScreenOffWhileStillBuffering() = runTest {
        val load = preparation(0, play = true)
        var activityVisible = true
        var mediaForeground = false
        var promotions = 0
        val start = async {
            load.awaitWithAdmission({ load.result.await() }) {
                ++promotions
                // A background app that has no existing eligible service cannot first promote
                // after the Activity goes away. This is a platform seam, not a device power test.
                if (!activityVisible && !mediaForeground) AudioResult.BLOCKED else {
                    mediaForeground = true
                    AudioResult.OK
                }
            }
        }
        runCurrent() // ExoPlayer is still BUFFERING; no playWhenReady/isPlaying claim.
        assertFalse(start.isCompleted)
        activityVisible = false // Home or locking the display; not onTaskRemoved/Work Offline.
        load.result.complete(AudioResult.OK) // Media3 eventually reaches READY while backgrounded.
        assertEquals(AudioResult.OK, start.await())
        assertTrue(mediaForeground)
        assertEquals(1, promotions)
    }

    @Test fun rejectedOrRefusedAdmissionDoesNotWaitForReadiness() = runTest {
        for (result in listOf(AudioResult.BLOCKED, AudioResult.REJECTED)) {
            val load = preparation(0, play = true)
            assertEquals(result, load.awaitWithAdmission({ error("Retired preparation consumed readiness") }) { result })
        }
    }

    @Test fun pausedPreparationNeverRequestsForegroundEvenAfterBecomingReady() = runTest {
        val paused = preparation(0)
        assertEquals(AudioResult.OK, paused.awaitWithAdmission({ AudioResult.OK }) { error("Paused preparation started a service") })
    }

    @Test fun bufferingRemainsPendingAndReadyCompletesNormally() {
        val preparation = preparation(0)
        assertNull(preparation.outcome(Player.STATE_BUFFERING, false, 120_000))
        assertEquals(AudioResult.OK, preparation.outcome(Player.STATE_READY, false, 120_000))
    }

    @Test fun stoppedPreparationAtKnownEofCompletesWithoutAReadyTransitionOrTraversalEvent() {
        val preparation = preparation(120_000)
        assertEquals(AudioResult.OK, preparation.outcome(Player.STATE_ENDED, false, 120_000))
        assertFalse(preparation.reportsNativeEnd(Player.STATE_ENDED, false, 120_000))
        assertFalse(preparation.result.isCompleted)
        preparation.result.complete(AudioResult.OK)
        assertFalse(preparation.reportsNativeEnd(Player.STATE_ENDED, false, 120_000))
    }

    @Test fun millisecondConversionRoundingDoesNotLeaveEofPreparationHanging() {
        assertEquals(AudioResult.OK, preparation(119_999).outcome(Player.STATE_ENDED, false, 120_000))
    }

    @Test fun errorAndUnexpectedOrUnknownTerminationAreNotAcceptedAsKnownEof() {
        assertEquals(AudioResult.MEDIA, preparation(120_000).outcome(Player.STATE_ENDED, true, 120_000))
        assertEquals(AudioResult.MEDIA, preparation(0).outcome(Player.STATE_ENDED, false, 120_000))
        assertEquals(AudioResult.MEDIA, preparation(120_000).outcome(Player.STATE_ENDED, false, -1))
        assertEquals(AudioResult.MEDIA, preparation(120_000).outcome(Player.STATE_ENDED, false, 0))
    }

    @Test fun staleGenerationBindingAndMediaCannotCompleteTheCurrentPreparation() {
        val preparation = preparation(120_000)
        assertTrue(preparation.matches(3, binding, "track"))
        assertFalse(preparation.matches(4, binding, "track"))
        assertFalse(preparation.matches(3, binding.copy(instructionId = "replacement"), "track"))
        assertFalse(preparation.matches(3, binding, "other"))
    }

    @Test fun onlyAnErrorFreeNativeEndForThePlayOperationCanReportTraversal() {
        val preparation = preparation(120_000, play = true)
        assertTrue(preparation.reportsNativeEnd(Player.STATE_ENDED, false, 120_000))
        assertFalse(preparation.reportsNativeEnd(Player.STATE_READY, false, 120_000))
        assertFalse(preparation.reportsNativeEnd(Player.STATE_ENDED, true, 120_000))
        assertFalse(preparation(0, play = true).reportsNativeEnd(Player.STATE_ENDED, false, 120_000))
    }

    private fun preparation(positionMs: Long, play: Boolean = false) = NativePreparation(3, binding, "track", positionMs, play)
}
