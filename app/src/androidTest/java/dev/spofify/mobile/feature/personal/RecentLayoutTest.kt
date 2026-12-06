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
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.playback.RecentHistoryView
import java.io.File
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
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

    private fun assertNewestAtTop() {
        val heading = compose.onNodeWithText("History", useUnmergedTree = true)
        compose.onNodeWithText("Recent").assertIsSelected()
        row(1).assertIsDisplayed()
        row(2).assertIsDisplayed()
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue(top(heading) < top(row(1)))
        assertTrue(top(row(1)) < top(row(2)))
        assertTrue(top(row(1)) < root.center.y)
    }

    private fun row(rank: Int) = compose.onNodeWithText("Track $rank", useUnmergedTree = true)
    private fun top(node: SemanticsNodeInteraction) = node.fetchSemanticsNode().boundsInRoot.top

    private fun showRecent(count: Int) {
        val loader = ImageLoader.Builder(compose.activity).build()
        val rows = List(count) { index ->
            val rank = index + 1
            PersonalHistoryEntry("event-$rank", Instant.ofEpochSecond(1_800_000_000L - index).toString(),
                PersonalTrack("track", "track-$rank", "Track $rank", rank % 2 == 0, PersonalCoverage(1, 1, 1),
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
                    HistoryTabs(top = false, onSelectTop = {}) {
                        RecentScreen(source, loader, playback = null, onNavigate = {})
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
