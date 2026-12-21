package dev.spofify.mobile.core.offline

import dev.spofify.mobile.core.cache.CacheOptions
import dev.spofify.mobile.core.cache.MusicBlobStore
import dev.spofify.mobile.core.cache.MusicOwner
import dev.spofify.mobile.core.cache.SongKey
import dev.spofify.mobile.core.http.AudioStream
import dev.spofify.mobile.core.offline.OfflineDiagnosticStage.*
import java.io.InputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOn

/** Counts playlist entries, including each occurrence of a verified shared track. */
data class OfflinePlaylistProgress(val verified: Int, val total: Int)

/** One account+origin facade over the app's existing store, not a service or queue. The caller
 * owns the Job (cancel on retirement/policy change) and a nonblocking generation/policy check.
 * Reads have no network dependency. Pending work is never a selectable playlist.
 */
class OfflinePlaylistRepository(
    private val store: MusicBlobStore,
    private val owner: MusicOwner,
    private val manifest: suspend (OfflineCollectionRef) -> OfflineManifest,
    private val prepare: suspend (String) -> OfflineTrackAdmission,
    private val open: suspend (OfflineMediaDescriptor) -> AudioStream,
) {
    suspend fun complete(): List<OfflineManifest> = withContext(Dispatchers.IO) { store.complete(owner) }
    suspend fun select(id: String): OfflineManifest? = withContext(Dispatchers.IO) { store.select(owner, id) }
    fun completeIds() = store.completePlaylistIds(owner)
    /** Durable order survives loss of audio; [completeIds] tracks current playback completeness. */
    fun observeCommitted() = store.observeCommitted(owner).flowOn(Dispatchers.IO)
    suspend fun retainedIds(): Set<String> = withContext(Dispatchers.IO) { store.retainedPlaylistIds(owner) }

    suspend fun refresh(id: String, cap: Int, onProgress: (OfflinePlaylistProgress) -> Unit = {},
        trace: OfflineAttemptTrace? = null, commit: (() -> Unit) -> Boolean = { it(); true },
        current: () -> Boolean): OfflineManifest = withContext(Dispatchers.IO + PlaylistRefresh()) {
        val ref = OfflineCollectionRef(OfflineCollectionKind.PLAYLIST, id)
        require(cap in CacheOptions.caps && OfflineParser.validReference(ref))
        val job = currentCoroutineContext().job
        fun live() = job.isActive && current()
        fun checkCurrent() { if (!live()) throw CancellationException("Playlist work retired") }
        store.attemptPlaylist(owner, id, trace) {
            try {
                checkCurrent()
                val result = transient(::checkCurrent, trace) {
                    store.readPlaylistManifest(owner, trace) {
                        checkCurrent()
                        trace?.step(MANIFEST_REQUEST)
                        manifest(ref)
                    }
                }
                checkCurrent()
                trace?.step(MANIFEST_VALIDATION)
                validatePlaylist(id, result)
                val remaining = result.items.groupingBy { it.track.id }.eachCount().toMutableMap()
                val keys = trackKeys(owner, result)
                trace?.step(RESUME)
                val ready = store.resumePlaylist(owner, id, keys, trace, ::checkCurrent)
                var verified = ready.sumOf { remaining.remove(it.id) ?: 0 }
                checkCurrent()
                trace?.step(RESUMED, verified, result.items.size)
                trace?.step(PROGRESS, verified, result.items.size)
                onProgress(OfflinePlaylistProgress(verified, result.items.size))
                for (item in result.items) {
                    val track = item.track
                    val occurrences = remaining.remove(track.id) ?: continue
                    checkCurrent()
                    trace?.beginMedia()
                    store.stage(id, SongKey(owner, track.id), track.name, cap, ::live, prepare = {
                        transient(::checkCurrent, trace) {
                            trace?.step(MEDIA_PREPARE)
                            prepare(track.id)
                        }
                    }, trace = trace) { media, consume ->
                        checkCurrent()
                        trace?.step(MEDIA_OPEN)
                        open(media).consumeBody(::checkCurrent, consume)
                    }
                    checkCurrent()
                    verified += occurrences
                    trace?.step(PROGRESS, verified, result.items.size)
                    onProgress(OfflinePlaylistProgress(verified, result.items.size))
                }
                checkCurrent()
                trace?.step(COMMIT)
                store.commit(owner, result, cap, trace) { publish ->
                    var committed = false
                    commit {
                        checkCurrent()
                        publish()
                        committed = true
                    } && committed
                }
                trace?.step(COMMITTED)
                checkCurrent()
                result
            } catch (e: Exception) {
                checkCurrent() // Late errors from non-cooperative functions must not escape retirement.
                throw e
            }
        }
    }

    suspend fun remove(id: String, cap: Int, current: () -> Boolean): Boolean = withContext(Dispatchers.IO) {
        require(cap in CacheOptions.caps)
        val job = currentCoroutineContext().job
        store.writePlaylist(owner, id) {
            store.remove(owner, id, cap) {
                if (!job.isActive || !current()) throw CancellationException("Playlist work retired")
            }
        }
    }

    /** Only retry classified transient metadata reads once. No retry of auth, stale membership,
     * storage, or an interrupted body within this attempt. The caller owns retry policy.
     */
    private suspend fun <T> transient(checkCurrent: () -> Unit, trace: OfflineAttemptTrace?, read: suspend () -> T): T {
        val waitMs = 250L
        checkCurrent()
        try { return read() } catch (e: OfflineException) {
            if (e.isBackpressure || e.failure !in setOf(OfflineFailure.UNAVAILABLE, OfflineFailure.BUSY, OfflineFailure.TIMEOUT) ||
                e.status !in setOf(0, 408, 421, 500, 502, 503, 504)) throw e
            trace?.metadataRetry(e, waitMs)
        }
        delay(waitMs)
        checkCurrent()
        return read()
    }

    // Closing a response body concurrently with its read is not a socket cancellation. Signal
    // Call.cancel on parent cancellation; the reader alone closes the body when read unwinds.
    private suspend fun AudioStream.consumeBody(checkCurrent: () -> Unit, consume: (InputStream) -> Unit) = use {
        coroutineScope {
            val reader = currentCoroutineContext().job
            val interrupt = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { if (!reader.isActive) this@consumeBody.cancel() }
            }
            try { checkCurrent(); consume(input) } finally { interrupt.cancel() }
        }
    }
}
