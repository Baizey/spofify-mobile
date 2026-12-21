package dev.spofify.mobile.feature.personal

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import coil3.ImageLoader
import dev.spofify.mobile.core.library.AlbumArtist
import dev.spofify.mobile.core.library.Artist
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.designsystem.TrackRowCue
import dev.spofify.mobile.feature.library.MusicDestination
import dev.spofify.mobile.playback.*
import dev.spofify.mobile.runBeforeContent
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Actual History chrome, toolbar, sheets and rows, with synthetic results and no network. */
@OptIn(ExperimentalTestApi::class)
class HistoryTopLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val destinations = mutableListOf<MusicDestination>()
    private val source = SongActionSource()
    private val current = HistoryPeriod(2026, 1)
    private val manualArtistId = "manual-artist-" + "a".repeat(32)

    @Test fun shortLandscapeKeepsRankedResultsAndBothControlGroupsReachable() {
        showTop(short = false, landscape = true)
        val row = compose.onNodeWithText("Synthetic track 1").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val rank = compose.onNodeWithContentDescription("Rank by: Tracks").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val month = compose.onNodeWithText("Month").assertIsSelected().assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(row.height >= 48f && row.bottom <= rank.top)
        assertEquals(rank.center.y, month.center.y, 1f)
        compose.onNodeWithContentDescription("Previous month").performClick()
        compose.onNodeWithText("December 2025").assertIsDisplayed()
    }

    @Test fun compactTabsPeriodJumpAndRankSheetUseTheDisplayedChoice() {
        showTop(short = false)
        compose.onNodeWithText("Month").assertIsSelected()
        compose.onNodeWithContentDescription("Next month").assertIsNotEnabled()
        assertPeriodAlignment("January 2026", "month")
        compose.onNodeWithText("Synthetic track 1").assertIsDisplayed()
        compose.onNodeWithText("Unavailable").assertDoesNotExist()
        compose.onNodeWithText("Not downloaded").assertDoesNotExist()
        compose.onNodeWithText("475 plays").assertIsDisplayed()
        val first = compose.onNode(hasContentDescription("Rank 1") and hasText("Synthetic track 1") and hasText("31 plays"))
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val second = compose.onNode(hasContentDescription("Rank 2") and hasText("Synthetic track 2"))
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val filters = compose.onNodeWithContentDescription("Rank by: Tracks").fetchSemanticsNode().boundsInRoot
        val tabs = selectorBounds()
        assertTrue(second.bottom <= first.top + 1f)
        assertTrue(first.bottom <= filters.top && filters.bottom <= tabs.first().top)
        assertTrue(filters.top - first.bottom < 20 * compose.activity.resources.displayMetrics.density)
        saveScreenshot("history-top-full.png")

        val prev = compose.onNodeWithContentDescription("Previous month")
        prev.performClick()
        compose.onNodeWithText("December 2025").assertIsDisplayed()
        prev.performClick()
        compose.onNodeWithText("November 2025").assertIsDisplayed().performClick()
        compose.onNodeWithText("Choose month").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextReplacement("2024")
        compose.onNodeWithText("Mar").performClick()
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithText("March 2024").assertIsDisplayed()
        compose.onNodeWithText("Year").performClick()
        assertPeriodAlignment("2024", "year")
        assertEquals(tabs, selectorBounds())
        compose.onNodeWithText("Month").performClick()
        compose.onNodeWithText("December 2024").assertIsDisplayed()

        openRank("Tracks")
        compose.onNode(hasText("Tracks") and isSelected()).assertIsDisplayed()
        saveSheet("history-rank-sheet.png")
        compose.onNodeWithText("Artists").assertIsDisplayed().performClick()
        compose.onNodeWithText("Synthetic artist 1").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf(MusicDestination.Detail(MusicKind.ARTIST, "artists-1")), destinations)
        }
        saveScreenshot("history-top-past-artists.png")
        compose.onNodeWithText("Top").performClick()
        compose.onNodeWithContentDescription("Previous month").assertDoesNotExist()
        compose.onNodeWithContentDescription("Previous year").assertDoesNotExist()
        compose.onNodeWithText("All time").assertIsDisplayed()
        assertEquals(filters, compose.onNodeWithContentDescription("Rank by: Artists").assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        assertEquals(tabs, selectorBounds())
        saveScreenshot("history-top-all.png")
        compose.onNodeWithText("Recent").performClick()
        compose.onNodeWithContentDescription("Rank by: Artists").assertDoesNotExist()
        assertEquals(tabs, selectorBounds())
        compose.onNodeWithText("Month").performClick()
        compose.onNodeWithText("December 2024").assertIsDisplayed()
        compose.onNodeWithContentDescription("Rank by: Artists").assertIsDisplayed()
    }

    @Test fun calendarDisablesFutureMonthsAndClampsOnReturnToTheCurrentYear() {
        showTop(short = false)
        compose.onNodeWithContentDescription("Choose month: January 2026").performClick()
        compose.onNodeWithText("Jan").assertIsSelected()
        compose.onNodeWithText("Feb").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Next year").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Previous year").performClick()
        compose.onNodeWithText("Dec").assertIsEnabled().performClick()
        compose.onNodeWithContentDescription("Next year").performClick()
        compose.onNodeWithText("Dec").assertIsNotEnabled()
        compose.onNodeWithText("Jan").assertIsSelected()
        compose.onNode(hasSetTextAction()).performTextReplacement("2027")
        compose.onNodeWithText("Done").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("January 2026").assertIsDisplayed()
    }

    @Test fun totalIsNotRecomputedFromVisibleRanksAndTheLastRankRemainsReachable() {
        val rows = List(100) { index -> HistoryTopRow("id-$index", "Fact $index", 1, null, metadataMissing = true) }
        showTop(short = false, rows = rows, totalPlays = 721)
        compose.onNodeWithText("721 plays").assertIsDisplayed()
        val first = compose.onNodeWithContentDescription("Rank 1").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(99)
        val last = compose.onNodeWithContentDescription("Rank 100").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(first.center.x, last.center.x, 1f)
        assertTrue(last.top < compose.onNodeWithContentDescription("Rank 99").fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithText("Month").performClick()
        compose.onNodeWithContentDescription("Rank 1").assertIsDisplayed()
        compose.onNodeWithText("Fact 0").assertIsDisplayed()
    }

    @Test fun shortTopWithLargeTextKeepsPeriodAndRankSheetReachable() {
        showTop(short = true)
        assertPeriodAlignment("January 2026", "month")
        compose.onNodeWithContentDescription("Rank by: Tracks").assertIsDisplayed()
        assertNotEllipsized("Recent")
        assertNotEllipsized("Synthetic track 1")
        saveScreenshot("history-top-short-large-text.png", compose.onNodeWithTag("history-viewport"))
        openRank("Tracks")
        compose.onNode(hasText("Tracks") and isSelected()).assertIsDisplayed()
        saveSheet("history-rank-sheet-large-text.png")
        compose.onNodeWithText("Genres").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("Rank 1").assertIsDisplayed()
        val fact = compose.onNodeWithText("Synthetic genre 1", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val count = compose.onNodeWithText("12,345 plays", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertNotEllipsized("Synthetic genre 1")
        assertNotEllipsized("12,345 plays")
        assertEquals(fact.left, count.left, 1f)
        assertTrue(fact.bottom <= count.top + 1f)
        saveScreenshot("history-top-large-text-facts.png", compose.onNodeWithTag("history-viewport"))
    }

    @Test fun cachedScopeChangesResetScrollButSameBucketRefreshKeepsPosition() {
        val refresh = mutableIntStateOf(0)
        val zone = mutableStateOf("UTC")
        showTop(short = false, refresh = refresh, zone = zone)
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToIndex(14)
        compose.onNodeWithText("Synthetic track 1").assertDoesNotExist()
        compose.runOnIdle { refresh.intValue++ }
        compose.onNodeWithText("Synthetic track 1").assertDoesNotExist()
        compose.onNodeWithContentDescription("Previous month").performClick()
        compose.onNodeWithText("Synthetic track 1").assertIsDisplayed()
        list.performScrollToIndex(14)
        openRank("Tracks")
        compose.onNodeWithText("Artists").performClick()
        compose.onNodeWithText("Synthetic artist 1").assertIsDisplayed()
        list.performScrollToIndex(14)
        compose.onNodeWithText("Top").performClick()
        compose.onNodeWithText("Synthetic artist 1").assertIsDisplayed()
        list.performScrollToIndex(14)
        compose.runOnIdle { zone.value = "+05:30" }
        compose.onNodeWithText("Synthetic artist 1").assertIsDisplayed()
    }

    @Test fun earlyMonthLabelsUseProlepticGregorianDates() {
        assertEquals("January 1500", HistoryPeriod(1500, 1).label(Locale.US))
    }

    @Test fun allRankPeriodsFollowPlaybackEvenWhenTrackMetadataIsMissing() {
        val first = MusicItem(MusicKind.TRACK, "space", "I Need My Space", listOf(Artist("tremolo", "Tremolo")),
            "lulu", "Where Is My Lulu", "", 0, 3, true, 1, 1)
        val second = first.copy(id = "extinction", name = "Bullish on Extinction", artists = emptyList(),
            albumId = "astra-blue", albumName = "Astra Blue", trackNumber = 4,
            albumArtist = AlbumArtist("astra-blue-artist", "Astra Blue"))
        val rows = listOf(HistoryTopRow(first.id, first.name, 9, first, false),
            HistoryTopRow(second.id, second.name, 7, second, false),
            HistoryTopRow("missing", "Unavailable track", 1, null, true))
        val cue = mutableStateOf<CurrentTrackCue?>(CurrentTrackCue(second.id, TrackRowCue.PLAYING))
        val playing = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Playing")
        val paused = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Current track")
        showTop(short = false, cue = cue, rows = rows)
        for (tab in listOf("Month", "Year", "Top")) {
            compose.onNodeWithText(tab).performClick()
            compose.onNode(hasText(second.name) and hasText("Astra Blue") and playing and hasContentDescription("Rank 2")).assertIsDisplayed()
        }
        saveScreenshot("history-top-playing.png")
        compose.runOnIdle { cue.value = CurrentTrackCue("missing", TrackRowCue.CURRENT) }
        compose.onAllNodes(playing).assertCountEquals(0)
        compose.onNode(hasText("Unavailable track") and paused and hasContentDescription("Rank 3")).assertIsDisplayed()
        compose.runOnIdle { cue.value = null }
        compose.onNodeWithText("Unavailable track").assertIsDisplayed()
        compose.onAllNodes(paused or playing).assertCountEquals(0)
    }

    @Test fun rankedSongsOpenKnownAlbumsAndAddOnlyToASeparateManualPlaylistAcrossPeriods() {
        val refresh = mutableIntStateOf(0)
        showTop(short = false, refresh = refresh)
        val more = compose.onNodeWithContentDescription("More actions for Synthetic track 1")
        for (tab in listOf("Month", "Year", "Top")) {
            compose.onNodeWithText(tab).performClick()
            more.performClick()
            compose.onNodeWithText("Play now").assertIsNotEnabled()
            compose.onNodeWithText("Play next").assertIsNotEnabled()
            compose.onNodeWithText("Add to queue").assertIsNotEnabled()
            compose.onNodeWithText("Remove this entry").assertDoesNotExist()
            compose.onNodeWithText("Add to playlist").assertIsEnabled()
            compose.onNodeWithText("Synthetic album").performScrollTo().performClick()
        }
        compose.runOnIdle {
            assertEquals(List(3) { MusicDestination.Detail(MusicKind.ALBUM, "record") }, destinations)
        }
        more.performClick()
        saveSheet("history-song-sheet.png")
        compose.onNodeWithText("Add to playlist").performClick()
        compose.runOnIdle { refresh.intValue++ }
        compose.onNodeWithText(source.list.name).performClick()
        compose.runOnIdle {
            assertEquals(PersonalIntent("addEntry", playlistId = source.list.id, trackId = "tracks-1"), source.commands.single())
        }
    }

    @Test fun topTracksMoreOffersExactArtistDestinationsEvenWithoutPlayback() {
        showTop(short = true)
        val more = compose.onNodeWithContentDescription("More actions for Synthetic track 1").assertIsDisplayed()
        fun openCredits() {
            more.performTouchInput { click() }
            compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText("Play now")))
                .performScrollToNode(hasText("Synthetic album"))
        }
        openCredits()
        compose.onNodeWithText("Go to").assertIsDisplayed()
        val artists = compose.onAllNodes(hasText("Shared artist") and hasClickAction()).assertCountEquals(2)
        val manual = artists[0].assertIsDisplayed()
        val provider = artists[1].assertIsDisplayed()
        compose.onNode(hasText("Unidentified guest") and hasClickAction()).assertDoesNotExist()
        val manualBounds = manual.fetchSemanticsNode().boundsInRoot
        val providerBounds = provider.fetchSemanticsNode().boundsInRoot
        assertEquals(manualBounds.left, providerBounds.left, 1f)
        assertEquals(manualBounds.right, providerBounds.right, 1f)
        assertTrue(manualBounds.height >= 48 * compose.activity.resources.displayMetrics.density - 1f)
        saveSheet("track-credit-sheet-large-text.png")
        manual.performTouchInput { click() }
        openCredits()
        provider.performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(listOf(MusicDestination.Detail(MusicKind.ARTIST, manualArtistId),
                MusicDestination.Detail(MusicKind.ARTIST, "provider-artist")), destinations)
        }
    }

    @Test fun offlineTopTracksRotateDisplayedRanksAndKeepQueueActionsOnOneTrack() {
        val available = setOf("tracks-1", "tracks-3", "tracks-4")
        val fixture = compose.runBeforeContent { OfflineHistoryPlayback(available) }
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
            compose.onNodeWithContentDescription("More actions for Synthetic track 2").performClick()
            for (action in listOf("Play now", "Add to queue", "Play next", "Add to playlist")) {
                compose.onNodeWithText(action).assertIsNotEnabled()
            }
            compose.onNodeWithContentDescription("Dismiss sheet").performClick()
            choose("More actions for Synthetic track 1", "Add to queue")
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

    private fun selectorBounds() = HistoryTab.entries.map { tab ->
        compose.onNodeWithText(tab.label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
    }

    private fun assertPeriodAlignment(label: String, unit: String) {
        val previous = compose.onNodeWithContentDescription("Previous $unit").assertIsDisplayed()
        val next = compose.onNodeWithContentDescription("Next $unit").assertIsDisplayed()
        val left = previous.fetchSemanticsNode().boundsInRoot
        val right = next.fetchSemanticsNode().boundsInRoot
        val target = 48 * compose.activity.resources.displayMetrics.density
        assertTrue(listOf(left, right).all { it.width >= target - 1f && it.height >= target - 1f })
        val title = compose.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(left.right <= title.left + 1f && title.right <= right.left + 1f)
        assertEquals((left.center.x + right.center.x) / 2, title.center.x, 1f)
        assertEquals(left.center.y, title.center.y, 1f)
        assertEquals(right.center.y, title.center.y, 1f)
    }

    private fun openRank(kind: String) {
        compose.onNodeWithContentDescription("Rank by: $kind").performClick()
        compose.onNodeWithText("Rank by").assertIsDisplayed()
    }

    private fun choose(description: String, choice: String) {
        compose.onNodeWithContentDescription(description).performClick()
        compose.onNodeWithText(choice).assertIsDisplayed().performClick()
    }

    private fun showTop(short: Boolean, playback: AppPlayback? = null, access: HistoryTrackAccess = HistoryTrackAccess(),
        refresh: IntState? = null, zone: State<String>? = null, cue: State<CurrentTrackCue?>? = null,
        rows: List<HistoryTopRow>? = null, totalPlays: Long? = null, landscape: Boolean = false) {
        val loader = ImageLoader.Builder(compose.activity).build()
        compose.setContent {
            SpofifyTheme {
                val density = LocalDensity.current
                val configuration = Configuration(LocalConfiguration.current).apply { setLocale(Locale.US) }
                CompositionLocalProvider(LocalCurrentTrackCue provides cue?.value, LocalConfiguration provides configuration,
                    LocalDensity provides Density(if (landscape) 1f else density.density, if (short) 1.65f else 1f)) {
                    Surface(Modifier.fillMaxSize()) {
                        Box {
                            val viewport = when {
                                landscape -> Modifier.width(640.dp).height(162.dp)
                                short -> Modifier.width(320.dp).height(430.dp)
                                else -> Modifier.fillMaxSize()
                            }
                            Surface(viewport.testTag("history-viewport")) {
                                var selection by remember { mutableStateOf(TopSelection(tab = HistoryTab.MONTH)) }
                                if (selection.tab == HistoryTab.RECENT) {
                                    HistoryTabs(selection.tab, { selection = selection.changeTab(it, current) }, rememberLazyListState()) { }
                                } else {
                                    val period = selection.period(current).takeIf { selection.tab.calendarUnit != null }
                                    val timeZone = zone?.value ?: "UTC"
                                    val version = refresh?.intValue ?: 0
                                    val result = remember(period, selection.kind, timeZone, version) {
                                        result(period, selection.kind, rows).let {
                                            it.copy(key = it.key.copy(timeZone = timeZone), asOf = it.asOf.plusSeconds(version.toLong()),
                                                totalPlays = totalPlays ?: it.totalPlays)
                                        }
                                    }
                                    CalendarTopContent(CalendarHistoryView(selection, current, period, result, TopStatus.READY, timeZone = timeZone),
                                        loader, source, choose = { selection = it }, navigate = { destinations += it }, playback = playback, access = access)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun result(period: HistoryPeriod?, kind: HistoryTopKind, suppliedRows: List<HistoryTopRow>?): HistoryTopResult {
        val instant = Instant.parse("2026-01-19T13:00:00Z")
        val rows = suppliedRows ?: List(25) { index ->
            val id = "${kind.wire}-${index + 1}"
            val name = "Synthetic ${kind.wire.dropLast(1)} ${index + 1}"
            val item = kind.musicKind?.let {
                val available = kind != HistoryTopKind.TRACKS || index != 2
                val owned = index == 0 && kind == HistoryTopKind.TRACKS
                val credits = if (owned) listOf(
                    Artist("", "Shared artist"), Artist("provider-artist", "Shared artist"), Artist("", "Unidentified guest"),
                ) else emptyList()
                MusicItem(it, id, name, credits, if (owned) "record" else "", if (owned) "Synthetic album" else "", "", 40_000, 1,
                    hasAudio = available, availableTracks = if (available) 1 else 0, totalTracks = 1,
                    albumArtist = if (owned) AlbumArtist(manualArtistId, "Shared artist") else null)
            }
            val plays = if (kind == HistoryTopKind.GENRES && index == 0) 12_345L else (31 - index).toLong()
            HistoryTopRow(id, name, plays, item, metadataMissing = false)
        }
        return HistoryTopResult(HistoryTopKey(period, kind, "UTC"), period?.firstDay?.atStartOfDay(ZoneOffset.UTC)?.toInstant(),
            period?.endDay?.atStartOfDay(ZoneOffset.UTC)?.toInstant(), instant, rows.sumOf { it.plays }, rows)
    }

    private fun assertNotEllipsized(text: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertTrue("$text should be readable at large font", (0 until layout.lineCount).none(layout::isLineEllipsized))
    }

    private fun saveScreenshot(name: String, node: SemanticsNodeInteraction = compose.onRoot()) =
        saveBitmap(name, node.captureToImage().asAndroidBitmap())

    private fun saveSheet(name: String) {
        compose.waitForIdle()
        saveBitmap(name, captureSettledWindow())
    }

    private fun saveBitmap(name: String, image: Bitmap) {
        File(compose.activity.cacheDir, name).outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}

/** Sheets and dropdowns use separate Android windows; Compose idleness alone doesn't settle them. */
internal fun captureSettledWindow(): Bitmap {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.waitForIdleSync()
    val automation = instrumentation.uiAutomation
    automation.waitForIdle(750, 5_000)
    return checkNotNull(automation.takeScreenshot())
}
