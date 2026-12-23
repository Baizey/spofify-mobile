package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.auth.SessionRepository
import dev.spofify.mobile.core.json.StrictJsonObject
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.library.PositiveMusicItemProjection
import dev.spofify.mobile.core.library.validMusicEntityId
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.serialization.json.*

private val historyPath = listOf("api", "me", "history", "v1")
private val namedZones by lazy { ZoneId.getAvailableZoneIds() + "UTC" }
private val fixedOffset = Regex("[+-](?:0[0-9]|1[0-3]):[0-5][0-9]|[+-]14:00")

/** Android can expose a custom GMT+HH:MM ID even when no region is configured. */
fun historyRequestZone(zone: ZoneId): String? {
    if (zone.id in namedZones) return zone.id
    val offset = zone.normalized() as? ZoneOffset ?: return null
    return when {
        offset == ZoneOffset.UTC -> "UTC"
        fixedOffset.matches(offset.id) -> offset.id
        else -> null
    }
}

enum class HistoryTopKind(val wire: String, val musicKind: MusicKind?) {
    TRACKS("tracks", MusicKind.TRACK), ARTISTS("artists", MusicKind.ARTIST),
    ALBUMS("albums", MusicKind.ALBUM), GENRES("genres", null),
}

enum class HistoryUnit { MONTH, YEAR }

data class HistoryPeriod(val year: Int, val month: Int? = null) {
    init { require(year in 1..9998 && (month == null || month in 1..12)) }
    val wire: String get() = year.toString().padStart(4, '0') + (month?.let { "-${it.toString().padStart(2, '0')}" } ?: "")
    val firstDay: LocalDate get() = LocalDate.of(year, month ?: 1, 1)
    val endDay: LocalDate get() = if (month == null) firstDay.plusYears(1) else firstDay.plusMonths(1)
    val earlierPeriods: Int get() = if (month == null) year - 1 else (year - 1) * 12 + month - 1

    /** Offset 0 is the device's present; clamp to the first period accepted by the wire. */
    fun earlierBy(offset: Int): HistoryPeriod {
        val distance = offset.coerceIn(0, earlierPeriods)
        if (month == null) return HistoryPeriod(year - distance)
        val selected = YearMonth.of(year, month).minusMonths(distance.toLong())
        return HistoryPeriod(selected.year, selected.monthValue)
    }
}

fun historyPeriod(now: Instant, zone: String, unit: HistoryUnit, offset: Int = 0): HistoryPeriod {
    val local = YearMonth.from(now.atZone(ZoneId.of(zone)))
    return HistoryPeriod(local.year, local.monthValue.takeIf { unit == HistoryUnit.MONTH }).earlierBy(offset)
}

data class HistoryTopKey(val period: HistoryPeriod?, val kind: HistoryTopKind, val timeZone: String, val artistId: String? = null) {
    init {
        require(timeZone in namedZones || fixedOffset.matches(timeZone))
        if (artistId != null) {
            validMusicEntityId(artistId)
            require(period == null && kind == HistoryTopKind.TRACKS)
        }
    }
    val wirePeriod: String get() = period?.wire ?: "all"
    internal val query get() = listOf("period" to wirePeriod, "kind" to kind.wire, "timeZone" to timeZone) + listOfNotNull(artistId?.let { "artistId" to it })
}

data class HistoryTopRow(val id: String, val name: String, val plays: Long, val item: MusicItem?, val metadataMissing: Boolean)

data class HistoryTopResult(
    val key: HistoryTopKey, val startAt: Instant?, val endAt: Instant?, val asOf: Instant,
    val totalPlays: Long, val items: List<HistoryTopRow>,
)

/** Server calendar date in the requested zone; counts run from six days ago through today. */
data class HistoryWeek(val today: LocalDate, val counts: List<Long>)

fun interface HistoryCalendarApi {
    suspend fun top(grant: OnlineGrant, key: HistoryTopKey): HistoryTopResult
}

class HistoryCalendarHttpFailure(val status: Int, val retryAfterMs: Long?) : IOException("History HTTP $status") {
    val temporary: Boolean get() = status in setOf(408, 429, 500, 502, 503, 504)
}

