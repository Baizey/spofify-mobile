package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.cache.*
import dev.spofify.mobile.core.http.OkHttpAuthApiFactory
import dev.spofify.mobile.core.offline.*
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.feature.personal.PlaylistDetailState
import dev.spofify.mobile.feature.personal.PlaylistSong
import dev.spofify.mobile.feature.library.forRows
import dev.spofify.mobile.feature.personal.activatePlaylistRow
import dev.spofify.mobile.feature.personal.canQueuePlaylistRow
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Uses pinned Go's real HTTP, account socket and media; Android decoding and UI are not exercised. */
class AccountPersonalGoFixtureTest {
    @get:Rule val folder = TemporaryFolder()

    private class FixtureAudio : AudioExecutor {
        override val observations = emptyFlow<AudioObservation>()
        private var facts = AudioFacts()
        override fun facts() = facts
        override fun pause() { facts = facts.copy(isPlaying = false) }
        override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double) = error("Use guarded execute")
        override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double,
            desiredPlaying: Boolean, isAuthorized: () -> Boolean): AudioResult {
            if (!isAuthorized()) return AudioResult.REJECTED
            facts = AudioFacts(binding, elapsed, duration = track?.duration ?: 0.0, isPlaying = desiredPlaying)
            return AudioResult.OK
        }
    }

    /** Both clients run on the same serialized test looper, but use distinct real sockets and caches. */
    private suspend fun verifyLayoutAndPlaylistPlayback(sessions: SessionRepository, grant: OnlineGrant, scope: CoroutineScope,
        source: AccountPersonalSource, channel: AccountChannel, reference: PlaybackTrackReference, context: PlaybackContext): PlaylistLayout {
        val peer = AccountPersonalSource(folder.newFolder("peer"), grant.identity, sessions, scope,
            monotonicMs = { System.nanoTime() / 1_000_000 })
        val socket = AccountChannel(sessions.playbackTransport(grant.identity), FixtureAudio(), scope)
        peer.attach(socket)
        val layoutChange = CompletableDeferred<JsonObject>()
        val playedChange = CompletableDeferred<JsonObject>()
        val listener = socket.onPersonal { update, _ ->
            val change = update?.get("change")?.jsonObject ?: return@onPersonal
            if ("layout" in change) layoutChange.complete(change)
            if ("playlistPlayedAt" in change) playedChange.complete(change)
        }
        socket.connect("Peer", "fixture-peer", grant)
        try {
            val initial = peer.replica.view.first { it.connected }
            assertEquals(PlaylistLayout(), initial.layout)
            assertTrue(initial.playlistPlayedAt.isEmpty())
            val folderRow = PlaylistLayoutRow("f:" + "a".repeat(32), 0, "Sunday 🎵")
            val proposal = PlaylistLayout(rows = listOf(folderRow, PlaylistLayoutRow("p:${context.id}", 1)))
            val confirmed = proposal.copy(revision = 1)
            val conflict = CompletableDeferred<JsonObject>()
            channel.onPersonal { update, _ -> update?.get("snapshot")?.let { conflict.complete(it.jsonObject) } }.use {
                // The second command leaves before the first echo, hence races on revision zero.
                assertTrue(source.command(PersonalIntent("setPlaylistLayout", layout = proposal)))
                assertTrue(source.command(PersonalIntent("setPlaylistLayout", layout = PlaylistLayout())))
                assertEquals(confirmed, Json.decodeFromJsonElement<PlaylistLayout>(conflict.await().getValue("layout")))
            }
            assertTrue(source.replica.view.value.connected)
            assertEquals(confirmed, source.replica.view.value.layout)
            assertEquals(setOf("layout"), layoutChange.await().keys)
            val broadcast = peer.replica.view.first { it.layout.revision > 0 }
            assertEquals(confirmed, broadcast.layout)
            assertTrue(broadcast.playlistPlayedAt.isEmpty())
            assertTrue(channel.playTrack(reference, context))
            val playing = channel.state.first { it.localOutput && it.isPlaying && it.current?.let { row ->
                row.entryId == reference.entryId && isPublishedQueueKey(row.key)
            } == true }
            val entries = source.replica.snapshots.value.details.getValue(context.id).rows.map { it.id }
            assertEquals(entries, playing.queue.map { it.entryId })
            assertTrue(playing.queue.all { isPublishedQueueKey(it.key) })
            assertEquals(1, playing.snapshot!!.state.position)
            val followed = socket.state.first { it.current?.key == playing.current?.key }
            assertEquals(playing.queue, followed.queue)
            assertEquals(1, followed.snapshot!!.state.position)
            val played = source.replica.view.first { context.id in it.playlistPlayedAt }.playlistPlayedAt
            assertEquals(setOf(context.id), played.keys)
            assertTrue(played.getValue(context.id) > 1_000_000_000_000L)
            assertEquals(setOf("playlistPlayedAt"), playedChange.await().keys)
            assertEquals(played, peer.replica.view.first { it.playlistPlayedAt.isNotEmpty() }.playlistPlayedAt)
            socket.connect("Peer", "fixture-peer", grant)
            assertFalse(peer.replica.view.value.connected)
            assertFalse(peer.command(PersonalIntent("setPlaylistLayout", layout = confirmed)))
            val reconnected = peer.replica.view.first { it.connected }
            assertEquals(confirmed, reconnected.layout)
            assertEquals(played, reconnected.playlistPlayedAt)
            assertTrue(peer.command(PersonalIntent("clearHistory")))
            assertEquals(confirmed, source.replica.view.first { it.playlistPlayedAt.isEmpty() }.layout)
            return confirmed
        } finally {
            listener.close()
            peer.attach(null)
            socket.close()
        }
    }

    @Test(timeout = 90_000)
    fun productionClientsPreserveSavedOccurrencesAcrossFailedRefreshAndOfflineReopen() = runBlocking {
        val executable = System.getenv("SPOFIFY_GO_FIXTURE_BIN")
        assumeTrue("Run scripts/test-current-go-offline.sh to build the pinned fixture", !executable.isNullOrEmpty())
        val fixtureRoot = Files.createDirectory(folder.root.toPath().resolve("go"),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))).toRealPath()
        val errors = File(folder.root, "go-stderr")
        val port = (System.getenv("SPOFIFY_GO_FIXTURE_PORT") ?: "0").toInt().also { require(it in 0..65535) }
        val revision = requireNotNull(System.getenv("SPOFIFY_GO_FIXTURE_REVISION"))
        require(revision.matches(Regex("[0-9a-f]{40}")))
        val process = ProcessBuilder(executable!!, "--parity", "--root", fixtureRoot.toString(), "--listen", "127.0.0.1:$port")
            .redirectError(errors).start()
        // The real controller/source each use one looper. An executor models that here without Android APIs.
        java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { looper ->
            val scope = CoroutineScope(SupervisorJob() + looper)
            var verified = false
            try {
                val ready = Json.parseToJsonElement(checkNotNull(process.inputStream.bufferedReader().readLine()) {
                    "Pinned Go fixture exited before its ready descriptor: ${errors.readText().trim()}"
                }).jsonObject
                fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
                assertEquals("ready", ready.string("event"))
                assertEquals(revision, ready.string("sourceRevision"))
                val origin = ready.string("origin").also {
                    val uri = URI(it)
                    require(uri.scheme == "http" && uri.host == "127.0.0.1" && uri.port in 1..65535 &&
                        uri.userInfo == null && uri.path.isEmpty() && uri.query == null && uri.fragment == null)
                }
                val targets = ready.getValue("targets").jsonArray.map { it.jsonObject }
                val manual = targets.single { it["playlistKind"]?.jsonPrimitive?.content == "manual" }.string("id")
                val derived = targets.single { it["playlistKind"]?.jsonPrimitive?.content == "derived" }.string("id")
                val trackIds = ready.getValue("trackIds").jsonArray.map { it.jsonPrimitive.content }
                val duplicate = ready.string("duplicateTrackId")
                val missingFile = ready.string("missingFileTrackId")
                val expected = listOf(duplicate, duplicate) + trackIds.filterNot { it == ready.string("metadataOnlyTrackId") }
                val parity = ready.getValue("parity").jsonObject
                val complete = parity.string("completePlaylistId")
                val displayOnly = parity.string("displayOnlyTrackId")
                val expectedCredit = PersonalArtist("", parity.string("displayOnlyArtistName"))
                val completeIds = parity.getValue("completeTrackIds").jsonArray.map { it.jsonPrimitive.content }
                assertEquals(listOf(duplicate, duplicate, displayOnly), completeIds)
                val login = object : LoginStore {
                    override fun read(): RememberedLogin? = null
                    override fun write(value: RememberedLogin) = Unit
                }
                val sessions = SessionRepository(object : SessionStore {
                    override fun read(): StoredSession? = null
                    override fun write(value: StoredSession?) = Unit
                }, login, OkHttpAuthApiFactory(), scope, manualOfflineStore = object : ManualOfflineStore {
                    private var offline = false
                    override fun read() = offline
                    override fun write(enabled: Boolean) { offline = enabled }
                })
                val cacheDir = folder.newFolder("personal")
                val blobDir = folder.newFolder("audio")
                val stamp = AtomicLong(1000)
                val clock = object : Clock() {
                    override fun getZone() = ZoneOffset.UTC
                    override fun withZone(zone: java.time.ZoneId): Clock = this
                    override fun instant(): Instant = Instant.ofEpochMilli(stamp.get())
                }
                withTimeout(35_000) {
                    sessions.start()
                    sessions.state.first { it is AuthState.SignedOut }
                    sessions.signIn(origin, ready.string("username"), ready.string("password"))
                    val grant = requireNotNull(sessions.onlineGrant.first { it != null })
                    val identity = grant.identity
                    assertEquals(ready.string("userId"), identity.accountId)
                    var wanted: Set<String>? = setOf(complete)
                    val source = withContext(looper) {
                        AccountPersonalSource(cacheDir, identity, sessions, scope, replica = AccountPersonalReplica(clock),
                            monotonicMs = { System.nanoTime() / 1_000_000 }, wantedOfflinePlaylists = { wanted })
                    }
                    val audio = FixtureAudio()
                    val channel = withContext(looper) {
                        AccountChannel(sessions.playbackTransport(identity), audio, scope,
                            canPlaySharedPlaylist = source.replica::canPlaySharedPlaylist,
                            canRevalidateManualOccurrence = source.replica::canRevalidateManualOccurrence).also {
                            source.attach(it)
                            it.connect("Android JVM fixture", "fixture-jvm", grant)
                        }
                    }
                    val initial = source.replica.view.first { it.connected }
                    assertEquals(setOf(manual, derived, complete), initial.playlists.map { it.id }.toSet())
                    assertTrue(initial.recent.isEmpty())
                    assertTrue(initial.details.isEmpty())
                    val watches = withContext(looper) {
                        source.availability(true, emptySet())
                        listOf(source.watch(manual), source.watch(derived), source.watch(complete))
                    }
                    val detail = source.replica.snapshots.first { it.details.keys.containsAll(listOf(manual, derived, complete)) }.details
                    for (id in listOf(manual, derived)) {
                        val rows = detail.getValue(id).rows
                        assertEquals(expected, rows.map { it.track.id })
                        assertEquals(rows.size, rows.map { it.id }.toSet().size)
                        assertEquals(rows.indices.map(Int::toLong), rows.map { it.position })
                    }
                    val completeRows = detail.getValue(complete).rows
                    assertEquals(completeIds, completeRows.map { it.track.id })
                    val duration = initial.playlists.single { it.id == complete }.durationMs
                    assertTrue(duration > 0)
                    assertEquals(completeRows.sumOf { it.track.durationMs }, duration)
                    assertEquals(listOf(expectedCredit), completeRows.last().track.artists)
                    val chosen = completeRows[1]
                    val reference = PlaybackTrackReference(chosen.track.id, entryId = chosen.id)
                    val context = PlaybackContext("playlist", complete, name = "Synthetic Complete Duplicates")
                    val confirmedLayout = withContext(looper) {
                        assertTrue(source.replica.canPlaySharedPlaylist(complete))
                        assertTrue(source.replica.canPlaySharedPlaylist(derived))
                        verifyLayoutAndPlaylistPlayback(sessions, grant, scope, source, channel, reference, context)
                    }
                    assertEquals(detail, source.replica.snapshots.value.details)

                    // Model the available playback socket preceding its personal snapshot. Cached
                    // membership (including duplicate IDs) already exists, but live personal edits
                    // and downloads are not confirmed. No local audio has been downloaded yet.
                    val cachedFirst = completeRows.first()
                    withContext(looper) {
                        source.attach(null)
                        val view = source.replica.view.value
                        assertFalse(view.connected)
                        assertFalse(source.replica.canPlaySharedPlaylist(complete))
                        assertTrue(PlayerPresentation(channel.state.value).onlineReady)
                        val cachedRows = view.details.getValue(complete).rows.map {
                            PlaylistSong(it.id, it.position, it.track, entryId = it.id)
                        }
                        val state = PlaylistDetailState(view.playlists.single { it.id == complete }, cachedRows, context,
                            canRevalidateOnlineRow = complete in view.revalidatableManualPlaylistIds)
                        val onlinePlayer = PlayerPresentation(channel.state.value).forRows()
                        assertNull(activatePlaylistRow(state, cachedRows.first(), onlinePlayer,
                            downloaded = false, play = channel::playTrack, openDetails = { error("Not a playback submission") }))
                        assertTrue(canQueuePlaylistRow(state, cachedRows[1], onlinePlayer, downloaded = false))
                        assertFalse(channel.playCollection(context))
                        assertFalse(channel.playCollection(context, shuffle = true))
                        assertFalse(channel.queueCollection(context))
                        assertFalse(channel.playTrack(reference.copy(entryId = "not-a-cached-entry"), context))
                    }
                    channel.state.first { it.current?.let { row -> row.entryId == cachedFirst.id && isPublishedQueueKey(row.key) } == true }
                    assertEquals(completeRows.map { it.id }, channel.state.value.queue.map { it.entryId })
                    sessions.audio(identity, cachedFirst.track.id, 0, 4).use {
                        assertEquals("RIFF", it.input.readNBytes(4).decodeToString())
                    }
                    withContext(looper) { assertTrue(channel.queueTrack(reference, context)) }
                    channel.state.first { view -> view.queue.count { it.entryId == chosen.id && isPublishedQueueKey(it.key) } == 2 }
                    withContext(looper) {
                        source.attach(channel)
                        assertTrue(channel.syncPersonal())
                    }
                    source.replica.view.first { it.connected }
                    stamp.addAndGet(300_001)
                    withContext(looper) { source.refreshAccount(); source.refreshAccount() }
                    // Account sync also refreshes each stale watch. Don't race the individual detail replies.
                    val refreshed = source.replica.snapshots.first { snapshot ->
                        snapshot.listsAt == stamp.get() && snapshot.recentAt == stamp.get() &&
                            detail.keys.all { snapshot.details[it]?.refreshedAt == stamp.get() }
                    }
                    assertEquals(detail.mapValues { it.value.copy(refreshedAt = stamp.get()) }, refreshed.details)
                    val row = detail.getValue(manual).rows[1]
                    val store = MusicBlobStore(blobDir, freeBytes = { Long.MAX_VALUE })
                    val media = OfflineClient(sessions, identity)
                    val key = SongKey(MusicOwner(identity.origin, identity.accountId), row.track.id)
                    val ref = OfflineCollectionRef(OfflineCollectionKind.PLAYLIST, complete)
                    // Wire control with no session: Mobile's production client won't admit this request.
                    withContext(Dispatchers.IO) {
                        val connection = URI("$origin/api/me/offline/v1/playlists/$complete/manifest").toURL()
                            .openConnection() as HttpURLConnection
                        try {
                            connection.connectTimeout = 2_000
                            connection.readTimeout = 2_000
                            connection.instanceFollowRedirects = false
                            connection.setRequestProperty("Origin", origin)
                            assertEquals(401, connection.responseCode)
                        } finally { connection.disconnect() }
                    }
                    suspend fun expectNotFound(action: suspend () -> Any) {
                        val failure = runCatching { action() }.exceptionOrNull() as OfflineException
                        assertEquals(404, failure.status)
                        assertEquals(OfflineFailure.NOT_FOUND, failure.failure)
                    }
                    expectNotFound { media.manifest(ref.copy(id = ready.string("otherPlaylistId"))) }
                    expectNotFound { media.prepareMedia(missingFile) }
                    for (id in listOf(manual, derived)) {
                        val manifest = media.manifest(ref.copy(id = id))
                        assertEquals(expected, manifest.items.map { it.track.id })
                        assertEquals(expected.indices.map(Int::toLong), manifest.items.map { it.position })
                        assertEquals(expected.size, manifest.items.map { it.occurrenceId }.toSet().size)
                        assertEquals(expected.size.toLong(), manifest.recordedAudioTotal)
                    }
                    val playlistDir = folder.newFolder("saved-playlists")
                    val playlistStore = MusicBlobStore(playlistDir, freeBytes = { Long.MAX_VALUE })
                    val prepared = mutableListOf<OfflineMediaDescriptor>()
                    val opened = mutableListOf<String>()
                    val repository = OfflinePlaylistRepository(playlistStore, key.owner, media::manifest,
                        { track -> media.prepareMedia(track).also(prepared::add) }) { descriptor ->
                        opened.add(descriptor.trackId)
                        sessions.versionedAudio(identity, descriptor)
                    }
                    val observation = scope.launch { repository.observeCommitted().collect(source::offlineMembership) }
                    val progress = mutableListOf<OfflinePlaylistProgress>()
                    val saved = sessions.withOnlineGrant(grant) {
                        repository.refresh(complete, 3, progress::add, commit = { sessions.publishIfCurrent(grant, it) }) {
                            sessions.onlineGrant.value === grant
                        }
                    }
                    assertEquals(completeIds, saved.items.map { it.track.id })
                    assertEquals(completeRows.map { it.id }, saved.items.map { it.occurrenceId })
                    assertEquals(listOf(expectedCredit), saved.items.last().track.artists)
                    assertEquals(listOf(0, 2, 3), progress.map { it.verified })
                    assertTrue(progress.all { it.total == 3 })
                    assertEquals(completeIds.distinct(), prepared.map { it.trackId })
                    assertEquals(completeIds.distinct(), opened)
                    val known = ready.getValue("media").jsonObject
                    val descriptorA = prepared.first()
                    assertEquals(known.string("sha256"), descriptorA.sha256)
                    assertEquals(known.string("mediaVersion"), descriptorA.mediaVersion)
                    assertEquals(known.string("downloadUrl"), descriptorA.downloadPath)
                    assertEquals(known.getValue("byteLength").jsonPrimitive.long, descriptorA.byteLength)
                    assertEquals("audio/wav", descriptorA.contentType)
                    withContext(looper) { source.persistPlaylistForDownload(manual, row.id, row.track.id, grant) }
                    withContext(Dispatchers.IO) {
                        sessions.withOnlineGrant(grant) {
                            store.download(key, row.track.name, 3, { sessions.onlineGrant.value === grant },
                                { media.prepareMedia(row.track.id) }, { sessions.publishIfCurrent(grant, it) }) { descriptor, consume ->
                                sessions.versionedAudio(identity, descriptor).use { consume(it.input) }
                            }
                        }
                    }
                    assertTrue(store.songs.value.single().direct)

                    // Exercise the production remove delta and scoped repair, not just startup order.
                    val manualBefore = detail.getValue(manual)
                    val removed = manualBefore.rows.first()
                    val survivors = manualBefore.rows.drop(1)
                    withContext(looper) {
                        watches[1].close() // Keep the last accepted derived rows; do not fetch a new materialization here.
                        assertTrue(source.command(PersonalIntent("removeEntry", playlistId = manual, entryId = removed.id)))
                    }
                    val repaired = source.replica.snapshots.first { snapshot ->
                        snapshot.details[manual]?.let { it.revision > manualBefore.revision && it.refreshedAt != null } == true
                    }.details.getValue(manual)
                    assertEquals(survivors.map { it.id }, repaired.rows.map { it.id })
                    assertEquals(survivors.indices.map(Int::toLong), repaired.rows.map { it.position })
                    assertEquals(1L, repaired.rows[1].position) // Former slot 2 is now the second visible duplicate.
                    withContext(looper) { source.persistPlaylistForDownload(manual, row.id, row.track.id, grant) }

                    // A raw non-owned probe is admitted only by this test transport, not Android UI.
                    // Verify Go returns the exact scoped missing envelope and still handles sync.
                    val foreign = ready.string("otherPlaylistId")
                    val missing = CompletableDeferred<JsonObject>()
                    val listener = withContext(looper) {
                        channel.onPersonal { update, _ -> if (update?.containsKey("missing") == true) missing.complete(update) }
                            .also {
                                assertTrue(channel.sendPersonal(buildJsonObject { put("type", "syncPlaylist"); put("playlistId", foreign) }))
                            }
                    }
                    try {
                        assertEquals(buildJsonObject { putJsonObject("missing") { put("playlistId", foreign) } }, missing.await())
                        stamp.addAndGet(300_001)
                        withContext(looper) { source.refreshAccount() }
                        source.replica.snapshots.first { snapshot -> snapshot.listsAt == stamp.get() }
                    } finally { withContext(looper) { listener.close() } }
                    // Advance live membership beyond the saved pin, then fail its attempted replacement.
                    withContext(looper) {
                        assertTrue(source.command(PersonalIntent("addEntry", playlistId = complete, trackId = missingFile)))
                    }
                    source.replica.snapshots.first { it.details[complete]?.rows?.lastOrNull()?.track?.id == missingFile }
                    withContext(looper) {
                        assertTrue(source.command(PersonalIntent("removeEntry", playlistId = complete, entryId = completeRows.first().id)))
                    }
                    val changed = source.replica.snapshots.first { snapshot ->
                        snapshot.details[complete]?.let { it.hasContinuity && it.rows.map { row -> row.track.id } ==
                            listOf(duplicate, displayOnly, missingFile) } == true
                    }.details.getValue(complete)
                    source.replica.view.first { it.details[complete]?.rows == changed.rows }
                    withContext(looper) { source.persistPlaylistForDownload(complete, chosen.id, chosen.track.id, grant) }
                    expectNotFound {
                        sessions.withOnlineGrant(grant) {
                            repository.refresh(complete, 3, commit = { sessions.publishIfCurrent(grant, it) }) {
                                sessions.onlineGrant.value === grant
                            }
                        }
                    }
                    assertEquals(completeIds.distinct(), opened) // No replay or retransfer of verified tracks.
                    assertEquals(saved, repository.select(complete))
                    // The separate direct-download store has no previous pin to preserve. Its first
                    // playlist attempt fails on the same missing file without unpublishing A.
                    val firstPin = OfflinePlaylistRepository(store, key.owner, media::manifest, media::prepareMedia) {
                        sessions.versionedAudio(identity, it)
                    }
                    expectNotFound {
                        sessions.withOnlineGrant(grant) {
                            firstPin.refresh(complete, 3, commit = { sessions.publishIfCurrent(grant, it) }) {
                                sessions.onlineGrant.value === grant
                            }
                        }
                    }
                    assertNull(firstPin.select(complete))
                    assertTrue(firstPin.completeIds().first().isEmpty()) // Nothing to mark Saved.
                    sessions.setManualOffline(true)
                    withContext(looper) {
                        watches[0].close(); watches[2].close(); source.attach(null); channel.close()
                        source.availability(false, playlistStore.songs.value.map { it.key.id }.toSet())
                    }
                    assertNull(sessions.onlineGrant.value)
                    source.replica.view.first { it.details[complete]?.rows?.map { row -> row.id } == completeRows.map { it.id } }
                    assertEquals(changed, source.replica.snapshots.value.details[complete])
                    assertFalse(source.replica.canPlaySharedPlaylist(complete))
                    assertEquals(1, source.resolveCachedPlaylist(context, reference, completeIds.toSet())?.selectedIndex)
                    assertTrue(runCatching { media.manifest(ref) }.exceptionOrNull() is CancellationException)
                    val reopenedPlaylistStore = MusicBlobStore(playlistDir)
                    val reopenedPlaylistRepo = OfflinePlaylistRepository(reopenedPlaylistStore, key.owner, media::manifest,
                        media::prepareMedia) { sessions.versionedAudio(identity, it) }
                    val reopenedMembership = reopenedPlaylistRepo.observeCommitted().first()
                    assertEquals(saved, reopenedMembership.single())
                    assertEquals(saved, reopenedPlaylistRepo.select(complete))
                    assertEquals(2, playlistDir.listFiles()!!.count { it.extension == "blob" })
                    assertEquals(2, reopenedPlaylistStore.songs.value.size)
                    for (d in prepared) {
                        reopenedPlaylistStore.pin(SongKey(key.owner, d.trackId), downloadOnly = true) { true }!!.use { pin ->
                            val bytes = pin.open(0).use { it.input.readBytes() }
                            assertEquals(d.byteLength, bytes.size.toLong())
                            assertEquals(d.sha256, MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
                            assertEquals("RIFF", bytes.copyOfRange(0, 4).decodeToString())
                        }
                    }
                    assertEquals(completeIds.distinct(), opened)
                    observation.cancelAndJoin()
                    val reopenedStore = MusicBlobStore(blobDir)
                    val firstPinOnDisk = OfflinePlaylistRepository(reopenedStore, key.owner, media::manifest, media::prepareMedia) {
                        sessions.versionedAudio(identity, it)
                    }.observeCommitted().first()
                    assertTrue(firstPinOnDisk.isEmpty())
                    reopenedStore.pin(key, downloadOnly = true) { true }!!.use { pin ->
                        pin.open(0).use { assertTrue(it.input.readBytes().isNotEmpty()) }
                    }
                    assertNull(reopenedStore.pin(SongKey(key.owner, trackIds[1]), downloadOnly = true) { true })
                    val reopenedSource = withContext(looper) {
                        AccountPersonalSource(cacheDir, identity, sessions, scope, monotonicMs = { System.nanoTime() / 1_000_000 },
                            wantedOfflinePlaylists = { wanted }).also { it.availability(false, completeIds.toSet()) }
                    }
                    reopenedSource.replica.view.first { it.ready }
                    assertEquals(changed, reopenedSource.replica.snapshots.value.details[complete])
                    withContext(looper) {
                        assertNull(reopenedSource.resolveCachedPlaylist(context, reference, completeIds.toSet()))
                        reopenedSource.offlineMembership(reopenedMembership)
                    }
                    val reopened = reopenedSource.replica.view.value
                    assertFalse(reopened.connected)
                    assertEquals(confirmedLayout, reopened.layout)
                    assertTrue(reopened.playlistPlayedAt.getValue(complete) > 0)
                    assertEquals(completeRows.map { it.id }, reopened.details.getValue(complete).rows.map { it.id })
                    val selection = requireNotNull(reopenedSource.resolveCachedPlaylist(context, reference, completeIds.toSet()))
                    assertEquals(1, selection.selectedIndex)
                    assertEquals(chosen.id, selection.tracks[selection.selectedIndex].entryId)
                    withContext(looper) {
                        // Hold membership publication back: the preference has committed, the old pin is
                        // still displayed, and its audio is still shared/directly retained.
                        wanted = emptySet()
                        assertEquals(completeRows.map { it.id }, reopenedSource.replica.view.value.details.getValue(complete).rows.map { it.id })
                        val removedRef = PlaybackTrackReference(duplicate, entryId = completeRows.first().id)
                        assertNull(reopenedSource.resolveCachedPlaylist(context, removedRef, completeIds.toSet()))
                        val unpinned = requireNotNull(reopenedSource.resolveCachedPlaylist(context, reference, completeIds.toSet()))
                        assertEquals(0, unpinned.selectedIndex)
                        assertEquals(changed.rows.map { it.id }, unpinned.tracks.map { it.entryId })
                    }
                    val directIds = reopenedStore.songs.value.filter { it.offline }.map { it.key.id }.toSet()
                    assertEquals(setOf(duplicate), directIds)
                    withContext(looper) {
                        wanted = setOf(complete)
                        reopenedSource.offlineMembership(firstPinOnDisk)
                        reopenedSource.availability(false, directIds)
                        assertNull(reopenedSource.resolveCachedPlaylist(context,
                            PlaybackTrackReference(duplicate, entryId = completeRows.first().id), directIds))
                        val local = requireNotNull(reopenedSource.resolveCachedPlaylist(context, reference, directIds))
                        assertEquals(chosen.id, local.tracks[local.selectedIndex].entryId)
                        assertEquals(listOf(duplicate), reopenedSource.replica.view.value.details.getValue(complete).rows
                            .filter { it.track.hasAudio }.map { it.track.id })
                        reopenedSource.availability(false, completeIds.toSet())
                    }
                    for (id in listOf(manual, derived)) {
                        val rows = reopened.details.getValue(id).rows
                        val accepted = if (id == manual) repaired else detail.getValue(derived)
                        assertEquals(accepted.rows.map { it.track.id }, rows.map { it.track.id })
                        assertEquals(accepted.rows.map { it.id to it.position }, rows.map { it.id to it.position })
                        assertEquals(rows.count { it.track.id in completeIds }, rows.count { it.track.hasAudio })
                    }

                    // Lose B after a valid commit. Current audio completeness is not membership.
                    val b = prepared.single { it.trackId == displayOnly }
                    val missingBlob = playlistDir.listFiles()!!.filter { it.extension == "blob" }.single { file ->
                        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) } == b.sha256
                    }
                    Files.delete(missingBlob.toPath())
                    reopenedPlaylistStore.verifyDownloads(key.owner) { true }
                    assertNull(reopenedPlaylistStore.pin(SongKey(key.owner, displayOnly), downloadOnly = true) { true })
                    assertNull(reopenedPlaylistRepo.select(complete))
                    assertTrue(reopenedPlaylistRepo.completeIds().first().isEmpty()) // Not Saved while B is missing.
                    val degraded = reopenedPlaylistRepo.observeCommitted().first()
                    assertEquals(listOf(saved), degraded)
                    val survivingIds = reopenedPlaylistStore.songs.value.filter { it.offline }.map { it.key.id }.toSet()
                    assertEquals(setOf(duplicate), survivingIds)
                    withContext(looper) {
                        reopenedSource.offlineMembership(degraded)
                        reopenedSource.availability(false, survivingIds)
                        val retained = reopenedSource.replica.view.value.details.getValue(complete).rows
                        assertEquals(completeRows.map { it.id }, retained.map { it.id })
                        assertEquals(listOf(true, true, false), retained.map { it.track.hasAudio })
                        val second = requireNotNull(reopenedSource.resolveCachedPlaylist(context, reference, survivingIds))
                        assertEquals(1, second.selectedIndex)
                        assertEquals(chosen.id, second.tracks[second.selectedIndex].entryId)
                    }
                    val offlineStart = CompletableDeferred<String?>()
                    val offlineAudio = object : AudioExecutor by audio {
                        override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double,
                            desiredPlaying: Boolean, isAuthorized: () -> Boolean): AudioResult {
                            check(isAuthorized())
                            offlineStart.complete(track?.entryId)
                            return AudioResult.OK
                        }
                    }
                    val local = withContext(looper) {
                        AccountChannel(PlaybackTransport { _, _, _ -> error("Unexpected offline socket") }, offlineAudio, scope,
                            library = object : LocalPlaybackLibrary {
                                override fun resolve(track: PlaybackTrackReference?, context: PlaybackContext?) =
                                    context?.let { reopenedSource.resolveCachedPlaylist(it, track, survivingIds) }
                                override suspend fun hasAudio(track: PlaybackTrack, isAuthorized: () -> Boolean) =
                                    reopenedPlaylistStore.pin(SongKey(key.owner, track.id), downloadOnly = true, isAuthorized)
                                        ?.use { true } ?: false
                            }).also { local ->
                            local.setOffline(true)
                            val missingRef = PlaybackTrackReference(displayOnly, entryId = completeRows.last().id)
                            assertTrue(local.playTrack(missingRef, context)) // Selected, not verified or admitted for output.
                        }
                    }
                    val denied = local.state.first { it.playback?.error == "unavailable" }
                    assertEquals(completeRows.last().id, denied.current?.entryId)
                    assertFalse(offlineStart.isCompleted)
                    assertTrue(runCatching { sessions.audio(identity, displayOnly, 0, 4) }.exceptionOrNull() is CancellationException)
                    withContext(looper) { assertTrue(local.playTrack(reference, context)) }
                    assertEquals(chosen.id, offlineStart.await())
                    val playing = local.state.first { it.current?.entryId == chosen.id }
                    assertEquals(completeRows.map { it.id }, playing.queue.map { it.entryId })
                    assertEquals(1, playing.snapshot!!.state.position)
                    withContext(looper) { local.close() }
                }
                verified = true
            } finally {
                scope.coroutineContext.job.cancelAndJoin()
                process.outputStream.close()
                // Go grants its own socket/HTTP shutdown up to 15 seconds; allow for its
                // shutdown budget rather than killing a still-cleaning process first.
                if (!process.waitFor(20, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    process.waitFor(5, TimeUnit.SECONDS)
                    if (verified) fail("Go fixture did not stop after closing its owned stdin")
                } else if (verified) {
                    assertEquals("Go fixture must exit cleanly", 0, process.exitValue())
                    val stopped = Json.parseToJsonElement(errors.readLines().last()).jsonObject
                    assertEquals(JsonPrimitive("stopped"), stopped["event"])
                    assertEquals(JsonPrimitive(true), stopped["clean"])
                    assertEquals(JsonPrimitive(revision), stopped["sourceRevision"])
                    assertEquals(JsonPrimitive(true), stopped["stateRetained"])
                }
            }
        }
    }
}
