package dev.spofify.mobile.playback

import dev.spofify.mobile.core.content.LyricLine
import dev.spofify.mobile.core.content.LyricsState
import dev.spofify.mobile.core.content.TrackLyrics
import dev.spofify.mobile.core.content.TrackContentFailure
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.*
import org.junit.Test

class PlayerLayoutTest {
    @Test fun tallLayoutCapsArtworkAndAssignsOnlyTheResidualGapToLyrics() {
        val metrics = PlayerMetrics(427.dp, 952.dp)
        val layout = budget(metrics = metrics, width = 387f, height = 878f, header = 64f, controls = 297f)
        assertEquals(385f, layout.artwork, .01f)
        assertEquals(120f, layout.gap, .01f)
        assertEquals(878f, layout.contentHeight, .01f)
        assertFalse(layout.wholePlayerScrolls)
    }

    @Test fun shorterLayoutShrinksArtworkBeforeMovingTheMeasuredTransportOffscreen() {
        val layout = budget(height = 680f)
        assertEquals(300f, layout.artwork, .01f)
        assertEquals(84f, layout.gap, .01f)
        assertEquals(680f, layout.contentHeight, .01f)
        assertFalse(layout.wholePlayerScrolls)
    }

    @Test fun veryShortLayoutScrollsAsAWholeWithoutCollapsingArtworkOrTheLyricViewport() {
        val layout = budget(height = 500f)
        assertEquals(164f, layout.artwork, .01f)
        assertEquals(84f, layout.gap, .01f)
        assertEquals(544f, layout.contentHeight, .01f)
        assertTrue(layout.wholePlayerScrolls)
    }

    @Test fun measuredAlbumHeaderAndWrappedIdentityAreIncludedRatherThanOverlappingControls() {
        val normal = budget(height = 760f)
        val largerHeader = budget(height = 760f, header = 120f)
        assertEquals(320.72f, normal.artwork, .01f)
        assertEquals(308f, largerHeader.artwork, .01f)
        assertEquals(84f, largerHeader.gap, .01f)
        val largerControls = budget(height = 760f, controls = 360f)
        assertEquals(260f, largerControls.artwork, .01f)
        assertEquals(760f, largerControls.contentHeight, .01f)
        assertFalse(largerControls.wholePlayerScrolls)
    }

    @Test fun largeTextUsesThe164CapAndKeepsTheSuppliedMeasuredLineAndPadding() {
        val layout = budget(height = 760f, largeText = true, controls = 320f,
            lineHeight = 80.52f)
        assertEquals(164f, layout.artwork, .01f)
        assertEquals(220f, layout.gap, .01f)
        assertFalse(layout.wholePlayerScrolls)
        val short = budget(height = 500f, largeText = true, controls = 360f,
            lineHeight = 80.52f)
        assertTrue(short.wholePlayerScrolls)
        assertEquals(80.52f + 24f, short.gap, .01f)
    }

    @Test fun compactWindowsUseTheSmallerCoverAndKeepTransportAndLyricsReadable() {
        val phone = PlayerMetrics(360.dp, 740.dp)
        assertEquals(16.dp, phone.gutter)
        assertEquals(24.sp, phone.titleSize)
        assertEquals(68.dp, phone.transportHeight)
        val layout = budget(metrics = phone, width = 328f, height = 677f, header = 51f, controls = 260f)
        assertEquals(273.8f, layout.artwork, .01f)
        assertEquals(87.2f, layout.gap, .01f)
        assertFalse(layout.wholePlayerScrolls)
        val landscape = budget(metrics = PlayerMetrics(740.dp, 360.dp), width = 520f, height = 300f)
        assertEquals(164f, landscape.artwork, .01f)
        assertEquals(67f, landscape.gap, .01f)
        assertTrue(landscape.wholePlayerScrolls)
    }

