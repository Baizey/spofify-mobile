package dev.spofify.mobile.feature.settings

import android.graphics.Bitmap
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.cache.MusicStorageUsage
import dev.spofify.mobile.designsystem.SpofifyTheme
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

    @Test fun settingsShowsNoPlaceholderWhileLoadingAndShowsEitherTotalOrFailure() {
        val usage = MusicStorageUsage(offlineBytes = 4096)
        val total = "${Formatter.formatShortFileSize(compose.activity, usage.totalBytes)} total"
        val status = MutableStateFlow<MusicStorageStatus>(MusicStorageStatus.Loading)
        compose.setContent {
            SpofifyTheme {
                Surface(Modifier.fillMaxSize()) {
                    SettingsScreen(AccountIdentity("https://fixture.invalid", "fixture", "Listener", 1), status,
                        modeSetting = {}, onCache = {}, onAccount = {}, onCredits = {})
                }
            }
        }
        val title = compose.onNodeWithText("Music storage", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Storage unavailable").assertDoesNotExist()
        compose.onNodeWithText(total).assertDoesNotExist()
        save("music-storage-loading.png")

        compose.runOnIdle { status.value = MusicStorageStatus.Ready(usage) }
        val titleBounds = title.fetchSemanticsNode().boundsInRoot
        val totalBounds = compose.onNodeWithText(total, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(titleBounds.left, totalBounds.left, 0.1f)
        assertTrue(totalBounds.top >= titleBounds.bottom)
        save("music-storage-ready.png")

        compose.runOnIdle { status.value = MusicStorageStatus.Unavailable }
        compose.onNodeWithText("Storage unavailable", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(total).assertDoesNotExist()
    }

    private fun save(name: String) {
        File(compose.activity.cacheDir, name).outputStream().use {
            check(compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }
}
