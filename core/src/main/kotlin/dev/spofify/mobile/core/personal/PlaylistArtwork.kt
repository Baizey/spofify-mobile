package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.auth.SessionRepository
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

enum class PlaylistArtworkSlot(val path: String, val width: Int, val height: Int, internal val maxBytes: Int) {
    COVER("cover", 512, 512, 2 * 1024 * 1024), BANNER("banner", 1720, 400, 4 * 1024 * 1024);

    internal fun accepts(bytes: ByteArray): Boolean {
        if (bytes.size !in 45..maxBytes) return false
        val png = ByteBuffer.wrap(bytes)
        if (png.long != 0x89504e470d0a1a0aUL.toLong()) return false
        // Validate the server's sanitized PNG envelope on disk too: a damaged IDAT must be a miss.
        val crc = CRC32()
        var pixels = false
        while (png.remaining() >= 12) {
            val length = png.int
            val type = png.int
            if (length !in 0..png.remaining() - 4) return false
            val start = png.position()
            crc.reset()
            crc.update(bytes, start - 4, length + 4)
            if (crc.value.toInt() != png.getInt(start + length)) return false
            if (start == 16 && type != IHDR) return false
            when (type) {
                IHDR -> if (start != 16 || length != 13 || png.int != width || png.int != height) return false
                IDAT -> if (length > 0) pixels = true
                IEND -> return pixels && length == 0 && png.remaining() == 4
            }
            png.position(start + length + 4)
        }
        return false
    }
}

private const val IHDR = 0x49484452
private const val IDAT = 0x49444154
private const val IEND = 0x49454e44

data class PlaylistArtworkRequest(val playlistId: String, val revision: Long, val slot: PlaylistArtworkSlot)

internal class PlaylistArtworkUnavailable(val retryAfterMs: Long?) : IOException("Playlist artwork unavailable")

private val absent = byteArrayOf(0)

/** On-demand reads for one account. A revision names both slots; a 204 names only one.
 * Disk is authoritative for a known slot even across grants, restarts and offline mode. */
class PlaylistArtworkCache(
    root: File,
    private val identity: AccountIdentity,
    private val sessions: SessionRepository,
    private val replica: AccountPersonalReplica,
) {
    private val directory = File(root, "playlist-artwork-v1/${identity.personalCacheKey}")
    private val reads = ConcurrentHashMap<PlaylistArtworkRequest, PersonalReadRecovery>()

    private fun current(request: PlaylistArtworkRequest) = sessions.isCurrent(identity) &&
        replica.snapshots.value.playlists.any { it.id == request.playlistId && it.artworkRevision == request.revision }

    suspend fun load(request: PlaylistArtworkRequest, grant: OnlineGrant?): ByteArray? = withContext(Dispatchers.IO) {
        if (request.revision <= 0 || !current(request)) return@withContext null
        val (id, revision, slot) = request
        val file = File(directory, "${personalCacheKey(id)}-$revision.${slot.path}")
        val result = if (grant == null) cached(file, slot) else sessions.withOnlineGrant(grant) {
            // Serialize only identical reads. A slow banner cannot hold up covers (or newer revisions).
            reads.computeIfAbsent(request) { PersonalReadRecovery() }.read(grant) {
                if (!current(request)) return@read absent
                cached(file, slot)?.let { return@read it }
                val response = sessions.get(identity, listOf("api", "me", "playlists", id, "artwork", revision.toString(), slot.path),
                    artwork = true, requiredGrant = grant)
                val bytes = when (response.status) {
                    200 -> response.bytes.takeIf {
                        response.mediaType?.substringBefore(';')?.trim().equals("image/png", ignoreCase = true) && slot.accepts(it)
                    } ?: return@read absent
                    204 -> absent
                    408, 429, 500, 502, 503, 504 -> throw PlaylistArtworkUnavailable(response.retryAfterMs)
                    else -> return@read absent // Including a stale revision (404); never persist as missing.
                }
                if (!current(request)) return@read absent
                try {
                    store(file, bytes) { replace ->
                        ensureActive()
                        sessions.publishIfCurrent(grant) { if (current(request)) replace() }
                    }
                } catch (_: IOException) { /* A disk failure cannot fail a valid online read. */ }
                bytes
            }
        }
        result?.takeIf { it !== absent && current(request) }
    }

    private fun cached(file: File, slot: PlaylistArtworkSlot): ByteArray? = try {
        if (file.length() !in 1..slot.maxBytes.toLong()) null else file.readBytes().let {
            when {
                it.contentEquals(absent) -> absent
                slot.accepts(it) -> it
                else -> null
            }
        }
    } catch (_: IOException) { null }

    private fun store(file: File, bytes: ByteArray, commit: (() -> Unit) -> Unit) {
        Files.createDirectories(directory.toPath())
        val temporary = Files.createTempFile(directory.toPath(), ".artwork-", ".tmp")
        try {
            FileOutputStream(temporary.toFile()).use { it.write(bytes); it.fd.sync() }
            commit { Files.move(temporary, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING) }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    /** Called off the looper after restoring or saving the account list. Never touch another account. */
    fun prune() {
        val playlists = replica.snapshots.value.playlists
        reads.keys.removeIf { !current(it) }
        val files = directory.listFiles() ?: return
        val keep = playlists.filter { it.artworkRevision > 0 }.mapTo(hashSetOf()) { "${personalCacheKey(it.id)}-${it.artworkRevision}" }
        for (file in files) {
            if (file.extension == "tmp" || file.nameWithoutExtension in keep) continue
            sessions.commitLocalIfCurrent(identity) {
                if (replica.snapshots.value.playlists === playlists) file.delete()
            }
        }
    }
}
