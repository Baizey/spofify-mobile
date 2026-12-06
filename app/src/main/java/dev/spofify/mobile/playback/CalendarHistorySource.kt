package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.AuthFailure
import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.auth.SessionRepository
import dev.spofify.mobile.core.personal.*
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

internal data class TopSelection(
    val unit: HistoryUnit = HistoryUnit.MONTH,
    val fixedPeriod: HistoryPeriod? = null, // null follows the account's present; past choices are absolute
    val kind: HistoryTopKind = HistoryTopKind.TRACKS,
) {
    init { require(fixedPeriod == null || (fixedPeriod.month != null) == (unit == HistoryUnit.MONTH)) }

    fun currentPeriod(currentMonth: HistoryPeriod) = if (unit == HistoryUnit.MONTH) currentMonth else currentMonth.copy(month = null)

    fun period(currentMonth: HistoryPeriod): HistoryPeriod {
        val current = currentPeriod(currentMonth)
        return fixedPeriod?.takeIf { it.earlierPeriods <= current.earlierPeriods } ?: current
    }

    fun move(earlier: Boolean, currentMonth: HistoryPeriod): TopSelection {
        val current = currentPeriod(currentMonth)
        val distance = current.earlierPeriods - period(currentMonth).earlierPeriods
        val target = (distance + if (earlier) 1 else -1).coerceIn(0, current.earlierPeriods)
        if (target == distance) return this
        return copy(fixedPeriod = current.earlierBy(target).takeIf { target != 0 })
    }

    fun changeUnit(target: HistoryUnit, currentMonth: HistoryPeriod?): TopSelection {
        if (unit == target) return this
        if (currentMonth == null) return copy(unit = target, fixedPeriod = null)
        val selected = period(currentMonth)
        val next = when {
            target == HistoryUnit.YEAR -> HistoryPeriod(selected.year).takeIf { selected.year < currentMonth.year }
            selected.year == currentMonth.year -> null // latest month in the present year
            else -> HistoryPeriod(selected.year, 12) // latest month in the selected past year
        }
        return copy(unit = target, fixedPeriod = next)
    }
}

internal data class HistoryZoneEdit(val timeZone: String, val expected: HistoryPreferences)
internal enum class TopStatus { LOADING, OFFLINE, UNAVAILABLE, READY }
internal enum class HistoryZoneNotice { CHANGED_ELSEWHERE, NOT_CONFIRMED }
internal data class CalendarHistoryView(
    val selection: TopSelection,
    val preferences: HistoryPreferences? = null,
    val currentMonth: HistoryPeriod? = null,
    val period: HistoryPeriod? = null,
    val result: HistoryTopResult? = null,
    val status: TopStatus = TopStatus.LOADING,
    val canChangeZone: Boolean = false,
    val zoneNotice: HistoryZoneNotice? = null,
) {
    val canGoEarlier: Boolean get() = (period?.earlierPeriods ?: 0) > 0
    val canGoLater: Boolean get() = currentMonth?.let { period != selection.currentPeriod(it) } == true
}

