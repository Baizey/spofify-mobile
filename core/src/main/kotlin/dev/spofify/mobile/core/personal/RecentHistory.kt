package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.auth.SessionRepository
import java.nio.charset.CharacterCodingException
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

private const val LIMIT = 100
private val utc = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?Z")
private fun key(row: PersonalHistoryEntry) = RecentKey(row.id, row.origin.orEmpty())
private val order = compareByDescending<Pair<PersonalHistoryEntry, Instant>> { it.second }
    .thenBy { it.first.id }.thenBy { it.first.origin.orEmpty() }

@Serializable
data class RecentHistorySnapshot(val items: List<PersonalHistoryEntry>) {
    init {
        fun isUtc(value: String) = utc.matches(value) && runCatching { Instant.parse(value) }.isSuccess
        require(items.size <= LIMIT && items.distinctBy { it.track.id }.size == items.size &&
            items.distinctBy(::key).size == items.size)
        require(items.all { it.id.isNotBlank() && validPlaylistTrack(it.track) && isUtc(it.playedAt) &&
            (it.receivedAt == null || isUtc(it.receivedAt)) })
        require(items.zipWithNext().all { (first, next) -> Instant.parse(first.playedAt) >= Instant.parse(next.playedAt) })
    }
}

class RecentHistoryClient(private val sessions: SessionRepository, private val identity: AccountIdentity) {
    suspend fun read(grant: OnlineGrant): RecentHistorySnapshot? {
        val response = sessions.get(identity, listOf("api", "me", "history", "v1", "recent"), requiredGrant = grant)
        if (response.status in setOf(408, 429, 500, 502, 503, 504)) {
            throw RecentHistoryUnavailable(response.retryAfterMs)
        }
        if (response.status != 200) return null
        val text = try { response.bytes.decodeToString(throwOnInvalidSequence = true) }
        catch (_: CharacterCodingException) { throw IllegalArgumentException("Invalid history response encoding") }
        val body = json.parseToJsonElement(text).jsonObject
        require(body.keys == setOf("items"))
        return json.decodeFromJsonElement(RecentHistorySnapshot.serializer(), body)
    }

    private companion object {
        // The envelope is exact; rows use the existing forward-compatible listener-safe codec.
        val json = Json { ignoreUnknownKeys = true }
    }
}

class RecentHistoryUnavailable(val retryAfterMs: Long?) : java.io.IOException("Recent history unavailable")

/** This projection never acknowledges local plays or changes the live occurrence window. */
fun recentHistoryRows(
    full: RecentHistorySnapshot?, legacy: PersonalCacheSnapshot, liveLegacy: Boolean,
    online: Boolean, verifiedLocalIds: Set<String>,
): List<PersonalHistoryEntry>? {
    if (full == null && legacy.recentAt == null && legacy.localPlays.isEmpty()) return null
    val events = linkedMapOf<RecentKey, PersonalHistoryEntry>()
    full?.items?.forEach { events[key(it)] = it }
    for (row in legacy.recent) {
        val event = key(row)
        val prior = events[event]
        if (prior == null || Instant.parse(row.playedAt).compareTo(Instant.parse(prior.playedAt)).let {
                it > 0 || it == 0 && liveLegacy
            }) events[event] = row
    }
    for (row in legacy.localPlays) events.putIfAbsent(key(row), row)
    return events.values.map { it to Instant.parse(it.playedAt) }.sortedWith(order).asSequence().map { it.first }
        .distinctBy { it.track.id }.take(LIMIT).map { row ->
            row.copy(track = row.track.copy(hasAudio = online && !row.metadataMissing && row.track.hasAudio ||
                row.track.id in verifiedLocalIds))
        }.toList()
}
