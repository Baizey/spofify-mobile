package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.personal.*
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CalendarHistorySourceTest {
    @Test fun onlyVisibleOnlineRequestsAndExactBucketLastGoodIncludingSuccessfulEmpty() = runTest {
        val f = Fixture(this)
        assertEquals(0, f.reads)
        assertNull(f.snapshot().result)
        val watch = f.watch()
        assertEquals(1, f.reads)
        assertEquals(9L, f.snapshot().result?.totalPlays)
        watch.cancelAndJoin()
        f.result = CompletableDeferred()
        f.watch()
        assertEquals(9L, f.snapshot().result?.totalPlays)
        f.selection.value = TopSelection(kind = HistoryTopKind.ARTISTS)
        runCurrent()
        assertNull(f.snapshot().result)
        f.selection.value = TopSelection()
        runCurrent()
        assertEquals(9L, f.snapshot().result?.totalPlays)
        f.result!!.complete(0)
        runCurrent()
        assertEquals(0L, f.snapshot().result?.totalPlays)
        sessionsOffline(f)
        val requestCount = f.requested.size
        assertEquals(TopStatus.OFFLINE, f.snapshot().status)
        assertEquals(0L, f.snapshot().result?.totalPlays)
        f.selection.value = TopSelection(fixedPeriod = HistoryPeriod(2026, 1))
        runCurrent()
        assertNull(f.snapshot().result)
        assertEquals(requestCount, f.requested.size)
        assertEquals(2, f.reads)
    }

    @Test fun periodControlsReachArbitraryMonthsAndYearsAndStopAtAccountPresent() = runTest {
        val f = Fixture(this, Instant.parse("2026-01-01T04:30:00Z"))
        f.serverPrefs = HistoryPreferences("America/New_York", 1)
        f.watch()
        fun step(earlier: Boolean) {
            val view = f.snapshot()
            f.selection.value = view.selection.move(earlier, requireNotNull(view.currentMonth))
            runCurrent()
        }
        fun unit(target: HistoryUnit) {
            val view = f.snapshot()
            f.selection.value = view.selection.changeUnit(target, view.currentMonth)
            runCurrent()
        }
        assertEquals(HistoryPeriod(2025, 12), f.snapshot().period)
        assertFalse(f.snapshot().canGoLater)
        step(earlier = false)
        assertEquals(1, f.requested.size)
        repeat(2) { step(earlier = true) }
        assertEquals(HistoryPeriod(2025, 10), f.requested.last().period)
        assertTrue(f.snapshot().canGoLater)
        unit(HistoryUnit.YEAR)
        assertEquals(HistoryPeriod(2025), f.requested.last().period)
        repeat(2) { step(earlier = true) }
        assertEquals(HistoryPeriod(2023), f.requested.last().period)
        unit(HistoryUnit.MONTH)
        assertEquals(HistoryPeriod(2023, 12), f.requested.last().period)
        repeat(9) { step(earlier = true) }
        assertEquals(HistoryPeriod(2023, 3), f.requested.last().period)
        unit(HistoryUnit.YEAR)
        assertEquals(HistoryPeriod(2023), f.requested.last().period)
        repeat(3) { step(earlier = false) }
        assertEquals(HistoryPeriod(2025), f.snapshot().period)
        assertNull(f.selection.value.fixedPeriod)
        assertFalse(f.snapshot().canGoLater)
        unit(HistoryUnit.MONTH)
        assertEquals(HistoryPeriod(2025, 12), f.snapshot().period)
    }

    @Test fun monthToPresentYearKeepsFollowingNewYearInTheAccountZone() = runTest {
        val f = Fixture(this, Instant.parse("2026-01-01T04:59:00Z"))
        f.serverPrefs = HistoryPreferences("America/New_York", 1)
        f.selection.value = TopSelection(fixedPeriod = HistoryPeriod(2025, 11))
        f.watch()
        val currentMonth = requireNotNull(f.snapshot().currentMonth)
        assertEquals(HistoryPeriod(2025, 12), currentMonth)
        assertEquals(HistoryPeriod(2024), TopSelection(fixedPeriod = HistoryPeriod(2024, 11))
            .changeUnit(HistoryUnit.YEAR, currentMonth).fixedPeriod)
        f.selection.value = f.selection.value.changeUnit(HistoryUnit.YEAR, currentMonth)
        runCurrent()
        assertNull(f.selection.value.fixedPeriod)
        assertEquals(HistoryPeriod(2025), f.requested.last().period)
        f.instant = Instant.parse("2026-01-01T05:00:00Z")
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(HistoryPeriod(2026), f.snapshot().period)
        assertEquals(HistoryPeriod(2026), f.requested.last().period)
        assertFalse(f.snapshot().canGoLater)
    }

    @Test fun historicalSelectionStaysPinnedAtRolloverAndWhenAccountZoneChanges() = runTest {
        val f = Fixture(this, Instant.parse("2026-03-01T04:30:00Z"))
        val fixed = HistoryPeriod(2024, 3)
        f.serverPrefs = HistoryPreferences("America/New_York", 1)
        f.selection.value = TopSelection(fixedPeriod = fixed)
        f.watch()
        assertEquals(HistoryPeriod(2026, 2), f.snapshot().currentMonth)
        assertEquals(fixed, f.requested.single().period)
        f.instant = Instant.parse("2026-04-01T03:59:59Z")
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(HistoryPeriod(2026, 3), f.snapshot().currentMonth)
        assertEquals(fixed, f.snapshot().period)
        assertEquals(1, f.requested.size)
        f.edits.emit(HistoryZoneEdit("UTC", f.serverPrefs))
        runCurrent()
        assertEquals(HistoryPeriod(2026, 4), f.snapshot().currentMonth)
        assertEquals(fixed, f.snapshot().period)
        assertEquals(HistoryTopKey(fixed, HistoryTopKind.TRACKS, "UTC"), f.requested.last())
    }

    @Test fun knownClearCancelsAnInFlightReadAndInvalidatesAcrossKinds() = runTest {
        val f = Fixture(this)
        f.watch()
        f.selection.value = TopSelection(kind = HistoryTopKind.ALBUMS)
        runCurrent()
        val oldFetch = CompletableDeferred<Long>()
        f.result = oldFetch
        f.selection.value = TopSelection()
        runCurrent()
        assertNotNull(f.snapshot().result)
        f.result = CompletableDeferred()
        f.source.clear()
        runCurrent()
        oldFetch.complete(99L)
        runCurrent()
        assertNull(f.snapshot().result)
        assertNull(f.source.snapshot(TopSelection(kind = HistoryTopKind.ALBUMS)).result)
        f.result!!.complete(0L)
        runCurrent()
        assertEquals(0L, f.snapshot().result?.totalPlays)
    }

    @Test fun preferenceConflictGetsFreshZoneWithoutWriteReplayAndRekeysCalendar() = runTest {
        val f = Fixture(this)
        f.watch()
        assertEquals(HistoryPeriod(2026, 3), f.requested.single().period)
        val prior = f.snapshot().preferences!!
        f.serverPrefs = HistoryPreferences("America/Los_Angeles", 2)
        f.result = CompletableDeferred()
        f.edits.emit(HistoryZoneEdit("Asia/Tokyo", prior))
        runCurrent()
        assertEquals(listOf("Asia/Tokyo" to 1L), f.writes)
        assertEquals(2, f.reads)
        assertEquals(f.serverPrefs, f.snapshot().preferences)
        assertEquals(HistoryZoneNotice.CHANGED_ELSEWHERE, f.snapshot().zoneNotice)
        assertEquals(HistoryPeriod(2026, 2), f.requested.last().period)
        assertNull(f.snapshot().result)
        f.result!!.complete(4)
        runCurrent()
        f.edits.emit(HistoryZoneEdit("Asia/Tokyo", f.serverPrefs))
        runCurrent()
        assertEquals(listOf("Asia/Tokyo" to 1L, "Asia/Tokyo" to 2L), f.writes)
        assertEquals(HistoryPreferences("Asia/Tokyo", 3), f.snapshot().preferences)
        assertEquals(HistoryPeriod(2026, 3), f.requested.last().period)
        assertEquals(2, f.reads)
    }

    @Test fun missingApiStopsPermanentlyWhileTransientTopReadRetriesOnce() = runTest {
        val f = Fixture(this)
        f.preferencesFailure = HistoryCalendarHttpFailure(404, null)
        val hidden = f.watch()
        advanceTimeBy(3000)
        assertEquals(TopStatus.UNAVAILABLE, f.snapshot().status)
        assertEquals(1, f.reads)
        assertTrue(f.requested.isEmpty())
        hidden.cancelAndJoin()
        f.preferencesFailure = null
        f.topFailure = HistoryCalendarHttpFailure(503, 800)
        f.watch()
        assertEquals(1, f.requested.size)
        advanceTimeBy(799)
        runCurrent()
        assertEquals(1, f.requested.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, f.requested.size)
        advanceTimeBy(3000)
        assertEquals(2, f.requested.size)
        assertEquals(TopStatus.UNAVAILABLE, f.snapshot().status)
    }

    @Test fun retiringGrantCancelsReadsAndAccountSwitchWhileOfflineCannotExposeCache() = runTest {
        val f = Fixture(this)
        val watch = f.watch()
        val cached = f.snapshot().result
        assertNotNull(cached)
        watch.cancelAndJoin()
        f.result = CompletableDeferred()
        f.watch()
        assertEquals(2, f.requested.size)
        sessionsOffline(f)
        assertEquals(1, f.cancelledReads)
        assertEquals(cached, f.snapshot().result)
        f.sessions.useManualLogin()
        f.sessions.signIn(f.origin, "Other", "unused")
        runCurrent()
        assertNull(f.snapshot().result)
        assertNull(f.snapshot().preferences)
        assertEquals(2, f.requested.size)
    }

    private suspend fun TestScope.sessionsOffline(f: Fixture) {
        f.sessions.setManualOffline(true)
        runCurrent()
    }

    private class Fixture(private val test: TestScope,
        var instant: Instant = Instant.parse("2026-03-01T04:30:00Z")) : HistoryCalendarApi {
        val origin = "https://history.example"
        private val summary = SessionSummary("one", "Listener", "user", "csrf-one")
        private val store = StoredSession(origin, "__Host-spofify_session=one; Path=/; Secure; HttpOnly", summary, null)
        private val dispatcher = StandardTestDispatcher(test.testScheduler)
        val sessions = SessionRepository(object : SessionStore {
            override fun read() = store
            override fun write(value: StoredSession?) = Unit
        }, object : LoginStore {
            override fun read(): RememberedLogin? = null
            override fun write(value: RememberedLogin) = Unit
        }, AuthApiFactory { server ->
            object : AuthApi {
                override val origin = server
                override fun cancel() = Unit
                override fun validateCookie(cookie: String) = Unit
                private val other = SessionSummary("two", "Other", "user", "csrf-two")
                override suspend fun login(username: String, password: String) = AuthReply(other, "__Host-spofify_session=two; Path=/; Secure; HttpOnly", null)
                override suspend fun session(cookie: String) = AuthReply(if (cookie.contains("=two")) other else summary, null, null)
                override suspend fun logout(cookie: String, csrfToken: String) = Unit
            }
        }, test.backgroundScope, dispatcher, manualOfflineStore = object : ManualOfflineStore {
            override fun read() = false
            override fun write(enabled: Boolean) = Unit
        })
        val source: CalendarHistorySource
        val selection = MutableStateFlow(TopSelection())
        val edits = MutableSharedFlow<HistoryZoneEdit>(extraBufferCapacity = 1)
        val requested = mutableListOf<HistoryTopKey>()
        val writes = mutableListOf<Pair<String, Long>>()
        var serverPrefs = HistoryPreferences("UTC", 1)
        var reads = 0
        var cancelledReads = 0
        var result: CompletableDeferred<Long>? = null
        var topFailure: Exception? = null
        var preferencesFailure: Exception? = null

        init {
            sessions.start()
            test.runCurrent()
            val identity = requireNotNull(sessions.onlineGrant.value).identity
            source = CalendarHistorySource(identity, sessions, this, clock = { instant }, io = dispatcher)
        }

        fun snapshot() = source.snapshot(selection.value)
        fun watch(): Job = test.backgroundScope.launch(dispatcher) { source.watch(selection, edits) }.also { test.runCurrent() }
        override suspend fun preferences(grant: OnlineGrant): HistoryPreferences {
            reads++
            preferencesFailure?.let { throw it }
            return serverPrefs
        }

        override suspend fun top(grant: OnlineGrant, key: HistoryTopKey): HistoryTopResult {
            requested += key
            topFailure?.let { throw it }
            val total = try { result?.await() ?: 9L } catch (cancelled: CancellationException) {
                cancelledReads++
                throw cancelled
            }
            return HistoryTopResult(key, instant, instant.plusSeconds(86400), instant, total, emptyList())
        }

        override suspend fun setTimeZone(grant: OnlineGrant, timeZone: String, expectedRevision: Long): HistoryPreferences? {
            writes += timeZone to expectedRevision
            if (serverPrefs.revision != expectedRevision) return null
            return HistoryPreferences(timeZone, expectedRevision + 1).also { serverPrefs = it }
        }
    }
}
