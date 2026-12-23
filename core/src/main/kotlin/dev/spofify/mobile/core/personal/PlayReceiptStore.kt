package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.offline.OfflinePlayReceipt
import dev.spofify.mobile.core.playback.QualifiedPlay
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import kotlinx.serialization.json.Json

/** Single account writer. The browse cache can be replaced, cleared or truncated independently.
 * One atomic record per visit keeps writes and ACKs independent of the backlog size. */
class PlayReceiptStore(root: File, identity: AccountIdentity) {
    private val directory = File(root, "history-outbox-v1/${identity.personalCacheKey}").toPath()
    private fun path(id: String) = directory.resolve("${personalCacheKey(id)}.json")
    private fun rejected(id: String) = directory.resolve("${personalCacheKey(id)}.rejected")
    private fun sync() = FileChannel.open(directory, READ).use { it.force(true) }

    /** Ignore incomplete staging and isolate a malformed file without losing its siblings. */
    fun read(): List<QualifiedPlay> {
        if (!Files.exists(directory)) return emptyList()
        return Files.newDirectoryStream(directory, "*.json").use { files ->
            files.mapNotNull { file ->
                try {
                    if (Files.size(file) !in 1..MAX_RECORD_BYTES) return@mapNotNull null
                    Json.decodeFromString<QualifiedPlay>(file.toFile().readText()).takeIf { path(it.receipt.eventId) == file }
                } catch (_: IOException) { null }
                catch (_: IllegalArgumentException) { null }
            }.sortedBy { it.receipt.occurredAtMs }
        }
    }

    fun save(play: QualifiedPlay, commit: (() -> Unit) -> Boolean): Boolean {
        Files.createDirectories(directory)
        val id = play.receipt.eventId
        val target = path(id)
        if (Files.exists(rejected(id))) return false
        if (Files.exists(target)) {
            // A retry after a failed directory sync must not overwrite the original evidence.
            if (Json.decodeFromString<QualifiedPlay>(target.toFile().readText()) != play) return false
        } else {
            val temporary = Files.createTempFile(directory, ".receipt-", ".tmp")
            try {
                val bytes = Json.encodeToString(play).encodeToByteArray()
                require(bytes.size <= MAX_RECORD_BYTES)
                FileOutputStream(temporary.toFile()).use { file ->
                    file.write(bytes)
                    file.fd.sync()
                }
                if (!commit { Files.move(temporary, target, ATOMIC_MOVE) }) return false
            } finally { Files.deleteIfExists(temporary) }
        }
        sync()
        return true
    }

    /** A permanent payload rejection is quarantined, not treated as an acknowledgement. */
    fun finish(receipt: OfflinePlayReceipt, acknowledged: Boolean, commit: (() -> Unit) -> Boolean): Boolean {
        val file = path(receipt.eventId)
        if (!commit {
            if (acknowledged) Files.deleteIfExists(file)
            else Files.move(file, rejected(receipt.eventId), ATOMIC_MOVE)
        }) return false
        sync()
        return true
    }

    private companion object {
        // Bound decoding a single damaged metadata record, never the number of receipts.
        const val MAX_RECORD_BYTES = 2L * 1024 * 1024
    }
}
