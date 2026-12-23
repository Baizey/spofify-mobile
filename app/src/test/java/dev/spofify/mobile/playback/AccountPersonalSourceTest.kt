package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.cache.*
import dev.spofify.mobile.core.offline.*
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import dev.spofify.mobile.core.origin.ServerOrigin
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.core.playback.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.json.*
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class AccountPersonalSourceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val origin = ServerOrigin.parse("https://offline-fixture.test")
    private val at = Instant.parse("2026-01-01T00:00:00Z")
    private val summary = PersonalPlaylistSummary("p", "Saved name", "", PersonalPlaylistKind.MANUAL,
        PersonalCountState.EXACT, 0, 0, PersonalPlaylistCapabilities(true, true, false, true, false, true, true), 1, "", "")
    private val unavailable = PersonalUpdate(unavailable = PersonalUnavailable("PERSONAL_UNAVAILABLE"))
    private val healthy = PersonalUpdate(snapshot = PersonalSnapshot(listOf(summary), emptyList()))

    @Test fun unavailableStopsAfterThreeRetriesUntilAFreshSnapshotAndNeverReplaysTheWrite() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        f.open()
        f.update(healthy)
        val write = PersonalIntent("createPlaylist", name = "Sent once")
        assertTrue(f.source.command(write))
        val saved = f.saved.read()
        for ((attempt, wait) in listOf(2_000L, 4_000L, 8_000L).withIndex()) {
            f.update(unavailable)
            assertTrue(f.source.replica.view.value.personalUnavailable)
            assertFalse(f.source.command(write))
            advanceTimeBy(wait - 1)
            f.update(unavailable) // Repeated reports cannot postpone recovery or create another timer.
            repeat(3) { f.source.checkFreshness() }
            assertEquals(attempt, f.socket.syncs())
            advanceTimeBy(1)
            runCurrent()
            assertEquals(attempt + 1, f.socket.syncs())
            f.playerSnapshot()
        }
        f.update(unavailable)
        assertEquals(PersonalSyncIssue.UNAVAILABLE, f.source.replica.view.value.syncIssue)
        f.clock = Clock.offset(f.clock, java.time.Duration.ofMinutes(5))
        repeat(3) {
            f.source.checkFreshness()
            f.update(unavailable)
            f.source.watch(summary.id).close()
            advanceTimeBy(120_000)
        }
        assertFalse(f.source.command(write))
        assertEquals(saved, f.saved.read())
        f.update(healthy)
        advanceTimeBy(120_000)
        assertEquals(3, f.socket.syncs())
        assertTrue(f.socket.isOpen)
        assertTrue(f.source.replica.view.value.connected)
        assertEquals(1, f.socket.commands().size)
        assertTrue(f.source.command(PersonalIntent("renamePlaylist", playlistId = "p", name = "Recovered")))
        f.update(unavailable)
        advanceTimeBy(2_001)
        assertEquals(4, f.socket.syncs())
    }

    @Test fun silentInitialAndRefreshReadsRecoverButInvalidSnapshotsStopWithoutPolling() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        f.open()
        advanceTimeBy(22_001)
        assertEquals(1, f.socket.syncs())
        assertTrue(f.source.replica.view.value.personalUnavailable)
        advanceTimeBy(24_000) // The previous sync never even got its player echo.
        assertEquals(2, f.socket.syncs())
        f.playerSnapshot()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(listOf(summary, summary), emptyList())))
        assertFalse(f.source.replica.view.value.connected)
        assertEquals(listOf(summary), f.saved.read().playlists)
        advanceTimeBy(120_000)
        assertEquals(2, f.socket.syncs())
        assertEquals(PersonalSyncIssue.UNAVAILABLE, f.source.replica.view.value.syncIssue)
        f.update(healthy)
        f.clock = Clock.offset(f.clock, java.time.Duration.ofMinutes(5))
        f.source.refreshAccount()
        assertEquals(3, f.socket.syncs())
        f.playerSnapshot() // Playback alone cannot complete a personal read.
        advanceTimeBy(22_001)
        assertEquals(4, f.socket.syncs())
        f.playerSnapshot()
        f.update(healthy)
        assertTrue(f.source.replica.view.value.connected)
    }

    @Test fun unansweredWatchedReadsCannotRestartTheBudgetWithEachListSnapshot() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        f.open()
        f.update(healthy)
        f.source.watch(summary.id).use {
            for ((attempt, wait) in listOf(2_000L, 4_000L, 8_000L).withIndex()) {
                advanceTimeBy(20_000 + wait + 1)
                assertEquals(attempt + 1, f.socket.syncs())
                f.playerSnapshot()
                f.update(healthy)
                assertEquals(attempt + 2, f.socket.commands().size)
            }
            advanceTimeBy(300_000)
            assertEquals(3, f.socket.syncs())
            assertEquals(PersonalSyncIssue.UNAVAILABLE, f.source.replica.view.value.syncIssue)
            f.updateMissing(summary.id)
            assertEquals(listOf(summary), f.saved.read().playlists)
            f.update(healthy)
            assertEquals(5, f.socket.commands().size)
            assertTrue(f.socket.commands().all { it["type"] == JsonPrimitive("syncPlaylist") })
        }
    }

    @Test fun recoveringReadsStopOnDetachDisconnectAndOfflineMode() = runTest {
        for (mode in listOf("detach", "disconnect", "offline")) {
            val f = Fixture(this, temporary.newFolder(), stale = false)
            f.open()
            f.update(unavailable)
            when (mode) {
                "detach" -> f.source.attach(null)
                "disconnect" -> f.socket.close()
                "offline" -> f.sessions.setManualOffline(true)
            }
            runCurrent()
            if (mode != "disconnect") f.update(healthy)
            advanceTimeBy(120_000)
            assertEquals(0, f.socket.syncs())
            assertFalse(f.source.replica.view.value.connected)
            assertFalse(f.source.replica.view.value.personalUnavailable)
        }
    }

    @Test fun stalledPlaylistReadRestartsOnlyAfterAFullSnapshotAndOnlyWhileWatched() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        f.open()
        f.update(healthy)
        f.source.watch(summary.id).use {
            assertEquals(1, f.socket.commands().size)
            advanceTimeBy(22_001)
            assertEquals(1, f.socket.syncs())
            f.updateMissing(summary.id) // Old scoped reply during recovery is no longer authoritative.
            assertEquals(listOf(summary), f.saved.read().playlists)
            assertEquals(1, f.socket.commands().size)
            f.playerSnapshot()
            f.update(healthy)
            assertEquals(2, f.socket.commands().size)
            assertTrue(f.socket.commands().all { it["type"] == JsonPrimitive("syncPlaylist") })
            f.update(unavailable)
        }
        // The account snapshot did not resolve the scoped read. Keep increasing the delay.
        advanceTimeBy(3_999)
        assertEquals(1, f.socket.syncs())
        advanceTimeBy(2)
        f.playerSnapshot()
        f.update(healthy)
        advanceTimeBy(60_000)
        assertEquals(2, f.socket.syncs())
        assertEquals(2, f.socket.commands().size)
    }

    @Test fun anAbandonedReadDoesNotInterruptTheLibraryAndItsLateReplyCannotDeleteANewWatch() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        f.open()
        f.update(healthy)
        f.source.watch(summary.id).close()
        advanceTimeBy(120_000)
        assertTrue(f.source.replica.view.value.connected)
        assertEquals(0, f.socket.syncs())
        f.source.watch(summary.id).use {
            assertEquals(1, f.socket.syncs())
            f.updateMissing(summary.id)
            assertTrue(f.source.replica.confirmsPlaylist(summary.id))
            assertEquals(1, f.socket.commands().size)
            f.playerSnapshot()
            f.update(healthy)
            assertEquals(2, f.socket.commands().size)
        }
    }

    @Test fun aContinuationCannotCrossAnOutstandingRefreshEvenWhenItsReplyIsLate() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        val list = summary.copy(trackCount = 2, availableCount = 2)
        val snapshot = PersonalUpdate(snapshot = PersonalSnapshot(listOf(list), emptyList()))
        val row = PersonalManualEntry("one", 0, PersonalTrack("track", "track", "Song", true, PersonalCoverage(1, 1, 1)))
        val first = PlaylistPart(list, token = "a".repeat(64), offset = 0, rows = listOf(row), more = true)
        f.open()
        f.update(snapshot)
        f.source.watch(list.id).use {
            f.clock = Clock.offset(f.clock, java.time.Duration.ofMinutes(5))
            f.source.refreshAccount()
            assertEquals(1, f.socket.syncs())
            f.update(PersonalUpdate(part = first))
            assertEquals(1, f.socket.commands().size)
            advanceTimeBy(20_001)
            f.playerSnapshot()
            f.update(snapshot)
            assertEquals(2, f.socket.commands().size)
            assertNull(f.socket.commands().last()["offset"])
            f.update(PersonalUpdate(part = first))
            assertEquals(JsonPrimitive(1), f.socket.commands().last()["offset"])
            val last = row.copy(id = "two", position = 1)
            f.update(PersonalUpdate(part = first.copy(offset = 1, rows = listOf(last), more = false)))
            assertEquals(listOf(row, last), f.saved.read().details.getValue(list.id).rows)
            assertTrue(f.source.replica.view.value.failedDetails.isEmpty())
        }
    }

    @Test fun playbackRepairAlsoFencesPlaylistContinuations() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        val list = summary.copy(trackCount = 2, availableCount = 2)
        val other = summary.copy(id = "other")
        val snapshot = PersonalUpdate(snapshot = PersonalSnapshot(listOf(list, other), emptyList()))
        val row = PersonalManualEntry("one", 0, PersonalTrack("track", "track", "Song", true, PersonalCoverage(1, 1, 1)))
        val first = PlaylistPart(list, token = "a".repeat(64), offset = 0, rows = listOf(row), more = true)
        f.open()
        f.update(snapshot)
        f.source.watch(list.id).use {
            f.source.watch(other.id).use {
                f.socket.offer("""{"type":"state","revision":2,"generation":0,"delta":{"repeat":"all"}}""")
                f.update(PersonalUpdate(part = first))
                assertEquals(1, f.socket.syncs())
                assertEquals(2, f.socket.commands().size)
                f.update(unavailable)
                f.playerSnapshot(revision = 2)
                f.update(snapshot)
                assertEquals(4, f.socket.commands().size)
                assertTrue(f.socket.commands().all { it["offset"] == null })
            }
        }
    }

    @Test fun rejectedTerminalPartStopsLoadingAndUnknownRulesDoNotDiscardPlayableRows() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        val list = summary.copy(revision = 2)
        val rules = summary.copy(id = "rules", kind = PersonalPlaylistKind.DERIVED,
            capabilities = summary.capabilities.copy(editDefinition = true, editEntries = false, addTracks = false),
            evaluationState = PersonalEvaluationState.READY, trackCount = 1, availableCount = 1)
        val song = PersonalManualEntry("one", 0, PersonalTrack("track", "track", "Song", true, PersonalCoverage(1, 1, 1)))
        f.open()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(listOf(list, rules), emptyList())))
        f.source.watch(list.id).use {
            f.update(PersonalUpdate(part = PlaylistPart(summary, token = "a".repeat(64), offset = 0, rows = emptyList(), more = false)))
            assertEquals(setOf(list.id), f.source.replica.view.value.failedDetails)
            assertNull(f.source.replica.view.value.details[list.id])
        }
        f.source.watch(rules.id).use {
            f.update(PersonalUpdate(part = PlaylistPart(rules, JsonObject(emptyMap()), "b".repeat(64), 0, listOf(song), false)))
            assertTrue(rules.id in f.source.replica.view.value.failedDetails)
            assertTrue(f.source.replica.canPlaySharedPlaylist(rules.id))
            assertTrue(f.source.replica.view.value.definitions.isEmpty())
            assertEquals(listOf(song), f.saved.read().details.getValue(rules.id).rows)
            advanceTimeBy(120_000)
            assertEquals(2, f.socket.commands().size)
        }
    }

    @Test fun malformedPersonalEnvelopeStopsRecoveryButKeepsPlaybackOnline() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        f.open()
        f.update(healthy)
        f.update(unavailable)
        f.socket.offer("""{"type":"personal","update":null}""")
        advanceTimeBy(120_000)
        assertEquals(0, f.socket.syncs())
        assertTrue(f.socket.isOpen)
        assertEquals(PersonalSyncIssue.UNAVAILABLE, f.source.replica.view.value.syncIssue)
        assertFalse(f.source.command(PersonalIntent("createPlaylist", name = "Not sent")))
        f.update(healthy)
        assertTrue(f.source.replica.view.value.connected)
    }

    @Test fun invalidScopedPartWaitsForAChangedRevisionWithoutInterruptingTheAccount() = runTest {
        val part = PlaylistPart(summary, token = "bad", offset = 0, rows = emptyList(), more = false)
        for (close in listOf(false, true)) {
            val f = Fixture(this, temporary.newFolder(), stale = false)
            f.open()
            f.update(healthy)
            val watch = f.source.watch(summary.id)
            f.update(PersonalUpdate(part = part))
            if (close) watch.close()
            advanceTimeBy(120_000)
            f.source.checkFreshness()
            assertEquals(1, f.socket.commands().size)
            assertTrue(summary.id in f.source.replica.view.value.failedDetails)
            f.update(PersonalUpdate(change = PersonalChange(playlist = summary.copy(revision = 2))))
            assertFalse(summary.id in f.source.replica.view.value.failedDetails)
            assertEquals(if (close) 1 else 2, f.socket.commands().size)
            assertEquals(0, f.socket.syncs())
            assertTrue(f.source.replica.view.value.connected)
        }
    }

    @Test fun diskFirstAndAccountSyncCoalescesWithoutAcceptingRetiredGrant() = runTest {
        val f = Fixture(this, temporary.root, stale = true)
        runCurrent()
        assertEquals("Saved name", f.source.replica.view.value.playlists.single().name)
        assertTrue(f.source.replica.view.value.historyKnown)
        f.source.checkFreshness()
        assertTrue(f.socket.sent.isEmpty())
        f.open()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(listOf(summary), emptyList())))
        repeat(6) { f.source.checkFreshness() }
        assertEquals(0, f.socket.sent.count { it["type"] == JsonPrimitive("sync") })
        f.clock = Clock.offset(f.clock, java.time.Duration.ofMinutes(5))
        repeat(6) { f.source.checkFreshness() }
        assertEquals(1, f.socket.sent.count { it["type"] == JsonPrimitive("sync") })
        f.playerSnapshot()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(listOf(summary), emptyList())))
        val acceptedAt = f.clock.millis()
        f.clock = Clock.offset(f.clock, java.time.Duration.ofMinutes(5))
        repeat(6) { f.source.checkFreshness() }
        assertEquals(2, f.socket.sent.count { it["type"] == JsonPrimitive("sync") })
        f.sessions.setManualOffline(true)
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(listOf(summary.copy(name = "Late response")), emptyList())))
        assertEquals("Saved name", f.source.replica.view.value.playlists.single().name)
        assertEquals(acceptedAt, f.saved.read().listsAt)
    }

    @Test fun socketReconnectKeepsDistinctRecentRowsAndLocalUnmatchedOccurrence() = runTest {
        val track = PersonalTrack("track", "same-track", "Song", true, PersonalCoverage(1, 1, 1))
        val one = PersonalHistoryEntry("same-event", at.toString(), track)
        val two = one.copy(origin = "offline")
        val three = two.copy(id = "offline-device-only")
        val f = Fixture(this, temporary.root, stale = false, initial = PersonalCacheSnapshot(localPlays = listOf(three)))
        f.open()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(listOf(summary), listOf(one, two))))
        f.socket.close()
        runCurrent()
        assertFalse(f.source.replica.view.value.connected)
        f.socket = TestSocket()
        f.open()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(listOf(summary), listOf(one, two))))
        assertEquals(3, f.source.replica.view.value.recent.size)
        assertEquals(listOf(one, two), f.saved.read().recent)
        assertEquals(listOf(three), f.saved.read().localPlays)
    }

    @Test fun exactlyQuotaSnapshotRemovesOmittedDiskPlaylistWithoutDispatchingReadOrEdit() = runTest {
        val initial = PersonalCacheSnapshot(listOf(summary), details = mapOf(summary.id to ReplicaPlaylist(1, emptyList())))
        val f = Fixture(this, temporary.root, stale = false, initial = initial)
        runCurrent()
        f.source.watch(summary.id).use {
            assertEquals(summary.id, f.source.replica.view.value.playlists.single().id)
            assertFalse(f.source.replica.view.value.playlists.single().capabilities.editMetadata)
            assertFalse(f.source.command(PersonalIntent("deletePlaylist", playlistId = summary.id)))
            f.open()
            assertTrue(f.socket.commands().isEmpty())
            val full = List(100) { summary.copy(id = "confirmed-$it") }
            f.update(PersonalUpdate(snapshot = PersonalSnapshot(full, emptyList())))
            assertTrue(f.socket.commands().isEmpty())
            assertFalse(f.source.command(PersonalIntent("renamePlaylist", playlistId = summary.id, name = "Discard")))
            assertEquals(full, f.saved.read().playlists)
            assertTrue(f.saved.read().details.isEmpty())
            assertTrue(summary.id in f.saved.read().deletedPlaylists)
            assertTrue(f.source.command(PersonalIntent("renamePlaylist", playlistId = full.first().id, name = "Allowed")))
        }
    }

    @Test fun scopedMissingIgnoresUnsolicitedIdsAndDeletesOnlyCurrentContinuationWithoutDisconnect() = runTest {
        val list = summary.copy(trackCount = 2, availableCount = 2)
        val other = summary.copy(id = "other")
        val row = PersonalManualEntry("one", 0, PersonalTrack("track", "track", "Song", true, PersonalCoverage(1, 1, 1)))
        val saved = listOf(row, row.copy(id = "two", position = 1))
        val initial = PersonalCacheSnapshot(listOf(list, other), details = mapOf(list.id to ReplicaPlaylist(list.revision, saved)))
        val f = Fixture(this, temporary.root, stale = false, initial = initial)
        f.open()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(listOf(list, other), emptyList())))
        f.updateMissing(list.id) // No admitted scoped request yet.
        assertTrue(f.source.replica.confirmsPlaylist(list.id))
        f.source.watch(list.id).use {
            f.update(PersonalUpdate(part = PlaylistPart(list, token = "a".repeat(64), offset = 0, rows = listOf(row), more = true)))
            assertEquals(JsonPrimitive(1), f.socket.commands().last()["offset"])
            assertEquals(saved, f.saved.read().details.getValue(list.id).rows)
            f.updateMissing(other.id)
            assertTrue(f.source.replica.confirmsPlaylist(other.id))
            f.updateMissing(list.id)
            runCurrent()
            assertFalse(f.source.replica.confirmsPlaylist(list.id))
            assertTrue(list.id in f.saved.read().deletedPlaylists)
            assertFalse(list.id in f.saved.read().details)
            assertTrue(f.source.replica.view.value.connected)
            assertTrue(f.socket.isOpen)
            assertTrue(f.source.command(PersonalIntent("renamePlaylist", playlistId = other.id, name = "Still connected")))
            f.update(PersonalUpdate(part = PlaylistPart(list, token = "a".repeat(64), offset = 1,
                rows = listOf(row.copy(id = "two", position = 1)), more = false)))
            assertFalse(list.id in f.saved.read().details)
        }
    }

    @Test fun scopedMissingFromSupersededRequestCannotDeleteAcceptedNewerState() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        f.open()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(listOf(summary), emptyList())))
        f.source.watch(summary.id).use {
            assertEquals(1, f.socket.commands().size)
            val edited = summary.copy(revision = 2, name = "Confirmed newer")
            f.update(PersonalUpdate(change = PersonalChange(playlist = edited)))
            f.updateMissing(summary.id)
            assertEquals(2, f.socket.commands().size)
            assertEquals(edited, f.saved.read().playlists.single())
            f.update(PersonalUpdate(part = PlaylistPart(edited, token = "a".repeat(64), offset = 0, rows = emptyList(), more = false)))
            assertEquals(2L, f.saved.read().details.getValue(summary.id).revision)
        }
    }

    @Test fun liveRulesUseTheAcceptedDefinitionAndFenceEditsByRevisionAndConnection() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        val list = summary.copy(id = "rules", kind = PersonalPlaylistKind.DERIVED,
            capabilities = summary.capabilities.copy(editDefinition = true, editEntries = false, addTracks = false),
            evaluationState = PersonalEvaluationState.READY)
        val draft = RuleDefinition(include = RulePredicate.Genre("rock"))
        val definition = Json.encodeToJsonElement(draft).jsonObject
        assertFalse(f.source.saveRules(draft, "Test", ""))
        f.open()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(listOf(list), emptyList())))
        assertTrue(f.source.saveRules(draft, "Test", ""))
        val create = f.socket.commands().last()
        assertEquals(setOf("type", "name", "description", "definition"), create.keys)
        assertEquals("createPlaylist", create.getValue("type").jsonPrimitive.content)
        assertEquals(definition, create["definition"])
        f.source.watch(list.id).use {
            assertFalse(f.source.saveRules(draft, list.name, "", list.id, list.revision))
            f.update(PersonalUpdate(part = PlaylistPart(list, definition, "a".repeat(64), 0, emptyList(), false)))
            assertEquals(draft, f.source.replica.view.value.definitions[list.id])
            val art = list.copy(artworkRevision = 1)
            val commands = f.socket.commands().size
            f.update(PersonalUpdate(change = PersonalChange(playlist = art)))
            assertEquals(commands, f.socket.commands().size)
            assertEquals(draft, f.source.replica.view.value.definitions[list.id])
            assertTrue(f.source.replica.canPlaySharedPlaylist(list.id))
            val edited = draft.copy(sort = "title")
            assertFalse(f.source.saveRules(edited, list.name, "", list.id, list.revision - 1))
            assertTrue(f.source.saveRules(edited, list.name, "", list.id, list.revision))
            val change = f.socket.commands().last()
            assertEquals(setOf("type", "playlistId", "definition"), change.keys)
            assertEquals("setPlaylistRules", change.getValue("type").jsonPrimitive.content)
            assertEquals(Json.encodeToJsonElement(edited), change["definition"])
            assertEquals(draft, f.source.replica.view.value.definitions[list.id])
            val pending = list.copy(revision = 2, countState = PersonalCountState.PENDING, trackCount = null,
                availableCount = null, evaluationState = PersonalEvaluationState.PENDING)
            f.update(PersonalUpdate(change = PersonalChange(playlist = pending, rowsInvalid = true)))
            assertTrue(f.source.replica.view.value.definitions.isEmpty())
            assertFalse(f.source.saveRules(draft, list.name, "", list.id, pending.revision))
            f.update(PersonalUpdate(part = PlaylistPart(pending, Json.encodeToJsonElement(edited).jsonObject,
                "b".repeat(64), 0, emptyList(), false)))
            assertEquals(edited, f.source.replica.view.value.definitions[list.id])
            f.sessions.setManualOffline(true)
            runCurrent()
            assertTrue(f.source.replica.view.value.definitions.isEmpty())
            assertFalse(f.source.saveRules(edited, list.name, "", list.id, pending.revision))
        }
    }

    @Test fun nonReadyWirePartsKeepLastGoodAndReadyChangeRepairsWithoutWaitingForCooldown() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        val list = summary.copy(kind = PersonalPlaylistKind.DERIVED, evaluationState = PersonalEvaluationState.READY,
            trackCount = 1, availableCount = 1)
        val definition = JsonObject(emptyMap())
        val token = "a".repeat(64)
        val row = PersonalManualEntry("accepted", 0, PersonalTrack("track", "track", "Song", true, PersonalCoverage(1, 1, 1)))
        f.open()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(listOf(list), emptyList())))
        f.source.watch(list.id).use {
            f.update(PersonalUpdate(part = PlaylistPart(list, definition, token, 0, listOf(row), false)))
            assertTrue(f.source.replica.canPlaySharedPlaylist(list.id))
            var updated = list
            for (evaluation in listOf(PersonalEvaluationState.STALE, PersonalEvaluationState.ERROR, PersonalEvaluationState.PENDING)) {
                val pending = evaluation == PersonalEvaluationState.PENDING
                updated = updated.copy(revision = updated.revision + 1, evaluationState = evaluation,
                    countState = if (pending) PersonalCountState.PENDING else PersonalCountState.STALE,
                    trackCount = if (pending) null else 1, availableCount = if (pending) null else 1)
                f.update(PersonalUpdate(change = PersonalChange(playlist = updated, rowsInvalid = true)))
                val requestCount = f.socket.commands().size
                val wireRows = if (pending) emptyList() else listOf(row.copy(id = "stale-only"))
                f.update(PersonalUpdate(part = PlaylistPart(updated, definition, token, 0, wireRows, false)))
                val retained = f.saved.read().details.getValue(list.id)
                assertEquals(listOf(row), retained.rows)
                assertEquals(at.toEpochMilli(), retained.refreshedAt)
                assertFalse(retained.hasContinuity)
                assertFalse(f.source.replica.canPlaySharedPlaylist(list.id))
                assertFalse(f.source.command(PersonalIntent("copyPlaylist", playlistId = list.id, name = "Copy")))
                f.source.watch(list.id).close()
                assertEquals(requestCount, f.socket.commands().size)
            }
            val ready = list.copy(revision = updated.revision + 1)
            val before = f.socket.commands().size
            f.update(PersonalUpdate(change = PersonalChange(playlist = ready, rowsInvalid = true)))
            assertEquals(before + 1, f.socket.commands().size)
            assertFalse(f.source.replica.canPlaySharedPlaylist(list.id))
            val replacement = row.copy(id = "recovered")
            f.clock = Clock.offset(f.clock, java.time.Duration.ofSeconds(1))
            f.update(PersonalUpdate(part = PlaylistPart(ready, definition, token, 0, listOf(replacement), false)))
            assertTrue(f.source.replica.canPlaySharedPlaylist(list.id))
            val accepted = f.saved.read().details.getValue(list.id)
            assertEquals(listOf(replacement), accepted.rows)
            assertEquals(at.plusSeconds(1).toEpochMilli(), accepted.refreshedAt)
            assertTrue(accepted.hasContinuity)
        }
    }

    @Test fun layoutWritesRequireLiveMembershipAndExpectedRevisionAndNeverReplayOnConflictOrReconnect() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        val layout = PlaylistLayout(rows = listOf(PlaylistLayoutRow("p:p", 0)))
        val edit = PersonalIntent("setPlaylistLayout", layout = layout)
        f.open()
        assertFalse(f.source.command(edit))
        f.update(healthy)
        assertFalse(f.source.command(edit.copy(layout = null)))
        assertFalse(f.source.command(edit.copy(layout = layout.copy(rows = layout.rows + layout.rows))))
        assertFalse(f.source.command(edit.copy(layout = layout.copy(rows = listOf(PlaylistLayoutRow("p:foreign", 0))))))
        assertTrue(f.source.command(edit))
        assertEquals(Json.parseToJsonElement("""{"type":"setPlaylistLayout","layout":{"revision":0,"rows":[{"key":"p:p","depth":0}]}}"""),
            f.socket.commands().single())
        assertEquals(PlaylistLayout(), f.source.replica.view.value.layout)
        assertEquals(PlaylistLayout(), f.saved.read().layout)
        val winner = PlaylistLayout(1, listOf(PlaylistLayoutRow("f:" + "b".repeat(32), 0, "Other")))
        val snapshot = PersonalUpdate(snapshot = PersonalSnapshot(listOf(summary), emptyList(), winner))
        f.update(snapshot) // A concurrent writer won the CAS. Keep their order, do not replay ours.
        assertTrue(f.source.replica.view.value.connected)
        assertEquals(winner, f.saved.read().layout)
        assertFalse(f.source.command(edit))
        assertTrue(f.source.command(edit.copy(layout = PlaylistLayout(1))))
        assertEquals(Json.parseToJsonElement("""{"revision":1,"rows":[]}"""), f.socket.commands().last()["layout"])
        f.socket.close()
        runCurrent()
        assertFalse(f.source.command(edit.copy(layout = PlaylistLayout(1))))
        assertEquals(winner, f.source.replica.view.value.layout)
        assertEquals(2, f.socket.commands().size)
        f.socket = TestSocket()
        f.open()
        f.update(snapshot)
        advanceTimeBy(30_000)
        assertTrue(f.socket.commands().isEmpty())
        assertEquals(0, f.socket.syncs())
    }

    @Test fun oversizeLayoutDoesNotSendOrWithdrawPlaybackAndPersonalAuthority() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        val lists = List(100) { summary.copy(id = it.toString().padStart(512, 'p')) }
        val rows = List(100) { PlaylistLayoutRow("f:" + it.toString().padStart(32, '0'), 0, "🎵".repeat(60)) }
        f.open()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(lists, emptyList())))
        val layout = PlaylistLayout(rows = rows).arranged(lists)
        assertTrue(layout.isValid())
        assertFalse(f.source.command(PersonalIntent("setPlaylistLayout", layout = layout)))
        assertTrue(f.socket.commands().isEmpty())
        assertTrue(f.socket.isOpen)
        assertTrue(f.source.replica.view.value.connected)
        assertTrue(f.source.command(PersonalIntent("setPlaylistLayout", layout = PlaylistLayout(rows = rows))))
    }

    @Test fun layoutAndPlayedAtDeltasKeepPendingTransferAndArtworkWithoutResync() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        val list = summary.copy(trackCount = 2, availableCount = 2, artworkRevision = 3)
        val row = PersonalManualEntry("first", 0, PersonalTrack("track", "track", "Song", true, PersonalCoverage(1, 1, 1)))
        val first = PlaylistPart(list, token = "a".repeat(64), offset = 0, rows = listOf(row), more = true)
        val last = first.copy(offset = 1, rows = listOf(row.copy(id = "last", position = 1)), more = false)
        f.open()
        val snapshot = PersonalSnapshot(listOf(list), emptyList())
        f.update(PersonalUpdate(snapshot = snapshot))
        val version = f.source.replica.version(list.id)
        f.source.watch(list.id).use {
            f.update(PersonalUpdate(part = first))
            val layout = PlaylistLayout(1, listOf(PlaylistLayoutRow("p:p", 0)))
            val times = mapOf(list.id to at.toEpochMilli())
            f.update(PersonalUpdate(change = PersonalChange(playlistPlayedAt = times)))
            f.update(PersonalUpdate(change = PersonalChange(layout = layout)))
            f.update(PersonalUpdate(part = last))
            assertEquals(version, f.source.replica.version(list.id))
            val saved = f.saved.read()
            assertEquals(layout, saved.layout)
            assertEquals(times, saved.playlistPlayedAt)
            assertEquals(list, saved.playlists.single())
            assertEquals(first.rows + last.rows, saved.details.getValue(list.id).rows)
            f.update(PersonalUpdate(change = PersonalChange(playlistPlayedAt = emptyMap())))
            assertTrue(f.saved.read().playlistPlayedAt.isEmpty())
            f.update(PersonalUpdate(change = PersonalChange(playlistPlayedAt = times)))
            f.update(PersonalUpdate(snapshot = snapshot.copy(layout = layout))) // Omitted on a full snapshot means empty.
            assertTrue(f.source.replica.view.value.playlistPlayedAt.isEmpty())
            assertEquals(0, f.socket.syncs())
            assertEquals(listOf(null, JsonPrimitive(first.token)), f.socket.commands().map { it["known"] })
        }
    }

    @Test fun artworkChangesDuringTransferKeepTheTokenAndNeverRollBackNewerArtOrReloadRows() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        f.open()
        val initial = summary.copy(trackCount = 3, availableCount = 3, artworkRevision = 1)
        val row = PersonalManualEntry("one", 3, PersonalTrack("track", "track", "Song", true, PersonalCoverage(1, 1, 1)))
        val rows = listOf(row, row.copy(id = "two", position = 4), row.copy(id = "three", position = 5))
        val token = "a".repeat(64)
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(listOf(initial), emptyList())))
        val replica = f.source.replica
        val version = replica.version(initial.id)
        f.source.watch(initial.id).use {
            for (index in rows.indices) {
                val part = initial.copy(artworkRevision = index + 1L)
                if (index == 2) f.update(PersonalUpdate(change = PersonalChange(playlist = initial.copy(artworkRevision = 4))))
                f.update(PersonalUpdate(part = PlaylistPart(part, token = token, offset = index,
                    rows = listOf(rows[index]), more = index < rows.lastIndex)))
            }
            assertEquals(listOf(null, JsonPrimitive(token), JsonPrimitive(token)), f.socket.commands().map { it["known"] })
            val saved = f.saved.read()
            assertEquals(4L, saved.playlists.single().artworkRevision)
            assertEquals(rows, saved.details.getValue(initial.id).rows)
            f.update(PersonalUpdate(change = PersonalChange(playlist = initial.copy(artworkRevision = 5))))
            f.update(PersonalUpdate(snapshot = PersonalSnapshot(listOf(initial.copy(artworkRevision = 6)), emptyList())))
            assertEquals(6L, f.saved.read().playlists.single().artworkRevision)
            assertEquals(version, replica.version(initial.id))
            assertEquals(saved.details, f.saved.read().details)
            assertEquals(3, f.socket.commands().size)
            f.update(PersonalUpdate(change = PersonalChange(playlist = initial.copy(artworkRevision = 7), rowsInvalid = true)))
            assertEquals(4, f.socket.commands().size)
            assertTrue(replica.detailStale(initial.id))
        }
    }

    @Test fun watchedInvalidationConsumesObsoleteContinuationBeforeRepairingAndNeverPublishesPrefix() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        f.open()
        val initial = summary.copy(trackCount = 2, availableCount = 2)
        val row = PersonalManualEntry("one", 3, PersonalTrack("track", "track", "Song", true, PersonalCoverage(1, 1, 1)))
        val token = "a".repeat(64)
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(listOf(initial), emptyList())))
        val one = f.source.watch(summary.id)
        val two = f.source.watch(summary.id)
        assertEquals(1, f.socket.commands().size)
        f.update(PersonalUpdate(part = PlaylistPart(initial, token = token, offset = 0, rows = listOf(row), more = true)))
        assertTrue(f.source.replica.snapshots.value.details.isEmpty())
        assertEquals(JsonPrimitive(1), f.socket.commands().last()["offset"])
        assertEquals(JsonPrimitive(token), f.socket.commands().last()["known"])
        val changed = initial.copy(name = "Confirmed", revision = 2)
        f.update(PersonalUpdate(change = PersonalChange(playlist = changed, rowsInvalid = true)))
        assertEquals(2, f.socket.commands().size)
        f.update(PersonalUpdate(part = PlaylistPart(initial, token = token, offset = 1, rows = listOf(row.copy(id = "two", position = 7)), more = false)))
        assertEquals(3, f.socket.commands().size)
        assertNull(f.socket.commands().last()["known"])
        assertTrue(f.source.replica.snapshots.value.details.isEmpty())
        f.update(PersonalUpdate(part = PlaylistPart(changed, token = "b".repeat(64), offset = 0,
            rows = listOf(row, row.copy(id = "two", position = 7)), more = false)))
        assertEquals(listOf("one", "two"), f.saved.read().details.getValue(summary.id).rows.map { it.id })
        assertEquals(2L, f.source.replica.snapshots.value.details.getValue(summary.id).revision)
        one.close(); two.close()
    }

    @Test fun selectedTrackIsNotDownloadedUntilTheDetailContainingItsOccurrenceIsDurable() = runTest {
        val initial = PersonalCacheSnapshot(listOf(summary), details = mapOf(summary.id to ReplicaPlaylist(1, emptyList(), at.toEpochMilli())),
            listsAt = at.toEpochMilli(), recentAt = at.toEpochMilli())
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fixture = Fixture(this, temporary.root, stale = false, initial = initial, beforePersist = {
            if (it.details[summary.id]?.revision == 2L) { held.complete(Unit); release.await() }
        })
        runCurrent()
        val grant = requireNotNull(fixture.sessions.onlineGrant.value)
        val row = PersonalManualEntry("added", 0, PersonalTrack("track", "track", "Song", true, PersonalCoverage(1, 1, 1)))
        fixture.open()
        fixture.update(PersonalUpdate(snapshot = PersonalSnapshot(listOf(summary), emptyList())))
        fixture.update(PersonalUpdate(change = PersonalChange(
            playlist = summary.copy(revision = 2, trackCount = 1, availableCount = 1), entries = EntryChange(added = row))))
        runCurrent()
        assertTrue(held.isCompleted)
        val store = MusicBlobStore(temporary.newFolder(), freeBytes = { Long.MAX_VALUE })
        val key = SongKey(MusicOwner(origin.value, grant.identity.accountId), row.track.id)
        val transfer = launch {
            fixture.sessions.withOnlineGrant(grant) {
                fixture.source.persistPlaylistForDownload(summary.id, row.id, row.track.id, grant)
                store.download(key, row.track.name, 3, { true }, { descriptor(key.id) },
                    commit = { fixture.sessions.publishIfCurrent(grant, it) }) { _, consume -> consume(bytes.inputStream()) }
            }
        }
        runCurrent()
        assertFalse(transfer.isCompleted)
        assertTrue(store.songs.value.isEmpty())
        assertTrue(fixture.saved.read().details.getValue(summary.id).rows.isEmpty())
        release.complete(Unit)
        transfer.join()
        assertEquals(listOf(row), fixture.saved.read().details.getValue(summary.id).rows)
        assertTrue(store.songs.value.single().direct)
    }

    @Test fun playlistManifestCannotPublishAfterAuthorityRetiresAtRename() = runTest {
        for (manual in listOf(false, true)) {
            val fixture = Fixture(this, temporary.newFolder(), stale = false)
            val grant = requireNotNull(fixture.sessions.onlineGrant.value)
            val owner = MusicOwner(origin.value, grant.identity.accountId)
            val path = temporary.newFolder()
            val store = MusicBlobStore(path, freeBytes = { Long.MAX_VALUE })
            val track = PersonalTrack("track", "track", "Song", true, PersonalCoverage(1, 1, 1))
            val manifest = OfflineManifest(OfflineCollection(OfflineCollectionRef(OfflineCollectionKind.PLAYLIST, summary.id),
                summary.name, OfflinePlaylistKind.MANUAL, "", 1), "fixture", listOf(OfflineOccurrence("one", 0, track)), 1, 1)
            val repository = OfflinePlaylistRepository(store, owner, { manifest }, ::descriptor) { error("Use the staged AUTO blob") }
            store.fill(SongKey(owner, track.id), track.name, 3, emptyList(), { true }, { descriptor(track.id) }) { _, read ->
                read(bytes.inputStream())
            }
            val reachedRename = CompletableDeferred<Unit>()
            val releaseRename = CountDownLatch(1)
            val saved = backgroundScope.async(Dispatchers.IO) {
                runCatching {
                    repository.refresh(summary.id, 3, commit = { rename ->
                        reachedRename.complete(Unit)
                        check(releaseRename.await(10, TimeUnit.SECONDS))
                        fixture.sessions.publishIfCurrent(grant, rename)
                    }) { fixture.sessions.onlineGrant.value === grant }
                }
            }
            try {
                withContext(Dispatchers.IO) { withTimeout(10_000) { reachedRename.await() } }
                if (manual) fixture.sessions.setManualOffline(true) else fixture.sessions.signOut()
                assertNull(fixture.sessions.onlineGrant.value)
            } finally { releaseRename.countDown() }
            assertTrue(saved.await().exceptionOrNull() is CancellationException)
            assertTrue(repository.complete().isEmpty())
            assertFalse(store.songs.value.single().offline)
            val reopened = MusicBlobStore(path)
            val checkDisk = OfflinePlaylistRepository(reopened, owner, { error("offline") }, ::descriptor) { error("offline") }
            assertTrue(checkDisk.complete().isEmpty())
            assertNull(reopened.pin(SongKey(owner, track.id), downloadOnly = true) { true })
        }
    }

    @Test fun retiredRemovalCannotDeleteSuccessorDownloadForTheSameAccount() = runTest {
        val fixture = Fixture(this, temporary.root, stale = false)
        val retired = requireNotNull(fixture.sessions.onlineGrant.value).identity
        val key = SongKey(MusicOwner(origin.value, retired.accountId), "track")
        val dir = temporary.newFolder()
        val store = MusicBlobStore(dir, freeBytes = { Long.MAX_VALUE })
        val admitted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val removal = async {
            assertTrue(fixture.sessions.isCurrent(retired))
            admitted.complete(Unit)
            release.await()
            store.removeDownload(key, 3) { replace -> fixture.sessions.commitLocalIfCurrent(retired, replace) }
        }
        admitted.await()
        fixture.sessions.signOut()
        fixture.sessions.signIn(origin.value, retired.username, "fixture")
        runCurrent()
        val successor = requireNotNull(fixture.sessions.onlineGrant.value)
        assertEquals(retired.accountId, successor.identity.accountId)
        assertNotEquals(retired.incarnation, successor.identity.incarnation)
        store.download(key, "Successor's song", 3, { true }, { descriptor(key.id) },
            commit = { fixture.sessions.publishIfCurrent(successor, it) }) { _, consume -> consume(bytes.inputStream()) }
        release.complete(Unit)
        assertFalse(removal.await())
        assertTrue(store.songs.value.single().direct)
        val reopened = MusicBlobStore(dir)
        reopened.pin(key, downloadOnly = true) { true }!!.use { pin ->
            pin.open(0).use { assertArrayEquals(bytes, it.input.readBytes()) }
        }
        assertTrue(reopened.removeDownload(key, 3) { replace -> fixture.sessions.commitLocalIfCurrent(successor.identity, replace) })
        assertNull(MusicBlobStore(dir).pin(key, downloadOnly = true) { true })
    }

    private val bytes = byteArrayOf(1, 2, 3)
    private fun descriptor(id: String): OfflineMediaDescriptor {
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return OfflineMediaDescriptor(id, "sha256:$sha", sha, bytes.size.toLong(), "mp3", "audio/mpeg", "")
    }

    @Test fun retiredCatalogWriterCannotUndoNewerSameAccountMetadata() = runTest {
        val fixture = Fixture(this, temporary.root, stale = false)
        val old = requireNotNull(fixture.sessions.onlineGrant.value).identity
        val reachedRename = CompletableDeferred<Unit>()
        val releaseRename = CountDownLatch(1)
        val replace = AtomicBoolean(false)
        val settled = CompletableDeferred<Throwable?>()
        val metadata = { title: String -> LocalTrackMetadata.Cached("track", title, "", "", emptyList(), 0) }
        val oldCatalog = LocalMusicCatalog(temporary.root, old, commit = { write ->
            reachedRename.complete(Unit)
            check(releaseRename.await(10, TimeUnit.SECONDS))
            fixture.sessions.commitLocalIfCurrent(old) { write(); replace.set(true) }
        }) { setOf("track") }
        val oldWrite = backgroundScope.launch(Dispatchers.IO) {
            settled.complete(runCatching { oldCatalog.rememberTracks(listOf(metadata("Old"))) }.exceptionOrNull())
        }
        try {
            // Real IO is outside the virtual clock. Wait with a real-time deadline.
            withContext(Dispatchers.IO) { withTimeout(10_000) { reachedRename.await() } }
            fixture.sessions.signOut()
            fixture.sessions.signIn(origin.value, old.username, "fixture")
            runCurrent()
            val successor = requireNotNull(fixture.sessions.onlineGrant.value).identity
            assertEquals(old.accountId, successor.accountId)
            assertNotEquals(old.incarnation, successor.incarnation)
            val currentCatalog = LocalMusicCatalog(temporary.root, successor,
                commit = { fixture.sessions.commitLocalIfCurrent(successor, it) }) { setOf("track") }
            currentCatalog.rememberTracks(listOf(metadata("New")))
            releaseRename.countDown()
            oldWrite.join()
            assertTrue(settled.await() is CancellationException)
            assertFalse(replace.get())
            val reopened = LocalMusicCatalog(temporary.root, successor) { setOf("track") }
            assertEquals("New", reopened.availableTracks().single().name)
        } finally { releaseRename.countDown() }
    }

    @Test fun lateOnlineCatalogWritesCannotPublishAfterManualModeEvenWithSameIdentity() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        val grant = requireNotNull(f.sessions.onlineGrant.value)
        val identity = grant.identity
        val catalog = LocalMusicCatalog(temporary.root, identity, commit = { f.sessions.commitLocalIfCurrent(identity, it) }) { setOf("track") }
        fun metadata(name: String) = LocalTrackMetadata.Cached("track", name)
        catalog.rememberTracks(listOf(metadata("Saved")))
        catalog.rememberArtwork(dev.spofify.mobile.core.library.MusicKind.TRACK, "track", byteArrayOf(4))
        val reachedCommit = CompletableDeferred<Unit>()
        val releaseCommit = CountDownLatch(1)
        val gated = f.sessions.catalogCommit(grant)
        val work = backgroundScope.async(Dispatchers.IO) {
            runCatching { catalog.rememberTracks(listOf(LocalTrackMetadata.Library(dev.spofify.mobile.core.library.MusicItem(
                dev.spofify.mobile.core.library.MusicKind.TRACK, "track", "Late", emptyList(), "", "", "", 0, 0, true, 1, 1))), commit = { rename ->
                reachedCommit.complete(Unit)
                check(releaseCommit.await(10, TimeUnit.SECONDS))
                gated(rename)
            }) }.exceptionOrNull()
        }
        try {
            withContext(Dispatchers.IO) { withTimeout(10_000) { reachedCommit.await() } }
            f.sessions.setManualOffline(true)
            assertTrue(f.sessions.isCurrent(identity))
            assertNull(f.sessions.onlineGrant.value)
        } finally { releaseCommit.countDown() }
        assertTrue(work.await() is CancellationException)
        val art = runCatching { catalog.rememberArtwork(dev.spofify.mobile.core.library.MusicKind.TRACK, "track", null, gated) }
        assertTrue(art.exceptionOrNull() is CancellationException)
        val reopened = LocalMusicCatalog(temporary.root, identity) { setOf("track") }
        assertEquals("Saved", reopened.availableTracks().single().name)
        assertArrayEquals(byteArrayOf(4), reopened.artwork(dev.spofify.mobile.core.library.MusicKind.TRACK, "track"))
    }

    @Test fun recentRecoversWithoutAnotherEventAndHonorsServerCooldownAcrossChanges() = runTest {
        val full = RecentHistorySnapshot(listOf(recentRow("updated", "track", "100000001")))
        var calls = 0
        val f = Fixture(this, temporary.root, stale = false, recentRead = {
            when (++calls) {
                1 -> throw RecentHistoryUnavailable(10_000L)
                2, 3 -> throw java.io.IOException()
                else -> full
            }
        })
        f.open()
        val snapshot = PersonalUpdate(snapshot = PersonalSnapshot(emptyList(), emptyList()))
        f.update(snapshot)
        f.source.watchRecent().use {
            advanceTimeBy(600)
            repeat(3) { f.update(snapshot) }
            advanceTimeBy(9_500)
            assertEquals(1, calls)
            advanceTimeBy(8_000)
            assertEquals(4, calls)
            assertEquals(full, f.saved.read().recentV1)
            advanceTimeBy(120_000)
            assertEquals(4, calls)
        }
    }

    @Test fun recentExhaustionKeepsSavedRowsUntilAFreshEvent() = runTest {
        val full = RecentHistorySnapshot(listOf(recentRow("updated", "track", "100000001")))
        var calls = 0
        val f = Fixture(this, temporary.root, stale = false, recentRead = {
            if (++calls in 2..5) throw RecentHistoryUnavailable(null)
            full
        })
        val state = f.source.recent.stateIn(backgroundScope, SharingStarted.Eagerly, RecentHistoryView())
        f.open()
        f.source.availability(true, emptySet())
        f.update(healthy)
        f.source.watchRecent().use {
            advanceTimeBy(501)
            f.update(healthy)
            advanceTimeBy(120_000)
            assertEquals(5, calls)
            assertTrue(state.value.updateFailed)
            assertEquals(full.items, state.value.items)
            f.update(healthy)
            advanceTimeBy(501)
            assertEquals(6, calls)
            assertFalse(state.value.updateFailed)
        }
    }

    @Test fun recentReopeningAndClearingCannotBypassRetryAfter() = runTest {
        var calls = 0
        val f = Fixture(this, temporary.root, stale = false, recentRead = {
            if (++calls == 1) throw RecentHistoryUnavailable(60_000L)
            RecentHistorySnapshot(emptyList())
        })
        val row = recentRow("first", "track", "100000001")
        f.open()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(emptyList(), listOf(row))))
        f.source.watchRecent().use { advanceTimeBy(600) }
        runCurrent()
        f.source.watchRecent().use {
            advanceTimeBy(1_000)
            assertEquals(1, calls)
            f.update(PersonalUpdate(change = PersonalChange(recent = RecentChange(removed = listOf(RecentKey(row.id))))))
            advanceTimeBy(58_899)
            assertEquals(1, calls)
            advanceTimeBy(2)
            assertEquals(2, calls)
        }
    }

    @Test fun recentReadsStopOnLastUnwatchPermanentFailureAndOfflineMode() = runTest {
        var calls = 0
        val f = Fixture(this, temporary.root, stale = false, recentRead = {
            if (++calls == 2) throw java.net.ProtocolException()
            throw RecentHistoryUnavailable(null)
        })
        f.source.watchRecent().use { advanceTimeBy(600) }
        advanceTimeBy(120_000)
        assertEquals(1, calls)
        f.source.watchRecent().use { advanceTimeBy(120_000) }
        assertEquals(2, calls)
        runCurrent()
        f.source.watchRecent().use {
            advanceTimeBy(600)
            f.sessions.setManualOffline(true)
            advanceTimeBy(120_000)
            assertEquals(3, calls)
        }
    }

    @Test fun recentOnlyReadsWhileWatchedAndRetainsLastCompleteSnapshotOnFailure() = runTest {
        var calls = 0
        var reply: suspend () -> RecentHistorySnapshot? = { null } // old-server 404
        val f = Fixture(this, temporary.root, stale = false, recentRead = { calls++; reply() })
        val state = f.source.recent.stateIn(backgroundScope, SharingStarted.Eagerly, RecentHistoryView())
        val first = recentRow("first", "same-track", "100000003")
        val older = recentRow("older", "same-track", "100000001")
        f.open()
        f.source.availability(true, emptySet())
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(emptyList(), listOf(first, older))))
        advanceTimeBy(30_000)
        assertEquals(0, calls)
        assertEquals(listOf(first.id), state.value.items?.map { it.id })
        var watch = f.source.watchRecent()
        advanceTimeBy(600)
        assertEquals(1, calls)
        assertEquals(listOf(first.id), state.value.items?.map { it.id })
        assertNull(f.saved.read().recentV1)

        val full = RecentHistorySnapshot(listOf(first, recentRow("new-feed-only", "only-full", "050000001")))
        reply = { full }
        repeat(5) { f.update(PersonalUpdate(snapshot = PersonalSnapshot(emptyList(), listOf(first, older)))) }
        advanceTimeBy(600)
        assertEquals(1, calls) // Unrelated snapshots do not retry an unsupported endpoint.
        watch.close()
        watch = f.source.watchRecent() // Even if zero watches is coalesced, this is a fresh read.
        advanceTimeBy(600)
        assertEquals(2, calls)
        assertEquals(full, f.saved.read().recentV1)
        assertEquals(full.items.map { it.id }, state.value.items?.map { it.id })
        assertEquals(listOf(first, older), f.saved.read().recent) // WS authority remains raw and unchanged.

        val newest = recentRow("newest-legacy", "same-track", "100000004")
        reply = { throw RecentHistoryUnavailable(null) }
        f.update(PersonalUpdate(change = PersonalChange(recent = RecentChange(inserted = listOf(RecentInsertion(0, newest))))))
        advanceTimeBy(3_000)
        assertEquals(4, calls) // First retry after 2 seconds, without a second retry yet.
        assertEquals(full, f.saved.read().recentV1)
        assertEquals(full.items.map { it.id }, state.value.items?.map { it.id }) // Tail signals refresh, never overlays the feed.
        reply = { null }
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(emptyList(), emptyList())))
        advanceTimeBy(600)
        assertEquals(5, calls)
        assertEquals(full.items.map { it.id }, state.value.items?.map { it.id }) // Empty legacy isn't a clear.
        val empty = RecentHistorySnapshot(emptyList())
        watch.close()
        runCurrent()
        watch = f.source.watchRecent()
        reply = { empty }
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(emptyList(), listOf(newest))))
        advanceTimeBy(600)
        assertEquals(6, calls)
        assertEquals(listOf(newest), f.saved.read().recent) // Simulate a tail from before an unobserved remote clear.
        assertEquals(empty, f.saved.read().recentV1)
        assertEquals(empty.items, state.value.items)
        reply = { full }
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(emptyList(), listOf(newest))))
        advanceTimeBy(600)
        assertEquals(7, calls)
        assertEquals(full.items, state.value.items)
        watch.close()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(emptyList(), emptyList())))
        advanceTimeBy(60_000)
        assertEquals(7, calls)

        f.sessions.setManualOffline(true)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val reopened = AccountPersonalSource(temporary.root, requireNotNull((f.sessions.state.value as AuthState.Authenticated).identity),
            f.sessions, backgroundScope, io = dispatcher, monotonicMs = { testScheduler.currentTime },
            recentRead = { calls++; error("Unexpected offline GET") })
        val offline = reopened.recent.stateIn(backgroundScope, SharingStarted.Eagerly, RecentHistoryView())
        reopened.availability(false, setOf("only-full"))
        reopened.watchRecent().use {
            advanceTimeBy(60_000)
            assertEquals(full.items.map { it.id }, offline.value.items?.map { it.id })
            assertEquals(listOf(false, true), offline.value.items?.map { it.track.hasAudio })
            assertEquals(7, calls)
        }
    }

    @Test fun confirmedClearInvalidatesDiskAndFencesAnInFlightRecentRead() = runTest {
        val old = recentRow("old", "visible", "100000001")
        val confirmed = recentRow("matched", "past-the-window", "100000000")
        val local = recentRow("matched", "offline-only", "100000003").copy(origin = "offline")
        val full = RecentHistorySnapshot(listOf(old, confirmed))
        val release = CompletableDeferred<Unit>()
        val beforeWrite = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        val beforeClearWrite = CompletableDeferred<Unit>()
        val releaseClearWrite = CompletableDeferred<Unit>()
        var calls = 0
        val f = Fixture(this, temporary.root, stale = false, initial = PersonalCacheSnapshot(localPlays = listOf(confirmed)),
            beforePersist = { candidate ->
            if (candidate.recent.firstOrNull()?.id == "second") {
                beforeWrite.complete(Unit)
                releaseWrite.await()
            } else if (candidate.historyReset > 0) {
                beforeClearWrite.complete(Unit)
                releaseClearWrite.await()
            }
        }, recentRead = {
            when (++calls) {
                1 -> full
                2 -> withContext(NonCancellable) { release.await(); full }
                else -> null
            }
        })
        val state = f.source.recent.stateIn(backgroundScope, SharingStarted.Eagerly, RecentHistoryView())
        f.open()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(emptyList(), listOf(old))))
        val pending = QualifiedPlay(OfflinePlayReceipt(local.id, local.track.id, at.toEpochMilli() + 100, 31_000, 31_000), local.track)
        f.source.recordLocal(pending)
        f.source.watchRecent().use {
            advanceTimeBy(600)
            assertEquals(full, f.saved.read().recentV1)
            val second = recentRow("second", "another", "100000002").copy(origin = "offline")
            f.update(PersonalUpdate(change = PersonalChange(recent = RecentChange(inserted = listOf(RecentInsertion(0, second))))))
            advanceTimeBy(600)
            assertEquals(2, calls)
            assertTrue(beforeWrite.isCompleted)
            f.update(PersonalUpdate(change = PersonalChange(recent = RecentChange(
                removed = listOf(RecentKey(old.id), RecentKey(second.id, "offline"))))))
            assertEquals(listOf(local.track.id), state.value.items?.map { it.track.id })
            // No intermediate disk state can publish a cleared v1 result alongside the stale raw tail.
            assertEquals(full, f.saved.read().recentV1)
            assertEquals(listOf(old), f.saved.read().recent)
            releaseWrite.complete(Unit)
            runCurrent()
            assertTrue(beforeClearWrite.isCompleted)
            // The cleared write is held; the stale, resumed writer must not land.
            assertEquals(listOf(old), f.saved.read().recent)
            releaseClearWrite.complete(Unit)
            release.complete(Unit)
            advanceTimeBy(600)
            assertEquals(3, calls)
            assertEquals(listOf(local.track.id), state.value.items?.map { it.track.id })
            val persisted = f.saved.read()
            assertEquals(1L, persisted.historyReset)
            assertNull(persisted.recentV1)
            assertTrue(persisted.recent.isEmpty())
            assertTrue(persisted.localPlays.isEmpty()) // Pending evidence never lives in the replaceable cache.

            f.sessions.setManualOffline(true)
            val identity = (f.sessions.state.value as AuthState.Authenticated).identity
            val reopened = AccountPersonalSource(temporary.root, identity, f.sessions, backgroundScope,
                io = StandardTestDispatcher(testScheduler), recentRead = { error("No offline history read") })
            runCurrent()
            val afterRestart = reopened.recent.first { it.ready }
            assertEquals(listOf(local.track.id), afterRestart.items?.map { it.track.id })
        }
    }

    @Test fun coalescedPlayAndClearStillEstablishAnEmptyOfflineView() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        val state = f.source.recent.stateIn(backgroundScope, SharingStarted.Eagerly, RecentHistoryView())
        f.open()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(emptyList(), emptyList())))
        assertNull(state.value.items)
        val play = recentRow("briefly-listed", "track", "100000003")
        f.source.replica.receiveChange(PersonalChange(recent = RecentChange(inserted = listOf(RecentInsertion(0, play)))))
        f.source.replica.receiveChange(PersonalChange(recent = RecentChange(removed = listOf(RecentKey(play.id)))))
        runCurrent()
        assertEquals(emptyList<PersonalHistoryEntry>(), state.value.items)
    }

    private fun play(index: Int): QualifiedPlay {
        val track = PersonalTrack("track", "song-${index % 110}", "Local", true, PersonalCoverage(1, 1, 0))
        return QualifiedPlay(OfflinePlayReceipt("mobile:$index", track.id, at.toEpochMilli() + index, 31_000, 31_000), track)
    }

    @Test fun attachedVisitClearedBeforeDetachNeverReappearsAsAnOfflineOverlay() = runTest {
        val f = Fixture(this, temporary.root, stale = false)
        val play = play(1).let { it.copy(receipt = it.receipt.copy(eventId = "v3:" + "2".repeat(64), origin = "online")) }
        f.open()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(emptyList(), listOf(play.entry))))
        f.update(PersonalUpdate(change = PersonalChange(recent = RecentChange(removed = listOf(RecentKey(play.receipt.eventId))))))
        f.socket.close(); runCurrent()
        f.source.recordLocal(play)
        runCurrent()
        assertTrue(f.source.recent.first { it.ready }.items!!.isEmpty())
        val observed = mutableListOf<String>()
        val store = PlayReceiptStore(temporary.root, requireNotNull(f.sessions.onlineGrant.value).identity)
        assertEquals(listOf(play), store.read { observed += it })
        assertEquals(listOf(play.receipt.eventId), observed)
    }

    @Test fun transientUnreadableRecordIsRecoveredOnBoundedRestoreRetry() = runTest {
        val owner = AccountIdentity(origin.value, "account", "Listener", 1)
        val store = PlayReceiptStore(temporary.root, owner)
        assertTrue(store.save(play(1)) { it(); true })
        val path = temporary.root.walk().single { it.extension == "json" }.toPath()
        val held = path.resolveSibling("held.tmp")
        Files.move(path, held)
        Files.createDirectory(path) // Opening it as an ordinary receipt raises IOException.
        val f = Fixture(this, temporary.root, stale = false)
        runCurrent()
        Files.delete(path)
        Files.move(held, path)
        advanceTimeBy(2_001)
        assertEquals(play(1).receipt.eventId, f.source.recent.first { it.ready }.items?.single()?.id)
    }

    @Test fun observedPendingEventsStayHiddenAfterLostAckClearAndOfflineRestartWithoutSuppressingOtherOrigins() = runTest {
        val ws = play(1)
        val rest = play(2).let { it.copy(receipt = it.receipt.copy(eventId = "v3:" + "1".repeat(64), origin = "online")) }
        val newer = play(3)
        val rows = listOf(ws, rest, newer)
        val calls = mutableListOf<OfflinePlayReceipt>()
        val f = Fixture(this, temporary.root, stale = false, recentRead = { RecentHistorySnapshot(listOf(rest.entry)) },
            submit = { receipt, _ -> calls += receipt; awaitCancellation() })
        rows.forEach(f.source::recordLocal)
        runCurrent()
        f.network.value = true
        f.open(); f.update(healthy)
        val grant = requireNotNull(f.sessions.onlineGrant.value)
        val store = PlayReceiptStore(temporary.root, grant.identity)
        val state = f.source.recent.stateIn(backgroundScope, SharingStarted.Eagerly, RecentHistoryView())
        f.source.watchRecent().use {
            f.update(PersonalUpdate(change = PersonalChange(recent = RecentChange(inserted = listOf(
                RecentInsertion(0, newer.entry.copy(origin = null)), RecentInsertion(1, ws.entry))))))
            advanceTimeBy(600)
            assertEquals(listOf(ws.receipt), calls)
            val observed = mutableSetOf<String>()
            assertEquals(rows, store.read { observed += it })
            assertEquals(setOf(ws.receipt.eventId, rest.receipt.eventId), observed)
            f.update(PersonalUpdate(change = PersonalChange(recent = RecentChange(removed = listOf(
                RecentKey(newer.receipt.eventId), RecentKey(ws.receipt.eventId, "offline"))))))
            assertEquals(listOf(newer.receipt.eventId), state.value.items?.map { it.id })
            f.sessions.setManualOffline(true)
            runCurrent()
        }
        assertEquals(rows, store.read()) // Only a POST ACK can retire the evidence.
        val reopened = AccountPersonalSource(temporary.root, grant.identity, f.sessions, backgroundScope,
            io = StandardTestDispatcher(testScheduler), monotonicMs = { currentTime })
        runCurrent()
        val restored = reopened.recent.first { it.ready }.items!!
        assertEquals(listOf(newer.receipt.eventId), restored.map { it.id })
        assertEquals("offline", restored.single().origin)
    }

    @Test fun uploadsBeyondBothDisplayWindowsAndDefersClockErrorsAndUnmatchedAcksWithoutBlockingOthers() = runTest {
        val plays = List(125, ::play)
        val attempts = mutableListOf<OfflinePlayReceipt>()
        var recovered = false
        val f = Fixture(this, temporary.root, stale = false, submit = { receipt, _ ->
            attempts += receipt
            when {
                !recovered && receipt == plays[0].receipt -> throw OfflineException(OfflineFailure.CLOCK_ERROR, 422)
                !recovered && receipt == plays[1].receipt -> OfflineReceiptAck("wrong", 10, true)
                receipt == plays[2].receipt -> throw OfflineException(OfflineFailure.RECEIPT_CONFLICT, 409)
                else -> OfflineReceiptAck(receipt.eventId, 10, recovered)
            }
        })
        val store = PlayReceiptStore(temporary.root, requireNotNull(f.sessions.onlineGrant.value).identity)
        plays.forEach(f.source::recordLocal)
        runCurrent()
        assertTrue(attempts.isEmpty())
        assertEquals(plays, store.read())
        assertEquals(100, f.source.recent.first { it.ready }.items?.size)
        f.network.value = true
        runCurrent()
        assertEquals(plays.map { it.receipt }, attempts)
        assertEquals(plays.take(2), store.read())
        recovered = true
        f.network.value = false; runCurrent()
        f.network.value = true; runCurrent()
        assertEquals((plays + plays.take(2)).map { it.receipt }, attempts)
        assertTrue(store.read().isEmpty())
    }

    @Test fun retryAfterAndExhaustionKeepTheSameReceiptUntilAuthenticatedReconnect() = runTest {
        val calls = mutableListOf<Pair<Long, OnlineGrant>>()
        val original = play(1)
        val f = Fixture(this, temporary.root, stale = false, network = MutableStateFlow(true), submit = { receipt, grant ->
            assertEquals(original.receipt, receipt)
            calls += currentTime to grant
            when (calls.size) {
                1 -> throw OfflineException(OfflineFailure.BUSY, 429, retryAfterMs = 7_000)
                in 2..4 -> throw OfflineException(OfflineFailure.UNAVAILABLE, 503)
                else -> OfflineReceiptAck(receipt.eventId, 50, true)
            }
        })
        val owner = requireNotNull(f.sessions.onlineGrant.value)
        val store = PlayReceiptStore(temporary.root, owner.identity)
        f.source.recordLocal(original)
        advanceTimeBy(60_000)
        assertEquals(listOf(0L, 7_000L, 11_000L, 19_000L), calls.map { it.first })
        assertEquals(listOf(original), store.read())
        f.sessions.setManualOffline(true)
        advanceTimeBy(60_000)
        assertEquals(4, calls.size)
        f.sessions.setManualOffline(false)
        runCurrent()
        assertEquals(5, calls.size)
        assertNotSame(owner, calls.last().second)
        assertTrue(store.read().isEmpty())
    }

    @Test fun manualOfflineCancelsTheGrantAndRetainsUncertainCommitUntilTheExactRetry() = runTest {
        val attempts = mutableListOf<OfflinePlayReceipt>()
        var cancelled = false
        val f = Fixture(this, temporary.root, stale = false, network = MutableStateFlow(true), submit = { receipt, _ ->
            attempts += receipt
            if (attempts.size == 1) try { awaitCancellation() } finally { cancelled = true }
            OfflineReceiptAck(receipt.eventId, 10, true)
        })
        val store = PlayReceiptStore(temporary.root, requireNotNull(f.sessions.onlineGrant.value).identity)
        f.source.recordLocal(play(1)); runCurrent()
        assertEquals(listOf(play(1)), store.read())
        f.sessions.setManualOffline(true); runCurrent()
        assertTrue(cancelled)
        f.source.recordLocal(play(2)); runCurrent()
        assertEquals(listOf(play(1), play(2)), store.read())
        assertEquals(1, attempts.size)
        f.sessions.setManualOffline(false); runCurrent()
        assertEquals(listOf(play(1).receipt, play(1).receipt, play(2).receipt), attempts)
        assertTrue(store.read().isEmpty())
    }

    @Test fun exhaustedDiskWritesRetainEvidenceUntilTheNextPlayAndNeverSendVolatileRecords() = runTest {
        val blocked = temporary.newFile("history-outbox-v1")
        val calls = mutableListOf<OfflinePlayReceipt>()
        val f = Fixture(this, temporary.root, stale = false, network = MutableStateFlow(true), submit = { receipt, _ ->
            calls += receipt
            OfflineReceiptAck(receipt.eventId, 50, false)
        })
        f.source.recordLocal(play(1))
        advanceTimeBy(60_000)
        assertTrue(calls.isEmpty())
        assertEquals(play(1).receipt.eventId, f.source.recent.first { it.ready }.items?.single()?.id)
        assertTrue(blocked.delete())
        f.source.recordLocal(play(2))
        runCurrent()
        assertEquals(listOf(play(1).receipt, play(2).receipt), calls)
    }

    @Test fun emptyRecentEditAndAcknowledgementRefreshAllWatchedHistoryWithoutClearing() = runTest {
        val prior = recentRow("known", "known-track", "100000003")
        val oldLocal = recentRow("unverified", "old-track", "100000004")
        var reads = 0
        val requested = mutableListOf<HistoryTopKey>()
        val f = Fixture(this, temporary.root, stale = false, initial = PersonalCacheSnapshot(localPlays = listOf(oldLocal)),
            recentRead = { reads++; RecentHistorySnapshot(listOf(prior)) },
            calendar = HistoryCalendarApi { _, key ->
                requested += key
                HistoryTopResult(key, null, null, at, requested.size.toLong(), emptyList())
            }, submit = { receipt, _ -> OfflineReceiptAck(receipt.eventId, 42, true) })
        f.open()
        f.update(PersonalUpdate(snapshot = PersonalSnapshot(emptyList(), listOf(prior))))
        val calendar = f.source.calendarHistory
        val selected = MutableStateFlow(TopSelection(tab = HistoryTab.YEAR, unit = HistoryUnit.YEAR))
        backgroundScope.launch { calendar.watch(selected) }
        val state = f.source.recent.stateIn(backgroundScope, SharingStarted.Eagerly, RecentHistoryView())
        f.source.watchRecent().use {
            advanceTimeBy(600)
            assertEquals(1, reads)
            assertEquals(1, requested.size)
            assertEquals(listOf(prior.id), state.value.items?.map { it.id })
            assertTrue(f.saved.read().localPlays.isEmpty())
            f.update(PersonalUpdate(change = PersonalChange(recent = RecentChange())))
            assertEquals(0L, f.source.replica.snapshots.value.historyReset)
            assertEquals(1L, calendar.snapshot(selected.value).result?.totalPlays)
            assertEquals(listOf(prior), f.source.replica.snapshots.value.recent)
            advanceTimeBy(600)
            assertEquals(2, reads)
            assertEquals(2, requested.size)
            val pending = QualifiedPlay(OfflinePlayReceipt("mobile:later", oldLocal.track.id, at.toEpochMilli() + 500,
                31_000, 31_000), oldLocal.track)
            f.source.recordLocal(pending)
            runCurrent()
            assertEquals(listOf(pending.receipt.eventId, prior.id), state.value.items?.map { it.id })
            f.network.value = true
            advanceTimeBy(600)
            assertEquals(listOf(prior.id), state.value.items?.map { it.id })
            assertEquals(3, reads)
            assertEquals(3, requested.size)
            assertEquals(3L, calendar.snapshot(selected.value).result?.totalPlays)
            val inserted = recentRow("newest", "added", "900000000")
            f.update(PersonalUpdate(change = PersonalChange(recent = RecentChange(inserted = listOf(RecentInsertion(0, inserted))))))
            advanceTimeBy(600)
            assertEquals(4, reads)
            assertEquals(4, requested.size)
        }
    }

    private fun recentRow(eventId: String, trackId: String, fraction: String) = PersonalHistoryEntry(
        eventId, "2026-01-01T00:00:00.${fraction}Z", PersonalTrack("track", trackId, "Song", true, PersonalCoverage(1, 1, 1)))

    private inner class Fixture(private val test: TestScope, root: java.io.File, stale: Boolean,
        initial: PersonalCacheSnapshot? = null, beforePersist: suspend (PersonalCacheSnapshot) -> Unit = {},
        recentRead: suspend (OnlineGrant) -> RecentHistorySnapshot? = { error("Unexpected Recent HTTP") },
        val network: MutableStateFlow<Boolean> = MutableStateFlow(false),
        submit: suspend (OfflinePlayReceipt, OnlineGrant) -> OfflineReceiptAck = { _, _ -> error("Unexpected receipt") },
        calendar: HistoryCalendarApi = HistoryCalendarApi { _, _ -> error("Unexpected Top HTTP") }) {
        private val dispatcher = StandardTestDispatcher(test.testScheduler)
        var clock = Clock.fixed(at, ZoneOffset.UTC)
        private val clockProxy = object : Clock() {
            override fun instant() = clock.instant()
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId) = clock.withZone(zone)
        }
        private val identity = AccountIdentity(origin.value, "account", "Listener", 1)
        private val account = SessionSummary(identity.accountId, identity.username, "user", "csrf-fixture")
        private val session = StoredSession(origin.value, "__Host-spofify_session=fixture; Path=/; HttpOnly; Secure", account, null)
        val sessions = SessionRepository(object : SessionStore {
            override fun read() = session
            override fun write(value: StoredSession?) = Unit
        }, object : LoginStore {
            override fun read(): RememberedLogin? = null
            override fun write(value: RememberedLogin) = Unit
        }, AuthApiFactory { server ->
            object : AuthApi {
                override val origin = server
                override fun cancel() = Unit
                override fun validateCookie(cookie: String) = Unit
                override suspend fun login(username: String, password: String) = AuthReply(account, session.cookie, null)
                override suspend fun session(cookie: String) = AuthReply(account, null, null)
                override suspend fun logout(cookie: String, csrfToken: String) = Unit
            }
        }, test.backgroundScope, dispatcher, manualOfflineStore = object : ManualOfflineStore {
            override fun read() = false
            override fun write(enabled: Boolean) = Unit
        })
        val saved = PersonalCacheFile(root, identity)
        var socket = TestSocket()
        private val channel = AccountChannel(PlaybackTransport { _, _, _ -> socket }, object : AudioExecutor {
            override val observations = emptyFlow<AudioObservation>()
            override fun facts() = AudioFacts()
            override fun pause() = Unit
            override suspend fun prepare(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double) = AudioResult.OK
            override suspend fun execute(binding: AudioBinding, track: PlaybackTrack?, elapsed: Double,
                desiredPlaying: Boolean, isAuthorized: () -> Boolean) = AudioResult.OK
        }, test.backgroundScope)

        fun open() {
            channel.connect("Phone", "phone", requireNotNull(sessions.onlineGrant.value))
            playerSnapshot()
            test.runCurrent()
        }

        fun playerSnapshot(revision: Long = 0) {
            socket.offer("""{"type":"snapshot","sessionId":"room","connectionId":"conn","revision":$revision,"owner":{"generation":0},"devices":[{"deviceId":"phone","name":"Phone","canPlay":true}],"player":{"queue":[],"cursor":{"key":0,"positionMs":0,"desiredPlaying":false},"repeat":"off","shuffle":false},"serverTimeMs":${at.toEpochMilli()}}""")
        }

        fun updateMissing(id: String) {
            socket.offer("""{"type":"personal","update":{"missing":{"playlistId":"$id"}}}""")
            test.runCurrent()
        }

        fun update(update: PersonalUpdate) {
            socket.offer(buildJsonObject {
                put("type", "personal")
                put("update", Json { explicitNulls = false }.encodeToJsonElement(update))
            }.toString())
            test.runCurrent()
        }
        val source: AccountPersonalSource
        init {
            val stamp = at.toEpochMilli() - if (stale) 300_000 else 0
            saved.write(initial ?: PersonalCacheSnapshot(listOf(summary), listsAt = stamp, recentAt = stamp))
            sessions.start()
            test.runCurrent()
            assertEquals(identity, sessions.onlineGrant.value?.identity)
            source = AccountPersonalSource(root, identity, sessions, test.backgroundScope,
                replica = AccountPersonalReplica(clockProxy), io = dispatcher,
                monotonicMs = { test.testScheduler.currentTime }, beforePersist = beforePersist, recentRead = recentRead,
                receiptNetwork = network, submitReceipt = submit, calendar = calendar)
            source.attach(channel)
        }
    }

    private class TestSocket : PlaybackConnection {
        private val inbox = Channel<String>(Channel.UNLIMITED)
        override val messages = inbox.receiveAsFlow()
        override val isOpen get() = open
        private var open = true
        val sent = mutableListOf<JsonObject>()
        fun offer(frame: String) { check(inbox.trySend(frame).isSuccess) }
        fun syncs() = sent.count { it["type"] == JsonPrimitive("sync") }
        fun commands() = sent.mapNotNull { it["command"]?.jsonObject }
        override fun close() { open = false; inbox.close() }
        override fun send(text: String): Boolean = open.also { if (it) sent += Json.parseToJsonElement(text).jsonObject }
    }
}
