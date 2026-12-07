package dev.spofify.mobile.core.library

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.*

/** An authoritative album owner, not a performing credit or an audio-availability fact. */
data class AlbumArtist(val id: String, val name: String) {
    init {
        validMusicEntityId(id)
        require(id == id.trim() && id.hasValidUnicode())
        require(name.isNotBlank() && name.hasValidUnicode() &&
            name.none { it.isISOControl() && it != '\n' && it != '\t' })
    }
}

private fun String.hasValidUnicode() = codePoints().noneMatch { it in 0xD800..0xDFFF }

/** Optional means absent, not null. The exact nested shape applies even in forward-compatible parents. */
internal object OptionalAlbumArtistSerializer : KSerializer<AlbumArtist?> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("AlbumArtist") {
        element<String>("id")
        element<String>("name")
    }.nullable // Route explicit null through this serializer instead of the decoder's nullable shortcut.

    override fun deserialize(decoder: Decoder): AlbumArtist = parse((decoder as JsonDecoder).decodeJsonElement())

    override fun serialize(encoder: Encoder, value: AlbumArtist?) {
        requireNotNull(value)
        (encoder as JsonEncoder).encodeJsonElement(buildJsonObject {
            put("id", value.id)
            put("name", value.name)
        })
    }

    fun parse(value: JsonElement): AlbumArtist {
        val owner = value as? JsonObject ?: error("Invalid album artist")
        require(owner.keys == setOf("id", "name"))
        fun string(key: String) = (owner[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: error("Invalid album artist $key")
        return AlbumArtist(string("id"), string("name"))
    }
}
