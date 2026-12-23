package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.auth.SessionRepository
import dev.spofify.mobile.core.personal.*
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal enum class HistoryTab(val label: String, val calendarUnit: HistoryUnit? = null) {
    RECENT("Recent"), TOP("Top"), YEAR("Year", HistoryUnit.YEAR), MONTH("Month", HistoryUnit.MONTH),
}

/** The tab and rank are independent of the last calendar choice. null period follows the device. */
internal data class TopSelection(
    val tab: HistoryTab = HistoryTab.TOP,
    val unit: HistoryUnit = HistoryUnit.MONTH,
    val fixedPeriod: HistoryPeriod? = null,
    val kind: HistoryTopKind = HistoryTopKind.TRACKS,
    val artistId: String? = null,
) {
    init {
        require(tab.calendarUnit == null || tab.calendarUnit == unit)
        require(fixedPeriod == null || (fixedPeriod.month != null) == (unit == HistoryUnit.MONTH))
    }

    fun currentPeriod(currentMonth: HistoryPeriod) = if (unit == HistoryUnit.MONTH) currentMonth else currentMonth.copy(month = null)

    fun period(currentMonth: HistoryPeriod): HistoryPeriod {
        val current = currentPeriod(currentMonth)
        return fixedPeriod?.takeIf { it.earlierPeriods <= current.earlierPeriods } ?: current
    }

    fun choosePeriod(target: HistoryPeriod, currentMonth: HistoryPeriod): TopSelection {
        val current = currentPeriod(currentMonth)
        if ((target.month != null) != (current.month != null) || target.earlierPeriods > current.earlierPeriods) return this
        return copy(fixedPeriod = target.takeUnless { it == current })
    }

    fun move(earlier: Boolean, currentMonth: HistoryPeriod): TopSelection {
        val current = currentPeriod(currentMonth)
        val distance = current.earlierPeriods - period(currentMonth).earlierPeriods
        val target = (distance + if (earlier) 1 else -1).coerceIn(0, current.earlierPeriods)
        if (target == distance) return this
        return choosePeriod(current.earlierBy(target), currentMonth)
    }

    fun changeTab(target: HistoryTab, currentMonth: HistoryPeriod?): TopSelection {
        val targetUnit = target.calendarUnit
        if (targetUnit == null || targetUnit == unit) return copy(tab = target)
        if (currentMonth == null) return copy(tab = target, unit = targetUnit, fixedPeriod = null)
        val selected = period(currentMonth)
        val next = when {
            targetUnit == HistoryUnit.YEAR -> HistoryPeriod(selected.year).takeIf { selected.year < currentMonth.year }
            selected.year == currentMonth.year -> null
            else -> HistoryPeriod(selected.year, 12)
        }
        return copy(tab = target, unit = targetUnit, fixedPeriod = next)
    }
}

internal enum class TopStatus { LOADING, OFFLINE, UNAVAILABLE, READY }
internal data class CalendarHistoryView(
    val selection: TopSelection,
    val currentMonth: HistoryPeriod? = null,
    val period: HistoryPeriod? = null,
    val result: HistoryTopResult? = null,
    val status: TopStatus = TopStatus.LOADING,
    val timeZone: String? = null,
) {
    val canGoEarlier: Boolean get() = (period?.earlierPeriods ?: 0) > 0
    val canGoLater: Boolean get() = period != null && currentMonth?.let { period != selection.currentPeriod(it) } == true
}

