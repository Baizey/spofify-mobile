package dev.spofify.mobile.feature.personal

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.feature.library.MusicDestination
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.CalendarHistoryView
import dev.spofify.mobile.playback.TopSelection
import dev.spofify.mobile.playback.TopStatus
import java.io.File
import java.time.Instant
import java.util.Locale
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Actual History chrome and Top content, with synthetic results and no network or installed account. */
@OptIn(ExperimentalTestApi::class)
class HistoryTopLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val destinations = mutableListOf<MusicDestination>()
    private val current = HistoryPeriod(2026, 1)
    private val zone = "America/Argentina/Buenos_Aires"

    @Test fun fullTopStartsAlignedAndStepsAcrossMonthsYearsAndKinds() {
        showTop(short = false)
        compose.onNodeWithText("Top").assertIsSelected()
        compose.onNodeWithContentDescription("Next month").assertIsNotEnabled()
        assertPeriodAlignment("January 2026", "month")
        compose.onNodeWithText("Synthetic track 1").assertIsDisplayed()
        compose.onNodeWithText("Unavailable").assertDoesNotExist()
        compose.onNodeWithText("Not downloaded").assertDoesNotExist()
        saveScreenshot("history-top-full.png")

        val prev = compose.onNodeWithContentDescription("Previous month")
        prev.performClick()
        compose.onNodeWithText("December 2025").assertIsDisplayed()
        prev.performClick()
        compose.onNodeWithText("November 2025").assertIsDisplayed()
        choose("Calendar unit: Month", "Year")
        assertPeriodAlignment("2025", "year")
        compose.onNodeWithContentDescription("Previous year").performClick()
        compose.onNodeWithText("2024").assertIsDisplayed()
        choose("Calendar unit: Year", "Month")
        compose.onNodeWithText("December 2024").assertIsDisplayed()
        choose("Rank by: Tracks", "Artists")
        compose.onNodeWithText("Synthetic artist 1").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf(MusicDestination.Detail(MusicKind.ARTIST, "artists-1")), destinations)
        }
        saveScreenshot("history-top-past-artists.png")
    }

    @Test fun shortTopWithLargeTextKeepsControlsReachableAndCanFindATimeZone() {
        showTop(short = true)
        assertPeriodAlignment("January 2026", "month")
        compose.onNodeWithContentDescription("Calendar unit: Month").assertIsDisplayed()
        compose.onNodeWithContentDescription("Rank by: Tracks").assertIsDisplayed()
        val zoneControl = compose.onNodeWithText("Time zone · $zone")
        zoneControl.assertIsDisplayed()
        saveScreenshot("history-top-short-large-text.png")

        zoneControl.performClick()
        compose.onNodeWithText(zone).assertIsSelected()
        compose.onNode(hasSetTextAction()).performTextInput("new york")
        compose.onNodeWithText("America/New_York").assertIsDisplayed().performClick()
        compose.onNodeWithText("Time zone · America/New_York").assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(2)
        compose.onNodeWithText("Synthetic track 1").assertIsDisplayed()
    }

    @Test fun offlineTopTracksRotateDisplayedRanksAndKeepQueueActionsOnOneTrack() {
        val available = setOf("tracks-1", "tracks-3", "tracks-4")
        val fixture = compose.runOnIdle { OfflineHistoryPlayback(available) }
        try {
            showTop(short = false, fixture.playback, HistoryTrackAccess(workOffline = true, verifiedDownloads = available))
            val expected = listOf("tracks-3", "tracks-4", "tracks-1")
            compose.onNodeWithText("Synthetic track 3").performClick()
            compose.runOnIdle { assertEquals(expected, fixture.order()) }
            compose.onNode(hasText("Synthetic track 2") and hasText("Not downloaded")).assertIsDisplayed().performClick()
            compose.runOnIdle {
                assertEquals(expected, fixture.order())
                assertEquals(listOf(MusicDestination.Detail(MusicKind.TRACK, "tracks-2")), destinations)
            }
            choose("More actions for Synthetic track 1", "Queue")
            compose.runOnIdle { assertEquals(expected + "tracks-1", fixture.order()) }
            choose("More actions for Synthetic track 1", "Play next")
            compose.runOnIdle { assertEquals(listOf("tracks-3", "tracks-1", "tracks-4", "tracks-1", "tracks-1"), fixture.order()) }
            choose("More actions for Synthetic track 3", "Play now")
            compose.runOnIdle { assertEquals(expected, fixture.order()) }
            saveScreenshot("history-top-ordered-play.png")
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    private fun assertPeriodAlignment(label: String, unit: String) {
        val previous = compose.onNodeWithContentDescription("Previous $unit").assertIsDisplayed()
        val next = compose.onNodeWithContentDescription("Next $unit").assertIsDisplayed()
        val left = previous.fetchSemanticsNode().boundsInRoot
        val right = next.fetchSemanticsNode().boundsInRoot
        val target = 48 * compose.activity.resources.displayMetrics.density
        assertTrue(listOf(left, right).all { it.width >= target - 1f && it.height >= target - 1f })
        val title = compose.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(left.right <= title.left && title.right <= right.left)
        assertEquals((left.center.x + right.center.x) / 2, title.center.x, 1f)
        assertEquals(left.center.y, title.center.y, 1f)
        assertEquals(right.center.y, title.center.y, 1f)
    }

    private fun choose(description: String, choice: String) {
        compose.onNodeWithContentDescription(description).performClick()
        compose.onNodeWithText(choice).assertIsDisplayed().performClick()
    }

    private fun showTop(short: Boolean, playback: AppPlayback? = null, access: HistoryTrackAccess = HistoryTrackAccess()) {
        val loader = ImageLoader.Builder(compose.activity).build()
        compose.setContent {
            SpofifyTheme {
                val density = LocalDensity.current
                val configuration = Configuration(LocalConfiguration.current).apply { setLocale(Locale.US) }
                CompositionLocalProvider(LocalConfiguration provides configuration,
                    LocalDensity provides Density(density.density, if (short) 1.65f else 1f)) {
                    Surface(if (short) Modifier.width(320.dp).height(430.dp) else Modifier.fillMaxSize()) {
                        var selection by remember { mutableStateOf(TopSelection()) }
                        var currentZone by remember { mutableStateOf(zone) }
                        var openZone by remember { mutableStateOf(false) }
                        val period = selection.period(current)
                        val result = remember(period, selection.kind, currentZone) { result(period, selection.kind, currentZone) }
                        HistoryTabs(top = true, onSelectTop = {}) {
                            CalendarTopContent(CalendarHistoryView(selection, HistoryPreferences(currentZone, 1), current,
                                period, result, TopStatus.READY, canChangeZone = true), loader,
                                choose = { selection = it }, openZone = { openZone = true }, navigate = { destinations += it },
                                playback = playback, access = access)
                        }
                        if (openZone) HistoryZonePicker(currentZone, onDismiss = { openZone = false }) {
                            currentZone = it
                            openZone = false
                        }
                    }
                }
            }
        }
    }

    private fun result(period: HistoryPeriod, kind: HistoryTopKind, timeZone: String): HistoryTopResult {
        val instant = Instant.parse("2026-01-19T13:00:00Z")
        val rows = List(25) { index ->
            val id = "${kind.wire}-${index + 1}"
            val name = "Synthetic ${kind.wire.dropLast(1)} ${index + 1}"
            val item = kind.musicKind?.let {
                MusicItem(it, id, name, emptyList(), "", "", "", 40_000, 1,
                    hasAudio = kind != HistoryTopKind.TRACKS || index != 2, availableTracks = 1, totalTracks = 1)
            }
            HistoryTopRow(id, name, (31 - index).toLong(), item, metadataMissing = false)
        }
        return HistoryTopResult(HistoryTopKey(period, kind, timeZone), instant, instant.plusSeconds(86400), instant,
            rows.sumOf { it.plays }, rows)
    }

    private fun saveScreenshot(name: String) {
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, name).outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}
