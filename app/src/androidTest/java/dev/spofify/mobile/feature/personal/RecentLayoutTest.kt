package dev.spofify.mobile.feature.personal

import android.graphics.Bitmap
import android.text.format.DateFormat
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import coil3.ImageLoader
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.CalendarHistoryView
import dev.spofify.mobile.playback.TopSelection
import dev.spofify.mobile.playback.RecentHistoryView
import dev.spofify.mobile.runBeforeContent
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class RecentLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val source = SongActionSource()

    @Test fun shortRecentKeepsNewestPlayAtTheBottom() {
        showRecent(2)
        assertNewestAtBottom()
        compose.onNodeWithText("Today").assertIsDisplayed()
        val time = DateTimeFormatter.ofPattern(if (DateFormat.is24HourFormat(compose.activity)) "HH:mm" else "h:mm a",
            compose.activity.resources.configuration.locales[0])
        compose.onNode(hasText("Track 1") and hasText(time.format(today.atTime(12, 0)))).assertIsDisplayed()
        saveScreenshot("recent-short.png")
    }

    @Test fun restingAboveThePlayerLeavesNoSliverOfAnOlderDay() {
        showRecent(24, dockViewport = true)
        val list = compose.onNode(hasScrollToIndexAction()).fetchSemanticsNode().boundsInRoot
        val yesterday = compose.onNodeWithText("Yesterday").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(list.top, yesterday.top, 1f)
        row(8).assertIsDisplayed()
        row(9).assertIsNotDisplayed()
    }

    @Test fun hundredRowsScrollUpToOldestAndReselectReturnsToNewest() {
        showRecent(100)
        assertNewestAtBottom()
        val selector = compose.onNodeWithText("Recent")
        val edge = top(selector)
        val list = compose.onNode(hasScrollToIndexAction())
        saveScreenshot("recent-100-bottom.png")
        list.performScrollToIndex(99)
        row(100).assertIsDisplayed()
        assertTrue(top(row(100)) < top(row(99)))
        row(1).assertDoesNotExist()
        assertTrue(top(selector) < edge)
        saveScreenshot("recent-100-top.png")
        val anchor = top(row(100))
        compose.onNodeWithText("Top").performTouchInput { click() }
        compose.onNodeWithText("Top").assertIsSelected()
        selector.performTouchInput { click() }
        assertEquals(anchor, top(row(100)), 1f)
        selector.performClick()
        assertEquals(edge, top(selector), 1f)
        assertNewestAtBottom()
    }

    @Test fun newPlaysFollowTheRestingEdgeButDoNotPullReadersOffAnOlderTrack() {
        val history = showRecent(60, perDay = 60)
        fun prepend(number: Int) {
            compose.runOnIdle {
                val rows = requireNotNull(history.value.items)
                val source = rows.first()
                val played = today.atTime(12, number).atZone(ZoneId.systemDefault()).toInstant()
                val entry = source.copy(id = "event-new-$number", playedAt = played.toString(),
                    track = source.track.copy(id = "new-$number", name = "New $number"))
                history.value = history.value.copy(items = listOf(entry) + rows)
            }
        }
        assertNewestAtBottom()
        prepend(1)
        val newest = compose.onNodeWithText("New 1", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(top(newest) > top(row(1)))
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(30)
        val anchor = top(row(30))
        prepend(2)
        assertEquals(anchor, top(row(30)), 1f)
        compose.onNodeWithText("New 2").assertDoesNotExist()
        compose.onNodeWithText("Today").assertIsDisplayed()
        compose.onNodeWithText("Recent").performClick()
        compose.onNodeWithText("New 2").assertIsDisplayed()
    }

    @Test fun playlistDraftFollowsARecordingAcrossNewPlaysAndRechecksAudioBeforeAdding() {
        val history = showRecent(3)
        val rows = requireNotNull(history.value.items)
        val selected = rows[1]
        compose.onNodeWithContentDescription("More actions for Track 2").performClick()
        compose.onNodeWithText("Add to playlist").performClick()
        compose.onNodeWithText("New playlist").performClick()
        val field = compose.onNodeWithContentDescription("Playlist name")
        field.performTextInput("Slow morning")
        compose.runOnIdle { history.value = history.value.copy(items = rows.filterNot { it == selected }) }
        field.assertTextContains("Slow morning")
        compose.onNodeWithText("Create").assertIsNotEnabled()
        compose.runOnIdle {
            history.value = history.value.copy(items = listOf(selected.copy(id = "replayed"), rows[0], rows[2]))
        }
        field.assertTextContains("Slow morning")
        compose.onNodeWithText("Create").performClick()
        val list = compose.onNodeWithText(source.list.name)
        compose.runOnIdle {
            history.value = history.value.copy(items = listOf(rows[0], selected.copy(track = selected.track.copy(hasAudio = false))))
        }
        list.assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals("Slow morning", source.commands.single().name)
            history.value = history.value.copy(items = rows.reversed())
        }
        list.assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf(PersonalIntent("createPlaylist", name = "Slow morning", description = ""),
                PersonalIntent("addEntry", playlistId = source.list.id, trackId = selected.track.id)), source.commands)
        }
    }

    @Test fun menuPlayUsesTheRefreshedOrderAndNeverSubstitutesAnotherRow() {
        val available = setOf("track-1", "track-2", "track-3")
        val fixture = compose.runBeforeContent { OfflineHistoryPlayback(available) }
        try {
            val history = showRecent(3, fixture.playback, HistoryTrackAccess(true, available))
            val rows = requireNotNull(history.value.items)
            compose.onNodeWithContentDescription("More actions for Track 2").performClick()
            compose.runOnIdle { history.value = history.value.copy(items = rows.filterNot { it == rows[1] }) }
            compose.onNodeWithText("Play now").assertIsNotEnabled()
            compose.onNodeWithText("Add to queue").assertIsNotEnabled()
            compose.onNodeWithText("Play next").assertIsNotEnabled()
            compose.runOnIdle { history.value = history.value.copy(items = rows.reversed()) }
            compose.onNodeWithText("Play now").assertIsEnabled().performClick()
            compose.runOnIdle { fixture.assertQueue(listOf("track-1", "track-2", "track-3"), 1) }
        } finally { compose.runOnIdle { fixture.close() } }
    }

    @Test fun headingsSeparateLocalDaysAboveTheirRows() {
        showRecent(4, perDay = 2)
        val yesterday = compose.onNodeWithText("Yesterday").assertIsDisplayed()
        val today = compose.onNodeWithText("Today").assertIsDisplayed()
        assertTrue(top(yesterday) < top(row(4)))
        assertTrue(top(row(3)) < top(today) && top(today) < top(row(2)))
        assertNewestAtBottom()
    }

    @Test fun offlineTapAndMenuPlayReplaceWithTheSameHistoryOrderWhileQueueAddsOneRow() {
        val available = setOf("track-1", "track-2", "track-3")
        val fixture = compose.runBeforeContent { OfflineHistoryPlayback(available) }
        try {
            showRecent(4, fixture.playback, HistoryTrackAccess(workOffline = true, verifiedDownloads = available),
                hasAudio = { "track-$it" in available })
            val expected = listOf("track-3", "track-2", "track-1")
            assertTrue(top(row(3)) < top(row(2)) && top(row(2)) < top(row(1)))
            row(2).performTouchInput { click() }
            compose.runOnIdle { fixture.assertQueue(expected, 1) }
            row(4).performTouchInput { click() }
            compose.onNodeWithText("Not downloaded").assertIsDisplayed()
            compose.runOnIdle { fixture.assertQueue(expected, 1) }
            compose.onNodeWithContentDescription("More actions for Track 1").performClick()
            compose.onNodeWithText("Add to queue").performClick()
            compose.runOnIdle { fixture.assertQueue(expected + "track-1", 1) }
            compose.onNodeWithContentDescription("More actions for Track 3").performClick()
            compose.onNodeWithText("Play next").performClick()
            compose.runOnIdle { fixture.assertQueue(listOf("track-3", "track-2", "track-3", "track-1", "track-1"), 1) }
            compose.onNodeWithContentDescription("More actions for Track 2").performClick()
            compose.onNodeWithText("Play now").performClick()
            compose.runOnIdle { fixture.assertQueue(expected, 1) }
            saveScreenshot("history-recent-ordered-play.png")
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    private fun assertNewestAtBottom() {
        val heading = compose.onNodeWithText("History", useUnmergedTree = true)
        compose.onNodeWithText("Recent").assertIsSelected()
        compose.onNodeWithText("Unavailable").assertDoesNotExist()
        compose.onNodeWithText("Not downloaded").assertDoesNotExist()
        row(1).assertIsDisplayed()
        row(2).assertIsDisplayed()
        val tab = compose.onNodeWithText("Recent")
        val first = compose.onNodeWithText("Track 1").fetchSemanticsNode().boundsInRoot
        assertTrue(top(heading) < top(row(2)) && top(row(2)) < top(row(1)))
        val bottom = compose.onRoot().fetchSemanticsNode().boundsInRoot.bottom
        assertTrue(top(tab) < first.top && first.bottom <= bottom)
        assertTrue(bottom - first.bottom <= 10 * compose.activity.resources.displayMetrics.density)
    }

    private fun row(rank: Int) = compose.onNodeWithText("Track $rank", useUnmergedTree = true)
    private fun top(node: SemanticsNodeInteraction) = node.fetchSemanticsNode().boundsInRoot.top

    private val today = LocalDate.now()

    private fun showRecent(count: Int, playback: AppPlayback? = null, access: HistoryTrackAccess = HistoryTrackAccess(),
        hasAudio: (Int) -> Boolean = { it % 2 == 0 }, perDay: Int = 4, dockViewport: Boolean = false): MutableStateFlow<RecentHistoryView> {
        val loader = ImageLoader.Builder(compose.activity).build()
        val rows = List(count) { index ->
            val rank = index + 1
            val played = today.minusDays((index / perDay).toLong()).atTime(12, 0).minusMinutes((index % perDay).toLong())
            PersonalHistoryEntry("event-$rank", played.atZone(ZoneId.systemDefault()).toInstant().toString(),
                PersonalTrack("track", "track-$rank", "Track $rank", hasAudio(rank), PersonalCoverage(1, 1, 1),
                    artists = listOf(PersonalArtist("artist", "Synthetic artist"))))
        }
        source.recent.value = RecentHistoryView(rows, ready = true)
        compose.setContent {
            SpofifyTheme {
                // Use integral pixels for the exact 742dp window; fractional densities round each row separately.
                val density = if (dockViewport) Density(2f) else LocalDensity.current
                CompositionLocalProvider(LocalDensity provides density) {
                    Surface(if (dockViewport) Modifier.height(742.dp) else Modifier) {
                        val recent = remember { mutableStateOf(true) }
                        HistoryContent(CalendarHistoryView(TopSelection()), loader, source, recent = recent.value,
                            showRecent = { recent.value = it }, choose = {}, navigate = {}, playback = playback, access = access)
                    }
                }
            }
        }
        return source.recent
    }

    private fun saveScreenshot(name: String) {
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, name).outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }
}
