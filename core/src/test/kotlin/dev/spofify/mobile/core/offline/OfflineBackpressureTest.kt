package dev.spofify.mobile.core.offline

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OfflineBackpressureTest {
    @Test fun retriesAtTheGreaterOfBackoffAndServerDelayAndStopsAfterThreeAttempts() = runTest {
        val times = mutableListOf<Long>()
        val busy = OfflineException(OfflineFailure.BUSY, 429, 1_000)
        val failure = runCatching {
            retryOfflineBackpressure {
                times += currentTime
                if (times.size == 1) throw OfflineException(OfflineFailure.BUSY, 429, 7_000)
                throw busy
            }
        }.exceptionOrNull()
        assertSame(busy, failure)
        assertEquals(listOf(0L, 7_000L, 11_000L), times)
    }

    @Test fun longCooldownsAndPermanentErrorsAreNotRetried() = runTest {
        for ((status, cooldown) in listOf(429 to 301_000L, 503 to Long.MAX_VALUE, 409 to 1_000L, 500 to 1_000L)) {
            val rejected = OfflineException(OfflineFailure.UNAVAILABLE, status, cooldown)
            var attempts = 0
            assertSame(rejected, runCatching { retryOfflineBackpressure { attempts++; throw rejected } }.exceptionOrNull())
            assertEquals(1, attempts)
            assertEquals(0L, currentTime)
        }
    }
}
