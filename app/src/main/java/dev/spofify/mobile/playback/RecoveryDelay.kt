package dev.spofify.mobile.playback

/** Repeated, read-only recovery while the account is online. Reset to zero on success. */
internal fun nextRecoveryDelayMs(previous: Long): Long =
    if (previous == 0L) 2_000L else minOf(previous * 2, 60_000L)