/** Exact account owner; Recent remains independent. Only a resumed, visible rank tab reads. */
internal class CalendarHistorySource(
    private val identity: AccountIdentity,
    private val sessions: SessionRepository,
    private val api: HistoryCalendarApi = HistoryCalendarClient(sessions, identity),
    private val clock: () -> Instant = Instant::now,
    private val deviceZone: () -> ZoneId = ZoneId::systemDefault,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val monotonicMs: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    private data class ClockReading(val instant: Instant, val zone: ZoneId, val wireZone: String?) {
        val currentMonth: HistoryPeriod? get() = runCatching { historyPeriod(instant, zone.id, HistoryUnit.MONTH) }.getOrNull()
    }
    private data class Saved(
        val clock: ClockReading,
        val results: Map<HistoryTopKey, HistoryTopResult> = emptyMap(),
        val generation: Long = 0,
        val failed: HistoryTopKey? = null,
        val temporaryFailure: Boolean = false,
        val refreshAfter: Long? = null,
    )
    private data class Request(val grant: OnlineGrant, val key: HistoryTopKey, val generation: Long)
    private val state = MutableStateFlow(Saved(readClock()))
    private val recovery = PersonalReadRecovery(monotonicMs)
    private val offline = combine(sessions.manualOffline, sessions.onlineValidation, ::isAccountOffline)

    fun snapshot(selection: TopSelection): CalendarHistoryView =
        render(state.value, selection, readClock(), sessions.onlineGrant.value,
            isAccountOffline(sessions.manualOffline.value, sessions.onlineValidation.value))

    fun view(selection: Flow<TopSelection>): Flow<CalendarHistoryView> =
        combine(state, selection, sessions.onlineGrant, sessions.state, offline) { saved, selected, grant, _, disconnected ->
            render(saved, selected, readClock(), grant, disconnected)
        }.distinctUntilChanged()

    private fun render(saved: Saved, selected: TopSelection, reading: ClockReading, grant: OnlineGrant?,
        disconnected: Boolean): CalendarHistoryView {
        if (!sessions.isCurrent(identity)) return CalendarHistoryView(selected, status = TopStatus.OFFLINE)
        val current = reading.currentMonth
        val key = key(selected, reading)
        val sameZone = saved.clock.zone == reading.zone
        val result = if (sameZone) saved.results[key] else null
        val status = when {
            disconnected -> TopStatus.OFFLINE
            grant?.identity != identity -> if (result == null) TopStatus.LOADING else TopStatus.READY
            key == null || sameZone && key == saved.failed -> TopStatus.UNAVAILABLE
            result != null -> TopStatus.READY
            else -> TopStatus.LOADING
        }
        val period = if (selected.tab.calendarUnit != null) current?.let(selected::period) else null
        return CalendarHistoryView(selected, current, period, result, status, reading.wireZone)
    }

    fun clear() { state.update { Saved(it.clock, generation = it.generation + 1) } }

    /** Every visible bucket, including an artist's tracks, may be affected. Coalesce receipt bursts
     * while fencing older reads immediately; a mere invalidation never blanks the last good rows. */
    fun historyChanged() {
        state.update { it.copy(generation = it.generation + 1, refreshAfter = monotonicMs() + 500L) }
    }

    /** A reconnect can have missed changes outside the 40-event socket tail. */
    fun accountRefreshed() {
        state.update { if (it.failed != null && !it.temporaryFailure) it else it.copy(generation = it.generation + 1) }
    }

    /** Also called for Android civil-time broadcasts while resumed. The ticker covers clock rollover. */
    fun clockChanged() {
        val fresh = readClock()
        state.update { old ->
            if (old.clock.zone == fresh.zone) old.copy(clock = fresh)
            else Saved(fresh, generation = old.generation + 1)
        }
    }

    suspend fun watch(selection: StateFlow<TopSelection>): Unit = coroutineScope {
        clockChanged()
        launch {
            while (true) {
                delay(60_000L - Math.floorMod(clock().toEpochMilli(), 60_000L))
                clockChanged()
            }
        }
        combine(state, selection, sessions.onlineGrant) { saved, selected, grant ->
            grant?.takeIf { it.identity == identity }?.let { owner -> key(selected, saved.clock)?.let { Request(owner, it, saved.generation) } }
        }.distinctUntilChanged().collectLatest { request ->
            if (request == null) return@collectLatest
            sessions.withOnlineGrant(request.grant) {
                state.value.refreshAfter?.let { delay(it - monotonicMs()) }
                state.update { if (it.failed == request.key) it.copy(failed = null) else it }
                val read = recovery.readHistory(request.grant) { withContext(io) { api.top(request.grant, request.key) } }
                val result = read.value
                currentCoroutineContext().ensureActive()
                sessions.publishIfCurrent(request.grant) {
                    val live = readClock()
                    state.update { saved ->
                        if (saved.generation != request.generation || saved.clock.zone != live.zone ||
                            key(selection.value, live) != request.key) return@update saved
                        if (result == null) saved.copy(failed = request.key, temporaryFailure = read.temporaryFailure)
                        else saved.copy(failed = null, results = (saved.results - request.key + (request.key to result))
                            .entries.toList().takeLast(MAX_BUCKETS).associate { it.key to it.value })
                    }
                }
            }
        }
    }

    private fun readClock(): ClockReading {
        val zone = deviceZone()
        return ClockReading(clock(), zone, historyRequestZone(zone))
    }

    private fun key(selection: TopSelection, reading: ClockReading): HistoryTopKey? {
        val zone = reading.wireZone ?: return null
        return when (selection.tab) {
            HistoryTab.RECENT -> null
            HistoryTab.TOP -> HistoryTopKey(null, selection.kind, zone, selection.artistId)
            HistoryTab.MONTH, HistoryTab.YEAR -> reading.currentMonth?.let { HistoryTopKey(selection.period(it), selection.kind, zone) }
        }
    }

    private companion object {
        const val MAX_BUCKETS = 16
    }
}
