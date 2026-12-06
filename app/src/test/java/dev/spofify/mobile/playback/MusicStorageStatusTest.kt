package dev.spofify.mobile.playback

import dev.spofify.mobile.core.cache.MusicStorageUsage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MusicStorageStatusTest {
    @Test fun startupIsPendingUntilStorageActuallyFails() = runTest {
        val initialized = CompletableDeferred<Flow<MusicStorageUsage>?>()
        val status = observeMusicStorage(backgroundScope) { initialized.await() }
        val page = backgroundScope.launch { status.collect {} }
        runCurrent()
        assertEquals(MusicStorageStatus.Loading, status.value)

        initialized.complete(null)
        runCurrent()
        assertEquals(MusicStorageStatus.Unavailable, status.value)

        page.cancel()
        runCurrent()
        assertEquals(MusicStorageStatus.Unavailable, status.value)
    }

    @Test fun previousTotalStaysVisibleUntilTheNextReadingAfterReturning() = runTest {
        val first = MusicStorageUsage()
        val next = MusicStorageUsage(offlineBytes = 4096)
        val usage = MutableStateFlow(first)
        val status = observeMusicStorage(backgroundScope) { usage }
        val page = backgroundScope.launch { status.collect {} }
        runCurrent()
        assertEquals(MusicStorageStatus.Ready(first), status.value)

        page.cancel()
        runCurrent()
        assertEquals(0, usage.subscriptionCount.value)
        usage.value = next
        runCurrent()
        assertEquals(MusicStorageStatus.Ready(first), status.value)

        backgroundScope.launch { status.collect {} }
        runCurrent()
        assertEquals(MusicStorageStatus.Ready(next), status.value)
    }
}
