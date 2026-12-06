package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.AccountIdentity
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest
import kotlinx.serialization.json.Json

/** Separate from legacy occurrence persistence; credentials and account incarnations are not stored. */
class RecentHistoryCache(root: File, identity: AccountIdentity) {
    private val directory = File(root, "history-recent-v1").toPath()
    private val file = directory.resolve(MessageDigest.getInstance("SHA-256")
        .digest("${identity.origin.length}:${identity.origin}${identity.accountId}".encodeToByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 255) } + ".json")

    fun read(): RecentHistorySnapshot? = runCatching {
        Files.newInputStream(file).use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= MAX_BYTES)
                output.write(buffer, 0, count)
            }
            Json.decodeFromString<RecentHistorySnapshot>(output.toByteArray().decodeToString(throwOnInvalidSequence = true))
        }
    }.getOrNull()

    fun write(snapshot: RecentHistorySnapshot?, commit: (() -> Unit) -> Unit = { it() }) {
        var published = false
        if (snapshot == null) {
            commit { published = Files.deleteIfExists(file) }
        } else {
            val bytes = Json.encodeToString(snapshot).encodeToByteArray()
            require(bytes.size <= MAX_BYTES)
            Files.createDirectories(directory)
            val temporary = Files.createTempFile(directory, ".recent-", ".tmp")
            try {
                FileOutputStream(temporary.toFile()).use { it.write(bytes); it.fd.sync() }
                commit {
                    Files.move(temporary, file, ATOMIC_MOVE, REPLACE_EXISTING)
                    published = true
                }
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
        if (published) FileChannel.open(directory, READ).use { it.force(true) }
    }

    private companion object { const val MAX_BYTES = 2 * 1024 * 1024 }
}
