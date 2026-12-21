package dev.spofify.mobile.feature.personal

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import coil3.ImageLoader
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.HistoryTab
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.playback.RecentHistoryView
import dev.spofify.mobile.runBeforeContent
import java.io.File
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class RecentLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun shortRecentStartsBelowHeadingNotAtBottom() {
        showRecent(2)
        assertNewestAtTop()
        saveScreenshot("recent-short.png")
    }

    @Test fun hundredRowsStartNewestAndScrollDownToOldest() {
        showRecent(100)
        assertNewestAtTop()
        saveScreenshot("recent-100-top.png")
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToIndex(99)
        row(100).assertIsDisplayed()
        assertTrue(top(row(99)) < top(row(100)))
        row(1).assertDoesNotExist()
        saveScreenshot("recent-100-bottom.png")
    }

    @Test fun offlineTapAndMenuPlayReplaceWithTheSameHistoryOrderWhileQueueAddsOneRow() {
        val available = setOf("track-1", "track-2", "track-3")
        val fixture = compose.runBeforeContent { OfflineHistoryPlayback(available) }
        try {
            showRecent(4, fixture.playback, HistoryTrackAccess(workOffline = true, verifiedDownloads = available),
                hasAudio = { "track-$it" in available })
            val expected = listOf("track-2", "track-3", "track-1")
            row(2).performTouchInput { click() }
            compose.runOnIdle { assertEquals(expected, fixture.order()) }
            row(4).performTouchInput { click() }
            compose.onNodeWithText("Not downloaded").assertIsDisplayed()
            compose.runOnIdle { assertEquals(expected, fixture.order()) }
            compose.onNodeWithContentDescription("More actions for Track 1").performClick()
            compose.onNodeWithText("Queue").performClick()
            compose.runOnIdle { assertEquals(expected + "track-1", fixture.order()) }
            compose.onNodeWithContentDescription("More actions for Track 1").performClick()
            compose.onNodeWithText("Play next").performClick()
            compose.runOnIdle { assertEquals(listOf("track-2", "track-1", "track-3", "track-1", "track-1"), fixture.order()) }
            compose.onNodeWithContentDescription("More actions for Track 2").performClick()
            compose.onNodeWithText("Play now").performClick()
            compose.runOnIdle { assertEquals(expected, fixture.order()) }
            saveScreenshot("history-recent-ordered-play.png")
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    private fun assertNewestAtTop() {
        val heading = compose.onNodeWithText("History", useUnmergedTree = true)
        compose.onNodeWithText("Recent").assertIsSelected()
        compose.onNodeWithText("Unavailable").assertDoesNotExist()
        compose.onNodeWithText("Not downloaded").assertDoesNotExist()
        row(1).assertIsDisplayed()
        row(2).assertIsDisplayed()
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue(top(heading) < top(row(1)))
        assertTrue(top(row(1)) < top(row(2)))
        assertTrue(top(row(1)) < root.center.y)
    }

    private fun row(rank: Int) = compose.onNodeWithText("Track $rank", useUnmergedTree = true)
    private fun top(node: SemanticsNodeInteraction) = node.fetchSemanticsNode().boundsInRoot.top

    private fun showRecent(count: Int, playback: AppPlayback? = null, access: HistoryTrackAccess = HistoryTrackAccess(),
        hasAudio: (Int) -> Boolean = { it % 2 == 0 }) {
        val loader = ImageLoader.Builder(compose.activity).build()
        val rows = List(count) { index ->
            val rank = index + 1
            PersonalHistoryEntry("event-$rank", Instant.ofEpochSecond(1_800_000_000L - index).toString(),
                PersonalTrack("track", "track-$rank", "Track $rank", hasAudio(rank), PersonalCoverage(1, 1, 1),
                    artists = listOf(PersonalArtist("artist", "Synthetic artist"))))
        }
        val source = object : LivePersonal {
            override val replica = AccountPersonalReplica()
            override val recent = MutableStateFlow(RecentHistoryView(rows, ready = true))
            override fun watchRecent() = AutoCloseable {}
            override fun watch(id: String) = AutoCloseable {}
            override fun command(intent: PersonalIntent) = false
            override fun refreshAccount() = Unit
        }
        compose.setContent {
            SpofifyTheme {
                Surface {
                    HistoryTabs(tab = HistoryTab.RECENT, onSelect = {}) {
                        RecentScreen(source, loader, playback = playback, onNavigate = {}, access = access)
                    }
                }
            }
        }
    }

    private fun saveScreenshot(name: String) {
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, name).outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }
}
