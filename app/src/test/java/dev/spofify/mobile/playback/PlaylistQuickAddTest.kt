package dev.spofify.mobile.playback

import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.personal.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistQuickAddTest {
    private val source = Source()
    private val song = MusicItem(MusicKind.TRACK, "song", "Glasshouse", emptyList(), "", "", "", 123000, 1, true, 1, 1)
    private val entry = PersonalManualEntry("first", 0, PersonalTrack("track", "existing", "Song", true, PersonalCoverage(1, 1, 1)))
    private val list = PersonalPlaylistSummary("list", "Night drive", "", PersonalPlaylistKind.MANUAL,
        PersonalCountState.EXACT, 1, 1, PersonalPlaylistCapabilities(true, true, false, true, false, true, true), 1, "", "")
    private val other = list.copy(id = "other", trackCount = 0, availableCount = 0)

    @Test fun onlyConfirmedMembershipGetsACheckAndRepeatedTapsSendOnce() = runTest {
        val quick = PlaylistQuickAdd(source, backgroundScope)
        source.replica.receiveSnapshot(PersonalSnapshot(listOf(list), emptyList()))
        quick.pin(list.id)
        val pin = requireNotNull(quick.state.value.pin)
        quick.add(pin, song)
        assertTrue(source.commands.isEmpty())
        assertEquals(AddStatus.CHECKING, quick.state.value.status(song.id))
        source.replica.replaceDetail(source.replica.version(list.id), list, listOf(entry))
        runCurrent()
        assertEquals(AddStatus.PRESENT, quick.state.value.status(entry.track.id))
        quick.add(pin, song.copy(id = entry.track.id))
        quick.add(pin, song.copy(hasAudio = false))
        quick.add(pin, song.copy(kind = MusicKind.ALBUM))
        repeat(3) { quick.add(pin, song) }
        assertEquals(PersonalIntent("addEntry", playlistId = list.id, trackId = song.id), source.commands.single())
        assertEquals(AddStatus.PENDING, quick.state.value.status(song.id))
        source.replica.receiveChange(PersonalChange(playlist = list.copy(trackCount = 2, availableCount = 2, revision = 2),
            entries = EntryChange(added = PersonalManualEntry("second", 1, entry.track.copy(id = song.id)))))
        runCurrent()
        assertEquals(AddStatus.PRESENT, quick.state.value.status(song.id))
        advanceTimeBy(31_000)
        assertEquals(AddStatus.PRESENT, quick.state.value.status(song.id))
    }

    @Test fun oneOffAddsShareDuplicateProtectionAndLeaveThePinAlone() = runTest {
        source.replica.receiveSnapshot(PersonalSnapshot(listOf(list, other), emptyList()))
        val quick = PlaylistQuickAdd(source, backgroundScope)
        quick.pin(other.id)
        val pin = requireNotNull(quick.state.value.pin)
        val once = async { quick.addOnce(list.id, entry.track.id) }
        runCurrent()
        assertEquals(list.id, source.watching)
        source.replica.replaceDetail(source.replica.version(list.id), list, listOf(entry))
        assertEquals(AddStatus.PRESENT, once.await())
        assertNull(source.watching)
        assertSame(pin, quick.state.value.pin)
        quick.add(pin, song)
        quick.addOnce(other.id, song.id)
        assertEquals(1, source.commands.size)
        advanceTimeBy(31_000)
        assertEquals(AddStatus.UNCONFIRMED, quick.state.value.status(song.id))
        quick.clear()
        quick.pin(other.id)
        quick.add(requireNotNull(quick.state.value.pin), song)
        assertEquals(1, source.commands.size)
    }

    @Test fun dismissingAOneOffPickerCancelsTheMembershipWatchAndCannotSendLater() = runTest {
        source.replica.receiveSnapshot(PersonalSnapshot(listOf(list), emptyList()))
        val quick = PlaylistQuickAdd(source, backgroundScope)
        val checking = async { quick.addOnce(list.id, song.id) }
        runCurrent()
        assertEquals(list.id, source.watching)
        checking.cancel()
        source.replica.replaceDetail(source.replica.version(list.id), list, listOf(entry))
        runCurrent()
        assertTrue(checking.isCancelled)
        assertNull(source.watching)
        assertTrue(source.commands.isEmpty())
    }

    @Test fun anAcknowledgedSongCanBeAddedAgainAfterRemoval() = runTest {
        source.replica.receiveSnapshot(PersonalSnapshot(listOf(other), emptyList()))
        val quick = PlaylistQuickAdd(source, backgroundScope)
        assertEquals(AddStatus.PENDING, quick.addOnce(other.id, song.id))
        val receipt = async { quick.receipt(other.id, song.id) }
        runCurrent()
        val updated = other.copy(revision = 2, trackCount = 1, availableCount = 1)
        source.replica.receiveChange(PersonalChange(playlist = updated))
        source.replica.replaceDetail(source.replica.version(other.id), updated, listOf(entry.copy(track = entry.track.copy(id = song.id))))
        runCurrent()
        assertTrue(receipt.isCompleted)
        assertEquals(AddStatus.PRESENT, receipt.await())
        assertNull(source.watching)
        source.replica.receiveChange(PersonalChange(playlist = other.copy(revision = 3)))
        runCurrent()
        quick.pin(other.id)
        assertEquals(AddStatus.READY, quick.state.value.status(song.id))
        quick.add(requireNotNull(quick.state.value.pin), song)
        assertEquals(2, source.commands.size)
    }

    @Test fun lostConnectionAndAChangedSelectionInvalidateOldButtons() = runTest {
        val snapshot = PersonalSnapshot(listOf(list, other), emptyList())
        source.replica.receiveSnapshot(snapshot)
        val quick = PlaylistQuickAdd(source, backgroundScope)
        quick.pin(other.id)
        val old = requireNotNull(quick.state.value.pin)
        quick.pin(list.id)
        quick.pin(other.id)
        quick.add(old, song)
        assertTrue(source.commands.isEmpty())
        val pin = requireNotNull(quick.state.value.pin)
        quick.add(pin, song)
        source.replica.disconnected()
        runCurrent()
        assertFalse(quick.state.value.online)
        source.replica.receiveSnapshot(snapshot)
        runCurrent()
        quick.add(pin, song.copy(id = "late"))
        assertEquals(AddStatus.UNCONFIRMED, quick.state.value.status(song.id))
        source.replica.receiveChange(PersonalChange(deleted = other.id))
        runCurrent()
        assertNull(quick.state.value.pin)
        assertEquals(1, source.commands.size)
    }

    @Test fun readOnlyAndRulePlaylistsNeverBecomeTargets() = runTest {
        val rules = list.copy(kind = PersonalPlaylistKind.DERIVED, evaluationState = PersonalEvaluationState.READY)
        val locked = other.copy(capabilities = other.capabilities.copy(addTracks = false))
        source.replica.receiveSnapshot(PersonalSnapshot(listOf(rules, locked), emptyList()))
        val quick = PlaylistQuickAdd(source, backgroundScope)
        for (target in listOf(rules, locked)) {
            quick.pin(target.id)
            assertNull(quick.state.value.pin)
            assertEquals(AddStatus.NOT_SENT, quick.addOnce(target.id, song.id))
        }
        assertTrue(source.commands.isEmpty())
    }

    private class Source : LivePersonal {
        override val replica = AccountPersonalReplica().apply { restore(PersonalCacheSnapshot()); availability(true, emptySet()) }
        override val recent = MutableStateFlow(RecentHistoryView())
        override fun watchRecent() = AutoCloseable {}
        override fun refreshAccount() = Unit
        var watching: String? = null
        override fun watch(id: String): AutoCloseable { watching = id; return AutoCloseable { watching = null } }
        val commands = mutableListOf<PersonalIntent>()
        override fun command(intent: PersonalIntent) = commands.add(intent)
    }
}
