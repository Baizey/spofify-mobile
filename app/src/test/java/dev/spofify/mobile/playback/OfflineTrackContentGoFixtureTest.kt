package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.cache.*
import dev.spofify.mobile.core.content.*
import dev.spofify.mobile.core.http.OkHttpAuthApiFactory
import dev.spofify.mobile.core.offline.*
import dev.spofify.mobile.core.playback.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Opt-in real Go fixture. The Media3 decoder is simulated; the client, cold account, ranges and store are real. */
class OfflineTrackContentGoFixtureTest {
    @get:Rule val folder = TemporaryFolder()

    @Test(timeout = 80_000)
    fun realBundlesSurviveSameDurationReplacementAndColdWorkOfflineWithoutNetwork() = runBlocking {
        val executable = System.getenv("SPOFIFY_GO_TRACK_CONTENT_FIXTURE_BIN")
        assumeTrue("Set SPOFIFY_GO_TRACK_CONTENT_FIXTURE_BIN to the pinned Go fixture", !executable.isNullOrEmpty())
        val revision = requireNotNull(System.getenv("SPOFIFY_GO_TRACK_CONTENT_FIXTURE_REVISION"))
        require(revision.matches(Regex("[0-9a-f]{40}")))
        val sandbox = Files.createDirectory(folder.root.toPath().resolve("go"),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))).toRealPath()
        val errors = File(folder.root, "fixture-stderr")
        val process = ProcessBuilder(executable!!, "--offline-track-content", "--parity", "--root", sandbox.toString(), "--listen", "127.0.0.1:0")
            .redirectError(errors).apply { environment()["SPOFIFY_OFFLINE_LYRICS"] = "1" }.start()
        try {
            java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { looper ->
                val scope = CoroutineScope(SupervisorJob() + looper)
                try {
                    withTimeout(55_000) {
                        val ready = Json.parseToJsonElement(requireNotNull(process.inputStream.bufferedReader().readLine()) {
                            "Pinned synthetic fixture did not start: ${errors.readText().trim()}"
                        }).jsonObject
                        assertEquals("ready", ready.text("event"))
                        assertEquals(revision, ready.text("sourceRevision"))
                        val origin = ready.text("origin").also {
                            val url = URI(it)
                            require(url.scheme == "http" && url.host == "127.0.0.1" && url.port in 1..65535 &&
                                url.path.isEmpty() && url.rawQuery == null && url.rawFragment == null && url.rawUserInfo == null)
                        }
                        val fixture = ready.getValue("offlineTrackContent").jsonObject
                        val id = fixture.text("trackId")
                        val plain = fixture.text("plainTrackId")
                        val playlist = ready.getValue("parity").jsonObject.text("completePlaylistId")
                        val credentials = MemorySession()
                        val online = SessionRepository(credentials, NoLogin, OkHttpAuthApiFactory(), scope)
                        online.start()
                        online.state.first { it is AuthState.SignedOut }
                        online.signIn(origin, ready.text("username"), ready.text("password"))
                        val identity = online.onlineGrant.first { it != null }!!.identity
                        val owner = MusicOwner(identity.origin, identity.accountId)
                        val key = SongKey(owner, id)
                        val api = OfflineClient(online, identity)
                        val original = api.prepareMedia(id)
                        val downloads = mutableListOf<TrackContentDownload>()
                        val client = TrackContentClient(online, identity) { downloads.add(it) }
                        val liveLyrics = client.lyrics(id)
                        assertTrue(liveLyrics.offlineTransferAllowed)
                        val liveWave = client.waveform(id)
                        val metadata = folder.newFolder("player-metadata")
                        val catalog = LocalMusicCatalog(metadata, identity) { emptySet() }
                        for (download in downloads) catalog.rememberPlayer(download) { it(); true }
                        val restoredMetadata = LocalMusicCatalog(metadata, identity) { emptySet() }
                        assertEquals(liveLyrics, restoredMetadata.savedLyrics(id))
                        assertEquals(liveWave, restoredMetadata.savedWaveform(id))
                        val path = folder.newFolder("music-store")
                        val store = MusicBlobStore(path)
                        var prepares = 0
                        val repo = OfflinePlaylistRepository(store, owner, api::manifest, { track ->
                            prepares++
                            api.prepareBundle(track).also { if (track == id) assertEquals(original, it.media) }
                        }) { online.versionedAudio(identity, it) }
                        val manifest = repo.refresh(playlist, 3) { true }
                        assertEquals(listOf(id, id, plain), manifest.items.map { it.track.id })
                        assertEquals(2, prepares)
                        assertEquals(manifest, repo.refresh(playlist, 3) { true })
                        assertEquals(2, prepares)
                        store.download(key, "Fixture", 3, { true }, { error("Shared verified audio must be reused") }, { it(); true }) { _, _ -> error("Already verified") }
                        fun recording(track: String) = requireNotNull(store.songs.value.single { it.key.id == track }.contentRecording)
                        val saved = recording(id)
                        val untimed = store.retainedContent(SongKey(owner, plain), recording(plain), true) { true }!!
                        assertEquals("Synthetic untimed lyrics", untimed.lyrics?.plainText)
                        val timed = store.retainedContent(key, saved, true) { true }!!
                        val waveform = requireNotNull(timed.waveform)
                        assertEquals("energy-u8-v1", waveform.algorithmVersion)
                        assertEquals(-24.75, waveform.integratedLoudnessLufs!!, 0.0)
                        assertEquals(listOf(100L, 600L), timed.lyrics!!.lines.map { it.startMs })
                        assertTrue(timed.lyrics!!.offlineTransferAllowed)
                        assertNotNull(timed.artwork)

                        fun fixturePath(field: String) = File(fixture.text(field)).toPath().toRealPath().also { require(it.startsWith(sandbox)) }
                        Files.move(fixturePath("replacementPath"), fixturePath("audioPath"), ATOMIC_MOVE, REPLACE_EXISTING)
                        val replacement = api.prepareBundle(id)
                        assertNotEquals(saved.sha256, replacement.media.sha256)
                        val changed = runCatching { online.versionedAudio(identity, original).close() }.exceptionOrNull() as AuthFailure
                        assertEquals(AuthFailure.Kind.UNAVAILABLE, changed.kind)

                        val calls = AtomicInteger()
                        val cold = SessionRepository(MemorySession(credentials.read()), NoLogin, AuthApiFactory {
                            calls.incrementAndGet()
                            error("Cold Work offline attempted transport creation")
                        }, scope, manualOfflineStore = object : ManualOfflineStore {
                            override fun read() = true
                            override fun write(enabled: Boolean) = Unit
                        })
                        cold.start()
                        val coldIdentity = (cold.state.first { it is AuthState.Authenticated } as AuthState.Authenticated).identity
                        assertEquals(owner, MusicOwner(coldIdentity.origin, coldIdentity.accountId))
                        assertNull(cold.onlineGrant.value)
                        val reopened = MusicBlobStore(path)
                        val coldRepo = OfflinePlaylistRepository(reopened, owner, { error("No manifest request offline") },
                            { error("No preparation offline") }, { error("No transfer offline") })
                        val savedManifest = requireNotNull(coldRepo.select(playlist))
                        assertEquals(manifest, savedManifest)
                        assertEquals(OfflinePlaylistKind.MANUAL, savedManifest.collection.playlistKind)
                        val collection = savedManifest.collection
                        val context = PlaybackContext("playlist", playlist, collection.name, collection.revision)
                        val savedRows = savedManifest.items.map { row ->
                            PlaybackTrack(row.track.id, row.track.name, emptyList(), "", "", 1.0, 0, 0, "", entryId = row.occurrenceId)
                        }
                        assertNotEquals(savedRows[0].entryId, savedRows[1].entryId)
                        val library = object : LocalPlaybackLibrary {
                            override fun resolve(track: PlaybackTrackReference?, context: PlaybackContext?): LocalPlaybackRows? {
                                if (context?.kind != "playlist" || context.id != playlist || track?.entryId == null) return null
                                val selected = savedRows.indexOfFirst { it.id == track.id && it.entryId == track.entryId }
                                return if (selected < 0) null else LocalPlaybackRows(savedRows, selected)
                            }
                            override suspend fun hasAudio(track: PlaybackTrack, isAuthorized: () -> Boolean) =
                                reopened.pin(SongKey(owner, track.id), downloadOnly = true, current = isAuthorized)?.use { true } ?: false
                        }
                        var facts = AudioFacts()
                        var installation = 0
                        val audio = object : AudioExecutor {
                            override val observations = emptyFlow<AudioObservation>()
                            override fun facts() = facts
                            override fun pause() { facts = facts.copy(isPlaying = false) }
                            override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double) =
                                execute(binding, track, elapsed, false) { true }
                            override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double,
                                desiredPlaying: Boolean, isAuthorized: () -> Boolean): AudioResult {
                                track ?: return AudioResult.OK
                                val source = AudioSourceOwner((++installation).toString(), track.id)
                                LocalMusicRanges(source, isAuthorized) { current ->
                                    MusicSourceChoice({ trackId -> reopened.pin(SongKey(owner, trackId), true, current) })
                                }.use { ranges ->
                                    ranges.open(source.key, 0).use { stream ->
                                        if (track.id == id) assertEquals(saved.sha256, sha(stream.input.readBytes()))
                                    }
                                    facts = AudioFacts(binding, 0.15, 1.0, desiredPlaying, localRecording = source.localRecording)
                                }
                                return AudioResult.OK
                            }
                        }
                        val channel = withContext(looper) {
                            AccountChannel(cold.playbackTransport(coldIdentity), audio, scope,
                                current = { cold.isCurrent(coldIdentity) }, library = library).also {
                                it.setOffline(true)
                                assertTrue(it.playTrack(PlaybackTrackReference(id, entryId = savedRows[0].entryId), context))
                            }
                        }
                        try {
                            val first = channel.state.first { it.localRecording == saved && it.isPlaying }
                            assertEquals(savedRows.map { it.entryId }, first.queue.map { it.entryId })
                            assertEquals(savedRows[0].entryId, first.current?.entryId)
                            val firstVisit = first.snapshot!!.state.occurrence!!.eventId
                            val clock = PlayerPresentation(first).savedLyricClock(saved)!!
                            assertEquals(1000L, clock.throughMs)
                            val restored = requireNotNull(reopened.retainedContent(key, saved, true) { true })
                            assertEquals(waveform, restored.waveform)
                            assertEquals(timed.lyrics!!.lines.first(), restored.lyrics!!.currentLine(clock.elapsedMs!!, clock.throughMs))
                            withContext(looper) { channel.next() }
                            val repeated = channel.state.first { it.localRecording == saved && it.isPlaying && it.snapshot?.state?.occurrence?.eventId != firstVisit }
                            assertEquals(id, repeated.current?.id)
                            assertEquals(savedRows[1].entryId, repeated.current?.entryId)
                            assertEquals(0, calls.get())
                        } finally { withContext(looper) { channel.close() } }

                        assertTrue(coldRepo.remove(playlist, 3) { true })
                        assertTrue(reopened.removeDownload(key, 3) { it(); true })
                        reopened.download(key, "Replacement", 3, { true }, { replacement }, { it(); true }) { media, consume ->
                            online.versionedAudio(identity, media).use { consume(it.input) }
                        }
                        assertNull(reopened.retainedContent(key, saved, true) { true })
                        reopened.pin(key, downloadOnly = true) { true }!!.use { pin ->
                            pin.open(0).use { assertEquals(replacement.media.sha256, sha(it.input.readBytes())) }
                        }
                        assertEquals(0, calls.get())
                    }
                } finally { scope.coroutineContext.job.cancelAndJoin() }
            }
        } finally {
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
        }
        Unit
    }

    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private class MemorySession(@Volatile private var value: StoredSession? = null) : SessionStore {
        override fun read() = value
        override fun write(value: StoredSession?) { this.value = value }
    }
    private object NoLogin : LoginStore {
        override fun read(): RememberedLogin? = null
        override fun write(value: RememberedLogin) = Unit
    }
}
