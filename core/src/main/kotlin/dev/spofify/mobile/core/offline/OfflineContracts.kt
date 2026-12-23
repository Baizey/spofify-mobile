package dev.spofify.mobile.core.offline

import dev.spofify.mobile.core.personal.PersonalTrack
import kotlinx.serialization.Serializable

enum class OfflineCollectionKind(val path: String) { PLAYLIST("playlists"), ALBUM("albums"), ARTIST("artists") }
data class OfflineCollectionRef(val kind: OfflineCollectionKind, val id: String)
enum class OfflinePlaylistKind { MANUAL, DERIVED }

data class OfflineCollection(
    val reference: OfflineCollectionRef,
    val name: String,
    val playlistKind: OfflinePlaylistKind? = null,
    val description: String? = null,
    val revision: Long? = null,
)

data class OfflineOccurrence(val occurrenceId: String, val position: Long, val track: PersonalTrack)

/** Complete fenced membership only. This does not claim any downloaded or playable local bytes. */
data class OfflineManifest(
    val collection: OfflineCollection,
    val fence: String,
    val items: List<OfflineOccurrence>,
    val total: Long,
    val recordedAudioTotal: Long,
)

sealed interface OfflineTrackAdmission {
    val media: OfflineMediaDescriptor
}

/** Prepared current representation, not a bearer capability or permission to authenticate arbitrary URLs. */
data class OfflineMediaDescriptor(
    val trackId: String,
    val mediaVersion: String,
    val sha256: String,
    val byteLength: Long,
    val format: String,
    val contentType: String,
    val downloadPath: String,
) : OfflineTrackAdmission {
    override val media: OfflineMediaDescriptor get() = this
}

internal class OfflineTrackBundle(
    override val media: OfflineMediaDescriptor,
    val content: OfflineBundleContent,
) : OfflineTrackAdmission

private val sharedEvent = Regex("v3:[0-9a-f]{64}")

/** Construct once at actual qualification; an outbox must persist and retry this exact immutable payload. */
@Serializable
data class OfflinePlayReceipt(
    val eventId: String,
    val trackId: String,
    val occurredAtMs: Long,
    val elapsedMs: Long,
    val progressedMs: Long,
    val origin: String = "offline",
) {
    init {
        require(OfflineValidation.id(eventId, 128) && OfflineValidation.id(trackId) &&
            (origin == "offline" && !sharedEvent.matches(eventId) || origin == "online" && sharedEvent.matches(eventId)) &&
            progressedMs in 30_001..elapsedMs && occurredAtMs >= elapsedMs) {
            "Invalid offline receipt"
        }
    }
}

data class OfflineReceiptAck(val eventId: String, val receivedAtMs: Long, val duplicate: Boolean)

/** Local rejection bounds, not server catalog-size guarantees. Exceeding either fails the WHOLE read. */
data class OfflineReadLimits(val maxManifestBytes: Long = Long.MAX_VALUE, val maxOccurrences: Int = Int.MAX_VALUE) {
    init { require(maxManifestBytes > 0 && maxOccurrences > 0) }
}

enum class OfflineFailure {
    INVALID_REQUEST, INVALID_RESPONSE, LIMIT_EXCEEDED, STALE_MANIFEST,
    CONFLICT_REPREPARE, NOT_FOUND, UNAVAILABLE, BUSY, UNAUTHORIZED, FORBIDDEN, UNSUPPORTED,
    INVALID_CURSOR, SOURCE_UNAVAILABLE, MEDIA_CHANGED, TIMEOUT,
    RECEIPT_CONFLICT, CLOCK_ERROR,
}

/** No raw transport/provider errors, operational diagnostics, cookies, or response bodies escape. */
class OfflineException(
    val failure: OfflineFailure,
    val status: Int = 0,
    val retryAfterMs: Long? = null,
    internal val versionedAudioTimeout: Boolean = false,
    private val transientTransport: Boolean = true,
) : Exception("Offline request failed") {
    /** Status zero alone cannot distinguish a disconnected route from a rejected TLS peer. */
    val isTransientRead: Boolean get() = transientTransport &&
        failure in setOf(OfflineFailure.UNAVAILABLE, OfflineFailure.BUSY, OfflineFailure.TIMEOUT) &&
        status in setOf(0, 408, 421, 429, 500, 502, 503, 504)

    /** Outer workers must not replay a read that owns its own retry budget. */
    val isBackpressure: Boolean get() = status == 429 || retryAfterMs != null || versionedAudioTimeout
}

/** One authenticated account/session incarnation. Reads may retry admission failures; writes are one-shot. */
interface OfflineApi {
    suspend fun manifest(collection: OfflineCollectionRef): OfflineManifest
    suspend fun prepareMedia(trackId: String): OfflineMediaDescriptor
    suspend fun submitReceipt(receipt: OfflinePlayReceipt): OfflineReceiptAck
}

internal object OfflineValidation {
    fun text(value: String, maxBytes: Int, multiline: Boolean = false): Boolean =
        value.toByteArray(Charsets.UTF_8).size <= maxBytes &&
            value.codePoints().noneMatch { it in 0xD800..0xDFFF } &&
            value.none { it.isISOControl() && !(multiline && (it == '\n' || it == '\t')) }

    fun id(value: String, maxBytes: Int = 512): Boolean = value.isNotBlank() && value == value.trim() && text(value, maxBytes)
}
