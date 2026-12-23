package dev.spofify.mobile.core.playback

import dev.spofify.mobile.core.offline.OfflinePlayReceipt
import org.junit.Assert.*
import org.junit.Test

class PlaybackHistoryTest {
    @Test fun detachedQualificationUsesSharedIdEvenAcrossRejoinButFullyOnlinePlaybackStaysServerOwned() {
        var time = 0L
        val clock = object : PlaybackClock {
            override fun monotonicMs() = time
            override fun wallTimeMs() = 1_700_000_000_000L + time
        }
        val local = mutableListOf<QualifiedPlay>()
        val history = PlaybackHistory(clock, local::add)
        val row = PlaybackTrack("song", "Song", emptyList(), "", "", 120.0, 1, 1, "")
        fun sample(event: String, seconds: Long, online: Boolean) {
            time += 10_000
            val facts = AudioFacts(AudioBinding("start", 1, event, row.id), seconds.toDouble(), isPlaying = true)
            history.sample(row, event, "room".takeIf { online }, facts, offline = !online)
        }
        for (i in 0L..4L) sample("online", i * 10, true)
        assertTrue(local.isEmpty())
        for (i in 0L..4L) sample("visit", i * 10, i !in 1L..2L)
        val id = "v3:01e73a6cba91fffc2533830ff48b58df3c1a21b80dfc405ca89df6058a5afc30"
        assertEquals(OfflinePlayReceipt(id, "song", clock.wallTimeMs(), 40_000, 40_000, "online"), local.single().receipt)
        assertNull(local.single().entry.origin)
    }

    @Test fun usesObservedProgressNotPositionAndCreditsEachVisitOnce() {
        var time = 0L
        val clock = object : PlaybackClock {
            override fun monotonicMs() = time
            override fun wallTimeMs() = 1_700_000_000_000L + time
        }
        val local = mutableListOf<QualifiedPlay>()
        val history = PlaybackHistory(clock, local::add)
        val row = PlaybackTrack("song", "Song", emptyList(), "", "", 120.0, 1, 1, "")
        var binding = AudioBinding("start", 1, "a", row.id)
        fun sample(ms: Long, position: Double, event: String = "a", playing: Boolean = true) {
            time += ms
            history.sample(row, event, null, AudioFacts(binding, position, isPlaying = playing), offline = true)
        }
        sample(0, 0.0)
        sample(10, 60.0) // seek alone earns nothing
        sample(20_000, 80.0)
        sample(5_000, 80.0, playing = false)
        binding = binding.copy(instructionId = "resume")
        sample(0, 80.0)
        sample(10_000, 90.0)
        assertTrue(local.isEmpty())
        sample(1, 90.001)
        sample(5_000, 95.001)
        assertEquals(OfflinePlayReceipt("mobile:a", "song", 1_700_000_035_011L, 30_001, 30_001), local.single().receipt)
        sample(0, 0.0, "b")
        sample(31_000, 31.0, "b")
        assertEquals(listOf("mobile:a", "mobile:b"), local.map { it.entry.id })
        assertTrue(local.all { it.track.id == row.id && it.entry.origin == "offline" })
    }
}
