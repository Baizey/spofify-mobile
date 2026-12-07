package dev.spofify.mobile.playback

import dev.spofify.mobile.core.cache.MusicStorageUsage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn

internal sealed interface MusicStorageStatus {
    data class Estimating(val total: Long?) : MusicStorageStatus
    data class Unavailable(val lastTotal: Long?) : MusicStorageStatus
    data class Ready(val usage: MusicStorageUsage) : MusicStorageStatus
}

/** A display-only total, measured from the store's existing accounting, never a playback hint. */
internal fun observeMusicStorage(
    scope: CoroutineScope,
    lastTotal: Long?,
    openUsage: suspend () -> Flow<MusicStorageUsage>?,
    rememberTotal: (Long) -> Unit,
): StateFlow<MusicStorageStatus> = flow<MusicStorageStatus> {
    val usage = openUsage()
    if (usage == null) emit(MusicStorageStatus.Unavailable(lastTotal))
    else usage.collect {
        rememberTotal(it.totalBytes)
        emit(MusicStorageStatus.Ready(it))
    }
    // Keep measuring even if Settings has never been opened this launch.
}.stateIn(scope, SharingStarted.Eagerly, MusicStorageStatus.Estimating(lastTotal))