    @Test fun narrowScreensNeverProduceArtworkWiderThanTheAvailableContent() {
        val exact = budget(width = 120f, height = 500f)
        assertEquals(120f, exact.artwork, .01f)
        assertEquals(84f, exact.gap, .01f)
        assertEquals(500f, exact.contentHeight, .01f)
        assertFalse(exact.wholePlayerScrolls)
        val overflow = budget(width = 120f, height = 499f)
        assertEquals(exact.artwork, overflow.artwork, .01f)
        assertEquals(exact.contentHeight, overflow.contentHeight, .01f)
        assertTrue(overflow.wholePlayerScrolls)
    }

    @Test fun accessibleOverflowDescriptionReflectsActualScrollRangeIncludingBothEnds() {
        assertEquals(LyricOverflow(false, false), lyricOverflow(0, 0))
        assertEquals(LyricOverflow(false, true), lyricOverflow(0, 400))
        assertEquals(LyricOverflow(true, true), lyricOverflow(200, 400))
        assertEquals(LyricOverflow(true, false), lyricOverflow(400, 400))
        assertEquals(LyricOverflow(false, true), lyricOverflow(-10, 400))
        assertEquals(LyricOverflow(true, false), lyricOverflow(900, 400))
    }

    @Test fun progressTicksAndSeekingWithinTheSameTimedLineDoNotResetItsViewport() {
        val content = timedContent()
        val initial = lyricViewportKey(content, 1_000, 60_000)
        assertNotNull(initial)
        assertEquals(initial, lyricViewportKey(content, 7_000, 60_000))
        assertEquals(initial, lyricViewportKey(content, 2_000, 60_000))
    }

    @Test fun repeatedWordsAtANewTimedIndexStillResetTheViewport() {
        val content = timedContent()
        val first = lyricViewportKey(content, 1_000, 60_000)!!
        val second = lyricViewportKey(content, 11_000, 60_000)!!
        assertEquals(first.text, second.text)
        assertNotEquals(first, second)
        assertNotEquals(first.index, second.index)
    }

    @Test fun occurrenceTrackOrContentVersionChangesResetTheViewport() {
        val content = timedContent()
        val initial = lyricViewportKey(content, 1_000, 60_000)
        assertNotEquals(initial, lyricViewportKey(content.copy(binding = "new occurrence"), 1_000, 60_000))
        assertNotEquals(initial, lyricViewportKey(content.copy(trackId = "other track"), 1_000, 60_000))
        assertNotEquals(initial, lyricViewportKey(content.copy(lyrics = content.lyrics!!.copy(recordingVersion = "new recording")), 1_000, 60_000))
        assertNotEquals(initial, lyricViewportKey(content.copy(lyrics = content.lyrics.copy(sourceGeneration = "new source")), 1_000, 60_000))
    }

    @Test fun silentClearingLinesAndUnconfirmedDurationDoNotInventInlineLyrics() {
        val content = timedContent()
        assertNull(lyricViewportKey(content, 1_000, 0))
        assertNull(lyricViewportKey(content, 21_000, 60_000))
        assertNull(lyricViewportKey(content.copy(lyrics = content.lyrics!!.copy(state = LyricsState.PLAIN)), 1_000, 60_000))
        assertNull(lyricViewportKey(TrackContentState(), 1_000, 60_000))
    }

    @Test fun longMultilingualTextIsPreservedInFullRatherThanShortenedForTheViewport() {
        val text = "窓辺の青い紙 — A line across the quiet room — نترك مساحة صغيرة للضوء\n".repeat(100)
        val content = timedContent().let { it.copy(lyrics = it.lyrics!!.copy(lines = listOf(LyricLine(0, text)))) }
        assertEquals(text, lyricViewportKey(content, 1_000, 60_000)?.text)
    }

    @Test fun inlineLyricsKeepTheirOwnReadableScaleAndNormalWeight() {
        assertEquals(14.sp, playerSupportingTextStyle.fontSize)
        assertEquals(20.3.sp, playerSupportingTextStyle.lineHeight)
        assertEquals(FontWeight.Normal, playerSupportingTextStyle.fontWeight)
        val layout = budget(height = 500f, largeText = true, controls = 360f,
            lineHeight = playerSupportingTextStyle.lineHeight.value * 2f)
        assertEquals(84f, layout.gap, .01f)
        assertTrue(layout.wholePlayerScrolls)
    }

