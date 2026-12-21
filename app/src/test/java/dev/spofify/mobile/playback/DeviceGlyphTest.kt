package dev.spofify.mobile.playback

import androidx.compose.ui.unit.dp
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.designsystem.SpofifyGlyph
import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceGlyphTest {
    @Test fun pickerUsesSingleOutputGlyphsAtTheExistingSize() {
        val expected = mapOf(
            PlaybackDeviceKind.DESKTOP to SpofifyGlyph.DesktopOutput,
            PlaybackDeviceKind.MOBILE to SpofifyGlyph.MobileOutput,
            PlaybackDeviceKind.NEUTRAL to SpofifyGlyph.NeutralOutput,
        )
        expected.forEach { (kind, glyph) ->
            assertEquals(glyph, outputGlyph(kind))
            assertEquals(24.dp, glyph.vector.defaultWidth)
            assertEquals(24.dp, glyph.vector.defaultHeight)
        }
    }

    @Test fun triggerProjectsOnlyTheReachableSelectedKindAndIgnoresElapsedTicks() {
        val pc = PlaybackDevice("pc", "Phone", available = true, canPlay = true, kind = PlaybackDeviceKind.DESKTOP)
        val phone = PlaybackDevice("phone", "Desktop", available = true, canPlay = true, kind = PlaybackDeviceKind.MOBILE)
        val unknown = PlaybackDevice("unknown", "Computer", available = true, canPlay = true)
        val queue = PlaybackQueueState(occurrence = PlaybackOccurrence(1, "track", "visit", 0.0, true))
        val status = PlaybackStatus(1, 1, 1, "visit", true, 0.0, 60.0, true, false, false, "")
        val snapshot = PlaybackSnapshot("room", 1, 1, queue, status, listOf(phone, unknown, pc), "pc", "socket", null, 0)
        val ready = PlaybackView(connection = PlaybackConnectionState.READY, snapshot = snapshot, playback = status)
        fun output(view: PlaybackView) = PlayerPresentation(view).outputState()
        fun glyph(view: PlaybackView) = outputGlyph(output(view).kind)

        assertEquals(SpofifyGlyph.DesktopOutput, glyph(ready))
        assertEquals("Phone", PlayerPresentation(ready).outputCaption()) // The remote computer's actual name.
        assertEquals("This phone", PlayerPresentation(ready.copy(localOutput = true)).outputCaption())
        assertEquals("Offline", PlayerPresentation(ready.copy(offline = true, offlineConfirmed = true, localOutput = true)).outputCaption())
        assertEquals("Devices", PlayerPresentation(ready.copy(snapshot = snapshot.copy(selectedDeviceId = "detached"))).outputCaption())
        assertEquals(output(ready), output(ready.copy(playback = status.copy(elapsed = 9.0))))
        assertEquals(SpofifyGlyph.MobileOutput, glyph(ready.copy(snapshot = snapshot.copy(selectedDeviceId = "phone"))))
        assertEquals(SpofifyGlyph.NeutralOutput, glyph(ready.copy(snapshot = snapshot.copy(selectedDeviceId = "unknown"))))
        assertEquals(SpofifyGlyph.NeutralOutput, glyph(ready.copy(snapshot = snapshot.copy(selectedDeviceId = "detached"))))
        for (ineligible in listOf(pc.copy(available = false), pc.copy(canPlay = false))) {
            val inactive = ready.copy(snapshot = snapshot.copy(devices = listOf(ineligible, phone)))
            assertEquals(SpofifyGlyph.NeutralOutput, glyph(inactive))
            assertEquals(PlayerOutputState(true, false, false, null, PlaybackDeviceKind.NEUTRAL), output(inactive))
        }
        assertEquals(SpofifyGlyph.NeutralOutput, glyph(ready.copy(offline = true)))
    }
}
