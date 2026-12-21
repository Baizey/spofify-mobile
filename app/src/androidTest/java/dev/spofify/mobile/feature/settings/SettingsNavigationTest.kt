package dev.spofify.mobile.feature.settings

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.designsystem.SpofifyTheme
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class SettingsNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun back() {
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
    }

    @Test fun smallPhoneSearchRevealsTheActualControlWithoutExecutingItAndBackKeepsTheQuery() {
        var reselect by mutableIntStateOf(0)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.65f)) {
                SpofifyTheme {
                    Surface(Modifier.width(320.dp).height(430.dp)) { SettingsFixture(reselect = reselect) }
                }
            }
        }
        val search = compose.onNodeWithContentDescription("Search settings")
        compose.onNodeWithText("Seekbar style").assertDoesNotExist()
        search.performTextReplacement("no match here")
        compose.onNodeWithText("No matching settings").assertIsDisplayed()
        search.performTextReplacement("fade")
        compose.onNodeWithText("Crossfade").assertIsDisplayed().performClick()
        search.assertDoesNotExist()
        compose.onNodeWithText("Crossfade").assertIsDisplayed().assertIsOn().performClick().assertIsOff()
        back()
        search.assert(hasText("fade"))
        compose.onNodeWithText("Crossfade").assert(hasText("Customization · Off"))
        search.performTextReplacement("sparse")
        search.performImeAction()
        compose.onNodeWithText("Sparse peaks").assertIsDisplayed().assertIsNotSelected().performClick().assertIsSelected()
        back()
        search.assert(hasText("sparse"))
        compose.onNodeWithContentDescription("Clear search").performClick()
        compose.onNodeWithText("Customization").assert(hasText("Sparse peaks"))
        search.performTextReplacement("cellular")
        compose.onNodeWithText("Cache on metered networks").performClick()
        compose.onNodeWithText("Cache on metered networks").assertIsDisplayed().assertIsOff()
        compose.runOnIdle { reselect++ }
        search.assert(hasText(""))
        compose.onNodeWithText("Account").performScrollTo().performClick()
        compose.onNodeWithText("Account details").assertIsDisplayed()
    }

    @Test fun nestedPagesReturnToTheirCallerAndLicenseSearchSkipsIntermediateLinks() {
        compose.setContent { SpofifyTheme { SettingsFixture() } }
        compose.onNodeWithText("About").performScrollTo().performClick()
        compose.onNodeWithText("Credits").performScrollTo().performClick()
        compose.onNodeWithText("JetBrains Mono").performClick()
        compose.onNodeWithText("Font license").assertIsDisplayed()
        back()
        compose.onNodeWithText("JetBrains Mono").assertHasClickAction()
        back()
        compose.onNodeWithText("Version").assertExists()
        back()
        val field = compose.onNodeWithContentDescription("Search settings")
        field.performTextReplacement("ofl")
        compose.onNodeWithText("Font license").performClick()
        compose.onNodeWithText("SIL OPEN FONT LICENSE", substring = true).assertExists()
        back()
        field.assert(hasText("ofl"))
        back()
        field.assert(hasText(""))
        compose.onNodeWithText("Offline mode").performScrollTo().assertIsOff().performClick()
        compose.onNodeWithText("Music storage").performScrollTo().performClick()
        compose.onNodeWithText("Offline mode").performScrollTo().assertIsOn()
    }

    @Test fun crossing660dpKeepsTheDetailAndShowsAnIndependentSelectedCategory() {
        var width by mutableIntStateOf(660)
        compose.setContent {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val density = minOf(1f, constraints.maxWidth / 660f)
                CompositionLocalProvider(LocalDensity provides Density(density)) {
                    SpofifyTheme { SettingsFixture(width = width.dp) }
                }
            }
        }
        val field = compose.onNodeWithContentDescription("Search settings")
        val storage = compose.onNode(hasText("Music storage") and hasClickAction())
        storage.assertIsSelected()
        compose.onNodeWithText("Keep cached songs").assertIsDisplayed()
        val rail = field.fetchSemanticsNode().boundsInRoot
        val detail = compose.onNodeWithText("Keep cached songs").fetchSemanticsNode().boundsInRoot
        assertTrue(rail.right < detail.left)
        val placeholder = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Search settings", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(placeholder) }
        assertTrue("Search settings must fit the 240 dp pane", !placeholder.single().isLineEllipsized(0))
        compose.onNodeWithText("Customization").performClick()
        compose.onNode(hasText("Customization") and hasClickAction()).assertIsSelected()
        compose.onNodeWithText("Crossfade").performScrollTo().performClick()
        compose.runOnIdle { width = 659 }
        field.assertDoesNotExist()
        compose.onNodeWithText("Crossfade").assertIsOff()
        back()
        field.assertExists()
        compose.runOnIdle { width = 660 }
        storage.assertIsSelected()
        field.performTextReplacement("ribbon")
        val clear = compose.onNodeWithContentDescription("Clear search").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(field.fetchSemanticsNode().boundsInRoot.right <= clear.left && clear.right < detail.left)
        compose.onNodeWithText("Threaded ribbon").performClick()
        field.assert(hasText("ribbon"))
        compose.onNode(hasText("Threaded ribbon") and isSelectable() and isNotSelected()).performClick()
        compose.onAllNodes(hasText("Threaded ribbon") and isSelected()).assertCountEquals(2)
    }

    @Test fun phoneOverviewPlaybackAndStorageAndTabletStorage() {
        var tablet by mutableStateOf(false)
        compose.setContent {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val width = if (tablet) 820 else 426
                val height = if (tablet) 776 else 749
                val density = minOf(constraints.maxWidth.toFloat() / width, constraints.maxHeight.toFloat() / height)
                CompositionLocalProvider(LocalDensity provides Density(density)) {
                    SpofifyTheme {
                        Surface(Modifier.size(width.dp, height.dp).testTag("settings-frame"), color = MaterialTheme.colorScheme.background) {
                            SettingsFixture(width.dp)
                        }
                    }
                }
            }
        }
        fun capture(name: String) {
            val image = compose.onNodeWithTag("settings-frame").captureToImage().asAndroidBitmap()
            File(compose.activity.cacheDir, "settings-$name.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        capture("overview")
        compose.onNodeWithText("Customization").performClick()
        compose.onNodeWithText("Crossfade").assertIsDisplayed()
        capture("playback")
        back()
        compose.onNodeWithText("Music storage").performClick()
        compose.onNodeWithText("Offline mode").assertIsDisplayed()
        capture("usage")
        compose.runOnIdle { tablet = true }
        compose.onNodeWithContentDescription("Search settings").assertIsDisplayed()
        capture("tablet")
    }
}
