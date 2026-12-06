package dev.spofify.mobile.feature.settings

import android.text.format.Formatter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.spofify.mobile.core.cache.CacheOptions
import dev.spofify.mobile.designsystem.SpofifySurfaces
import dev.spofify.mobile.designsystem.SpofifySwitchIndicator
import dev.spofify.mobile.playback.AutomaticMusicCache
import dev.spofify.mobile.playback.CacheClearState
import dev.spofify.mobile.playback.MusicStorageStatus

@Composable
private fun storageSize(bytes: Long) = Formatter.formatShortFileSize(LocalContext.current, bytes)

@Composable
internal fun musicStorageSummary(status: MusicStorageStatus): String = when (status) {
    is MusicStorageStatus.Estimating -> status.total?.let { "${storageSize(it)} total" } ?: "Calculating…"
    is MusicStorageStatus.Unavailable -> status.lastTotal?.let { "${storageSize(it)} total · Storage unavailable" }
        ?: "Storage unavailable"
    is MusicStorageStatus.Ready -> "${storageSize(status.usage.totalBytes)} total"
}

@Composable
internal fun MusicCacheScreen(cache: AutomaticMusicCache) {
    val options by cache.options.collectAsStateWithLifecycle()
    val status by cache.usage.collectAsStateWithLifecycle()
    val clear by cache.clearState.collectAsStateWithLifecycle()
    MusicCacheScreen(options, status, clear, cache::clearAutomaticCache, cache::configure)
}

@Composable
internal fun MusicCacheScreen(
    options: CacheOptions,
    status: MusicStorageStatus,
    clear: CacheClearState,
    onClear: () -> Unit,
    onConfigure: (CacheOptions) -> Unit,
) {
    val storage = (status as? MusicStorageStatus.Ready)?.usage
    SettingsPage("Music storage") {
        StorageCaption(musicStorageSummary(status))

        SettingsGroup("Offline playlists")
        if (storage != null) {
            Text("${storageSize(storage.offlineBytes)} · ${storage.offlinePlaylistCount} " +
                if (storage.offlinePlaylistCount == 1) "playlist" else "playlists")
        }

        SettingsGroup("Automatic cache")
        if (storage != null) {
            Text("${storageSize(storage.cacheBytes)} · ${storage.cachedSongCount} " +
                if (storage.cachedSongCount == 1) "song" else "songs")
        }
        TextButton(onClear, enabled = storage != null && clear != CacheClearState.CLEARING,
            contentPadding = PaddingValues(0.dp)) {
            Text(if (clear == CacheClearState.CLEARING) "Clearing…" else "Clear cache")
        }
        if (clear == CacheClearState.FAILED) {
            Text("Couldn’t clear cache", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        CacheSelector("Keep cached songs", options.cap, CacheOptions.caps) { onConfigure(options.copy(cap = it)) }
        Row(Modifier.fillMaxWidth().heightIn(min = 62.dp)
            .toggleable(options.metered, role = Role.Switch) { onConfigure(options.copy(metered = it)) },
            verticalAlignment = Alignment.CenterVertically) {
            Text("Cache on metered networks", Modifier.weight(1f))
            SpofifySwitchIndicator(options.metered, enabled = true)
        }
    }
}

@Composable
private fun StorageCaption(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 6.dp))
}

@Composable
private fun CacheSelector(label: String, value: Int, choices: List<Int>, select: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        SettingsLink(label, value.toString()) { expanded = true }
        val colors = MaterialTheme.colorScheme
        DropdownMenu(expanded, { expanded = false },
            shape = SpofifySurfaces.panel, containerColor = colors.surface, tonalElevation = 0.dp,
            border = BorderStroke(1.dp, colors.outlineVariant)) {
            choices.forEach { DropdownMenuItem(text = { Text(it.toString()) }, onClick = { expanded = false; select(it) }) }
        }
    }
}
