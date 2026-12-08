package dev.spofify.mobile.playback

import dev.spofify.mobile.core.playback.PlaybackDeviceKind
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
            assertEquals(SpofifyGlyph.Devices.vector.defaultWidth, glyph.vector.defaultWidth)
            assertEquals(SpofifyGlyph.Devices.vector.defaultHeight, glyph.vector.defaultHeight)
        }
    }
}
