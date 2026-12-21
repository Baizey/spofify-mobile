package dev.spofify.mobile.feature.settings

import android.graphics.Bitmap
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.spofify.mobile.core.cache.MusicStorageUsage
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.playback.CacheClearState
import dev.spofify.mobile.playback.MusicStorageStatus
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class MusicStorageStatusTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun settingsAndStorageShowTheSameTotalBeforeRecoveryAndRealFailureAfterward() {
        val usage = MusicStorageUsage(offlineBytes = 4096, offlinePlaylistCount = 1, cachedSongCount = 2, cacheBytes = 1024)
        val total = "${Formatter.formatShortFileSize(compose.activity, usage.totalBytes)} total"
        val status = MutableStateFlow<MusicStorageStatus>(MusicStorageStatus.Estimating(null))
        var clear by mutableStateOf(CacheClearState.IDLE)
        var cleared = 0
        compose.setContent {
            SpofifyTheme {
                Surface(Modifier.fillMaxSize()) {
                    val storage by status.collectAsStateWithLifecycle()
                    SettingsFixture(storage = storage, clear = clear, onClear = { cleared++; clear = CacheClearState.CLEARING })
                }
            }
        }
        text("Calculating…").performScrollTo().assertIsDisplayed()
        text("Storage unavailable").assertDoesNotExist()
        save("settings-storage-calculating.png")
        compose.runOnIdle { status.value = MusicStorageStatus.Estimating(usage.totalBytes) }
        val title = text("Music storage").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val label = text(total).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(title.left, label.left, 0.1f)
        assertTrue(label.top >= title.bottom)
        text("Calculating…").assertDoesNotExist()
        save("settings-storage-estimate.png")

        compose.onNodeWithText("Music storage").performClick()
        text(total).assertIsDisplayed()
        compose.onNodeWithText("Clear cache").assertIsNotEnabled()
        save("music-storage-estimate.png")

        compose.runOnIdle { status.value = MusicStorageStatus.Ready(usage) }
        compose.onNodeWithContentDescription(total).assertIsDisplayed()
        compose.onNodeWithText("Clear cache").assertIsEnabled()
        val groupLeft = text("Automatic cache").fetchSemanticsNode().boundsInRoot.left
        assertEquals(groupLeft, text("Offline playlists").fetchSemanticsNode().boundsInRoot.left, 0.1f)
        compose.onNodeWithText("1 playlist", substring = true).assertIsDisplayed()
        compose.onNodeWithText("2 songs", substring = true).assertIsDisplayed()
        save("music-storage-ready.png")
        compose.onNodeWithContentDescription("100 songs").assertIsSelected()
        compose.onNodeWithContentDescription("3 songs").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("Cache on metered networks").assertIsOff().performClick().assertIsOn()
        compose.onNodeWithText("Clear cache").performScrollTo().performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(0, cleared) }
        compose.onNodeWithText("Clear cache").performClick()
        compose.onNode(hasText("Clear cache") and hasAnyAncestor(hasAnyDescendant(hasText("Cancel")))).performClick()
        compose.onNodeWithText("Clearing…").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(1, cleared); clear = CacheClearState.FAILED }
        compose.onNodeWithText("Couldn’t clear cache").assertExists()
        compose.runOnIdle { clear = CacheClearState.IDLE; status.value = MusicStorageStatus.Ready(MusicStorageUsage()) }
        compose.onNodeWithText("Clear cache").assertIsNotEnabled()

        compose.runOnIdle { status.value = MusicStorageStatus.Unavailable(usage.totalBytes) }
        text("$total · Storage unavailable").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Clear cache").assertIsNotEnabled()
        save("music-storage-unavailable.png")
    }

    private fun text(label: String) = compose.onNodeWithText(label, useUnmergedTree = true)

    private fun save(name: String) {
        File(compose.activity.cacheDir, name).outputStream().use {
            check(compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }
}
