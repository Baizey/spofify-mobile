package dev.spofify.mobile.feature.library

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.http.OkHttpAuthApiFactory
import dev.spofify.mobile.core.library.AlbumArtist
import dev.spofify.mobile.core.library.Artist
import dev.spofify.mobile.core.library.LibraryClient
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.offline.OfflineClient
import dev.spofify.mobile.core.offline.OfflineCollectionKind
import dev.spofify.mobile.core.offline.OfflineCollectionRef
import dev.spofify.mobile.feature.personal.musicItem
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Opt-in proof that the same credit mapping exercised by Compose opens the real Go artist entity. */
class MobileRowCreditsGoFixtureTest {
    @get:Rule val folder = TemporaryFolder()

    @Test(timeout = 90_000)
    fun exactPlaylistAndLibraryAlbumArtistActionsOpenTheirDetailsWithoutChangingAuthoredCredits() = runBlocking {
        val executable = System.getenv("SPOFIFY_GO_ROW_CREDITS_FIXTURE_BIN")
        assumeTrue("Run scripts/test-go-mobile-row-credits.sh with the exact Go revision", !executable.isNullOrEmpty())
        val revision = requireNotNull(System.getenv("SPOFIFY_GO_ROW_CREDITS_FIXTURE_REVISION"))
        require(revision.matches(Regex("[0-9a-f]{40}")))
        val root = Files.createDirectory(folder.root.toPath().resolve("go"),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))).toRealPath()
        val errors = File(folder.root, "go-stderr")
        val process = ProcessBuilder(executable!!, "--mobile-row-credits", "--root", root.toString(), "--listen", "127.0.0.1:0")
            .redirectError(errors).start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var verified = false
        try {
            val ready = Json.parseToJsonElement(checkNotNull(process.inputStream.bufferedReader().readLine()) {
                "Go fixture exited before its ready descriptor: ${errors.readText().trim().takeLast(2048)}"
            }).jsonObject
            assertEquals("ready", ready.string("event"))
            assertEquals(revision, ready.string("sourceRevision"))
            val origin = ready.string("origin")
            URI(origin).apply {
                require(scheme == "http" && host == "127.0.0.1" && port in 1..65535 &&
                    userInfo == null && path.isEmpty() && query == null && fragment == null)
            }
            val descriptor = ready.getValue("mobileRowCredits").jsonObject
            val owner = descriptor.string("ownerArtistId")
            val linkedArtist = descriptor.string("linkedArtistId")
            val ownedTrack = descriptor.string("ownedTrackId")
            val linkedTrack = descriptor.string("linkedTrackId")
            val guest = descriptor.string("guestArtistName")
            assertEquals("manual-artist-" + "a".repeat(32), owner) // same unlinked ID as the hosted Compose fixture
            val sessions = SessionRepository(object : SessionStore {
                override fun read(): StoredSession? = null
                override fun write(value: StoredSession?) = Unit
            }, object : LoginStore {
                override fun read(): RememberedLogin? = null
                override fun write(value: RememberedLogin) = Unit
            }, OkHttpAuthApiFactory(), scope)
            withTimeout(35_000) {
                sessions.start()
                sessions.state.first { it is AuthState.SignedOut }
                sessions.signIn(origin, ready.string("username"), ready.string("password"))
                val identity = requireNotNull(sessions.onlineGrant.first { it != null }).identity
                assertEquals(ready.string("userId"), identity.accountId)
                val library = LibraryClient(sessions, identity)
                val manifest = OfflineClient(sessions, identity).manifest(
                    OfflineCollectionRef(OfflineCollectionKind.PLAYLIST, descriptor.string("playlistId")))
                val manualDestination = MusicDestination.Detail(MusicKind.ARTIST, owner)
                val providerDestination = MusicDestination.Detail(MusicKind.ARTIST, linkedArtist)
                val ownerName = descriptor.string("ownerArtistName")
                val linkedName = descriptor.string("linkedArtistName")
                val ownerAlbum = descriptor.string("ownerAlbumId")
                val linkedAlbum = descriptor.string("linkedAlbumId")
                val expectedManual = listOf(MusicCredit(ownerName, null), MusicCredit(guest, null))
                val expectedLinked = listOf(MusicCredit(linkedName, providerDestination))
                for (item in listOf(manifest.items.single { it.track.id == ownedTrack }.track.musicItem(),
                    library.detail(MusicKind.TRACK, ownedTrack), library.albumTracks(ownerAlbum).items.single())) {
                    val credits = item.artists.map(Artist::musicCredit)
                    assertEquals(expectedManual, credits)
                    assertEquals(AlbumArtist(owner, ownerName), item.albumArtist)
                    assertEquals(MusicCredit("$ownerName · Album artist", manualDestination), albumArtistAction(item.albumArtist, credits))
                    val albumDestination = MusicDestination.Detail(MusicKind.ALBUM, ownerAlbum)
                    assertEquals(albumDestination, albumCredit(item.albumName, item.albumId)?.destination)
                    assertEquals(item.albumName, library.detail(albumDestination.kind, albumDestination.id).name)
                }
                for (item in listOf(manifest.items.single { it.track.id == linkedTrack }.track.musicItem(),
                    library.detail(MusicKind.TRACK, linkedTrack), library.albumTracks(linkedAlbum).items.single())) {
                    val credits = item.artists.map(Artist::musicCredit)
                    assertEquals(expectedLinked, credits)
                    assertEquals(AlbumArtist(linkedArtist, linkedName), item.albumArtist)
                    assertNull(albumArtistAction(item.albumArtist, credits))
                    assertEquals(linkedAlbum, item.albumId)
                }
                for ((destination, name, albumId) in listOf(
                    Triple(manualDestination, descriptor.string("ownerArtistName"), descriptor.string("ownerAlbumId")),
                    Triple(providerDestination, descriptor.string("linkedArtistName"), descriptor.string("linkedAlbumId")),
                )) {
                    val artist = library.detail(destination.kind, destination.id)
                    assertEquals(destination.id, artist.id)
                    assertEquals(name, artist.name)
                    assertEquals(listOf(albumId), library.artistAlbums(destination.id).items.map { it.id })
                }
            }
            verified = true
        } finally {
            scope.cancel()
            process.outputStream.close()
            val graceful = process.waitFor(20, TimeUnit.SECONDS)
            if (!graceful) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            if (verified) {
                assertTrue("Go fixture did not shut down after EOF", graceful)
                assertEquals(0, process.exitValue())
            }
        }
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
}
