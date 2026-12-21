package dev.spofify.mobile.feature.library

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.feature.personal.PersonalSongFilter
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class BrowseControlsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun tabsExposeSelectionAndClearingAPlaylistFilterDoesNotMoveTheTabs() {
        var query by mutableStateOf("Halcyon")
        compose.setContent {
            var tab by remember { mutableStateOf(MusicTab.PLAYLISTS) }
            SpofifyTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Column(Modifier.fillMaxSize()) {
                        PersonalSongFilter(query) { query = it }
                        Spacer(Modifier.weight(1f))
                        MusicNavigationBar(tab) { tab = it }
                    }
                }
            }
        }
        val tabs = MusicTab.entries.map { compose.onNodeWithText(it.title) }
        val bounds = tabs.map { it.assertHasClickAction().assertHeightIsAtLeast(48.dp).fetchSemanticsNode().boundsInRoot }
        bounds.zipWithNext().forEach { (left, right) ->
            assertTrue(left.right <= right.left)
            assertEquals(left.center.y, right.center.y, 1f)
        }
        compose.onNodeWithText("Playlists").assertIsSelected()
        val clear = compose.onNodeWithContentDescription("Clear filter")
        clear.assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, "browse-controls.png").outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        clear.performClick()
        compose.runOnIdle { assertEquals("", query) }
        clear.assertDoesNotExist()
        assertEquals(bounds, tabs.map { it.fetchSemanticsNode().boundsInRoot })
        tabs.forEach { tab ->
            tab.performClick().assertIsSelected()
            assertEquals(bounds, tabs.map { it.fetchSemanticsNode().boundsInRoot })
        }
        compose.onNodeWithText("Playlists").assertIsNotSelected()
    }

    @Test fun tabChangesRestoreRootsButNotNestedDestinationsOrSearchQueries() {
        lateinit var navigation: NavHostController
        compose.setContent {
            navigation = rememberNavController()
            NavHost(navigation, MusicTab.HISTORY.route) {
                MusicTab.entries.forEach { tab ->
                    composable(tab.route) {
                        var edited by rememberSaveable { mutableStateOf(false) }
                        androidx.compose.material3.Button({ edited = true }) {
                            androidx.compose.material3.Text(tab.title + if (edited) " edited" else "")
                        }
                    }
                }
                composable("detail") { androidx.compose.material3.Text("Detail") }
            }
        }
        var current = MusicTab.HISTORY
        fun select(next: MusicTab) {
            compose.runOnIdle { navigation.selectMusicTab(current, next) }
            compose.waitForIdle()
            current = next
        }
        compose.onNodeWithText("History").performClick()
        compose.runOnIdle { navigation.navigate("detail") }
        compose.onNodeWithText("Detail").assertIsDisplayed()
        select(MusicTab.SETTINGS)
        compose.onNodeWithText("Settings").performClick()
        select(MusicTab.HISTORY)
        compose.onNodeWithText("History edited").assertIsDisplayed()
        select(MusicTab.SEARCH)
        compose.onNodeWithText("Search").performClick()
        select(MusicTab.SETTINGS)
        compose.onNodeWithText("Settings edited").assertIsDisplayed()
        select(MusicTab.SEARCH)
        compose.onNodeWithText("Search").assertIsDisplayed()
        compose.runOnIdle { assertNull(navigation.previousBackStackEntry) }
    }

    @Test fun dockSharesOneRowOnlyWhenThereIsRoomForBothHalves() {
        var width by mutableStateOf(360.dp)
        var height by mutableStateOf(720.dp)
        compose.setContent {
            SpofifyTheme {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    Box(Modifier.width(width).height(height)) {
                        MusicDock(MusicTab.SEARCH, select = {}, mini = {
                            Spacer(Modifier.fillMaxWidth().height(64.dp).testTag("Playback"))
                        })
                    }
                }
            }
        }
        val player = compose.onNodeWithTag("Playback")
        val history = compose.onNodeWithText("History")
        val phone = player.fetchSemanticsNode().boundsInRoot
        assertTrue(phone.bottom <= history.fetchSemanticsNode().boundsInRoot.top)
        compose.runOnIdle { width = 660.dp }
        val wide = player.fetchSemanticsNode().boundsInRoot
        val tab = history.fetchSemanticsNode().boundsInRoot
        assertTrue(wide.right <= tab.left)
        assertEquals(wide.center.y, tab.center.y, 1f)
        compose.onNodeWithText("Search").assertIsSelected()
        compose.runOnIdle { width = 640.dp; height = 270.dp }
        assertTrue(player.fetchSemanticsNode().boundsInRoot.right <= history.fetchSemanticsNode().boundsInRoot.left)
    }
}
