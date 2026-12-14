package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.personal.PersonalReadRecovery
import dev.spofify.mobile.core.personal.isTransientPersonalRead
import kotlinx.coroutines.CancellationException

internal data class HistoryRead<T>(val value: T?, val temporaryFailure: Boolean = false)

/** Permanent failures and invalid responses never replace the last complete history result. */
internal suspend fun <T> PersonalReadRecovery.readHistory(grant: OnlineGrant, fetch: suspend () -> T): HistoryRead<T> =
    try {
        HistoryRead(read(grant, fetch))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        HistoryRead(null, failure.isTransientPersonalRead())
    }
