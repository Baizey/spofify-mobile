package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.http.OkHttpAuthApiFactory
import dev.spofify.mobile.core.personal.*
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Same private, stdin-owned Go runner as Recent; no live data or installed app. */
class HistoryCalendarGoFixtureTest {
    @get:Rule val folder = TemporaryFolder()

    @Test(timeout = 90_000)
    fun exactGoCalendarContract() = runBlocking {
        val binary = System.getenv("SPOFIFY_GO_HISTORY_CALENDAR_FIXTURE_BIN")
        assumeTrue("Set SPOFIFY_GO_HISTORY_CALENDAR_FIXTURE_BIN for the pinned Go fixture", !binary.isNullOrEmpty())
        val revision = requireNotNull(System.getenv("SPOFIFY_GO_HISTORY_CALENDAR_FIXTURE_REVISION"))
        require(revision.matches(Regex("[0-9a-f]{40}")))
        val port = (System.getenv("SPOFIFY_GO_FIXTURE_PORT") ?: "0").toInt().also { require(it in 0..65535) }
        val root = Files.createDirectory(folder.root.toPath().resolve("go"),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))).toRealPath()
        val errors = File(folder.root, "go-stderr")
        val process = ProcessBuilder(binary!!, "--history-calendar", "--root", root.toString(), "--listen", "127.0.0.1:$port")
            .redirectError(errors).start()
        var verified = false
        try {
            val ready = Json.parseToJsonElement(checkNotNull(process.inputStream.bufferedReader().readLine()) {
                "Go fixture exited before readiness: ${errors.readText().trim().takeLast(2048)}"
            }).jsonObject
            assertEquals("ready", ready.string("event"))
            assertEquals(revision, ready.string("sourceRevision"))
            val origin = ready.string("origin")
            URI(origin).apply {
                require(scheme == "http" && host == "127.0.0.1" && this.port in 1..65535 &&
                    userInfo == null && path.isEmpty() && query == null && fragment == null)
            }
            val expected = ready.getValue("historyCalendar").jsonObject
            assertEquals("/api/me/history/v1/top", expected.string("topPath"))
            assertEquals("/api/me/history/v1/preferences", expected.string("preferencesPath"))
            val initial = expected.getValue("defaultPreferences").jsonObject
            val utc = HistoryPreferences(initial.string("timeZone"), initial.number("revision"))
            assertEquals(HistoryPreferences("UTC", 1), utc)
            val accountZone = expected.string("timeZone")
            assertEquals("America/New_York", accountZone)

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                withTimeout(35_000) {
                    val primary = signedIn(scope, origin, ready)
                    val other = signedIn(scope, origin, ready.getValue("otherAccount").jsonObject)
                    assertNotEquals(primary.grant.identity, other.grant.identity)
                    val primaryRecent = RecentHistoryClient(primary.sessions, primary.grant.identity)
                    val recentBefore = checkNotNull(primaryRecent.read(primary.grant))
                    assertTrue(recentBefore.items.isNotEmpty())
                    assertEquals(utc, primary.api.preferences(primary.grant))
                    assertEquals(utc, other.api.preferences(other.grant))
                    val march = HistoryPeriod(2024, 3)
                    val underUtc = primary.api.top(primary.grant, HistoryTopKey(march, HistoryTopKind.TRACKS, utc.timeZone))
                    assertEquals(Instant.parse("2024-03-01T00:00:00Z"), underUtc.startAt)
                    assertEquals(utc, primary.api.setTimeZone(primary.grant, "UTC", 1)) // no-op
                    val zoned = HistoryPreferences(accountZone, 2)
                    assertEquals(zoned, primary.api.setTimeZone(primary.grant, accountZone, 1))
                    assertNull(primary.api.setTimeZone(primary.grant, "Asia/Tokyo", 1)) // stale; GET, never replay
                    assertEquals(zoned, primary.api.preferences(primary.grant))
                    assertEquals(utc, other.api.preferences(other.grant))
                    val month = assertBucket(primary, expected, "month", march, accountZone, 6L)
                    assertEquals(Instant.parse("2024-03-01T05:00:00Z"), month.startAt)
                    assertEquals(Instant.parse("2024-04-01T04:00:00Z"), month.endAt)
                    assertNotEquals(underUtc.items.map { it.id to it.plays }, month.items.map { it.id to it.plays })
                    assertBucket(primary, expected, "year", HistoryPeriod(2024), accountZone, 11L)
                    assertBucket(other, expected, "otherMonth", march, "UTC", 2L)
                    assertBucket(other, expected, "otherYear", HistoryPeriod(2024), "UTC", 2L)
                    val titled = month.items.filter { it.item != null }.groupBy { it.name }.values.single { it.size == 2 }
                    assertEquals(2, titled.map { it.id }.distinct().size)
                    assertEquals(setOf(true, false), titled.map { it.item!!.hasAudio }.toSet())
                    assertTrue(month.items.any { it.metadataMissing && it.item == null })
                    assertEquals(recentBefore, primaryRecent.read(primary.grant))

                    val instant = Instant.parse("2026-01-01T04:30:00Z") // UTC January, still December for this account
                    val source = CalendarHistorySource(primary.grant.identity, primary.sessions, clock = { instant })
                    val selection = MutableStateFlow(TopSelection())
                    assertNull(source.snapshot(selection.value).result)
                    val watch = scope.launch { source.watch(selection, emptyFlow()) }
                    try {
                        val present = source.view(selection).first { it.result != null }
                        assertEquals(HistoryPeriod(2025, 12), present.period)
                        assertFalse(present.canGoLater)
                        assertEquals(0L, present.result?.totalPlays)
                        selection.value = TopSelection(fixedPeriod = march)
                        val online = source.view(selection).first { it.result?.key?.period == march }
                        assertEquals(march, online.period)
                        assertEquals(month.items.map { it.id to it.plays }, online.result!!.items.map { it.id to it.plays })
                        primary.sessions.setManualOffline(true)
                        assertNull(primary.sessions.onlineGrant.value)
                        val offline = source.snapshot(selection.value)
                        assertEquals(TopStatus.OFFLINE, offline.status)
                        assertEquals(online.result, offline.result)
                        assertNull(source.snapshot(TopSelection(kind = HistoryTopKind.GENRES)).result)
                    } finally { watch.cancelAndJoin() }
                }
            } finally { scope.cancel(); scope.coroutineContext.job.join() }
            verified = true
        } finally {
            process.outputStream.close()
            val graceful = process.waitFor(20, TimeUnit.SECONDS)
            if (!graceful) {
                process.destroy()
                if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            }
            if (verified) {
                assertTrue("Go fixture did not shut down after EOF", graceful)
                assertEquals(0, process.exitValue())
                val stopped = errors.readLines().mapNotNull { line ->
                    runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull()
                }.single { it["event"]?.jsonPrimitive?.content == "stopped" }
                assertEquals(revision, stopped.string("sourceRevision"))
                assertEquals(root.resolve("offline-fixture").toString(), stopped.string("stateRoot"))
                assertTrue(stopped.getValue("stopped").jsonPrimitive.boolean)
                assertTrue(stopped.getValue("clean").jsonPrimitive.boolean)
                assertTrue(stopped.getValue("stateRetained").jsonPrimitive.boolean)
            }
        }
        Unit
    }

    private suspend fun assertBucket(account: SignedIn, expected: JsonObject, bucket: String,
        period: HistoryPeriod, zone: String, total: Long): HistoryTopResult {
        val info = expected.getValue(bucket).jsonObject
        assertEquals(period.wire, info.string("period"))
        assertEquals(total, info.number("totalPlays"))
        val rankings = info.getValue("rankings").jsonObject
        val results = HistoryTopKind.entries.associateWith { kind ->
            val result = account.api.top(account.grant, HistoryTopKey(period, kind, zone))
            assertEquals(Instant.parse(info.string("startAt")), result.startAt)
            assertEquals(Instant.parse(info.string("endAt")), result.endAt)
            assertEquals(total, result.totalPlays)
            assertEquals(rankings.getValue(kind.wire).jsonArray.map { it.jsonObject.string("id") to it.jsonObject.number("plays") },
                result.items.map { it.id to it.plays })
            if (kind == HistoryTopKind.GENRES) assertTrue(result.items.none { it.item != null })
            result
        }
        return results.getValue(HistoryTopKind.TRACKS)
    }

    private data class SignedIn(val sessions: SessionRepository, val grant: OnlineGrant) {
        val api = HistoryCalendarClient(sessions, grant.identity)
    }

    private suspend fun signedIn(scope: CoroutineScope, origin: String, account: JsonObject): SignedIn {
        val sessions = SessionRepository(object : SessionStore {
            override fun read(): StoredSession? = null
            override fun write(value: StoredSession?) = Unit
        }, object : LoginStore {
            override fun read(): RememberedLogin? = null
            override fun write(value: RememberedLogin) = Unit
        }, OkHttpAuthApiFactory(), scope, manualOfflineStore = object : ManualOfflineStore {
            override fun read() = false
            override fun write(enabled: Boolean) = Unit
        })
        sessions.start()
        sessions.state.first { it is AuthState.SignedOut }
        sessions.signIn(origin, account.string("username"), account.string("password"))
        val grant = requireNotNull(sessions.onlineGrant.first { it != null })
        assertEquals(account.string("userId"), grant.identity.accountId)
        return SignedIn(sessions, grant)
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.long
}
