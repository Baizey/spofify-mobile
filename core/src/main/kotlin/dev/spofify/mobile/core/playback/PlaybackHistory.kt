package dev.spofify.mobile.core.playback

import dev.spofify.mobile.core.offline.OfflinePlayReceipt
import dev.spofify.mobile.core.personal.*
import java.security.MessageDigest
import java.time.Instant
import kotlinx.serialization.Serializable

/** Only the immutable receipt goes on the wire. Metadata is the private, unacknowledged Recent overlay. */
@Serializable
data class QualifiedPlay(val receipt: OfflinePlayReceipt, val track: PersonalTrack) {
    init { require(receipt.trackId == track.id) }
    val entry get() = PersonalHistoryEntry(receipt.eventId, Instant.ofEpochMilli(receipt.occurredAtMs).toString(), track,
        origin = receipt.origin.takeIf { it == "offline" })
}

/** Same qualification as the shared player: over 30s of observed progress in a visit,
 * bounded by monotonic time plus one shared second of jitter. Seeks/restarts break the anchor. */
internal class PlaybackHistory(private val clock: PlaybackClock, private val record: (QualifiedPlay) -> Unit) {
    private data class Anchor(val binding: AudioBinding?, val time: Long, val position: Long)
    private var visit: String? = null
    private var sharedSession: String? = null
    private var detached = false
    private var anchor: Anchor? = null
    private var progress = 0L
    private var slack = 1_000L
    private var credited = false
    private var fallback: QualifiedPlay? = null

    private fun begin(event: String, session: String?) {
        visit = event; sharedSession = session
        anchor = null; progress = 0; slack = 1_000; credited = false; detached = false; fallback = null
    }

    /** The last report may have been suppressed, lost or committed without us knowing. Keep its
     * original qualification, not a later sample, and let Go deduplicate by the shared event ID. */
    fun detach(event: String, session: String) {
        if (event != visit) begin(event, session) // Loss can precede the first native sample.
        markDetached()
    }

    private fun markDetached() {
        detached = true
        fallback?.let(record)
        fallback = null
    }

    fun sample(row: PlaybackTrack?, event: String?, session: String?, facts: AudioFacts, offline: Boolean) {
        if (row == null || event == null || !facts.elapsed.isFinite() || facts.elapsed < 0) { anchor = null; return }
        // A retained private decoder can outlive the socket session. Only an authoritative
        // owner sample may start another session's visit with the same occurrence string.
        if (event != visit || !offline && session != sharedSession) begin(event, session)
        if (offline && !detached) markDetached()
        if (credited) return
        val playing = facts.isPlaying && !facts.isBuffering && !facts.ended && facts.error.isEmpty()
        val now = clock.monotonicMs()
        val position = (facts.elapsed * 1000).toLong()
        anchor?.takeIf { it.binding == facts.binding && (playing || facts.ended) }?.let {
            val delta = position - it.position
            val budget = now - it.time + slack
            if (delta in 0..budget) {
                progress += delta
                slack = minOf(1_000, budget - delta)
            }
        }
        anchor = if (playing) Anchor(facts.binding, now, position) else null
        if (progress > 30_000) {
            credited = true
            val occurredAtMs = clock.wallTimeMs()
            val serverId = sharedSession?.let { serverEvent(it, event) }
            val receipt = try {
                OfflinePlayReceipt(serverId ?: "mobile:$event", row.id, occurredAtMs, progress, progress,
                    if (serverId == null) "offline" else "online")
            } catch (_: IllegalArgumentException) { return } // Never invent evidence for a bad clock or ID.
            val metadata = PersonalTrack("track", row.id, row.name, true, PersonalCoverage(1, 1, 0),
                artists = row.artists.map { PersonalArtist(it.id.orEmpty(), it.name) }, albumId = row.albumId,
                albumArtist = row.albumArtist,
                albumName = row.albumName, durationMs = (row.duration * 1000).toLong())
            val play = QualifiedPlay(receipt, metadata)
            if (detached) record(play) else fallback = play
        }
    }

    fun discontinuity() { anchor = null }

    private fun serverEvent(session: String, event: String) = "v3:" + MessageDigest.getInstance("SHA-256")
        .digest("$session\u0000$event".encodeToByteArray()).joinToString("") { "%02x".format(it) }
}