    @Test fun veryLargeScaledLyricsKeepOneFullLineAndPaddingWithoutAHintRow() {
        val scaledLineHeight = playerSupportingTextStyle.lineHeight.value * 6f
        val layout = budget(height = 500f, largeText = true, controls = 360f,
            lineHeight = scaledLineHeight)
        assertEquals(scaledLineHeight + 24f, layout.gap, .01f)
        assertTrue(layout.wholePlayerScrolls)
    }

    @Test fun sheetEntryOffersRealPlainTextWithoutRequiringATimedCurrentLine() {
        val content = timedContent().let { it.copy(lyrics = it.lyrics!!.copy(
            state = LyricsState.PLAIN, plainText = "Full plain lyrics", lines = emptyList())) }
        assertNull(lyricViewportKey(content, 1_000, 60_000))
        assertEquals(LyricEntry.AVAILABLE, lyricEntry(content))
    }

    @Test fun timedClearingLinesAndUnconfirmedDurationRetainTheFullSheetEntry() {
        val content = timedContent()
        assertNull(lyricViewportKey(content, 21_000, 60_000))
        assertNull(lyricViewportKey(content, 1_000, 0))
        assertEquals(LyricEntry.AVAILABLE, lyricEntry(content))
    }

    @Test fun lyricResponsesWithoutTextShowTheUnavailableState() {
        for (state in LyricsState.entries - setOf(LyricsState.PLAIN, LyricsState.TIMED)) {
            val content = TrackContentState(lyrics = TrackLyrics("track", state, "recording", "source"))
            assertEquals(state.name, LyricEntry.UNAVAILABLE, lyricEntry(content))
        }
    }

    @Test fun lyricReadFailuresNeverOfferTheSheet() {
        for (failure in TrackContentFailure.entries) {
            assertEquals(LyricEntry.UNAVAILABLE, lyricEntry(TrackContentState(lyricsFailure = failure)))
            assertEquals(LyricEntry.UNAVAILABLE, lyricEntry(timedContent().copy(lyricsFailure = failure)))
        }
    }

    @Test fun completedOfflineReadWithNoFileIsUnavailableNotStillLoading() {
        val pending = TrackContentState(trackId = "offline", lyricsRead = 1, loadingLyrics = true)
        assertEquals(LyricEntry.HIDDEN, lyricEntry(pending))
        assertEquals(LyricEntry.UNAVAILABLE, lyricEntry(pending.copy(loadingLyrics = false)))
    }

    @Test fun initialLoadingAndUnrelatedWaveformFailuresDoNotShowALyricsPlaceholder() {
        assertEquals(LyricEntry.HIDDEN, lyricEntry(TrackContentState()))
        assertEquals(LyricEntry.HIDDEN, lyricEntry(TrackContentState(loadingLyrics = true)))
        assertEquals(LyricEntry.HIDDEN, lyricEntry(TrackContentState(loadingWaveform = true,
            waveformFailure = TrackContentFailure.UNAVAILABLE)))
    }

    private fun budget(width: Float = 360f, height: Float, header: Float = 48f, controls: Float = 240f,
        largeText: Boolean = false, lineHeight: Float = playerSupportingTextStyle.lineHeight.value,
        metrics: PlayerMetrics = PlayerMetrics(400.dp, 844.dp)) =
        playerLayoutBudget(metrics, width, height, header, controls, largeText, lineHeight)

    private fun timedContent() = TrackContentState(trackId = "track", binding = "occurrence:output", lyrics = TrackLyrics(
        "track", LyricsState.TIMED, "recording", "source", lines = listOf(
            LyricLine(0, "Repeated chorus"), LyricLine(10_000, "Repeated chorus"), LyricLine(20_000, ""))))
}
