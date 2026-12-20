package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.AccountIdentity
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.READ
import java.time.Instant
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream

internal fun personalCacheKey(value: String) = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())
    .joinToString("") { "%02x".format(it.toInt() and 255) }

internal val AccountIdentity.personalCacheKey get() = personalCacheKey("${origin.length}:$origin$accountId")

/** Single account-owned writer; persistence is independent of the socket and audio stores. */
@OptIn(ExperimentalSerializationApi::class)
class PersonalCacheFile(root: File, identity: AccountIdentity) {
    private val directory = File(root, "personal-v2")
    private val file = File(directory, "${identity.personalCacheKey}.json")

    fun read(): PersonalCacheSnapshot = runCatching {
        file.inputStream().buffered().use { Json.decodeFromStream<PersonalCacheSnapshot>(it) }.also { data ->
            (data.recent + data.localPlays).forEach { Instant.parse(it.playedAt) }
        }
    }.getOrDefault(PersonalCacheSnapshot())

    fun write(snapshot: PersonalCacheSnapshot, commit: (() -> Unit) -> Unit = { it() }) {
        Files.createDirectories(directory.toPath())
        val temporary = Files.createTempFile(directory.toPath(), ".personal-", ".tmp")
        try {
            FileOutputStream(temporary.toFile()).use { file ->
                val output = file.buffered()
                Json.encodeToStream(snapshot, output)
                output.flush()
                file.fd.sync()
            }
            var published = false
            commit {
                Files.move(temporary, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                published = true
            }
            if (published) FileChannel.open(directory.toPath(), READ).use { it.force(true) }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}
