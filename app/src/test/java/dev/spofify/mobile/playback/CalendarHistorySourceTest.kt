package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.personal.*
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CalendarHistorySourceTest {
    @Test fun onlyVisibleRankTabsReadAndExactBucketRetainsLastGoodUntilSuccessfulEmpty() = runTest {
        val f = Fixture(this)
        f.selection.value = TopSelection(tab = HistoryTab.RECENT)
        val watch = f.watch()
        assertTrue(f.requested.isEmpty())
        f.tab(HistoryTab.TOP)
        assertEquals(HistoryTopKey(null, HistoryTopKind.TRACKS, "UTC"), f.requested.single())
        assertEquals(9L, f.snapshot().result?.totalPlays)
        watch.cancelAndJoin()
        f.result = CompletableDeferred()
        f.watch()
        assertEquals(9L, f.snapshot().result?.totalPlays)
        f.selection.value = f.selection.value.copy(kind = HistoryTopKind.ARTISTS)
        runCurrent()
        assertNull(f.snapshot().result)
        f.selection.value = f.selection.value.copy(kind = HistoryTopKind.TRACKS)
        runCurrent()
        assertEquals(9L, f.snapshot().result?.totalPlays)
        f.result!!.complete(0)
        runCurrent()
        assertEquals(0L, f.snapshot().result?.totalPlays)
        f.tab(HistoryTab.RECENT)
        assertEquals(4, f.requested.size)
    }

    @Test fun calendarNavigationPreservesRankAndCalendarAcrossTopAndRecent() = runTest {
        val f = Fixture(this, Instant.parse("2026-01-01T04:30:00Z"), ZoneId.of("America/New_York"))
        f.selection.value = TopSelection(tab = HistoryTab.MONTH, kind = HistoryTopKind.GENRES)
        f.watch()
        assertEquals(HistoryPeriod(2025, 12), f.snapshot().period)
        assertFalse(f.snapshot().canGoLater)
        f.step(earlier = false)
        assertEquals(1, f.requested.size)
        repeat(2) { f.step(earlier = true) }
        assertEquals(HistoryPeriod(2025, 10), f.requested.last().period)
        f.tab(HistoryTab.TOP)
        assertNull(f.snapshot().period)
        assertEquals("all", f.requested.last().wirePeriod)
        f.tab(HistoryTab.RECENT)
        f.tab(HistoryTab.MONTH)
        assertEquals(HistoryPeriod(2025, 10), f.snapshot().period)
        f.tab(HistoryTab.YEAR)
        assertNull(f.selection.value.fixedPeriod)
        assertEquals(HistoryPeriod(2025), f.requested.last().period)
        repeat(2) { f.step(earlier = true) }
        assertEquals(HistoryPeriod(2023), f.requested.last().period)
        f.tab(HistoryTab.MONTH)
        assertEquals(HistoryPeriod(2023, 12), f.requested.last().period)
        assertEquals(HistoryTopKind.GENRES, f.requested.last().kind)
        val future = f.selection.value.choosePeriod(HistoryPeriod(2026, 1), requireNotNull(f.snapshot().currentMonth))
        assertEquals(f.selection.value, future)
    }

    @Test fun monthToPresentYearKeepsFollowingNewYearInTheDeviceZone() = runTest {
        val f = Fixture(this, Instant.parse("2026-01-01T04:59:00Z"), ZoneId.of("America/New_York"))
        f.selection.value = TopSelection(tab = HistoryTab.MONTH, fixedPeriod = HistoryPeriod(2025, 11))
        f.watch()
        assertEquals(HistoryPeriod(2025, 12), f.snapshot().currentMonth)
        f.tab(HistoryTab.YEAR)
        assertNull(f.selection.value.fixedPeriod)
        assertEquals(HistoryPeriod(2025), f.requested.last().period)
        f.instant = Instant.parse("2026-01-01T05:00:00Z")
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(HistoryPeriod(2026), f.snapshot().period)
        assertEquals(HistoryPeriod(2026), f.requested.last().period)
        assertFalse(f.snapshot().canGoLater)
        f.tab(HistoryTab.MONTH)
        assertEquals(HistoryPeriod(2026, 1), f.snapshot().period)
    }

    @Test fun zoneChangesCancelOldReadsAndInvalidateCacheWithoutMovingThePinnedPeriod() = runTest {
        val f = Fixture(this, Instant.parse("2026-04-01T03:59:59Z"), ZoneId.of("America/New_York"))
        val fixed = HistoryPeriod(2024, 3)
        f.selection.value = TopSelection(tab = HistoryTab.MONTH, fixedPeriod = fixed)
        val firstWatch = f.watch()
        assertEquals(HistoryPeriod(2026, 3), f.snapshot().currentMonth)
        assertEquals(fixed, f.requested.single().period)
        assertNotNull(f.snapshot().result)
        firstWatch.cancelAndJoin()
        val oldFetch = CompletableDeferred<Long>()
        f.result = oldFetch
        f.watch()
        assertNotNull(f.snapshot().result)
        f.zone = ZoneId.of("GMT+05:30")
        f.result = CompletableDeferred()
        f.source.clockChanged()
        runCurrent()
        assertEquals(1, f.cancelledReads)
        oldFetch.complete(99L)
        runCurrent()
        assertNull(f.snapshot().result)
        assertEquals(HistoryPeriod(2026, 4), f.snapshot().currentMonth)
        assertEquals(HistoryTopKey(fixed, HistoryTopKind.TRACKS, "+05:30"), f.requested.last())
        assertEquals(fixed, f.snapshot().period)
        f.result!!.complete(6L)
        runCurrent()
        assertEquals(6L, f.snapshot().result?.totalPlays)
        f.zone = ZoneId.of("America/New_York")
        f.result = CompletableDeferred()
        f.source.clockChanged()
        runCurrent()
        assertNull(f.snapshot().result) // a zone transition invalidates prior rows, even when returning to that zone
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

    @Test fun missingApiStopsWhileTransientRankingsRecoverOnTheSameView() = runTest {
        val f = Fixture(this)
        f.topFailure = HistoryCalendarHttpFailure(404, null)
        val hidden = f.watch()
        advanceTimeBy(3000)
        assertEquals(TopStatus.UNAVAILABLE, f.snapshot().status)
        repeat(3) { f.source.accountRefreshed(); runCurrent() }
        assertEquals(1, f.requested.size)
        assertNotNull(f.sessions.onlineGrant.value)
        hidden.cancelAndJoin()
        f.topFailure = HistoryCalendarHttpFailure(503, 8_000)
        f.watch()
        assertEquals(TopStatus.LOADING, f.snapshot().status)
        assertEquals(2, f.requested.size)
        advanceTimeBy(7_999)
        runCurrent()
        assertEquals(2, f.requested.size)
        f.topFailure = java.io.IOException()
        advanceTimeBy(1)
        runCurrent()
        assertEquals(3, f.requested.size)
        f.topFailure = null
        advanceTimeBy(4_001)
        assertEquals(4, f.requested.size)
        assertEquals(TopStatus.READY, f.snapshot().status)
        assertNotNull(f.snapshot().result)
    }

    @Test fun exhaustedRankingsKeepSavedResultsAndRecoverOnAFreshAccountSnapshot() = runTest {
        val f = Fixture(this)
        f.watch().cancelAndJoin()
        val saved = f.snapshot().result
        f.topFailure = HistoryCalendarHttpFailure(503, null)
        f.watch()
        advanceTimeBy(300_000)
        assertEquals(5, f.requested.size)
        assertEquals(TopStatus.UNAVAILABLE, f.snapshot().status)
        assertEquals(saved, f.snapshot().result)
        f.topFailure = null
        f.source.accountRefreshed()
        runCurrent()
        assertEquals(6, f.requested.size)
        assertEquals(TopStatus.READY, f.snapshot().status)
        f.source.accountRefreshed()
        runCurrent()
        assertEquals(7, f.requested.size) // A reconnect may have missed an out-of-tail play.
    }

    @Test fun changingRankingHonorsServerCooldownAndLeavingStopsRetries() = runTest {
        val f = Fixture(this)
        f.topFailure = HistoryCalendarHttpFailure(429, 10_000)
        val watch = f.watch()
        advanceTimeBy(1_000)
        f.tab(HistoryTab.YEAR)
        advanceTimeBy(8_999)
        assertEquals(1, f.requested.size)
        advanceTimeBy(2)
        assertEquals(2, f.requested.size)
        assertEquals(HistoryPeriod(2026), f.requested.last().period)
        watch.cancelAndJoin()
        advanceTimeBy(120_000)
        assertEquals(2, f.requested.size)
    }

    @Test fun validatingAnAccountKeepsCachedRanksVisibleAndNewTabsLoading() = runTest {
        val f = Fixture(this)
        f.watch()
        val cached = requireNotNull(f.snapshot().result)
        f.sessions.refresh()
        assertNull(f.sessions.onlineGrant.value)
        assertEquals(TopStatus.READY, f.snapshot().status)
        assertEquals(cached, f.snapshot().result)
        f.selection.value = TopSelection(tab = HistoryTab.MONTH)
        assertEquals(TopStatus.LOADING, f.snapshot().status)
        runCurrent()
        assertEquals(TopStatus.READY, f.snapshot().status)
        f.sessions.setManualOffline(true)
        assertEquals(TopStatus.OFFLINE, f.snapshot().status)
    }

    @Test fun retiringGrantCancelsReadsAndAccountSwitchWhileOfflineCannotExposeCache() = runTest {
        val f = Fixture(this)
        val watch = f.watch()
        val cached = f.snapshot().result
        assertNotNull(cached)
        watch.cancelAndJoin()
        f.result = CompletableDeferred()
        f.watch()
        f.sessions.setManualOffline(true)
        runCurrent()
        assertEquals(1, f.cancelledReads)
        assertEquals(TopStatus.OFFLINE, f.snapshot().status)
        assertEquals(cached, f.snapshot().result)
        f.tab(HistoryTab.MONTH)
        assertNull(f.snapshot().result)
        assertEquals(2, f.requested.size)
        f.sessions.useManualLogin()
        f.sessions.signIn(f.origin, "Other", "unused")
        f.tab(HistoryTab.TOP)
        assertNull(f.snapshot().result)
        assertEquals(2, f.requested.size)
    }

    private class Fixture(private val test: TestScope,
        var instant: Instant = Instant.parse("2026-03-01T04:30:00Z"), var zone: ZoneId = ZoneId.of("UTC")) : HistoryCalendarApi {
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
        val requested = mutableListOf<HistoryTopKey>()
        var cancelledReads = 0
        var result: CompletableDeferred<Long>? = null
        var topFailure: Exception? = null

        init {
            sessions.start()
            test.runCurrent()
            val identity = requireNotNull(sessions.onlineGrant.value).identity
            source = CalendarHistorySource(identity, sessions, this, clock = { instant }, deviceZone = { zone }, io = dispatcher,
                monotonicMs = { test.testScheduler.currentTime })
        }

        fun snapshot() = source.snapshot(selection.value)
        fun watch(): Job = test.backgroundScope.launch(dispatcher) { source.watch(selection) }.also { test.runCurrent() }
        fun tab(tab: HistoryTab) {
            selection.value = selection.value.changeTab(tab, snapshot().currentMonth)
            test.runCurrent()
        }
        fun step(earlier: Boolean) {
            selection.value = selection.value.move(earlier, requireNotNull(snapshot().currentMonth))
            test.runCurrent()
        }

        override suspend fun top(grant: OnlineGrant, key: HistoryTopKey): HistoryTopResult {
            requested += key
            topFailure?.let { throw it }
            val total = try { result?.await() ?: 9L } catch (cancelled: CancellationException) {
                cancelledReads++
                throw cancelled
            }
            val period = key.period
            val zone = ZoneId.of(key.timeZone)
            return HistoryTopResult(key, period?.firstDay?.atStartOfDay(zone)?.toInstant(),
                period?.endDay?.atStartOfDay(zone)?.toInstant(), instant, total, emptyList())
        }
    }
}
