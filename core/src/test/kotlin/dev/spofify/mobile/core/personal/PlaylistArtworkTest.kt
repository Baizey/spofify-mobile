package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.http.OkHttpAuthApiFactory
import dev.spofify.mobile.core.http.loopbackServer
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

class PlaylistArtworkTest {
    @get:Rule val folder = TemporaryFolder()
    private val summary = PersonalPlaylistSummary("p", "Night", "", PersonalPlaylistKind.MANUAL, PersonalCountState.EXACT,
        0, 0, PersonalPlaylistCapabilities(true, true, false, true, false, true, true), 1, "", "")
    private val replica = AccountPersonalReplica().apply {
        restore(PersonalCacheSnapshot())
        receiveSnapshot(PersonalSnapshot(listOf(summary), emptyList()))
    }
    private val cover = PlaylistArtworkRequest("p", 1, PlaylistArtworkSlot.COVER)
    private val banner = cover.copy(slot = PlaylistArtworkSlot.BANNER)
    private val server = loopbackServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cookie = "spofify_session=fixture; Path=/; HttpOnly; Expires=Tue, 01 Jan 2030 00:00:00 GMT"
    private val sessions = SessionRepository(object : SessionStore {
        override fun read(): StoredSession? = null
        override fun write(value: StoredSession?) = Unit
    }, object : LoginStore {
        override fun read(): RememberedLogin? = null
        override fun write(value: RememberedLogin) = Unit
    }, OkHttpAuthApiFactory(), scope, manualOfflineStore = object : ManualOfflineStore {
        override fun read() = false
        override fun write(enabled: Boolean) = Unit
    })

