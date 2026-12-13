package dev.spofify.mobile.core.personal

import java.text.Normalizer
import java.util.UUID
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Required
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

private val slotPattern = Regex("s_[0-9a-f]{32}")
private val playlistKinds = setOf("playlist", "trackedPlaylist")
private val spaces = Regex("[\\p{Z}\\s]+")

fun normalizeRuleGenre(value: String): String {
    val folded = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase()
    return Normalizer.normalize(folded, Normalizer.Form.NFKC).trim().replace(spaces, " ")
}

@Serializable
data class RuleTake(val side: String, val count: Int) {
    internal fun valid() = (side == "first" || side == "last") && count > 0
}

@Serializable
data class RuleSource(
    val kind: String,
    val playlistId: String? = null,
    val take: RuleTake? = null,
    // Preserve this slot while moving or editing a source. Repeated playlists have distinct slots.
    @Required val slotId: String = "s_" + UUID.randomUUID().toString().replace("-", ""),
)

@Serializable
data class RuleMembership(val kind: String, val playlistId: String)

@OptIn(ExperimentalSerializationApi::class)
@JsonClassDiscriminator("op")
@Serializable
sealed interface RulePredicate {
    @Serializable @SerialName("all") data class All(val args: List<RulePredicate>) : RulePredicate
    @Serializable @SerialName("any") data class Any(val args: List<RulePredicate>) : RulePredicate
    @Serializable @SerialName("not") data class Not(val arg: RulePredicate) : RulePredicate
    @Serializable @SerialName("genre") data class Genre(val value: String) : RulePredicate
    @Serializable @SerialName("genreKnown") data class GenreKnown(val value: Boolean) : RulePredicate
    @Serializable @SerialName("artist") data class Artist(val artistId: String) : RulePredicate
    @Serializable @SerialName("album") data class Album(val albumId: String) : RulePredicate
    @Serializable @SerialName("availability") data class Availability(val value: String) : RulePredicate
    @Serializable @SerialName("membership") data class Membership(val source: RuleMembership) : RulePredicate
}

internal fun validRuleId(id: String?) = !id.isNullOrBlank() && id.trim() == id &&
    id.none(Char::isISOControl) && id.encodeToByteArray().size <= 512

@Serializable
data class RuleDefinition(
    @Required val sources: List<RuleSource> = listOf(RuleSource("allSaved")),
    val include: RulePredicate? = null,
    val exclude: RulePredicate? = null,
    @Required val duplicates: String = "unique",
    @Required val sort: String = "sourceOrder",
    val take: RuleTake? = null,
    @Required val version: Int = 1,
) {
    /** Structural limits only. Ownership, references and cycles are evaluated by the server. */
    fun isValid(): Boolean {
        if (version != 1 || sources.size !in 1..4 || take?.valid() == false ||
            duplicates !in setOf("keep", "unique") || sort !in setOf("sourceOrder", "title")) return false
        val slots = mutableSetOf<String>()
        for (source in sources) {
            if (!slotPattern.matches(source.slotId) || !slots.add(source.slotId) || source.take?.valid() == false) return false
            if (source.kind == "allSaved") {
                if (source.playlistId != null) return false
            } else if (source.kind !in playlistKinds || !validRuleId(source.playlistId)) return false
        }
        var leaves = 0
        fun valid(predicate: RulePredicate, depth: Int): Boolean {
            if (depth > 4) return false
            when (predicate) {
                is RulePredicate.All -> return predicate.args.size in 1..32 && predicate.args.all { valid(it, depth + 1) }
                is RulePredicate.Any -> return predicate.args.size in 1..32 && predicate.args.all { valid(it, depth + 1) }
                is RulePredicate.Not -> return valid(predicate.arg, depth + 1)
                is RulePredicate.Genre -> {
                    val value = normalizeRuleGenre(predicate.value)
                    if (predicate.value.any(Char::isISOControl) || ',' in value || value in setOf("", "unknown", "undefined", "n/a") ||
                        value.codePointCount(0, value.length) > 100 || value.encodeToByteArray().size > 200) return false
                }
                is RulePredicate.GenreKnown -> Unit
                is RulePredicate.Artist -> if (!validRuleId(predicate.artistId)) return false
                is RulePredicate.Album -> if (!validRuleId(predicate.albumId)) return false
                is RulePredicate.Availability -> if (predicate.value !in setOf("available", "unavailable")) return false
                is RulePredicate.Membership -> if (predicate.source.kind !in playlistKinds ||
                    !validRuleId(predicate.source.playlistId)) return false
            }
            return ++leaves <= 32
        }
        return (include == null || valid(include, 1)) && (exclude == null || valid(exclude, 1))
    }
}

/** Preserve playable rows even when a newer definition cannot be edited safely on this client. */
internal fun readRuleDefinition(raw: JsonObject): RuleDefinition? {
    fun bounded(node: JsonElement, depth: Int): Boolean = depth <= 12 && when (node) {
        is JsonArray -> node.size <= 32 && node.all { bounded(it, depth + 1) }
        is JsonObject -> node.values.all { bounded(it, depth + 1) }
        else -> node != JsonNull
    }
    if (!bounded(raw, 0)) return null
    return try {
        Json.decodeFromJsonElement<RuleDefinition>(raw).takeIf(RuleDefinition::isValid)
    } catch (_: IllegalArgumentException) {
        null
    }
}
