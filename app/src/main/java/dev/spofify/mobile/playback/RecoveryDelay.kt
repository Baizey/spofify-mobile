package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.personal.PersonalReadRecovery
import kotlinx.coroutines.CancellationException

/** Permanent failures and invalid responses never replace the last complete history result. */
internal suspend fun <T> PersonalReadRecovery.readHistory(grant: OnlineGrant, fetch: suspend () -> T): T? =
    try {
        read(grant, fetch)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