/** Owned by one exact account, independent of Recent, with a resumed Top screen as its only reader. */
internal class CalendarHistorySource(
    private val identity: AccountIdentity,
    private val sessions: SessionRepository,
    private val api: HistoryCalendarApi = HistoryCalendarClient(sessions, identity),
    private val clock: () -> Instant = Instant::now,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val state = MutableStateFlow(Saved())
    private val now = MutableStateFlow(clock())

    private data class Saved(
        val preferences: HistoryPreferences? = null,
        val results: Map<HistoryTopKey, HistoryTopResult> = emptyMap(),
        val clearGeneration: Long = 0,
        val failed: HistoryTopKey? = null,
        val preferencesUnavailable: Boolean = false,
        val writable: Boolean = false,
        val zoneNotice: HistoryZoneNotice? = null,
    )

    private data class Request(val preferences: HistoryPreferences, val key: HistoryTopKey, val clearGeneration: Long)

    fun snapshot(selection: TopSelection): CalendarHistoryView =
        render(state.value, selection, clock(), sessions.onlineGrant.value)

    fun view(selection: Flow<TopSelection>): Flow<CalendarHistoryView> =
        combine(state, selection, now, sessions.onlineGrant, sessions.state) { saved, selected, _, grant, _ ->
            render(saved, selected, clock(), grant)
        }.distinctUntilChanged()

    private fun render(saved: Saved, selected: TopSelection, instant: Instant, grant: OnlineGrant?): CalendarHistoryView {
        if (!sessions.isCurrent(identity)) return CalendarHistoryView(selected, status = TopStatus.OFFLINE)
        val online = grant?.identity == identity
        val zone = saved.preferences?.timeZone
        val currentMonth = zone?.let { accountMonth(instant, it) }
        val selectedPeriod = currentMonth?.let(selected::period)
        val key = zone?.let { timeZone -> selectedPeriod?.let { HistoryTopKey(it, selected.kind, timeZone) } }
        val result = saved.results[key]
        val status = when {
            !online -> TopStatus.OFFLINE
            saved.preferencesUnavailable || (key != null && saved.failed == key) -> TopStatus.UNAVAILABLE
            result != null -> TopStatus.READY
            else -> TopStatus.LOADING
        }
        return CalendarHistoryView(selected, saved.preferences, currentMonth, selectedPeriod, result, status,
            online && saved.writable, saved.zoneNotice)
    }

    /** Called at the same accepted live clear signal as Recent, not on inferred empty history. */
    fun clear() {
        state.update { it.copy(results = emptyMap(), clearGeneration = it.clearGeneration + 1, failed = null) }
    }

    // Invoked only by the mounted, resumed and unobscured Top surface; UI inputs don't replay.
    suspend fun watch(selection: StateFlow<TopSelection>, edits: Flow<HistoryZoneEdit>): Unit = coroutineScope {
        launch {
            while (true) {
                val instant = clock()
                now.value = instant
                // Check at the next UTC minute, including account-zone boundary and clock changes.
                delay(60_000L - Math.floorMod(instant.toEpochMilli(), 60_000L))
            }
        }
        sessions.onlineGrant.collectLatest { grant ->
            if (grant?.identity != identity) return@collectLatest
            try {
                sessions.withOnlineGrant(grant) { watchGranted(grant, selection, edits) }
            } finally {
                state.update { it.copy(writable = false) }
            }
        }
    }

    private suspend fun watchGranted(grant: OnlineGrant, selection: StateFlow<TopSelection>, edits: Flow<HistoryZoneEdit>): Unit = coroutineScope {
        var reconciledZone = false
        val reconcile = Channel<Unit>(Channel.CONFLATED)
        val confirmed = MutableStateFlow(false)
        fun publishPreferences(preferences: HistoryPreferences?) {
            sessions.publishIfCurrent(grant) {
                state.update { saved ->
                    val changed = saved.preferences != preferences
                    saved.copy(preferences = preferences, writable = preferences != null,
                        results = if (changed) emptyMap() else saved.results,
                        clearGeneration = saved.clearGeneration + if (changed) 1 else 0,
                        failed = null, preferencesUnavailable = preferences == null)
                }
                confirmed.value = preferences != null
            }
        }
        suspend fun refreshPreferences() {
            val read = guardedRead { api.preferences(grant) }
            if (read != null) publishPreferences(read)
            else sessions.publishIfCurrent(grant) {
                // On an ordinary refresh failure the last known preference/result can still be displayed.
                state.update { it.copy(preferencesUnavailable = true, writable = false) }
            }
        }
        sessions.publishIfCurrent(grant) { state.update { it.copy(zoneNotice = null) } }
        refreshPreferences()
        launch {
            combine(state, selection, now, confirmed) { saved, selected, instant, ready ->
                saved.takeIf { ready }?.let { request(it, selected, instant) }
            }.distinctUntilChanged().collectLatest { request ->
                if (request == null) return@collectLatest
                try {
                    val result = guardedRead { api.top(grant, request.key) }
                    currentCoroutineContext().ensureActive()
                    sessions.publishIfCurrent(grant) {
                        if (request != request(state.value, selection.value, clock())) return@publishIfCurrent
                        state.update { saved ->
                            if (result == null) saved.copy(failed = request.key)
                            else saved.copy(failed = null, results = (saved.results - request.key + (request.key to result))
                                .entries.takeLastEntries(MAX_BUCKETS))
                        }
                    }
                } catch (_: HistoryCalendarZoneChanged) {
                    currentCoroutineContext().ensureActive()
                    sessions.publishIfCurrent(grant) {
                        if (request != request(state.value, selection.value, clock())) return@publishIfCurrent
                        // Drop the wrong zoning immediately; one independent preference reconciliation per visit/grant.
                        publishPreferences(null)
                        if (!reconciledZone) reconcile.trySend(Unit)
                    }
                }
            }
        }
        merge(edits.map<HistoryZoneEdit, HistoryZoneEdit?> { it }, reconcile.receiveAsFlow().map { null }).collect { edit ->
            if (edit == null) {
                reconciledZone = true
                refreshPreferences()
                return@collect
            }
            val saved = state.value
            if (!saved.writable || edit.expected != saved.preferences || edit.timeZone !in historyTimeZones ||
                edit.timeZone == edit.expected.timeZone) return@collect
            sessions.publishIfCurrent(grant) { state.update { it.copy(writable = false, zoneNotice = null) } }
            var completed = false
            try {
                val changed = withContext(io) { api.setTimeZone(grant, edit.timeZone, edit.expected.revision) }
                if (changed != null) publishPreferences(changed)
                else {
                    publishPreferences(null)
                    sessions.publishIfCurrent(grant) { state.update { it.copy(zoneNotice = HistoryZoneNotice.CHANGED_ELSEWHERE) } }
                    refreshPreferences()
                }
                completed = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // An uncertain write is never replayed. A GET is safe, and the previous zone may no longer be valid.
                val rejected = failure is HistoryCalendarHttpFailure && failure.status in setOf(400, 403, 422)
                if (!rejected) publishPreferences(null)
                sessions.publishIfCurrent(grant) { state.update { it.copy(zoneNotice = HistoryZoneNotice.NOT_CONFIRMED) } }
                if (!rejected) refreshPreferences() else publishPreferences(saved.preferences)
                completed = true
            } finally {
                if (!completed) state.update { it.copy(preferences = null, results = emptyMap(), writable = false) }
            }
        }
    }

    private fun request(saved: Saved, selected: TopSelection, instant: Instant): Request? {
        val preferences = saved.preferences ?: return null
        val period = accountMonth(instant, preferences.timeZone)?.let(selected::period) ?: return null
        return Request(preferences, HistoryTopKey(period, selected.kind, preferences.timeZone), saved.clearGeneration)
    }

    private fun accountMonth(now: Instant, zone: String) =
        runCatching { historyPeriod(now, zone, HistoryUnit.MONTH) }.getOrNull()

    private suspend fun <T> guardedRead(read: suspend () -> T): T? {
        repeat(2) { attempt ->
            try {
                return withContext(io) { read() }
            } catch (failure: Exception) {
                if (failure is CancellationException || failure is HistoryCalendarZoneChanged) throw failure
                val wait = maxOf(450L, (failure as? HistoryCalendarHttpFailure)?.retryAfterMs ?: 0L)
                val transient = when (failure) {
                    is HistoryCalendarHttpFailure -> failure.temporary
                    is AuthFailure -> failure.transient
                    else -> failure is IOException
                }
                if (!transient || attempt != 0 || wait > 2_000L) return null
                delay(wait)
            }
        }
        return null
    }

    private companion object {
        const val MAX_BUCKETS = 16 // arbitrary periods; keep only the most recently fetched exact keys
    }
}

private fun Set<Map.Entry<HistoryTopKey, HistoryTopResult>>.takeLastEntries(count: Int) =
    toList().takeLast(count).associate { it.key to it.value }
