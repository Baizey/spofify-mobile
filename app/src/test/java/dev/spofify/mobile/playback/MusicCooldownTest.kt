package dev.spofify.mobile.playback

import dev.spofify.mobile.core.cache.MusicOwner
import dev.spofify.mobile.core.cache.SongKey
import dev.spofify.mobile.core.offline.OfflineException
import dev.spofify.mobile.core.offline.OfflineFailure
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MusicCooldownTest {
    @get:Rule val root = TemporaryFolder()

    @Test fun serverDeadlineElapsesWhileTheWorkerSleeps() = runTest {
        var elapsed = 100L
        val store = openMusicBlobStore(root.root) { elapsed }
        val key = SongKey(MusicOwner("https://one.example", "account"), "track")
        var attempts = 0
        suspend fun fill() = runCatching {
            store.fill(key, "track", 3, listOf(key.id), { true }, prepare = {
                attempts++; throw OfflineException(OfflineFailure.BUSY, 429, 120_000L)
            }) { _, _ -> error("Busy media cannot be opened") }
        }.exceptionOrNull() as OfflineException

        assertEquals(120_000L, fill().retryAfterMs)
        elapsed += 119_999L
        assertEquals(1L, fill().retryAfterMs)
        assertEquals(1, attempts)
        elapsed += 8 * 3_600_000L // Only elapsedRealtime advanced, not coroutine time.
        assertEquals(120_000L, fill().retryAfterMs)
        assertEquals(2, attempts)
    }
}
