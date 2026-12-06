package dev.spofify.mobile.playback

import dev.spofify.mobile.core.cache.MusicStorageUsage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn

internal sealed interface MusicStorageStatus {
    data object Loading : MusicStorageStatus
    data object Unavailable : MusicStorageStatus
    data class Ready(val usage: MusicStorageUsage) : MusicStorageStatus
}

/** Retain the last reading for this account's lifetime, even between Settings visits. */
internal fun observeMusicStorage(
    scope: CoroutineScope,
    openUsage: suspend () -> Flow<MusicStorageUsage>?,
): StateFlow<MusicStorageStatus> = flow<MusicStorageStatus> {
    val usage = openUsage()
    if (usage == null) emit(MusicStorageStatus.Unavailable)
    else usage.collect { emit(MusicStorageStatus.Ready(it)) }
}.stateIn(scope, SharingStarted.WhileSubscribed(), MusicStorageStatus.Loading)
