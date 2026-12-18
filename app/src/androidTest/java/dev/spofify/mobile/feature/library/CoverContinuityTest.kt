package dev.spofify.mobile.feature.library

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.core.cache.MusicOwner
import dev.spofify.mobile.core.cache.MusicRecording
import dev.spofify.mobile.core.cache.SongKey
import dev.spofify.mobile.core.cache.StoredSong
import dev.spofify.mobile.core.library.LibraryApi
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.library.MusicPage
import dev.spofify.mobile.designsystem.SpofifyTheme
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class CoverContinuityTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun prefetchAndExpansionKeepTheThumbnailUntilLargerArtArrives() {
        val reads = AtomicInteger()
        val retainedReads = AtomicInteger()
        val full = CompletableDeferred<ByteArray>()
        val thumbnail = image(Color.GREEN)
        val api = object : LibraryApi {
            override suspend fun artwork(kind: MusicKind, id: String) =
                if (reads.incrementAndGet() == 1) thumbnail else full.await()
            override suspend fun artistAlbums(id: String, offset: Int): MusicPage = error("Unexpected listing")
            override suspend fun albumTracks(id: String, offset: Int): MusicPage = error("Unexpected listing")
            override suspend fun detail(kind: MusicKind, id: String): MusicItem = error("Unexpected detail")
        }
        val loader = artworkLoader(compose.activity, api) { _, _, _ -> retainedReads.incrementAndGet(); null }
        val song = StoredSong(SongKey(MusicOwner("https://library.test", "account"), "song"), "Song", 3,
            auto = true, offline = false, contentRecording = MusicRecording("sha", "instance"))
        var prefetched by mutableStateOf(false)
        var expanded by mutableStateOf(false)
        try {
            compose.setContent {
                SpofifyTheme {
                    val covers = if (prefetched) mapOf("song" to song) else emptyMap()
                    CompositionLocalProvider(LocalRetainedTrackCovers provides covers) {
                        Column {
                            MusicArtwork(MusicKind.TRACK, "song", loader, Modifier.size(40.dp).testTag("row"),
                                cover = TrackCoverPreference.Retained())
                            if (expanded) MusicArtwork(MusicKind.TRACK, "song", loader, Modifier.size(200.dp).testTag("player"),
                                cover = TrackCoverPreference.Installed(null, false))
                        }
                    }
                }
            }
            fun pixel(tag: String) = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap().run {
                getPixel(width / 2, height / 2)
            }
            compose.waitUntil(timeoutMillis = 10_000) { pixel("row") == Color.GREEN }
            compose.runOnIdle { prefetched = true }
            assertEquals(Color.GREEN, pixel("row"))
            compose.runOnIdle { expanded = true }
            compose.waitUntil(timeoutMillis = 10_000) { reads.get() == 2 }
            assertEquals(Color.GREEN, pixel("player"))
            assertEquals(1, retainedReads.get())
            full.complete(image(Color.BLUE))
            compose.waitUntil(timeoutMillis = 10_000) { pixel("player") == Color.BLUE }
        } finally {
            full.cancel()
            loader.shutdown()
        }
    }

    private fun image(color: Int) = ByteArrayOutputStream().use { stream ->
        val bitmap = Bitmap.createBitmap(1024, 1024, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
        bitmap.recycle()
        stream.toByteArray()
    }
}
