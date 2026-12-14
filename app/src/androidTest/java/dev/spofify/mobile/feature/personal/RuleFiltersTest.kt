package dev.spofify.mobile.feature.personal

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.designsystem.SpofifyTheme
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class RuleFiltersTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun namedSourcesAndNestedFiltersEditOnlyTheSelectedOccurrence() {
        val labels = RuleLabels(tracked = listOf(TrackedRuleSource("first", "Night bus", 11),
            TrackedRuleSource("second", "On repeat", 11), TrackedRuleSource("third", "Overplayed", 5)))
        val genres = listOf(RulePredicate.Genre("electronic"), RulePredicate.Genre("alt pop"))
        var draft by mutableStateOf(RuleDefinition(
            sources = listOf(RuleSource("trackedPlaylist", "first"), RuleSource("trackedPlaylist", "second")),
            include = RulePredicate.Any(genres),
            exclude = RulePredicate.Membership(RuleMembership("trackedPlaylist", "third")),
        ))
        var selection: RuleSheet? = null
        compose.setContent {
            SpofifyTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp)) {
                        RuleFilters(draft, labels, true, { selection = it }, { draft = it }) { _, _ -> null }
                    }
                }
            }
        }
        compose.onNodeWithText("Night bus").assertIsDisplayed()
        compose.onNodeWithText("On repeat").assertIsDisplayed()
        compose.onNodeWithText("In playlist · Overplayed").assertExists()
        val columns = listOf("Sources", "Include", "Exclude", "Result").map {
            compose.onNodeWithText(it).fetchSemanticsNode().boundsInRoot
        }
        columns.zipWithNext().forEach { (a, b) ->
            assertEquals(a.left, b.left, 1f)
            assertTrue(a.bottom <= b.top)
        }
        val screen = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, "rule-filters.png").outputStream().use {
            assertTrue(screen.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        compose.onNodeWithText("All").assertHasClickAction().performClick()
        compose.runOnIdle { assertEquals(RulePredicate.All(genres), draft.include) }
        compose.onNodeWithText("Genre · alt pop").performClick()
        compose.runOnIdle {
            assertEquals(RuleSheet.Condition(RulePath(true, listOf(1)), genres[1], false), selection)
        }
        compose.onNodeWithContentDescription("Remove Night bus").performClick()
        compose.runOnIdle { assertEquals("second", draft.sources.single().playlistId) }
        compose.onNodeWithText("Add source").performClick()
        compose.runOnIdle { assertEquals(RuleSheet.Source(null), selection) }
    }

    @Test fun previewKeepsTheArtistLinkAndAddsItsFilterSeparately() {
        val track = PersonalTrack("track", "test", "Night Ferry", true, PersonalCoverage(1, 1, 1),
            artists = listOf(PersonalArtist("vera", "Vera North")), albumId = "transit",
            albumName = "In Transit", genres = listOf("Electronic"))
        var filter: RulePredicate? = null
        var opened = false
        compose.setContent {
            SpofifyTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    PreviewRuleSheet(track, { opened = true }, {}) { include, value, _ ->
                        if (!include) filter = value
                    }
                }
            }
        }
        compose.onNodeWithText("Vera North").assertHasClickAction()
        compose.waitForIdle()
        val screen = captureSettledWindow()
        File(compose.activity.cacheDir, "rule-song-options.png").outputStream().use {
            assertTrue(screen.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        compose.onAllNodesWithText("Exclude")[0].performClick()
        compose.runOnIdle {
            assertEquals(RulePredicate.Artist("vera"), filter)
            assertFalse(opened)
        }
        compose.onNodeWithText("Vera North").performClick()
        compose.runOnIdle { assertTrue(opened) }
    }
}
