package dev.spofify.mobile.feature.personal

import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.playback.RecentHistoryView
import kotlinx.coroutines.flow.MutableStateFlow

/** A live manual destination, distinct from the read-only rows that open the picker. */
internal class SongActionSource : LivePersonal {
    val list = PersonalPlaylistSummary("manual", "Long walks", "", PersonalPlaylistKind.MANUAL,
        PersonalCountState.EXACT, 0, 0, PersonalPlaylistCapabilities(true, true, false, true, false, true, true), 1, "", "")
    val snapshot = PersonalSnapshot(listOf(list), emptyList())
    val commands = mutableListOf<PersonalIntent>()
    override val replica = AccountPersonalReplica().apply {
        restore(PersonalCacheSnapshot())
        availability(true, emptySet())
        receiveSnapshot(snapshot)
    }
    override val recent = MutableStateFlow(RecentHistoryView())
    override fun watchRecent() = AutoCloseable {}
    override fun watch(id: String) = AutoCloseable {}
    override fun command(intent: PersonalIntent) = commands.add(intent)
    override fun refreshAccount() = Unit
}
