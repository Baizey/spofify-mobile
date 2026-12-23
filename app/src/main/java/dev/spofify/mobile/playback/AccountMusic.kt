package dev.spofify.mobile.playback

import android.annotation.SuppressLint
import android.app.Application
import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.cache.*
import dev.spofify.mobile.core.library.LibraryClient
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.offline.*
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.core.personal.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json

/** One local account and the existing verified blob inventory. Network jobs capture the exact
 * grant; manual offline playback requires a verified download. */
internal class AccountMusic(app: Application, private val identity: AccountIdentity, private val sessions: SessionRepository,
    private val storage: MusicStorage, private val cache: AutomaticMusicCache, private val scope: CoroutineScope,
    downloadAllowed: StateFlow<Boolean> = MutableStateFlow(true)) {
    private val owner = MusicOwner(identity.origin, identity.accountId)
    private fun storedIds(songs: List<StoredSong>) = songs.filter { it.key.owner == owner && it.offline }
        .mapTo(hashSetOf()) { it.key.id }
    // Keep the first verified inventory distinct from an unopened or failed store.
    private val ids = MutableStateFlow<Set<String>?>(null)

    /** Null means the account’s verified download inventory is unavailable, not empty. */
    fun hasDownloadedTrack(id: String): Boolean? {
        if (!sessions.isCurrent(identity)) return null
        val key = SongKey(owner, id)
        return storage.ready.value?.songs?.value?.any { it.key == key && it.offline }
    }

    val catalog = LocalMusicCatalog(java.io.File(app.noBackupFilesDir, "offline-v2"), identity,
        commit = { replace -> sessions.commitLocalIfCurrent(identity, replace) }) {
        storage.initialized.await()?.songs?.value?.let(::storedIds).orEmpty()
    }
    private val api = OfflineClient(sessions, identity)
    private val repository = scope.async {
        storage.initialized.await()?.let { OfflinePlaylistRepository(it, owner, api::manifest, api::prepareBundle) { media ->
            sessions.versionedAudio(identity, media)
        } }
    }
    private val ownerActive = sessions.state.map { (it as? AuthState.Authenticated)?.identity == identity }
        .stateIn(scope, SharingStarted.Eagerly, sessions.isCurrent(identity))
    val verifiedDownloads = combine(ownerActive, ids) { active, verified ->
        verified.takeIf { active && sessions.isCurrent(identity) }
    }.stateIn(scope, SharingStarted.Eagerly, null)
    private val preferences = app.getSharedPreferences("offline-v2-playlists", 0)
    private val preferenceKey = "${identity.origin.length}:${identity.origin}:${identity.accountId}"
    private val retryKey = "retry:$preferenceKey"
    val offlinePlaylists = PlaylistOfflinePreference(scope,
        read = { withContext(Dispatchers.IO) {
            val retries = preferences.getString(retryKey, null)?.let { Json.decodeFromString<Map<String, PlaylistRetry>>(it) }.orEmpty()
            preferences.getStringSet(preferenceKey, null).orEmpty().associateWith { retries[it] }
        } },
        persist = ::persistOfflinePlaylists,
        readComplete = { repository.await()?.complete().orEmpty() },
        remove = { id, current -> repository.await()?.remove(id, cache.options.value.cap, current) },
        readRetainedIds = { repository.await()?.retainedIds().orEmpty() },
        diagnostics = playlistDownloadDiagnostics,
    )
    private val completePlaylistIds: Flow<Set<String>> = flow {
        emitAll(repository.await()?.completeIds() ?: flowOf(emptySet()))
    }
    private val networkPolicy = combine(sessions.onlineGrant, cache.link) { grant, link ->
        grant to link.takeIf { grant?.identity == identity }
    }.distinctUntilChanged()
    val pendingDownloads = flow {
        val repo = repository.await()
        if (repo == null) emit(PlaylistWork.Idle)
        else emitAll(offlinePlaylists.work(repo.completeIds(), networkPolicy.map { it.second }))
    }
    private val playlistProgress = MutableStateFlow<Map<String, OfflinePlaylistProgress>>(emptyMap())
    val offlinePlaylistStatuses = combine(offlinePlaylists.wanted, completePlaylistIds, playlistProgress, offlinePlaylists.failed, ::playlistOfflineStatuses)
        .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    // The KTX edit helper discards commit's result; don't publish an unpersisted choice.
    @SuppressLint("UseKtx")
    private suspend fun persistOfflinePlaylists(pins: Map<String, PlaylistRetry?>) = withContext(Dispatchers.IO) {
        val deadlines = pins.filterValues { it != null }
        val editor = preferences.edit().putStringSet(preferenceKey, pins.keys)
        if (deadlines.isEmpty()) editor.remove(retryKey) else editor.putString(retryKey, Json.encodeToString(deadlines))
        ensureActive()
        val current = sessions.commitLocalIfCurrent(identity) {
            if (!editor.commit()) throw IOException("Offline preference unavailable")
        }
        if (!current) throw CancellationException("Playlist owner retired")
    }

    val personal = AccountPersonalSource(app.noBackupFilesDir, identity, sessions, scope,
        wantedOfflinePlaylists = { offlinePlaylists.wanted.value }, receiptNetwork = cache.link.map { it != null },
        submitReceipt = api::submitReceipt)
    private val localSources = MusicSources(catalog, catalog, personal, catalog.trackContent(ownerActive), true)
    private val onlinePlayback = MutableStateFlow(false)
    private val mutableSources = MutableStateFlow(localSources)
    val sources = mutableSources.asStateFlow()
    val quickAdd by lazy { PlaylistQuickAdd(personal, scope) }
    private val metadataVersion = MutableStateFlow(0L)
    val canManageDownloads = onlinePlayback.asStateFlow()
    val directDownloads: StateFlow<Set<String>> = flow {
        storage.initialized.await()?.let { store -> emitAll(store.songs.map { songs ->
            songs.filter { it.key.owner == owner && it.direct }.mapTo(hashSetOf()) { it.key.id }
        }) }
    }.stateIn(scope, SharingStarted.Eagerly, emptySet())
    val trackDownloads = MutableStateFlow<Set<String>>(emptySet())
    val retainedExtras: StateFlow<Map<String, StoredSong>> = flow {
        storage.initialized.await()?.let { store -> emitAll(store.songs.map { songs ->
            songs.filter { it.key.owner == owner && it.recording != null }.associateBy { it.key.id }
        }) }
    }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    suspend fun readRetainedContent(id: String, recording: MusicRecording, downloadOnly: Boolean, current: () -> Boolean): RetainedTrackContent? =
        withContext(Dispatchers.IO) {
            storage.ready.value?.retainedContent(SongKey(owner, id), recording, downloadOnly) {
                sessions.isCurrent(identity) && current() && (downloadOnly || !sessions.manualOffline.value)
            }
        }

    fun setPlaylistOffline(id: String, save: Boolean) {
        if (!save || onlinePlayback.value && personal.replica.canPlaySharedPlaylist(id)) offlinePlaylists.set(id, save)
    }

    fun download(track: PersonalTrack, playlistId: String, occurrenceId: String, failure: () -> Unit) {
        if (!personal.replica.canPlaySharedPlaylist(playlistId)) return
        val grant = sessions.onlineGrant.value?.takeIf { it.identity == identity && onlinePlayback.value } ?: return
        if (track.id in trackDownloads.value) return
        trackDownloads.update { it + track.id }
        scope.launch {
            try {
                val store = storage.initialized.await() ?: error("Download storage unavailable")
                sessions.withOnlineGrant(grant) {
                    personal.persistPlaylistForDownload(playlistId, occurrenceId, track.id, grant)
                    catalog.rememberTracks(listOf(LocalTrackMetadata.Personal(track)), sessions.catalogCommit(grant))
                    withContext(Dispatchers.IO) {
                        val job = coroutineContext.job
                        store.download(SongKey(owner, track.id), track.name, cache.options.value.cap,
                            { job.isActive && sessions.onlineGrant.value === grant }, { api.prepareBundle(track.id) },
                            commit = { publish ->
                                var committed = false
                                sessions.publishIfCurrent(grant) {
                                    if (job.isActive) { publish(); committed = true }
                                }
                                committed
                            }) { media, consume ->
                            sessions.versionedAudio(identity, media).use { consume(it.input) }
                        }
                    }
                }
                metadataVersion.value++
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (sessions.isCurrent(identity)) failure() }
            finally { trackDownloads.update { it - track.id } }
        }
    }

    fun verifyDownloads() {
        scope.launch(Dispatchers.IO) {
            storage.initialized.await()?.verifyDownloads(owner) { sessions.isCurrent(identity) }
        }
    }

    fun removeDownload(id: String, failure: () -> Unit) {
        scope.launch {
            try {
                val store = storage.initialized.await() ?: error("Download storage unavailable")
                withContext(Dispatchers.IO) {
                    store.removeDownload(SongKey(owner, id), cache.options.value.cap) { replace ->
                        sessions.commitLocalIfCurrent(identity, replace)
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (sessions.isCurrent(identity)) failure() }
        }
    }
    private var deviceIndex: DeviceMusicLibrary? = null
    private val mutableIndexReady = MutableStateFlow(false)
    val indexReady = mutableIndexReady.asStateFlow()
    val library = object : LocalPlaybackLibrary {
        override fun resolve(track: PlaybackTrackReference?, context: PlaybackContext?) = resolve(track, context, false)
        override fun resolveForProjection(track: PlaybackTrackReference?, context: PlaybackContext?) = resolve(track, context, true)
        override fun resolveStart(track: PlaybackTrackReference, context: PlaybackContext?): PlaybackTrack? {
            if (!sessions.isCurrent(identity)) return null
            val stored = cache.storedAudio(track.id) ?: return null
            if (context == null) return deviceIndex?.resolveStart(track, null)
                ?: PlaybackTrack(track.id, stored.title, emptyList(), "", "", 0.0, 0, 0, "")
            if (context.kind != "playlist" || track.entryId == null || !personal.replica.canPlaySharedPlaylist(context.id)) return null
            val snapshot = personal.replica.snapshots.value
            val summary = snapshot.playlists.firstOrNull { it.id == context.id } ?: return null
            val detail = snapshot.details[context.id]?.takeIf { it.hasContinuity && it.revision == summary.revision } ?: return null
            if (context.revision?.let { it != detail.revision } == true) return null
            val entry = detail.rows.firstOrNull { it.id == track.entryId && it.track.id == track.id } ?: return null
            return cachedPlaylistRows(listOf(entry), context, track, setOf(track.id))?.tracks?.singleOrNull()
                ?.copy(playbackContext = context.copy(revision = detail.revision))
        }
        private fun resolve(track: PlaybackTrackReference?, context: PlaybackContext?, forProjection: Boolean): LocalPlaybackRows? {
            if (!sessions.isCurrent(identity)) return null
            if (context == null || context.kind !in setOf("playlist", "derived")) return deviceIndex?.resolve(track, context)
            return personal.resolveCachedPlaylist(context, track, ids.value.orEmpty(), forOnlineProjection = forProjection)
        }
        override suspend fun hasAudio(track: PlaybackTrack, isAuthorized: () -> Boolean): Boolean {
            if (!isAuthorized()) return false
            return withContext(Dispatchers.IO) { cache.hasPlayableLocal(track.id, sessions.manualOffline.value, isAuthorized) }
        }
        override suspend fun hasStartAudio(track: PlaybackTrack, isAuthorized: () -> Boolean): Boolean =
            withContext(Dispatchers.IO) { cache.hasPlayableLocal(track.id, downloadOnly = false, allowed = isAuthorized) }
    }

    private val queue = MutableStateFlow<Pair<OnlineGrant?, List<PlaybackTrack>>>(null to emptyList())
    fun observePlayback(view: PlaybackView, grant: OnlineGrant?) {
        val online = PlayerPresentation(view).onlineReady
        queue.value = grant to view.queue.takeIf { grant != null && online && !view.isolatedOutput }.orEmpty()
        onlinePlayback.value = online
    }

    init {
        scope.launch {
            combine(sessions.onlineGrant, onlinePlayback, ids) { grant, online, downloads ->
                (grant?.identity == identity && online) to downloads.orEmpty()
            }.distinctUntilChanged().collect { (online, downloads) -> personal.availability(online, downloads) }
        }
        scope.launch {
            sessions.onlineGrant.map { grant -> grant?.takeIf { it.identity == identity } }
                .distinctUntilChanged().collect { grant ->
                    mutableSources.value = if (grant == null) localSources else onlineMusicSources(sessions, grant, catalog, personal, scope)
                }
        }
        scope.launch {
            val store = storage.initialized.await() ?: return@launch
            combine(store.songs, queue) { songs, (grant, tracks) ->
                val byId = tracks.associateBy { it.id }
                grant to songs.filter { it.key.owner == owner && (it.auto || it.offline) }.map {
                    val row = byId[it.key.id]
                    val local = LocalTrackMetadata.Cached(it.key.id, it.title, "", "", emptyList(), 0)
                    local to row?.let { track -> local.copy(title = track.name.ifBlank { it.title }, albumId = track.albumId,
                        album = track.albumName, artists = track.artists, durationMs = (track.duration * 1000).toLong(),
                        albumArtist = track.albumArtist) }
                }
            }.distinctUntilChanged().collect { (grant, observations) ->
                for (batch in observations.chunked(500)) try {
                    catalog.rememberTracks(batch.map { it.first })
                    if (grant != null) catalog.rememberTracks(batch.mapNotNull { it.second }, sessions.catalogCommit(grant))
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive() // A rejected old grant does not retire this local observer.
                } catch (_: Exception) { /* Unusable metadata is not playback authority. */ }
                metadataVersion.value++
            }
        }
        scope.launch {
            storage.initialized.await()?.songs?.map(::storedIds)?.distinctUntilChanged()?.collect { ids.value = it }
        }
        scope.launch {
            val repo = repository.await()
            if (repo == null) {
                personal.replica.offlineMembershipUnavailable()
                return@launch
            }
            combine(repo.observeCommitted(), offlinePlaylists.wanted.filterNotNull()) { manifests, wanted ->
                // A durable opt-out can precede on-disk removal, including across restart.
                manifests.filter { it.collection.reference.id in wanted }
            }.catch { failure ->
                if (failure !is IOException && failure !is IllegalArgumentException) throw failure
                personal.replica.offlineMembershipUnavailable()
            }.collect(personal::offlineMembership)
        }
        scope.launch {
            for (manifest in offlinePlaylists.complete()) remember(manifest, null)
            metadataVersion.value++
        }
        scope.launch {
            // Keep this ready before an online owner detaches; a mode change needn't await reindexing.
            combine(ids, metadataVersion) { _, _ -> Unit }.collectLatest {
                deviceIndex = withContext(Dispatchers.Default) {
                    DeviceMusicLibrary(catalog.availableTracks()) { it in ids.value.orEmpty() }
                }
                mutableIndexReady.value = true
            }
        }
        scope.launch {
            val diagnostics = playlistDownloadDiagnostics
            var lastPolicy: OfflineDiagnosticEvent? = null
            fun policy(event: OfflineDiagnosticEvent) {
                if (diagnostics != null && event != lastPolicy) {
                    lastPolicy = event
                    diagnostics.event(event)
                }
            }
            // Do not mistake initial validation after process reclamation or a JobService
            // start for reconnection: both must respect the persisted schedule.
            var hadLink = false
            networkPolicy.onEach { (_, link) ->
                if (link != null) {
                    if (hadLink) offlinePlaylists.networkPolicyChanged()
                    hadLink = true
                }
            }.combine(downloadAllowed) { (grant, link), allowed -> grant to link.takeIf { allowed } }
                .distinctUntilChanged().collectLatest { (grant, link) ->
                if (grant?.identity != identity) {
                    policy(OfflineDiagnosticEvent.POLICY_NO_GRANT)
                    return@collectLatest
                }
                if (link == null) {
                    policy(OfflineDiagnosticEvent.POLICY_NO_LINK)
                    return@collectLatest
                }
                if (diagnostics != null && !repository.isCompleted) policy(OfflineDiagnosticEvent.POLICY_WAIT_STORAGE)
                val repo = repository.await() ?: run {
                    policy(OfflineDiagnosticEvent.POLICY_NO_STORAGE)
                    return@collectLatest
                }
                policy(if (link.metered) OfflineDiagnosticEvent.POLICY_ELIGIBLE_METERED else OfflineDiagnosticEvent.POLICY_ELIGIBLE)
                offlinePlaylists.download(repo.completeIds(), link.metered, authorized = {
                    downloadAllowed.value && sessions.onlineGrant.value === grant && cache.link.value == link
                }) { id, wanted, trace ->
                    trace?.step(OfflineDiagnosticStage.GRANT)
                    sessions.withOnlineGrant<Unit>(grant) {
                        // Explicit downloads may use metered data; background updates to an
                        // already saved playlist still wait for an unmetered link.
                        if (link.metered) trace?.step(OfflineDiagnosticStage.METERED_LOOKUP)
                        if (!link.metered || repo.select(id) == null) {
                            val manifest = try {
                                repo.refresh(id, cache.options.value.cap, onProgress = { progress ->
                                    playlistProgress.update { it + (id to progress) }
                                }, trace = trace, commit = { publish -> sessions.publishIfCurrent(grant, publish) }) {
                                    wanted()
                                }
                            } finally {
                                playlistProgress.update { it - id }
                            }
                            trace?.step(OfflineDiagnosticStage.CATALOG)
                            remember(manifest, grant)
                            metadataVersion.value++
                        } else {
                            trace?.step(OfflineDiagnosticStage.METERED_SKIP)
                        }
                    }
                }
            }
        }
        // AUTO only stores bytes and title. Get actual catalog metadata for those verified IDs;
        // never guess album or artist identities. At most one attempt per ID per grant.
        scope.launch {
            sessions.onlineGrant.collectLatest { grant ->
                if (grant?.identity != identity) return@collectLatest
                sessions.withOnlineGrant(grant) {
                    val seen = hashSetOf<String>()
                    val client = LibraryClient(sessions, identity)
                    ids.filterNotNull().collect { available ->
                        val known = catalog.availableTracks().filter { it.albumId.isNotEmpty() && it.artists.isNotEmpty() }.mapTo(hashSetOf()) { it.id }
                        for (id in available - known) if (seen.add(id)) {
                            try {
                                catalog.rememberTracks(listOf(LocalTrackMetadata.Library(client.detail(MusicKind.TRACK, id))),
                                    sessions.catalogCommit(grant))
                            }
                            catch (e: CancellationException) { throw e } catch (_: Exception) { /* No guessed metadata. */ }
                        }
                    }
                }
            }
        }
    }

    private suspend fun remember(manifest: OfflineManifest, grant: OnlineGrant?) {
        manifest.items.distinctBy { it.track.id }.chunked(500).forEach { chunk ->
            try { catalog.rememberTracks(chunk.map { LocalTrackMetadata.Personal(it.track) }, grant?.let(sessions::catalogCommit)) }
            catch (e: CancellationException) { throw e } catch (_: Exception) { /* Manifest retains its own verified metadata. */ }
        }
    }

}
