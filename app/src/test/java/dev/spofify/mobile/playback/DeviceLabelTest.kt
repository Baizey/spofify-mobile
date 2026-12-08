package dev.spofify.mobile.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceLabelTest {
    @Test fun prefersUserVisibleNameAndUsesDistinctModelsWhenUnavailable() {
        assertEquals("Study phone", defaultOutputName(" Study phone ", "Pixel 9"))
        assertEquals("Pixel 9", defaultOutputName(null, "Pixel 9"))
        assertEquals("Galaxy S25", defaultOutputName("", "Galaxy S25"))
    }

    @Test fun invalidSettingsAndModelsFallBackToSafeLabels() {
        assertEquals("Pixel 9", defaultOutputName("bad\nname", "Pixel 9"))
        assertEquals("Pixel 9", defaultOutputName("2ed5c486-5777-4521-a2a5-a9bc40f94563", "Pixel 9"))
        assertEquals("Android", defaultOutputName("\uFEFF", "unknown"))
        assertEquals("Android", defaultOutputName(null, "😀".repeat(65)))
    }
}
