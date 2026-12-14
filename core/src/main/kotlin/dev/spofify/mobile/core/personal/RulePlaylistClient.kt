package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.AuthFailure
import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.auth.SessionRepository
import dev.spofify.mobile.core.http.FeatureResponse
import dev.spofify.mobile.core.http.isTransientReadStatus
import dev.spofify.mobile.core.json.StrictJsonObject
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

data class TrackedRuleSource(val playlistId: String, val name: String, val trackCount: Long)
data class RulePreview(val items: List<PersonalTrack>, val total: Long, val nextCursor: String?, val fence: String)

interface RulePlaylistApi {
    suspend fun sources(): List<TrackedRuleSource>
    suspend fun preview(definition: RuleDefinition, playlistId: String? = null, revision: Long? = null,
        cursor: String? = null): RulePreview
}

class RulePlaylistFailure(val code: String, val status: Int) : IOException("Playlist read failed")

private const val SOURCES_LIMIT = 100
private const val PREVIEW_LIMIT = 40
private val path = listOf("api", "me", "playlists")
private val targetId = Regex("[A-Za-z0-9_-]{1,128}")
private val errorCode = Regex("[A-Z0-9_]{1,64}")
private val wire = Json { ignoreUnknownKeys = true }

@Serializable
private data class Choice(val id: String, val name: String, val state: String, val trackCount: Long?)
@Serializable
private data class Choices(val items: List<Choice>, val limit: Int, val offset: Int, val total: Int)
@Serializable
private data class PreviewEntry(val occurrenceId: String, val position: Long, val track: PersonalTrack,
    val selectionToken: String? = null)
@Serializable
private data class PreviewPage(val items: List<PreviewEntry>, val total: Long, val availableTotal: Long, val limit: Int,
    val revision: Long?, val nextCursor: String?, val fence: String, val complete: Boolean)

private fun token(value: String) = value.length in 1..4096 && value.all { it in '!'..'~' }

internal fun previewRequest(definition: RuleDefinition, playlistId: String?, revision: Long?, cursor: String?): String {
    require(definition.isValid() && (cursor == null || token(cursor)))
    require(if (playlistId == null) revision == null else targetId.matches(playlistId) && revision != null && revision > 0)
    return buildJsonObject {
        put("definition", Json.encodeToJsonElement(definition))
        if (playlistId != null) {
            put("targetPlaylistId", playlistId)
            put("expectedRevision", requireNotNull(revision))
        }
        put("limit", PREVIEW_LIMIT)
        if (cursor != null) put("cursor", cursor)
    }.toString()
}

internal fun decodeRulePreview(raw: JsonObject, revision: Long?, cursor: String?): RulePreview {
    val page = wire.decodeFromJsonElement<PreviewPage>(raw)
    require(page.complete && page.revision == revision && page.limit == PREVIEW_LIMIT && token(page.fence))
    require(page.availableTotal in 0..page.total && page.items.size <= page.limit && page.items.size <= page.total)
    require(page.items.isEmpty() == (page.total == 0L))
    if (page.nextCursor != null) require(token(page.nextCursor) && page.nextCursor != cursor && page.items.size < page.total)
    if (cursor == null) require((page.items.size.toLong() < page.total) == (page.nextCursor != null))
    var last = -1L
    val occurrences = mutableSetOf<String>()
    val tracks = page.items.map { row ->
        require(token(row.occurrenceId) && occurrences.add(row.occurrenceId) && row.position > last &&
            row.selectionToken == null && validPlaylistTrack(row.track) && validRuleId(row.track.id))
        last = row.position
        row.track
    }
    return RulePreview(tracks, page.total, page.nextCursor, page.fence)
}

/** Account-scoped read-only requests. The server admits one preview per listener at a time. */
class RulePlaylistClient(private val sessions: SessionRepository, private val identity: AccountIdentity) : RulePlaylistApi {
    private val previews = Mutex()

    private suspend fun <T : Any> read(block: suspend (OnlineGrant) -> T): T {
        val grant = sessions.onlineGrant.value?.takeIf { it.identity == identity }
            ?: throw RulePlaylistFailure("UNAVAILABLE", 0)
        return sessions.withOnlineGrant(grant) { withContext(Dispatchers.Default) { block(grant) } }
    }

    override suspend fun sources(): List<TrackedRuleSource> = read { grant ->
        val choices = linkedMapOf<String, TrackedRuleSource>()
        var offset = 0
        var end = Int.MAX_VALUE
        while (offset < end) {
            val query = listOf("limit" to SOURCES_LIMIT.toString(), "offset" to offset.toString())
            val raw = request { sessions.get(identity, path + "sources", query, requiredGrant = grant) }
            val page = wire.decodeFromJsonElement<Choices>(raw)
            require(page.offset == offset && page.limit == SOURCES_LIMIT && page.total >= 0)
            end = minOf(end, page.total)
            require(page.items.size == minOf(SOURCES_LIMIT, (page.total - offset).coerceAtLeast(0)))
            for (item in page.items) {
                require(validRuleId(item.id))
                when (item.state) {
                    "ready" -> {
                        val count = requireNotNull(item.trackCount)
                        require(count >= 0)
                        choices[item.id] = TrackedRuleSource(item.id, item.name, count)
                    }
                    "not-ready" -> require(item.trackCount == null)
                    else -> throw IllegalArgumentException("Invalid tracked playlist")
                }
            }
            offset += page.items.size
        }
        choices.values.toList()
    }

    override suspend fun preview(definition: RuleDefinition, playlistId: String?, revision: Long?,
        cursor: String?): RulePreview = read { grant ->
        val body = previewRequest(definition, playlistId, revision, cursor)
        previews.withLock {
            val raw = request { sessions.postJson(identity, path + "preview", body, requiredGrant = grant) }
            decodeRulePreview(raw, revision, cursor)
        }
    }

    // Only the two read operations above, including the read-only preview POST, may be retried.
    private suspend fun request(fetch: suspend () -> FeatureResponse): JsonObject {
        for (attempt in 0..2) {
            val backoff = if (attempt == 0) 300L else 900L
            val response = try { fetch() } catch (failure: IOException) {
                if (attempt == 2 || failure is AuthFailure && !failure.transient) throw failure
                delay(backoff)
                continue
            }
            if (response.status == 200) {
                require(response.mediaType?.substringBefore(';')?.trim().equals("application/json", ignoreCase = true))
                return StrictJsonObject.parse(response.bytes, 2 * 1024 * 1024, maxDepth = 16)
            }
            val code = runCatching {
                val error = StrictJsonObject.parse(response.bytes, 8192, maxDepth = 6).getValue("error").jsonObject
                error.getValue("code").jsonPrimitive.content.takeIf(errorCode::matches)
            }.getOrNull() ?: "UNAVAILABLE"
            val transient = isTransientReadStatus(response.status) || response.status == 429 && code == "EVALUATION_BUSY"
            val wait = maxOf(response.retryAfterMs ?: 0L, backoff)
            if (!transient || attempt == 2 || wait > 3000) throw RulePlaylistFailure(code, response.status)
            delay(wait)
        }
        error("Unreachable retry state")
    }
}
