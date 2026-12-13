package dev.spofify.mobile.feature.library

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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
        compose.onNodeWithText("History").performClick().assertIsSelected()
        compose.onNodeWithText("Playlists").assertIsNotSelected()
    }
}
