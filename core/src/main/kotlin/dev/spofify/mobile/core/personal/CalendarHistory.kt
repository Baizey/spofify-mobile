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
import kotlinx.serialization.json.*

private val historyPath = listOf("api", "me", "history", "v1")
private val zoneIds by lazy { (ZoneId.getAvailableZoneIds() + "UTC").sorted() }
val historyTimeZones: List<String> get() = zoneIds

data class HistoryPreferences(val timeZone: String, val revision: Long) {
    init { require(timeZone in historyTimeZones && revision > 0) }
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

    /** Offset 0 is the account's present; clamp to the first period accepted by the wire. */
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

data class HistoryTopKey(val period: HistoryPeriod, val kind: HistoryTopKind, val timeZone: String)

data class HistoryTopRow(val id: String, val name: String, val plays: Long, val item: MusicItem?, val metadataMissing: Boolean)

data class HistoryTopResult(
    val key: HistoryTopKey, val startAt: Instant, val endAt: Instant, val asOf: Instant,
    val totalPlays: Long, val items: List<HistoryTopRow>,
)

interface HistoryCalendarApi {
    suspend fun preferences(grant: OnlineGrant): HistoryPreferences
    suspend fun top(grant: OnlineGrant, key: HistoryTopKey): HistoryTopResult
    /** null is an explicit CAS conflict. The caller must GET; never replay a PUT. */
    suspend fun setTimeZone(grant: OnlineGrant, timeZone: String, expectedRevision: Long): HistoryPreferences?
}

class HistoryCalendarHttpFailure(val status: Int, val retryAfterMs: Long?) : IOException("History HTTP $status") {
    val temporary: Boolean get() = status in setOf(408, 429, 500, 502, 503, 504)
}

class HistoryCalendarClient(private val sessions: SessionRepository, private val identity: AccountIdentity) : HistoryCalendarApi {
    override suspend fun preferences(grant: OnlineGrant): HistoryPreferences {
        val response = sessions.get(identity, historyPath + "preferences", requiredGrant = grant)
        if (response.status != 200) throw HistoryCalendarHttpFailure(response.status, response.retryAfterMs)
        return decodeHistoryPreferences(response.bytes)
    }

    override suspend fun top(grant: OnlineGrant, key: HistoryTopKey): HistoryTopResult {
        val response = sessions.get(identity, historyPath + "top",
            listOf("period" to key.period.wire, "kind" to key.kind.wire), requiredGrant = grant)
        if (response.status != 200) throw HistoryCalendarHttpFailure(response.status, response.retryAfterMs)
        return decodeHistoryTop(response.bytes, key)
    }

    override suspend fun setTimeZone(grant: OnlineGrant, timeZone: String, expectedRevision: Long): HistoryPreferences? {
        val proposed = HistoryPreferences(timeZone, expectedRevision)
        val body = buildJsonObject { put("timeZone", proposed.timeZone); put("expectedRevision", proposed.revision) }
        val response = sessions.mutate(identity, historyPath + "preferences", "PUT", body.toString(), requiredGrant = grant)
        if (response.status == 409) return null
        if (response.status != 200) throw HistoryCalendarHttpFailure(response.status, response.retryAfterMs)
        return decodeHistoryPreferences(response.bytes).also {
            require(it.timeZone == timeZone && it.revision >= expectedRevision && it.revision - expectedRevision <= 1)
        }
    }
}

internal fun decodeHistoryPreferences(bytes: ByteArray): HistoryPreferences =
    StrictJsonObject.parse(bytes, 4096).let { HistoryPreferences(it.string("timeZone"), it.number("revision")) }

internal fun decodeHistoryTop(bytes: ByteArray, key: HistoryTopKey): HistoryTopResult {
    val top = StrictJsonObject.parse(bytes, 2 * 1024 * 1024)
    require(top.string("period") == key.period.wire && top.string("kind") == key.kind.wire)
    // The preference may have changed remotely after the client read it. Never key the response
    // by the old zone or combine it with the old period selection.
    if (top.string("timeZone") != key.timeZone) throw HistoryCalendarZoneChanged()
    val start = top.instant("startAt")
    val end = top.instant("endAt")
    val zone = ZoneId.of(key.timeZone)
    // The server owns exact UTC cutoffs (its tzdb can differ from this device's). At midnight
    // transitions it can choose a different side of an overlap/gap. Validate the calendar dates
    // with a one-day margin rather than rejecting a legitimate response because of our tzdb.
    require(start < end && start.nearDay(key.period.firstDay, zone) && end.nearDay(key.period.endDay, zone))
    val total = top.number("totalPlays")
    val rows = top.getValue("items") as? JsonArray ?: error("Invalid history rows")
    require(rows.size <= 100)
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

class HistoryCalendarZoneChanged : Exception("History time zone changed")

private val whole = Regex("0|[1-9][0-9]*")
private val timestamp = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?Z")
private fun JsonObject.string(key: String) = (getValue(key) as? JsonPrimitive)
    ?.takeIf { it.isString }?.content ?: error("Invalid $key")
private fun JsonObject.number(key: String) = (getValue(key) as? JsonPrimitive)
    ?.takeIf { !it.isString && whole.matches(it.content) }?.content?.toLong() ?: error("Invalid $key")
private fun JsonObject.instant(key: String) = string(key).let { require(timestamp.matches(it)); Instant.parse(it) }
private fun Instant.nearDay(day: LocalDate, zone: ZoneId) = atZone(zone).toLocalDate() in day.minusDays(1)..day.plusDays(1)
