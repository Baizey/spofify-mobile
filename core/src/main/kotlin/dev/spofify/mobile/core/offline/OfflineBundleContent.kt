package dev.spofify.mobile.core.offline

import dev.spofify.mobile.core.content.TrackContentParser
import dev.spofify.mobile.core.content.TrackLyrics
import dev.spofify.mobile.core.content.TrackWaveform
import dev.spofify.mobile.core.content.WaveformState
import dev.spofify.mobile.core.json.StrictJsonObject
import kotlinx.serialization.json.*
import java.util.Base64

internal const val OFFLINE_BUNDLE_BYTES = 1792 * 1024
private const val ARTWORK_BYTES = 1024 * 1024

/** Values verified for presentation; the store keeps the accepted wire fields in a lazy sidecar. */
class RetainedTrackContent internal constructor(val waveform: TrackWaveform?, val lyrics: TrackLyrics?, val artwork: ByteArray?)

internal class OfflineBundleContent private constructor(
    private val wire: JsonObject,
    val display: RetainedTrackContent,
) {
    fun retainedBytes(media: OfflineMediaDescriptor, instance: String): ByteArray? = if (wire.isEmpty()) null else buildJsonObject {
        put("trackId", media.trackId)
        put("sha256", media.sha256)
        put("instance", instance)
        put("content", wire)
    }.utf8().takeIf { it.size <= OFFLINE_BUNDLE_BYTES }

    companion object {
        private val fields = setOf("waveform", "lyrics", "artwork")
        fun read(bytes: ByteArray, id: String, sha256: String, instance: String): RetainedTrackContent {
            val root = StrictJsonObject.parse(bytes, OFFLINE_BUNDLE_BYTES)
            require(root.keys == setOf("trackId", "sha256", "instance", "content") && root["instance"] == JsonPrimitive(instance) &&
                root["trackId"] == JsonPrimitive(id) && root["sha256"] == JsonPrimitive(sha256))
            return parse(root["content"], id).display
        }

        fun parse(element: JsonElement?, id: String): OfflineBundleContent {
            val root = (element as? JsonObject)?.takeIf { it.keys.all(fields::contains) }.orEmpty()
            val accepted = linkedMapOf<String, JsonElement>()
            fun <T : Any> extra(name: String, parse: (JsonElement) -> T): T? {
                val value = root[name] ?: return null
                // An invalid optional member is not authority to reject the audio or its siblings.
                return try { parse(value).also { accepted[name] = value } } catch (_: Exception) { null }
            }
            val waveform = extra("waveform") { TrackContentParser.waveform(it.utf8(), id).also { waveform ->
                require(waveform.state == WaveformState.READY)
            } }
            val lyrics = extra("lyrics") { TrackContentParser.lyrics(it.utf8(), id, offline = true) }
            val artwork = extra("artwork", ::artwork)
            return OfflineBundleContent(JsonObject(accepted), RetainedTrackContent(waveform, lyrics, artwork))
        }

        private fun artwork(element: JsonElement): ByteArray {
            val root = element as? JsonObject ?: error("Invalid artwork")
            require(root.keys == setOf("contentType", "base64"))
            val type = (root["contentType"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val encoded = (root["base64"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("Invalid base64")
            require(encoded.length in 4..((ARTWORK_BYTES + 2) / 3 * 4))
            val decoded = Base64.getDecoder().decode(encoded)
            require(decoded.size in 1..ARTWORK_BYTES && Base64.getEncoder().encodeToString(decoded) == encoded)
            fun starts(vararg magic: Int) = decoded.size >= magic.size && magic.indices.all { (decoded[it].toInt() and 255) == magic[it] }
            require(when (type) {
                "image/jpeg" -> starts(0xff, 0xd8, 0xff)
                "image/png" -> starts(0x89, 80, 78, 71, 13, 10, 26, 10)
                "image/webp" -> starts(82, 73, 70, 70) && decoded.size >= 12 &&
                    decoded.copyOfRange(8, 12).contentEquals(byteArrayOf(87, 69, 66, 80))
                else -> false
            })
            return decoded
        }
    }
}

private fun JsonElement.utf8() = toString().toByteArray(Charsets.UTF_8)
