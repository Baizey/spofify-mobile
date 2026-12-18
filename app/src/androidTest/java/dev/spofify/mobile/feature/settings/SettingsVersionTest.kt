package dev.spofify.mobile.feature.settings

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.playback.MusicStorageStatus
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class SettingsVersionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun packagedVersionIsReadOnlyAtNormalTextSize() = checkVersion(1f, "settings-version-normal.png")

    @Test fun packagedVersionIsReadOnlyAtLargeTextSize() = checkVersion(1.65f, "settings-version-large-text.png")

    private fun checkVersion(fontScale: Float, screenshot: String) {
        val activity = compose.activity
        @Suppress("DEPRECATION")
        val version = requireNotNull(activity.packageManager.getPackageInfo(activity.packageName, 0).versionName)
        assertTrue(version.isNotBlank())
        val storage = MutableStateFlow<MusicStorageStatus>(MusicStorageStatus.Estimating(null))
        var creditsOpened = false
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                SpofifyTheme {
                    Surface(Modifier.fillMaxSize()) {
                        SettingsScreen(AccountIdentity("https://fixture.invalid", "fixture", "Listener", 1), storage,
                            modeSetting = {}, onCache = {}, onAccount = {}, onCredits = { creditsOpened = true }, onTokens = {})
                    }
                }
            }
        }
        val interactive = hasClickAction() or SemanticsMatcher.keyIsDefined(SemanticsProperties.Role)
        val label = compose.onNodeWithText("Version", useUnmergedTree = true)
        val value = compose.onNodeWithText(version, useUnmergedTree = true)
        val credits = compose.onNodeWithText("Credits").performScrollTo().assertHasClickAction()
        for (node in listOf(label, value)) {
            node.assertIsDisplayed().assert(!interactive and !hasAnyAncestor(interactive))
        }
        val about = compose.onNodeWithText("About").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val labelBounds = label.fetchSemanticsNode().boundsInRoot
        val valueBounds = value.fetchSemanticsNode().boundsInRoot
        val creditsBounds = credits.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(about.left, labelBounds.left, 0.1f)
        assertEquals(labelBounds.left, valueBounds.left, 0.1f)
        assertTrue(about.bottom <= labelBounds.top && labelBounds.bottom <= valueBounds.top &&
            valueBounds.bottom <= creditsBounds.top)

        File(activity.cacheDir, screenshot).outputStream().use {
            check(compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        credits.performClick()
        compose.runOnIdle { assertTrue(creditsOpened) }
    }
}
