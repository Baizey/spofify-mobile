package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.AuthFailure
import dev.spofify.mobile.core.auth.OnlineGrant
import java.net.ProtocolException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PersonalReadRecoveryTest {
    private val grant = OnlineGrant(AccountIdentity("https://example.test", "id", "listener", 1), 1)

    @Test fun finalAttemptStillEnforcesRetryAfterOnTheNextRead() = runTest {
        val recovery = PersonalReadRecovery { testScheduler.currentTime }
        val times = mutableListOf<Long>()
        val failure = runCatching {
            recovery.read(grant) {
                times += currentTime
                throw RulePlaylistFailure("UNAVAILABLE", 503, if (times.size == 4) 20_000L else null)
            }
        }.exceptionOrNull()
        assertTrue(failure is RulePlaylistFailure)
        assertEquals(listOf(0L, 2_000L, 6_000L, 14_000L), times)
        val next = recovery.read(grant) { currentTime }
        assertEquals(34_000L, next)
    }

    @Test fun longCooldownIsNotAnEndlessLoadingStateAndDoesNotBlockANewGrant() = runTest {
        val recovery = PersonalReadRecovery { testScheduler.currentTime }
        var calls = 0
        repeat(2) {
            assertTrue(runCatching {
                recovery.read(grant) { calls++; throw RecentHistoryUnavailable(120_000L) }
            }.isFailure)
        }
        assertEquals(1, calls)
        assertEquals(0L, currentTime)
        assertEquals("new", recovery.read(OnlineGrant(grant.identity, 2)) { "new" })
        assertEquals(0L, currentTime)
    }

    @Test fun permanentFailuresAndCancellationAreNotRetried() = runTest {
        for (error in listOf(
            RulePlaylistFailure("REVISION_CONFLICT", 409), HistoryCalendarHttpFailure(403, null),
            AuthFailure(AuthFailure.Kind.INVALID_RESPONSE), ProtocolException(), java.nio.charset.CharacterCodingException(), CancellationException(),
        )) {
            var attempts = 0
            val recovery = PersonalReadRecovery { testScheduler.currentTime }
            val result = runCatching { recovery.read(grant) { attempts++; throw error } }
            assertSame(error, result.exceptionOrNull())
            assertEquals(1, attempts)
        }
        assertEquals(0L, currentTime)
    }
}
