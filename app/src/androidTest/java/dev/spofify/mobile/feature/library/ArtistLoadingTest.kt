package dev.spofify.mobile.feature.library

import android.graphics.Bitmap
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import coil3.ImageLoader
import dev.spofify.mobile.core.library.LibraryApi
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.library.MusicPage
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.runBeforeContent
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class ArtistLoadingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val store = ViewModelStore()

    @After fun clearModel() = compose.runOnIdle { store.clear() }

    @Test fun indicatorStaysSquareBeforeAndAfterIdentityAtDefaultWidth() =
        checkLoading(compact = false, fontScale = 1f, configuration = "normal")

    @Test fun indicatorStaysSquareBeforeAndAfterIdentityAtCompactLargeText() =
        checkLoading(compact = true, fontScale = 1.65f, configuration = "compact-large-text")

    private fun checkLoading(compact: Boolean, fontScale: Float, configuration: String) {
        val api = GatedLibrary(listOf(release(0, "First album", "album", own = true)))
        val model = showArtist(api, compact, fontScale)
        val loading = compose.onNodeWithContentDescription("Loading music")
        val dimensions = mutableListOf<Pair<Float, Float>>()
        fun captureLoading(stage: String) {
            loading.assertIsDisplayed().assert(SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate,
            ))
            val bounds = loading.getUnclippedBoundsInRoot()
            val width = bounds.right - bounds.left
            val height = bounds.bottom - bounds.top
            dimensions += width.value to height.value
            Log.i("ArtistLoadingTest", "$configuration $stage indicator=$width × $height")
            capture("artist-loading-$configuration-$stage.png")
        }

        compose.onNodeWithText(ARTIST_NAME).assertDoesNotExist()
        compose.runOnIdle { assertTrue(api.offsets.isEmpty()) }
        captureLoading("identity")

        api.identity.complete(Unit)
        compose.onNodeWithText(ARTIST_NAME).assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(0), api.offsets) }
        captureLoading("releases")

        api.pages.getValue(0).complete(Unit)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("First album"))
        compose.onNodeWithText("First album").assertIsDisplayed()
        loading.assertDoesNotExist()
        compose.runOnIdle { assertFalse(model.state.value.loading) }
        dimensions.forEach { (width, height) ->
            assertEquals("$configuration indicator width (dp)", 24f, width, 0.6f)
            assertEquals("$configuration indicator height (dp)", 24f, height, 0.6f)
        }
    }

    @Test fun sparsePrimaryReleasesContinueWithAppearancesCollapsedAndStopAtExhaustion() {
        // Newest-first wire order: first 40 are guests; then a single; finally an older album
        // that is displayed above the single because the UI groups by relationship and type.
        val api = GatedLibrary(List(83) { index ->
            when (index) {
                40 -> release(index, "Newer single", "single", own = true)
                80 -> release(index, "Older album", "album", own = true)
                else -> release(index, "Guest release $index", if (index % 2 == 0) "album" else "single")
            }
        })
        val model = showArtist(api)
        val loading = compose.onNodeWithContentDescription("Loading music")
        val appearances = compose.onNodeWithText("Appears on")
        val single = compose.onNodeWithText("Newer single", useUnmergedTree = true)
        val album = compose.onNodeWithText("Older album", useUnmergedTree = true)
        api.identity.complete(Unit)
        api.pages.getValue(0).complete(Unit)
        compose.waitUntil(timeoutMillis = GATED_PAGE_TIMEOUT_MS) { model.state.value.nextOffset == 40 && model.state.value.loading }
        loading.assertIsDisplayed()
        appearances.assertIsDisplayed().assertHasClickAction().assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed"))
        compose.onNodeWithText("Guest release 0").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(0, 40), api.offsets) }
        capture("artist-loading-sparse-guests.png")

        api.pages.getValue(40).complete(Unit)
        compose.waitUntil(timeoutMillis = GATED_PAGE_TIMEOUT_MS) { model.state.value.nextOffset == 80 && model.state.value.loading }
        loading.assertIsDisplayed()
        val before = single.getUnclippedBoundsInRoot().top
        compose.runOnIdle { assertEquals(listOf(0, 40, 80), api.offsets) }
        capture("artist-loading-sparse-single.png")

        api.pages.getValue(80).complete(Unit)
        compose.waitUntil(timeoutMillis = GATED_PAGE_TIMEOUT_MS) { model.state.value.rows.size == 83 && !model.state.value.loading }
        loading.assertDoesNotExist()
        album.assertIsDisplayed()
        single.assertIsDisplayed()
        val after = single.getUnclippedBoundsInRoot().top
        assertTrue("The older album is inserted above the newer single", album.getUnclippedBoundsInRoot().top < after)
        assertTrue("Inserting the album moves the visible single down", before < after)
        Log.i("ArtistLoadingTest", "Sparse continuation: offsets 0,40,80; single y=$before → $after")
        capture("artist-loading-sparse-complete.png")

        val grid = compose.onNode(hasScrollToIndexAction())
        grid.performScrollToNode(hasText("Appears on"))
        appearances.assertIsDisplayed().performClick()
        appearances.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded"))
        grid.performScrollToNode(hasText("Guest release 0"))
        compose.onNodeWithText("Guest release 0").assertIsDisplayed()
        grid.performScrollToNode(hasText("Guest release 82"))
        compose.onNodeWithText("Guest release 82").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(0, 40, 80), api.offsets)
            assertEquals(api.releases, model.state.value.rows)
            assertNull(model.state.value.nextOffset)
            assertFalse(model.state.value.failed)
        }
    }

    @Test fun densePrimaryReleasesWaitForScrollBeforeRequestingMore() {
        val api = GatedLibrary(List(41) { index -> release(index, "Album $index", "album", own = true) })
        val model = showArtist(api)
        val loading = compose.onNodeWithContentDescription("Loading music")
        api.identity.complete(Unit)
        api.pages.getValue(0).complete(Unit)
        compose.onNodeWithText("Album 0").assertIsDisplayed()
        loading.assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(40, model.state.value.nextOffset)
            assertEquals(listOf(0), api.offsets)
        }

        // Rankings, Albums heading, then 40 tiles. Jump to the last row, exposing the footer.
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(41)
        compose.waitUntil(timeoutMillis = GATED_PAGE_TIMEOUT_MS) { model.state.value.loading }
        loading.assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(0, 40), api.offsets) }
        api.pages.getValue(40).complete(Unit)
        compose.waitUntil(timeoutMillis = GATED_PAGE_TIMEOUT_MS) { model.state.value.rows.size == 41 && !model.state.value.loading }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Album 40"))
        compose.onNodeWithText("Album 40").assertIsDisplayed()
        loading.assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(0, 40), api.offsets) }
    }

    private fun showArtist(api: GatedLibrary, compact: Boolean = false, fontScale: Float = 1f): DetailViewModel {
        val loader = ImageLoader.Builder(compose.activity).build()
        val model = compose.runBeforeContent {
            DetailViewModel(api, MusicKind.ARTIST, ARTIST_ID).also { store.put("artist", it) }
        }
        compose.setContent {
            SpofifyTheme {
                val density = LocalDensity.current.density
                CompositionLocalProvider(LocalDensity provides Density(density, fontScale)) {
                    Surface(Modifier.fillMaxSize()) {
                        Box {
                            Box(Modifier.widthIn(max = if (compact) 320.dp else 440.dp).fillMaxHeight()) {
                                DetailScreen(model, loader, onBack = {}, onOpen = {}, onNavigate = {})
                            }
                        }
                    }
                }
            }
        }
        return model
    }

    private fun capture(name: String) {
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, name).outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private class GatedLibrary(val releases: List<MusicItem>) : LibraryApi {
        val identity = CompletableDeferred<Unit>()
        val pages = releases.indices.step(40).associateWith { CompletableDeferred<Unit>() }
        val offsets = mutableListOf<Int>()

        override suspend fun detail(kind: MusicKind, id: String): MusicItem {
            check(kind == MusicKind.ARTIST && id == ARTIST_ID)
            identity.await()
            return MusicItem(kind, id, ARTIST_NAME, emptyList(), "", "", "", 0, 0, false, 1, 1)
        }

        override suspend fun artistAlbums(id: String, offset: Int): MusicPage {
            check(id == ARTIST_ID)
            offsets += offset
            pages.getValue(offset).await()
            return MusicPage(releases.drop(offset).take(40), releases.size.toLong(), offset, 40, 7)
        }

        override suspend fun albumTracks(id: String, offset: Int): MusicPage = error("Unexpected track listing")
        override suspend fun artwork(kind: MusicKind, id: String): ByteArray? = null
    }

    private companion object {
        const val ARTIST_ID = "artist-loading-fixture"
        const val ARTIST_NAME = "Aster"
        // The fixture holds the requested page open. Allow the hosted emulator to run
        // main-thread continuations and layout that starts the next gated request.
        const val GATED_PAGE_TIMEOUT_MS = 10_000L

        fun release(index: Int, name: String, type: String, own: Boolean = false) =
            MusicItem(MusicKind.ALBUM, "release-$index", name, emptyList(), "", "",
                "${2026 - index / 12}-${(12 - index % 12).toString().padStart(2, '0')}-01",
                0, 0, false, 1, 1, albumType = type, relation = if (own) "release" else "appearance")
    }
}
