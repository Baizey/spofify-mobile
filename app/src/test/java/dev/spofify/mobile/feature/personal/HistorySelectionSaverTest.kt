package dev.spofify.mobile.feature.personal

import dev.spofify.mobile.core.personal.HistoryPeriod
import dev.spofify.mobile.core.personal.HistoryTopKind
import dev.spofify.mobile.core.personal.HistoryUnit
import dev.spofify.mobile.playback.HistoryTab
import dev.spofify.mobile.playback.TopSelection
import org.junit.Assert.*
import org.junit.Test

class HistorySelectionSaverTest {
    @Test fun oldAndMalformedStateUseTheDefaultInsteadOfThrowing() {
        val invalid = listOf(
            listOf("MONTH", "TRACKS", 2024, 3), // former four-field Calendar saver
            true, // former Recent/Top toggle, should it reach the same slot
            listOf("UNKNOWN", "MONTH", "TRACKS", 2024, 3),
            listOf("RECENT", "MONTH", "TRACKS", 2024, 3), // Recent is not a ranking period
            listOf("MONTH", "YEAR", "TRACKS", 2024, 0),
            listOf("TOP", "MONTH", "TRACKS", 0, 3),
            listOf("TOP", "MONTH", "TRACKS", 2024, 13),
            listOf("TOP", "MONTH", "TRACKS", "2024", 3),
        )
        for (value in invalid) assertNull(historySelectionSaver.restore(value))
    }

    @Test fun restoresRankAndPinnedMonthWhileTopIsSelected() {
        val restored = historySelectionSaver.restore(listOf("TOP", "MONTH", "ARTISTS", 2024, 3))
        assertEquals(TopSelection(HistoryTab.TOP, HistoryUnit.MONTH, HistoryPeriod(2024, 3), HistoryTopKind.ARTISTS), restored?.value)
    }
}