class HistoryCalendarClient(private val sessions: SessionRepository, private val identity: AccountIdentity) : HistoryCalendarApi {
    override suspend fun top(grant: OnlineGrant, key: HistoryTopKey): HistoryTopResult {
        val response = sessions.get(identity, historyPath + "top", key.query, requiredGrant = grant)
        if (response.status != 200) throw HistoryCalendarHttpFailure(response.status, response.retryAfterMs)
        return decodeHistoryTop(response.bytes, key)
    }

    suspend fun week(grant: OnlineGrant, timeZone: String): HistoryWeek {
        require(timeZone in namedZones || fixedOffset.matches(timeZone))
        val response = sessions.get(identity, historyPath + "week", listOf("timeZone" to timeZone), requiredGrant = grant)
        if (response.status != 200) throw HistoryCalendarHttpFailure(response.status, response.retryAfterMs)
        return decodeHistoryWeek(response.bytes)
    }
}

internal fun decodeHistoryWeek(bytes: ByteArray): HistoryWeek {
    val body = StrictJsonObject.parse(bytes, 4096)
    require(body.keys == setOf("today", "counts"))
    val date = body.string("today")
    require(date.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")))
    val counts = body.getValue("counts").jsonArray
    require(counts.size == 7)
    return HistoryWeek(LocalDate.parse(date), counts.map { element ->
        val value = element.jsonPrimitive
        require(!value.isString && whole.matches(value.content))
        value.content.toLong()
    })
}

internal fun decodeHistoryTop(bytes: ByteArray, key: HistoryTopKey): HistoryTopResult {
    val top = StrictJsonObject.parse(bytes, 2 * 1024 * 1024)
    require(top.string("period") == key.wirePeriod && top.string("kind") == key.kind.wire &&
        top.string("timeZone") == key.timeZone)
    require(if (key.artistId == null) "artistId" !in top else top.string("artistId") == key.artistId)
    val (start, end) = if (key.period == null) {
        require("startAt" !in top && "endAt" !in top)
        null to null
    } else {
        val start = top.instant("startAt")
        val end = top.instant("endAt")
        val zone = ZoneId.of(key.timeZone)
        // Accept the server's actual UTC cutoffs, including timezone database rule differences.
        require(start < end && start.nearDay(key.period.firstDay, zone) && end.nearDay(key.period.endDay, zone))
        start to end
    }
    val total = top.number("totalPlays")
    val rows = top.getValue("items") as? JsonArray ?: error("Invalid history rows")
    require(rows.size <= (if (key.artistId == null) 100 else 5))
    val seen = hashSetOf<String>()
    val items = rows.map { element ->
        val row = element as? JsonObject ?: error("Invalid history row")
        val id = validMusicEntityId(row.string("id"))
        val name = row.string("name")
        val plays = row.number("plays")
        require(seen.add(id) && plays in 1..total)
        val missing = row["metadataMissing"]?.let {
            require(it is JsonPrimitive && !it.isString)
            requireNotNull(it.booleanOrNull)
        } ?: false
        val item = row["item"]?.takeUnless { it == JsonNull }?.let(PositiveMusicItemProjection::decode)
        require(item == null || (item.id == id && item.kind == key.kind.musicKind && !missing))
        HistoryTopRow(id, name, plays, item, missing)
    }
    return HistoryTopResult(key, start, end, top.instant("asOf"), total, items)
}

private val whole = Regex("0|[1-9][0-9]*")
private val timestamp = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?Z")
private fun JsonObject.string(key: String) = (getValue(key) as? JsonPrimitive)
    ?.takeIf { it.isString }?.content ?: error("Invalid $key")
private fun JsonObject.number(key: String) = (getValue(key) as? JsonPrimitive)
    ?.takeIf { !it.isString && whole.matches(it.content) }?.content?.toLong() ?: error("Invalid $key")
private fun JsonObject.instant(key: String) = string(key).let { require(timestamp.matches(it)); Instant.parse(it) }
private fun Instant.nearDay(day: LocalDate, zone: ZoneId) = atZone(zone).toLocalDate() in day.minusDays(1)..day.plusDays(1)
