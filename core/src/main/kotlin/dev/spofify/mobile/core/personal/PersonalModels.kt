package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.library.AlbumArtist
import dev.spofify.mobile.core.library.OptionalAlbumArtistSerializer
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class PersonalPlaylistKind {
    @SerialName("manual") MANUAL,
    @SerialName("derived") DERIVED,
}

@Serializable
enum class PersonalCountState {
    @SerialName("exact") EXACT,
    @SerialName("stale") STALE,
    @SerialName("pending") PENDING,
}

@Serializable
enum class PersonalEvaluationState {
    @SerialName("pending") PENDING,
    @SerialName("ready") READY,
    @SerialName("stale") STALE,
    @SerialName("error") ERROR,
}

@Serializable
data class PersonalArtist(val id: String, val name: String)

@Serializable
data class PersonalCoverage(val tracks: Long, val inLibrary: Long, val albums: Long)

/** Exact positive ListeningItem projection; hasAudio is required, even for administrators. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class PersonalTrack(
    val kind: String,
    val id: String,
    val name: String,
    val hasAudio: Boolean,
    val coverage: PersonalCoverage,
    val artists: List<PersonalArtist> = emptyList(),
    val genres: List<String> = emptyList(),
    val albumId: String = "",
    val albumName: String = "",
    val albumType: String = "",
    val releaseDate: String = "",
    val relation: String = "",
    val durationMs: Long = 0,
    val discNumber: Int = 0,
    val trackNumber: Int = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @Serializable(with = OptionalAlbumArtistSerializer::class) val albumArtist: AlbumArtist? = null,
) {
    init { require(albumArtist == null || kind == "track") }
}

@Serializable
data class PersonalPlaylistCapabilities(
    val editMetadata: Boolean,
    val editEntries: Boolean,
    val editDefinition: Boolean,
    val play: Boolean,
    val copyToManual: Boolean,
    val delete: Boolean,
    val addTracks: Boolean,
)

@Serializable
data class PersonalPlaylistSummary(
    val id: String,
    val name: String,
    val description: String,
    val kind: PersonalPlaylistKind,
    val countState: PersonalCountState,
    val trackCount: Long?,
    val availableCount: Long?,
    val capabilities: PersonalPlaylistCapabilities,
    val revision: Long,
    val createdAt: String,
    val updatedAt: String,
    val evaluationState: PersonalEvaluationState? = null,
    val evaluationErrorCode: String? = null,
    val artworkRevision: Long = 0,
    val durationMs: Long = 0,
) {
    init { require(artworkRevision >= 0 && durationMs >= 0) }

    val invalidRecipe: Boolean get() = evaluationErrorCode == "INVALID_RECIPE"

    /** Neither the row token nor the rule definition depends on display-only summary hints. */
    internal fun sameContentAs(other: PersonalPlaylistSummary?) =
        other != null && (this == other || copy(artworkRevision = other.artworkRevision, durationMs = other.durationMs) == other)

    internal fun withLatestArtwork(other: PersonalPlaylistSummary?) =
        if (other == null || artworkRevision >= other.artworkRevision) this else copy(artworkRevision = other.artworkRevision)
}

/** id is the server's entry identity; position is a stored slot, never a page index. */
@Serializable
data class PersonalManualEntry(val id: String, val position: Long, val track: PersonalTrack)

@Serializable
data class PersonalHistoryEntry(
    val id: String,
    val playedAt: String,
    val track: PersonalTrack,
    val origin: String? = null,
    val receivedAt: String? = null,
    val metadataMissing: Boolean = false,
)
