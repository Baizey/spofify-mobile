package dev.spofify.mobile.playback

import dev.spofify.mobile.core.cache.MusicStorageUsage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MusicStorageStatusTest {
    @Test fun startupUsesRecordedBytesBeforeRecoveryAndOnlyReportsActualFailure() = runTest {
        val recorded = MutableStateFlow<Long?>(null)
        val initialized = CompletableDeferred<Flow<MusicStorageUsage>?>()
        val status = observeMusicStorage(backgroundScope, null, recorded, { initialized.await() }) {}
        runCurrent()
        assertEquals(MusicStorageStatus.Estimating(null), status.value)

        recorded.value = 42
        runCurrent()
        assertEquals(MusicStorageStatus.Estimating(42), status.value)
        initialized.complete(null)
        runCurrent()
        assertEquals(MusicStorageStatus.Unavailable(42), status.value)
    }

    @Test fun measuredBytesAreRememberedWithoutAScreenAndAvailableBeforeRecoveryOnRestart() = runTest {
        val actual = MutableStateFlow(MusicStorageUsage(offlineBytes = 4096))
        var remembered: Long? = null
        val status = observeMusicStorage(backgroundScope, null, flowOf(null), { actual }) { remembered = it }
        runCurrent()
        assertEquals(MusicStorageStatus.Ready(actual.value), status.value)
        assertEquals(4096L, remembered)

        actual.value = MusicStorageUsage()
        runCurrent()
        assertEquals(0L, remembered)
        val initialized = CompletableDeferred<Flow<MusicStorageUsage>?>()
        val reopened = observeMusicStorage(backgroundScope, remembered, flowOf(null), { initialized.await() }) {}
        assertEquals(MusicStorageStatus.Estimating(0), reopened.value)
        runCurrent()
        assertEquals(MusicStorageStatus.Estimating(0), reopened.value)

        initialized.complete(null)
        runCurrent()
        assertEquals(MusicStorageStatus.Unavailable(0), reopened.value)
    }

    @Test fun firstLoadFailureCanReportUnavailableWithoutAnyNumber() = runTest {
        val status = observeMusicStorage(backgroundScope, null, flowOf(null), { null }) {}
        assertEquals(MusicStorageStatus.Estimating(null), status.value)
        runCurrent()
        assertEquals(MusicStorageStatus.Unavailable(null), status.value)
    }
}
