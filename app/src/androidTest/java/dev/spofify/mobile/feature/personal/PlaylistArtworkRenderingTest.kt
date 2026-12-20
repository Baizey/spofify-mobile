package dev.spofify.mobile.feature.personal

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.spofify.mobile.core.library.*
import dev.spofify.mobile.core.offline.OfflinePlaylistProgress
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.feature.library.artworkLoader
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.playback.PlaylistOfflineStatus
import dev.spofify.mobile.playback.RecentHistoryView
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class PlaylistArtworkRenderingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val sky = Color.rgb(34, 120, 173)

    private fun image(slot: PlaylistArtworkSlot): ByteArray {
        val bitmap = Bitmap.createBitmap(slot.width, slot.height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        Canvas(bitmap).apply {
            drawColor(sky)
            paint.color = Color.rgb(255, 201, 88)
            drawCircle(width * .36f, height * .44f, height * .26f, paint)
            paint.color = Color.rgb(4, 58, 89)
            drawRect(0f, height * .62f, width.toFloat(), height.toFloat(), paint)
        }
        return ByteArrayOutputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            bitmap.recycle()
            it.toByteArray()
        }
    }

    @Test fun overviewLoadsOnlyBannersAndReconnectingKeepsRowsInPlace() {
        val summary = PersonalPlaylistSummary("sea", "Over the water", "", PersonalPlaylistKind.MANUAL, PersonalCountState.EXACT,
            8, 8, PersonalPlaylistCapabilities(false, false, false, true, false, false, false), 1, "", "", artworkRevision = 1)
        val rows = List(8) { index ->
            val track = PersonalTrack("track", "song-$index", "Song ${index + 1}", true, PersonalCoverage(1, 1, 0),
                artists = listOf(PersonalArtist("artist", "Aster")))
            PersonalManualEntry("row-$index", index.toLong(), track)
        }
        val source = object : LivePersonal {
            override val replica = AccountPersonalReplica().apply {
                restore(PersonalCacheSnapshot())
                availability(true, emptySet())
                receiveSnapshot(PersonalSnapshot(listOf(summary), emptyList()))
                replaceDetail(version(summary.id), summary, rows)
            }
            override val recent = MutableStateFlow(RecentHistoryView())
            override fun watchRecent() = AutoCloseable {}
            override fun command(intent: PersonalIntent) = false
            override fun watch(id: String) = AutoCloseable {}
            override fun refreshAccount() = Unit
        }
        val library = object : LibraryApi {
            override suspend fun artwork(kind: MusicKind, id: String): ByteArray? = null
            override suspend fun artistAlbums(id: String, offset: Int): MusicPage = error("Unexpected browse")
            override suspend fun albumTracks(id: String, offset: Int): MusicPage = error("Unexpected browse")
            override suspend fun detail(kind: MusicKind, id: String): MusicItem = error("Unexpected detail")
        }
        val images = PlaylistArtworkSlot.entries.associateWith(::image)
        val misses = ConcurrentHashMap.newKeySet<PlaylistArtworkRequest>()
        val requests = ConcurrentHashMap.newKeySet<PlaylistArtworkRequest>()
        val offline = artworkLoader(compose.activity, library, local = true, playlistArtwork = { misses.add(it); null })
        val online = artworkLoader(compose.activity, library, playlistArtwork = { request ->
            requests.add(request)
            // Both slots, banner only, cover only, or neither.
            val available = when (request.playlistId) {
                "list-0" -> true
                summary.id -> request.slot == PlaylistArtworkSlot.BANNER
                "absent" -> false
                else -> request.slot == PlaylistArtworkSlot.COVER
            }
            images[request.slot]?.takeIf { available && request.revision == 1L }
        })
        var loader by mutableStateOf(offline)
        var detail by mutableStateOf(false)
        val titles = listOf("Over the water", "Night drive", "Fresh air", "High tide", "City lights", "Long days")
        val statuses = listOf(null, PlaylistOfflineStatus.Saved, PlaylistOfflineStatus.Downloading(OfflinePlaylistProgress(3, 8)),
            PlaylistOfflineStatus.Failed, PlaylistOfflineStatus.Pending, PlaylistOfflineStatus.Saved)
        try {
            compose.setContent {
                SpofifyTheme {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        if (detail) PlaylistDetailScreen(source, summary.id, loader, null, null, onBack = {}, onNavigate = {})
                        else Column {
                            titles.forEachIndexed { index, title ->
                                val id = if (index == titles.lastIndex) "absent" else "list-$index"
                                PlaylistSummaryRow(summary.copy(id = id, name = title), loader, statuses[index], onMore = {}) {}
                            }
                        }
                    }
                }
            }
            fun screen() = compose.onRoot().captureToImage().asAndroidBitmap()
            fun capture(name: String) = File(compose.activity.cacheDir, "$name.png").outputStream().use {
                check(screen().compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            fun bounds(title: String) = compose.onNodeWithText(title, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            compose.waitUntil(10_000) { misses.size >= titles.size }
            assertEquals(setOf(PlaylistArtworkSlot.BANNER), misses.map { it.slot }.toSet())
            val before = titles.map(::bounds)
            val play = titles.map { compose.onNodeWithContentDescription("Play $it").fetchSemanticsNode().boundsInRoot }
            // Sample the lower banner away from text and controls.
            fun banner(bitmap: Bitmap, index: Int) = bitmap.getPixel(bitmap.width / 2,
                (play[index].center.y + play[index].height * .78f).toInt())
            val fallback = screen()
            compose.runOnIdle { loader = online }
            compose.waitUntil(10_000) {
                requests.size >= titles.size && banner(screen(), 0) != banner(fallback, 0)
            }
            assertEquals(misses, requests)
            val connected = screen()
            for (index in 1..titles.lastIndex) {
                assertEquals(banner(fallback, index), banner(connected, index))
            }
            assertEquals(before, titles.map(::bounds))
            compose.onAllNodesWithContentDescription("Saved for offline").assertCountEquals(2)
            compose.onNodeWithContentDescription("Saving for offline: 3 of 8 songs verified").assertIsDisplayed()
            compose.onNodeWithContentDescription("Couldn’t save for offline").assertIsDisplayed()
            compose.onNodeWithContentDescription("Offline download pending").assertIsDisplayed()
            capture("playlist-overview")
            compose.runOnIdle { loader = offline; detail = true }
            fun skyPixel() = screen().run { getPixel(width / 2, height / 20) }
            val scenic = skyPixel()
            val withBanner = bounds(summary.name)
            val lastSong = bounds("Song 8")
            compose.runOnIdle { loader = online }
            compose.waitUntil(10_000) { skyPixel() != scenic }
            assertEquals(withBanner, bounds(summary.name))
            assertEquals(lastSong, bounds("Song 8"))
            fun moreCenter(name: String) = compose.onNodeWithContentDescription("More actions for $name")
                .fetchSemanticsNode().boundsInRoot.center.x
            assertEquals(moreCenter("Song 8"), moreCenter(summary.name), 1f)
            compose.onNodeWithText("Song 8").assertIsDisplayed()
            capture("playlist-banner")
            compose.runOnIdle { source.replica.receiveChange(PersonalChange(playlist = summary.copy(artworkRevision = 2))) }
            compose.waitUntil(10_000) { skyPixel() == scenic }
            assertEquals(withBanner, bounds(summary.name))
            assertEquals(lastSong, bounds("Song 8"))
            compose.onNodeWithText("Song 8").assertIsDisplayed()
        } finally { offline.shutdown(); online.shutdown() }
    }
}