    private fun session(account: String) = MockResponse().setHeader("Content-Type", "application/json")
        .setHeader("Set-Cookie", cookie)
        .setBody("""{"accountId":"$account","username":"fixture","role":"user","csrfToken":"csrf"}""")
    private fun png(slot: PlaylistArtworkSlot) = ByteArrayOutputStream().use { out ->
        ImageIO.write(BufferedImage(slot.width, slot.height, BufferedImage.TYPE_INT_RGB), "png", out)
        out.toByteArray()
    }
    private fun image(bytes: ByteArray) = MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(bytes))
    private fun next() = requireNotNull(server.takeRequest(3, TimeUnit.SECONDS))
    private fun cache(grant: OnlineGrant) = PlaylistArtworkCache(folder.root, grant.identity, sessions, replica)
    private suspend fun login(account: String): OnlineGrant {
        server.enqueue(session(account))
        server.enqueue(session(account))
        sessions.signIn(server.url("/").toString(), "fixture", "test")
        val grant = withTimeout(5_000) { sessions.onlineGrant.first { it != null } }!!
        assertEquals("/api/auth/login", next().path)
        assertEquals("/api/auth/session", next().path)
        return grant
    }

    @Before fun start() = runBlocking {
        server.start()
        sessions.start()
        withTimeout(5_000) { sessions.state.first { it is AuthState.SignedOut } }
        Unit
    }
    @After fun close() { scope.cancel(); server.shutdown() }

    @Test fun independentSlotsSurviveReopenAndOrdinaryEditsButNotAnArtworkChange() = runBlocking {
        val grant = login("first")
        val art = cache(grant)
        assertNull(art.load(cover.copy(revision = 0), grant))
        val initial = summary.copy(artworkRevision = 1)
        replica.receiveChange(PersonalChange(playlist = initial))
        val bytes = png(cover.slot)
        server.enqueue(image(bytes))
        server.enqueue(MockResponse().setResponseCode(204))
        assertArrayEquals(bytes, art.load(cover, grant))
        assertNull(art.load(banner, grant))
        for (slot in listOf("cover", "banner")) {
            val request = next()
            assertEquals("GET", request.method)
            assertEquals("/api/me/playlists/p/artwork/1/$slot", request.path)
            assertEquals("spofify_session=fixture", request.getHeader("Cookie"))
        }
        val renamed = initial.copy(revision = 2, name = "Evening")
        replica.receiveChange(PersonalChange(playlist = renamed))
        val reopened = cache(grant)
        reopened.prune()
        assertArrayEquals(bytes, reopened.load(cover, grant))
        assertNull(reopened.load(banner, grant))
        sessions.setManualOffline(true)
        assertArrayEquals(bytes, cache(grant).load(cover, null))
        replica.receiveChange(PersonalChange(playlist = renamed.copy(artworkRevision = 2)))
        reopened.prune()
        assertTrue(folder.root.walk().none { it.isFile })
        val fresh = banner.copy(revision = 2)
        assertNull(reopened.load(cover, null))
        assertNull(reopened.load(fresh, null))
        assertEquals(4, server.requestCount)
        server.enqueue(session("first"))
        sessions.setManualOffline(false)
        val returned = withTimeout(5_000) { sessions.onlineGrant.first { it != null } }!!
        assertEquals("/api/auth/session", next().path)
        val wide = png(banner.slot)
        server.enqueue(image(wide))
        assertArrayEquals(wide, reopened.load(fresh, returned))
        assertEquals("/api/me/playlists/p/artwork/2/banner", next().path)
    }

    @Test fun statusAndMalformedResponsesAreNotNegativeCacheEntries() = runBlocking {
        val grant = login("first")
        val art = cache(grant)
        replica.receiveChange(PersonalChange(playlist = summary.copy(artworkRevision = 1)))
        val valid = png(cover.slot)
        val corrupt = valid.clone().apply { this[size / 2] = (this[size / 2].toInt() xor 1).toByte() }
        val invalidLength = valid.clone().apply { this[33] = 0x7f }
        for (response in listOf(MockResponse().setResponseCode(404), image(png(banner.slot)), image(corrupt), image(invalidLength),
            image(valid).setHeader("Content-Type", "image/jpeg"), image(valid.copyOf(cover.slot.maxBytes + 1)))) {
            server.enqueue(response)
            assertNull(art.load(cover, grant))
            assertTrue(folder.root.walk().none { it.isFile })
        }
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(image(valid))
        assertArrayEquals(valid, art.load(cover, grant))
        folder.root.walk().single { it.isFile }.writeBytes(corrupt)
        assertNull(cache(grant).load(cover, null))
        server.enqueue(image(valid))
        assertArrayEquals(valid, cache(grant).load(cover, grant))
        assertEquals(11, server.requestCount)
    }

    @Test fun staleRepliesCannotPublishAcrossArtworkChangesOrSignOut() = runBlocking {
        val grant = login("first")
        val art = cache(grant)
        val bytes = png(cover.slot)
        replica.receiveChange(PersonalChange(playlist = summary.copy(artworkRevision = 1)))
        server.enqueue(image(bytes).setBodyDelay(500, TimeUnit.MILLISECONDS))
        val late = async(Dispatchers.IO) { art.load(cover, grant) }
        assertEquals("/api/me/playlists/p/artwork/1/cover", next().path)
        replica.receiveChange(PersonalChange(playlist = summary.copy(artworkRevision = 2)))
        assertNull(late.await())
        assertTrue(folder.root.walk().none { it.isFile })
        val current = cover.copy(revision = 2)
        server.enqueue(image(bytes))
        assertArrayEquals(bytes, art.load(current, grant))
        next()
        server.enqueue(image(png(banner.slot)).setBodyDelay(500, TimeUnit.MILLISECONDS))
        val retired = async(Dispatchers.IO) { art.load(banner.copy(revision = 2), grant) }
        assertEquals("/api/me/playlists/p/artwork/2/banner", next().path)
        server.enqueue(MockResponse().setResponseCode(204))
        sessions.signOut()
        assertEquals("/api/auth/logout", next().path)
        assertTrue(runCatching { retired.await() }.exceptionOrNull() is CancellationException)
        val other = login("second")
        assertNull(art.load(current, null))
        assertNull(cache(other).load(current, null))
        server.enqueue(MockResponse().setResponseCode(204))
        assertNull(cache(other).load(current, other))
        assertEquals("/api/me/playlists/p/artwork/2/cover", next().path)
        assertEquals(2, folder.root.walk().count { it.isFile })
    }
}
