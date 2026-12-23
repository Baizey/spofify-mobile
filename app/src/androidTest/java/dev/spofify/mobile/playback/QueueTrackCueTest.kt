package dev.spofify.mobile.playback

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.feature.personal.OfflineHistoryPlayback
import dev.spofify.mobile.runBeforeContent
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class QueueTrackCueTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun middleSelectionShowsOnlyTheSuffixUpNextAndLeavesEarlierTracksReachable() {
        val ids = listOf("Song A", "Song B", "Song C", "Song D")
        val fixture = compose.runBeforeContent { OfflineHistoryPlayback(ids.toSet()) }
        val controller = fixture.playback
        val loader = ImageLoader.Builder(compose.activity).build()
        try {
            compose.runBeforeContent { assertTrue(controller.controller.playOrderedTrack("Song C", ids)) }
            compose.setContent {
                SpofifyTheme {
                    CompositionLocalProvider(LocalCurrentTrackCue provides controller.observe().currentTrackCue) {
                        QueueSheet(controller, loader, {}, ids.toSet()) {}
                    }
                }
            }
            compose.runOnIdle { fixture.assertQueue(ids, 2) }
            compose.onNodeWithText("Song A").assertDoesNotExist()
            compose.onNodeWithText("Song B").assertDoesNotExist()
            compose.onNodeWithText("Song C").assertIsDisplayed()
            compose.onNode(hasText("Song D") and hasClickAction()).assertIsDisplayed().performClick()
            compose.onNodeWithText("Nothing up next").assertIsDisplayed()
            compose.runOnIdle { fixture.assertQueue(ids, 3); controller.previous() }
            compose.runOnIdle { controller.previous() }
            compose.runOnIdle { fixture.assertQueue(ids, 1) }
            compose.onNodeWithText("Song B").assertIsDisplayed()
            compose.onNode(hasText("Song C") and hasClickAction()).assertIsDisplayed()
        } finally {
            compose.runOnIdle { fixture.close(); loader.shutdown() }
        }
    }

    @Test fun upcomingCopiesShareTheHighlightAndKeepTheirOwnQueueActions() {
        val playback = compose.runBeforeContent { OfflineHistoryPlayback(setOf("Repeated song", "Other song")) }
        val controller = playback.playback
        val order = listOf("Repeated song", "Repeated song", "Other song", "Repeated song")
        val verified = mutableStateOf<Set<String>?>(null)
        val loader = ImageLoader.Builder(compose.activity).build()
        try {
            compose.runBeforeContent {
                assertTrue(controller.playTrack(PlaybackTrackReference(order.first())))
                order.drop(1).forEach { assertTrue(controller.queueTrack(PlaybackTrackReference(it))) }
            }
            compose.setContent {
                SpofifyTheme {
                    val current = controller.observeState().project { it.currentTrackCue }.value
                    CompositionLocalProvider(LocalCurrentTrackCue provides current) {
                        QueueSheet(controller, loader, {}, verified.value) {}
                    }
                }
            }
            val duplicate = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Same song as the current track")
            val copies = hasText("Repeated song") and duplicate
            compose.onAllNodes(copies).assertCountEquals(2)
            val menu = compose.onNodeWithContentDescription("More actions for Other song")
            menu.assertIsDisplayed().assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
            val rowBounds = compose.onNode(hasText("Other song") and hasClickAction()).fetchSemanticsNode().boundsInWindow
            val menuBounds = menu.fetchSemanticsNode().boundsInWindow
            assertTrue(rowBounds.right <= menuBounds.left)
            assertEquals(rowBounds.center.y, menuBounds.center.y, 1f)
            fun keys() = compose.runOnIdle { controller.presentation.queue!!.queue.map { it.key } }
            val original = keys()
            val menus = compose.onAllNodesWithContentDescription("More actions for Repeated song")
            menus[1].performClick()
            compose.onNodeWithText("Add to queue").assertIsNotEnabled()
            compose.onNodeWithText("Play next").performClick()
            assertEquals(listOf(original[0], original[3], original[1], original[2]), keys())
            menus[0].performClick()
            compose.onNodeWithText("Move to end").performClick()
            assertEquals(original, keys())
            compose.onAllNodes(copies).assertCountEquals(2)
            val secondKey = original[1]
            compose.onAllNodes(copies)[0].performClick()
            compose.onAllNodes(copies).assertCountEquals(1)
            compose.runOnIdle { assertEquals(secondKey, controller.presentation.queue!!.current!!.key) }
            compose.onNode(hasText("Other song") and hasClickAction()).performClick()
            compose.onAllNodes(duplicate).assertCountEquals(0)
            compose.onNodeWithText("Repeated song").assertIsDisplayed()
            val beforeAdd = keys()
            menus[0].performClick()
            compose.runOnIdle { verified.value = setOf("Other song") }
            compose.onNodeWithText("Add to queue").assertIsNotEnabled()
            compose.runOnIdle { verified.value = order.toSet() }
            compose.onNodeWithText("Add to queue").assertIsEnabled().performClick()
            val afterAdd = keys()
            assertEquals(beforeAdd, afterAdd.dropLast(1))
            assertFalse(afterAdd.last() in beforeAdd)
            compose.runOnIdle {
                assertEquals("Repeated song", controller.presentation.queue!!.queue.last().id)
                assertEquals("Other song", controller.presentation.queue!!.current!!.id)
            }
        } finally {
            compose.runOnIdle { playback.close(); loader.shutdown() }
        }
    }
}
