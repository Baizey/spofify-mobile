package dev.spofify.mobile.playback

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class PlayerSeekTest {
    @Test fun drawingKeepsShortProductsAndConstantLevelsUnchanged() {
        assertEquals(emptyList<Int>(), displayWaveformBins(emptyList()))
        val short = listOf(0, 128, 255, 64)
        assertSame(short, displayWaveformBins(short))
        assertSame(short, displayWaveformBins(short, maximum = short.size))
        for (level in listOf(0, 32, 160, 255)) {
            assertEquals(List(56) { level }, displayWaveformBins(List(2048) { level }))
        }
    }

    @Test fun equalTransientsDoNotFlattenQuietAndLoudSlices() {
        val quiet = List(15) { 32 } + 255
        val loud = List(15) { 160 } + 255
        assertEquals(listOf(72, 177), displayWaveformBins(quiet + loud, maximum = 2))
    }

    @Test fun unevenSlicesUseFloorBoundariesAndRoundHalfUpOnlyAfterWeighting() {
        // Slices [0, 8], [0, 9], [0, 0, 9] give 4.5, 5.0625 and 3.75.
        assertEquals(listOf(5, 5, 4), displayWaveformBins(listOf(0, 8, 0, 9, 0, 0, 9), maximum = 3))
    }

    @Test fun capturedGoToneRetainsItsEnergyContourAtPlayerResolution() {
        val body = requireNotNull(javaClass.getResourceAsStream("/tone.json")).bufferedReader().use { it.readText() }
        val bins = Json.parseToJsonElement(body).jsonObject.getValue("bins").jsonArray.map { it.jsonPrimitive.int }
        assertEquals(listOf(
            15, 38, 54, 61, 61, 56, 55, 64, 86, 115, 149, 183, 210, 225,
            225, 211, 184, 150, 116, 88, 71, 71, 87, 115, 149, 183, 210, 225,
            225, 211, 184, 150, 116, 88, 71, 71, 87, 115, 149, 183, 210, 225,
            225, 211, 184, 142, 99, 67, 48, 41, 42, 45, 46, 41, 29, 11,
        ), displayWaveformBins(bins))
    }

    @Test fun fullLengthProductIncludesBothEndsAndSplitsAtTheMidpoint() {
        val bins = MutableList(2048) { 0 }
        bins[0] = 32
        bins[1023] = 100
        bins[1024] = 255
        bins[2047] = 200
        val expected = MutableList(56) { 0 }
        expected[0] = 5
        expected[27] = 15
        expected[28] = 38
        expected[55] = 30
        assertEquals(expected, displayWaveformBins(bins))
    }
}
