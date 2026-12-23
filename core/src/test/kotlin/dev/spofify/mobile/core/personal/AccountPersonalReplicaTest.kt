package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.AccountIdentity
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AccountPersonalReplicaTest {
    @get:Rule val root = TemporaryFolder()
    private val at = Instant.parse("2026-01-01T00:00:00Z")
    private val track = PersonalTrack("track", "t", "Song", true, PersonalCoverage(1, 1, 1))
    private val summary = PersonalPlaylistSummary("p", "Saved", "", PersonalPlaylistKind.MANUAL,
        PersonalCountState.EXACT, 2, 2, PersonalPlaylistCapabilities(true, true, false, true, false, true, true), 1, "", "")
    private val one = PersonalManualEntry("one", 4, track)
    private val two = PersonalManualEntry("two", 8, track)
    private fun replica(saved: PersonalCacheSnapshot = PersonalCacheSnapshot(), now: Instant = at) =
        AccountPersonalReplica(Clock.fixed(now, ZoneOffset.UTC)).apply { restore(saved) }
    private val identity = AccountIdentity("https://example.invalid", "account", "fixture", 1)

    @Test fun unavailableRetainsSavedRowsWithoutPersonalAuthorityUntilFreshSnapshot() {
        val r = replica()
        val snapshot = PersonalSnapshot(listOf(summary), emptyList())
        r.availability(true, emptySet())
        r.receiveSnapshot(snapshot)
        r.replaceDetail(r.version("p"), summary, listOf(one, two))
        assertTrue(r.canPlaySharedPlaylist("p"))
        val cached = r.snapshots.value
        r.receiveUnavailable()
        assertTrue(r.view.value.personalUnavailable)
        assertFalse(r.view.value.connected)
        assertFalse(r.confirmsPlaylist("p"))
        assertFalse(r.canPlaySharedPlaylist("p"))
        assertEquals(cached, r.snapshots.value)
        r.receiveChange(PersonalChange(deleted = "p"))
        assertEquals(cached, r.snapshots.value)
        r.receiveSnapshot(snapshot)
        assertFalse(r.view.value.personalUnavailable)
        assertTrue(r.canPlaySharedPlaylist("p"))
        r.disconnected()
        assertFalse(r.canPlaySharedPlaylist("p"))
    }

    @Test fun cachedManualRowCanBeRevalidatedOnlyWhileAwaitingTheOnlinePersonalSnapshot() {
        val missing = PersonalManualEntry("silent", 9, track.copy(id = "other", hasAudio = false))
        val r = replica(PersonalCacheSnapshot(listOf(summary),
            details = mapOf("p" to ReplicaPlaylist(1, listOf(one, two, missing)))))
        r.availability(true, emptySet())
        assertEquals(setOf("p"), r.view.value.revalidatableManualPlaylistIds)
        assertEquals(listOf(true, true, false), r.view.value.details.getValue("p").rows.map { it.track.hasAudio })
        assertFalse(r.view.value.playlists.single().capabilities.play)
        assertFalse(r.canPlaySharedPlaylist("p"))
        assertTrue(r.canRevalidateManualOccurrence("p", two.id, track.id))
        assertFalse(r.canRevalidateManualOccurrence("p", null, track.id))
        assertFalse(r.canRevalidateManualOccurrence("p", "unknown-entry", track.id))
        assertFalse(r.canRevalidateManualOccurrence("p", one.id, missing.track.id))
        assertFalse(r.canRevalidateManualOccurrence("p", missing.id, missing.track.id))
        r.receiveUnavailable()
        assertFalse(r.canRevalidateManualOccurrence("p", two.id, track.id))
        r.disconnected()
        r.availability(false, emptySet())
        assertFalse(r.canRevalidateManualOccurrence("p", two.id, track.id))
        assertTrue(r.view.value.details.getValue("p").rows.none { it.track.hasAudio })
        r.availability(true, emptySet())
        r.receiveSnapshot(PersonalSnapshot(emptyList(), emptyList()))
        assertFalse(r.canRevalidateManualOccurrence("p", two.id, track.id))
        assertNull(r.view.value.details["p"])
    }

    @Test fun exactlyQuotaSnapshotIsCompleteAndDiskAloneNeverGrantsPlaylistAuthority() {
        val r = replica(PersonalCacheSnapshot(listOf(summary), details = mapOf("p" to ReplicaPlaylist(1, listOf(one, two)))))
        assertFalse(r.confirmsPlaylist("p"))
        assertFalse(r.view.value.playlists.single().capabilities.editEntries)
        assertEquals(listOf(one.id, two.id), r.view.value.details.getValue("p").rows.map { it.id })
        val canonical = List(100) { summary.copy(id = "new-$it") }
        r.receiveSnapshot(PersonalSnapshot(canonical, emptyList()))
        assertTrue(r.view.value.listsComplete)
        assertEquals(canonical, r.view.value.playlists)
        assertFalse(r.confirmsPlaylist("p"))
        assertFalse("p" in r.snapshots.value.details)
        assertTrue("p" in r.snapshots.value.deletedPlaylists)
        assertTrue(r.confirmsPlaylist(canonical.first().id))
    }

    @Test fun confirmedDeleteFencesLateDetailAndManifestHydrationAfterReopenEvenWhenCapped() {
        val r = replica()
        r.receiveSnapshot(PersonalSnapshot(listOf(summary), emptyList()))
        val beforeDelete = r.version("p")
        r.replaceDetail(beforeDelete, summary, listOf(one, two))
        r.receiveChange(PersonalChange(deleted = "p"))
        r.replaceDetail(beforeDelete, summary, listOf(one, two))
        r.offlineMembership(listOf(summary to ReplicaPlaylist(summary.revision, listOf(one, two))))
        assertFalse(r.view.value.playlists.any { it.id == "p" })
        assertFalse(r.snapshots.value.playlists.any { it.id == "p" })
        val file = PersonalCacheFile(root.root, identity)
        file.write(r.snapshots.value)
        val reopened = replica(file.read())
        reopened.receiveSnapshot(PersonalSnapshot(List(100) { summary.copy(id = "list-$it") }, emptyList()))
        reopened.offlineMembership(listOf(summary to ReplicaPlaylist(summary.revision, listOf(one, two))))
        assertFalse(reopened.view.value.playlists.any { it.id == "p" })
        assertFalse(reopened.snapshots.value.playlists.any { it.id == "p" })
        assertFalse("p" in reopened.snapshots.value.details)
    }

    @Test fun localSelectionWaitsForCommittedIndexAndDoesNotDependOnOnlinePresentation() {
        val newer = summary.copy(revision = 2)
        val cached = ReplicaPlaylist(2, listOf(two.copy(position = 0)))
        val retained = ReplicaPlaylist(1, listOf(one, two))
        val r = replica(PersonalCacheSnapshot(listOf(newer), details = mapOf("p" to cached)))
        assertNull(r.offlinePlaylistDetail("p", wanted = null))
        assertNull(r.offlinePlaylistDetail("p", wanted = true))
        assertEquals(cached.revision, r.view.value.details.getValue("p").revision)
        r.availability(true, setOf(track.id))
        r.receiveSnapshot(PersonalSnapshot(listOf(newer), emptyList()))
        assertEquals(cached.revision, r.view.value.details.getValue("p").revision)
        assertTrue(r.canPlaySharedPlaylist("p"))
        assertNull(r.offlinePlaylistDetail("p", wanted = true)) // Even during an online-to-local hand-off.
        r.offlineMembership(listOf(summary to retained))
        assertEquals(retained, r.offlinePlaylistDetail("p", wanted = true))
        assertEquals(cached.revision, r.view.value.details.getValue("p").revision)
        r.disconnected()
        r.availability(false, setOf(track.id))
        assertEquals(retained.rows.map { it.id }, r.view.value.details.getValue("p").rows.map { it.id })
        assertFalse(r.canPlaySharedPlaylist("p"))
        assertEquals(cached.rows.map { it.id }, r.offlinePlaylistDetail("p", wanted = false)!!.rows.map { it.id })
        assertNull(r.offlinePlaylistDetail("p", wanted = null))
        r.offlineMembershipUnavailable()
        assertNull(r.offlinePlaylistDetail("p", wanted = true))
        assertEquals(cached.rows.map { it.id }, r.offlinePlaylistDetail("p", wanted = false)!!.rows.map { it.id })
        assertEquals(cached.rows.map { it.id }, r.view.value.details.getValue("p").rows.map { it.id })
        r.offlineMembership(emptyList()) // A readable index proves there is no committed pin.
        assertEquals(cached.rows.map { it.id }, r.offlinePlaylistDetail("p", wanted = true)!!.rows.map { it.id })
    }

    @Test fun completeAccountSnapshotSuppressesAnOmittedManifestOnlyPlaylist() {
        val r = replica()
        val saved = summary to ReplicaPlaylist(summary.revision, listOf(one, two))
        r.offlineMembership(listOf(saved))
        assertEquals(listOf("p"), r.view.value.playlists.map { it.id })
        assertFalse(r.confirmsPlaylist("p"))
        assertFalse(r.canPlaySharedPlaylist("p"))
        assertTrue(r.snapshots.value.playlists.isEmpty())
        r.receiveSnapshot(PersonalSnapshot(emptyList(), emptyList()))
        assertTrue(r.snapshots.value.listsComplete)
        assertFalse("p" in r.snapshots.value.deletedPlaylists) // It was never in the durable browse list.
        assertTrue(r.view.value.playlists.isEmpty())
        assertFalse("p" in r.view.value.details)
        assertNull(r.offlinePlaylistDetail("p", wanted = true))
        r.offlineMembership(listOf(saved)) // Late storage publication must not resurrect it.
        assertTrue(r.view.value.playlists.isEmpty())
        assertNull(r.offlinePlaylistDetail("p", wanted = true))
    }

    @Test fun reconnectAndDiskReopenPreserveDistinctRepeatedTrackEventsAndOrigins() {
        val online = PersonalHistoryEntry("same-event", at.toString(), track)
        val fromOtherDevice = online.copy(origin = "offline")
        val local = online.copy(id = "local", origin = "offline")
        val r = replica(PersonalCacheSnapshot(localPlays = listOf(local)))
        r.receiveSnapshot(PersonalSnapshot(emptyList(), listOf(online)))
        r.disconnected()
        val file = PersonalCacheFile(root.root, identity)
        file.write(r.snapshots.value)
        val reopened = replica(file.read())
        reopened.receiveSnapshot(PersonalSnapshot(emptyList(), listOf(online, fromOtherDevice)))
        assertEquals(3, reopened.view.value.recent.size)
        reopened.receiveChange(PersonalChange(recent = RecentChange(removed = listOf(RecentKey(online.id)))))
        assertEquals(setOf("local" to "offline", "same-event" to "offline"), reopened.view.value.recent.map { it.id to it.origin }.toSet())
        assertTrue(PersonalCacheFile(root.root, identity.copy(accountId = "different")).read().recent.isEmpty())
    }

    @Test fun layoutAndPlayedAtAreIndependentAccountViewsAcrossDeltasOfflineReopenAndSnapshotReplacement() {
        val r = replica()
        val other = summary.copy(id = "other", artworkRevision = 3)
        val folder = PlaylistLayoutRow("f:" + "a".repeat(32), 0, "Mixes")
        val layout = PlaylistLayout(1, listOf(folder, PlaylistLayoutRow("p:p", 1)))
        val times = mapOf("p" to at.toEpochMilli(), "other" to at.toEpochMilli() - 1)
        val snapshot = PersonalSnapshot(listOf(summary, other), emptyList(), layout, times)
        r.receiveSnapshot(snapshot)
        val version = r.version("p")
        assertTrue(r.replaceDetail(version, summary, listOf(one, two)))
        val accepted = r.snapshots.value
        val projected = r.view.value.details
        val moved = requireNotNull(layout.arranged(snapshot.playlists).move("p:other", folder.key)).copy(revision = 2)
        assertNull(r.receiveChange(PersonalChange(layout = moved)))
        assertEquals(times, r.view.value.playlistPlayedAt)
        assertNull(r.receiveChange(PersonalChange(playlistPlayedAt = emptyMap())))
        assertTrue(r.view.value.playlistPlayedAt.isEmpty())
        assertEquals(moved, r.view.value.layout)
        val replacement = mapOf("other" to at.toEpochMilli())
        assertNull(r.receiveChange(PersonalChange(playlistPlayedAt = replacement)))
        assertNull(r.receiveChange(PersonalChange(layout = layout))) // An older echo cannot undo the move.
        assertEquals(version, r.version("p"))
        assertSame(accepted.details, r.snapshots.value.details)
        assertSame(projected, r.view.value.details)
        assertSame(accepted.playlists, r.snapshots.value.playlists)
        r.disconnected()
        assertEquals(moved, r.view.value.layout)
        assertEquals(replacement, r.view.value.playlistPlayedAt)
        val file = PersonalCacheFile(root.root, identity)
        file.write(r.snapshots.value)
        val reopened = replica(file.read())
        assertEquals(moved, reopened.view.value.layout)
        assertEquals(replacement, reopened.view.value.playlistPlayedAt)
        assertEquals(3L, reopened.view.value.playlists.single { it.id == "other" }.artworkRevision)
        assertFalse(reopened.view.value.connected)
        assertEquals(PersonalCacheSnapshot(), PersonalCacheFile(root.root, identity.copy(accountId = "other")).read())
        reopened.receiveSnapshot(PersonalSnapshot(snapshot.playlists, emptyList()))
        assertEquals(PlaylistLayout(), reopened.view.value.layout)
        assertTrue(reopened.view.value.playlistPlayedAt.isEmpty())
        assertEquals(accepted.details, reopened.snapshots.value.details)
    }

    @Test fun missingOrUnconfirmedIdsNeverBecomeLayoutMembersAndMalformedChangesCannotPartiallyDelete() {
        val r = replica()
        val folder = PlaylistLayoutRow("f:" + "b".repeat(32), 0, "Folder")
        val layout = PlaylistLayout(4, listOf(folder, PlaylistLayoutRow("p:p", 1), PlaylistLayoutRow("p:unknown", 0)))
        val times = mapOf("p" to 11L, "unknown" to 12L)
        r.receiveSnapshot(PersonalSnapshot(listOf(summary), emptyList(), layout, times))
        assertEquals(layout.rows.take(2), r.view.value.layout.rows)
        assertEquals(mapOf("p" to 11L), r.view.value.playlistPlayedAt)
        val accepted = r.snapshots.value
        val bad = layout.copy(rows = layout.rows + folder)
        assertThrows(IllegalArgumentException::class.java) {
            r.receiveChange(PersonalChange(deleted = "p", layout = bad, playlistPlayedAt = emptyMap()))
        }
        assertThrows(IllegalArgumentException::class.java) { r.receiveSnapshot(PersonalSnapshot(emptyList(), emptyList(), bad)) }
        assertThrows(IllegalArgumentException::class.java) { r.receiveChange(PersonalChange(layout = layout.copy(revision = 0))) }
        assertEquals(accepted, r.snapshots.value)
        assertTrue(r.confirmsPlaylist("p"))
        r.receiveMissing("p", r.version("p"))
        assertEquals(PlaylistLayout(4, listOf(folder)), r.view.value.layout)
        assertTrue(r.view.value.playlistPlayedAt.isEmpty())
        val another = replica(accepted)
        another.receiveSnapshot(PersonalSnapshot(listOf(summary), emptyList(), layout, times))
        another.receiveChange(PersonalChange(deleted = "p", layout = layout.copy(revision = 5), playlistPlayedAt = times))
        assertEquals(PlaylistLayout(5, listOf(folder)), another.view.value.layout)
        assertTrue(another.view.value.playlistPlayedAt.isEmpty())
    }

    @Test fun artworkBelongsToTheAccountSummaryEvenWhenPinnedRowsAreOlder() {
        assertThrows(IllegalArgumentException::class.java) { summary.copy(artworkRevision = -1) }
        val newer = summary.copy(revision = 2, artworkRevision = 3)
        val r = replica()
        r.receiveSnapshot(PersonalSnapshot(listOf(newer), emptyList()))
        r.replaceDetail(r.version("p"), newer, listOf(two.copy(position = 1), one))
        val before = r.snapshots.value.details
        val changed = newer.copy(artworkRevision = 4)
        assertNull(r.receiveChange(PersonalChange(playlist = changed)))
        assertSame(before, r.snapshots.value.details)
        r.receiveSnapshot(PersonalSnapshot(listOf(newer), emptyList())) // Older art must not win a race with account sync.
        r.receiveChange(PersonalChange(playlist = newer))
        assertEquals(changed, r.snapshots.value.playlists.single())
        val file = PersonalCacheFile(root.root, identity)
        file.write(r.snapshots.value)
        val reopened = replica(file.read())
        reopened.offlineMembership(listOf(summary to ReplicaPlaylist(1, listOf(one, two))))
        val offline = reopened.view.value
        assertEquals(4L, offline.playlists.single().artworkRevision)
        assertEquals(1L, offline.playlists.single().revision)
        assertEquals(listOf(one.id, two.id), offline.details.getValue("p").rows.map { it.id })
        assertEquals(before, reopened.snapshots.value.details)
    }

    @Test fun artworkDoesNotMaskOtherSameRevisionUpdatesOrInvalidTransferParts() {
        val changed = summary.copy(artworkRevision = 2)
        for (delta in listOf(PersonalChange(playlist = changed, rowsInvalid = true),
            PersonalChange(playlist = changed, entries = EntryChange(removed = one.id)),
            PersonalChange(playlist = changed.copy(availableCount = 1)))) {
            val r = replica()
            r.receiveSnapshot(PersonalSnapshot(listOf(summary), emptyList()))
            val version = r.version("p")
            r.replaceDetail(version, summary, listOf(one, two))
            assertEquals("p", r.receiveChange(delta))
            assertTrue(r.detailStale("p"))
            assertFalse(r.replaceDetail(version, summary, listOf(one, two)))
        }
        val first = PlaylistPart(changed, token = "a".repeat(64), offset = 0, rows = listOf(one), more = true)
        val transfer = PlaylistTransfer("p", 1)
        assertNull(transfer.accept(first))
        val last = first.copy(summary = summary, offset = 1, rows = listOf(two), more = false)
        assertThrows(IllegalArgumentException::class.java) { transfer.accept(last.copy(summary = summary.copy(name = "Changed"))) }
        assertEquals(listOf(one, two), transfer.accept(last))
        assertEquals(2L, transfer.summary.artworkRevision)
    }

    @Test fun manualMoveKeepsOccurrenceOrderAndStoredSlotsAndFencesOlderReads() {
        val r = replica()
        r.receiveSnapshot(PersonalSnapshot(listOf(summary), emptyList()))
        val version = r.version("p")
        r.replaceDetail(version, summary, listOf(one, two))
        r.receiveChange(PersonalChange(playlist = summary.copy(revision = 2), entries = EntryChange(moved = two.id)))
        r.replaceDetail(version, summary, listOf(one, two))
        assertEquals(listOf(two.copy(position = 4), one.copy(position = 8)), r.snapshots.value.details.getValue("p").rows)
        val edited = summary.copy(revision = 3, trackCount = 1, availableCount = 1)
        assertEquals("p", r.receiveChange(PersonalChange(playlist = edited, entries = EntryChange(removed = two.id))))
        assertTrue(r.detailStale("p"))
        val retained = r.snapshots.value.details.getValue("p")
        assertEquals(at.toEpochMilli(), retained.refreshedAt)
        assertFalse(retained.hasContinuity)
        assertEquals(listOf(two.copy(position = 4), one.copy(position = 8)), retained.rows)
        r.replaceDetail(r.version("p"), edited, listOf(one.copy(position = 1)))
        assertFalse(r.detailStale("p"))
        assertEquals(listOf(one.copy(position = 1)), r.snapshots.value.details.getValue("p").rows)
    }

    @Test fun nonReadyRulesRepliesPreserveAcceptedRowsAndRecoverAfterDiskReopen() {
        val ready = summary.copy(kind = PersonalPlaylistKind.DERIVED, evaluationState = PersonalEvaluationState.READY)
        for (evaluation in listOf(PersonalEvaluationState.STALE, PersonalEvaluationState.ERROR, PersonalEvaluationState.PENDING)) {
            val r = replica()
            r.availability(true, setOf(track.id))
            r.receiveSnapshot(PersonalSnapshot(listOf(ready), emptyList()))
            r.replaceDetail(r.version("p"), ready, listOf(one, two))
            assertTrue(r.canPlaySharedPlaylist("p"))
            assertFalse(r.detailStale("p"))
            val nonReady = ready.copy(revision = 2, evaluationState = evaluation,
                countState = if (evaluation == PersonalEvaluationState.PENDING) PersonalCountState.PENDING else PersonalCountState.STALE,
                trackCount = 1L.takeUnless { evaluation == PersonalEvaluationState.PENDING },
                availableCount = 1L.takeUnless { evaluation == PersonalEvaluationState.PENDING })
            val wireRows = if (nonReady.trackCount == null) emptyList() else listOf(two.copy(id = "not-last-good"))
            // A scoped reply may reveal materialization status before another account list arrives.
            r.replaceDetail(r.version("p"), nonReady, wireRows)
            assertEquals(nonReady, r.snapshots.value.playlists.single())
            val lastGood = ReplicaPlaylist(ready.revision, listOf(one, two), at.toEpochMilli(), invalidated = true)
            assertEquals(lastGood, r.snapshots.value.details.getValue("p"))
            assertTrue(r.detailStale("p"))
            assertFalse(r.canPlaySharedPlaylist("p"))
            val file = PersonalCacheFile(root.root, identity)
            file.write(r.snapshots.value)
            val recoveryTime = at.plusSeconds(1) // The old timestamp is still within the freshness window.
            val reopened = replica(file.read(), now = recoveryTime)
            reopened.availability(false, setOf(track.id))
            assertEquals(lastGood, reopened.view.value.details.getValue("p"))
            assertTrue(reopened.detailStale("p"))
            assertFalse(reopened.canPlaySharedPlaylist("p"))
            val recovered = ready.copy(revision = 3, trackCount = 1, availableCount = 1)
            reopened.availability(true, emptySet())
            reopened.receiveSnapshot(PersonalSnapshot(listOf(recovered), emptyList()))
            assertFalse(reopened.canPlaySharedPlaylist("p")) // A ready list summary cannot authorize old rows.
            assertEquals(lastGood, reopened.snapshots.value.details.getValue("p"))
            reopened.replaceDetail(reopened.version("p"), recovered, listOf(two))
            val replacement = reopened.snapshots.value.details.getValue("p")
            assertEquals(listOf(two), replacement.rows)
            assertEquals(recoveryTime.toEpochMilli(), replacement.refreshedAt)
            assertTrue(replacement.hasContinuity)
            assertTrue(reopened.canPlaySharedPlaylist("p"))
        }
    }

    @Test fun statusOnlyPendingIsNotEmptyAndOnlyCompleteStoredRowsCanSeedACache() {
        val pending = summary.copy(kind = PersonalPlaylistKind.DERIVED, evaluationState = PersonalEvaluationState.PENDING,
            countState = PersonalCountState.PENDING, trackCount = null, availableCount = null)
        val definition = JsonObject(emptyMap())
        val part = PlaylistPart(pending, definition, "a".repeat(64), 0, emptyList(), false)
        val r = replica()
        r.availability(true, emptySet())
        r.receiveSnapshot(PersonalSnapshot(listOf(pending), emptyList()))
        val version = r.version("p")
        assertThrows(IllegalArgumentException::class.java) { PlaylistTransfer("p", version).accept(part.copy(rows = listOf(one))) }
        r.replaceDetail(version, pending, requireNotNull(PlaylistTransfer("p", version).accept(part)))
        assertFalse("p" in r.snapshots.value.details)
        val stale = pending.copy(evaluationState = PersonalEvaluationState.ERROR, countState = PersonalCountState.STALE,
            trackCount = 2, availableCount = 2)
        val stored = part.copy(summary = stale, rows = listOf(one, two))
        assertThrows(IllegalArgumentException::class.java) { PlaylistTransfer("p", version).accept(stored.copy(rows = listOf(one))) }
        assertThrows(IllegalArgumentException::class.java) { PlaylistTransfer("p", version).accept(stored.copy(rows = listOf(one, one))) }
        assertThrows(IllegalArgumentException::class.java) { PlaylistTransfer("p", version).accept(stored.copy(rows = listOf(two, one))) }
        val inconsistent = stored.copy(summary = stale.copy(countState = PersonalCountState.EXACT))
        assertThrows(IllegalArgumentException::class.java) { PlaylistTransfer("p", version).accept(inconsistent) }
        r.replaceDetail(version, stale, requireNotNull(PlaylistTransfer("p", version).accept(stored)))
        assertEquals(ReplicaPlaylist(stale.revision, listOf(one, two)), r.snapshots.value.details.getValue("p"))
        assertTrue(r.detailStale("p"))
        assertFalse(r.canPlaySharedPlaylist("p"))
        assertFalse(r.view.value.playlists.single().capabilities.play)
        assertTrue(r.view.value.details.getValue("p").rows.none { it.track.hasAudio })
    }

    @Test fun invalidRulesAreAnOwnedStatusNotAnEmptyOrPlayableSnapshot() {
        val ready = summary.copy(kind = PersonalPlaylistKind.DERIVED, evaluationState = PersonalEvaluationState.READY,
            trackCount = 1, availableCount = 1)
        val r = replica()
        r.availability(true, emptySet())
        r.receiveSnapshot(PersonalSnapshot(listOf(ready), emptyList()))
        val version = r.version("p")
        r.replaceDetail(version, ready, listOf(one))
        assertTrue(r.canPlaySharedPlaylist("p"))
        val invalid = ready.copy(evaluationState = PersonalEvaluationState.ERROR, evaluationErrorCode = "INVALID_RECIPE",
            countState = PersonalCountState.PENDING, trackCount = null, availableCount = null,
            capabilities = ready.capabilities.copy(editDefinition = false, play = false, copyToManual = false))
        val part = PlaylistPart(invalid, null, "b".repeat(64), 0, emptyList(), false)
        assertThrows(IllegalArgumentException::class.java) {
            PlaylistTransfer("p", version).accept(part.copy(definition = JsonObject(emptyMap())))
        }
        r.replaceDetail(version, invalid, requireNotNull(PlaylistTransfer("p", version).accept(part)))
        assertTrue(r.view.value.playlists.single().invalidRecipe)
        assertTrue(r.confirmsPlaylist("p"))
        assertFalse(r.canPlaySharedPlaylist("p"))
        assertFalse("p" in r.view.value.details)
    }

    @Test fun transferChecksContinuationAndAllowsGoTokenResetWithoutCollapsingTrackDuplicates() {
        val derived = summary.copy(kind = PersonalPlaylistKind.DERIVED, evaluationState = PersonalEvaluationState.READY)
        val definition = JsonObject(emptyMap())
        val token = "a".repeat(64)
        val initial = PlaylistPart(derived, definition, token, 0, listOf(one), true)
        val bad = PlaylistTransfer("p", 1)
        assertNull(bad.accept(initial))
        assertThrows(IllegalArgumentException::class.java) { bad.accept(initial.copy(offset = 1, rows = listOf(one), more = false)) }
        val short = PlaylistTransfer("p", 1)
        assertThrows(IllegalArgumentException::class.java) { short.accept(initial.copy(more = false)) }
        val good = PlaylistTransfer("p", 1)
        assertNull(good.accept(initial))
        assertEquals(1, good.command().offset)
        assertEquals(token, good.command().known)
        val replacement = initial.copy(token = "b".repeat(64), rows = listOf(two.copy(position = 3)))
        assertNull(good.accept(replacement))
        assertEquals(listOf(two.copy(position = 3), one), good.accept(replacement.copy(offset = 1, rows = listOf(one), more = false)))
    }
}
