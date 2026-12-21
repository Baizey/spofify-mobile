package dev.spofify.mobile.feature.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.cache.CacheOptions
import dev.spofify.mobile.core.cache.MusicStorageUsage
import dev.spofify.mobile.playback.CacheClearState
import dev.spofify.mobile.playback.MusicStorageStatus
import dev.spofify.mobile.playback.SeekbarStyle

@Composable
internal fun SettingsFixture(
    width: Dp = 520.dp,
    identity: AccountIdentity = AccountIdentity("https://music.example", "fixture", "Listener", 1),
    storage: MusicStorageStatus = MusicStorageStatus.Ready(MusicStorageUsage(6, 1_540_000_000, cachedSongCount = 48,
        cacheBytes = 300_000_000)),
    clear: CacheClearState = CacheClearState.IDLE,
    onClear: () -> Unit = {},
    tokens: @Composable () -> Unit = { Text("Token list") },
    reselect: Int = 0,
) {
    var style by remember { mutableStateOf(SeekbarStyle.default) }
    var options by remember { mutableStateOf(CacheOptions(100)) }
    var crossfade by remember { mutableStateOf(true) }
    var offline by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.widthIn(max = width).fillMaxSize()) {
            SettingsScreen(SettingsValues(identity, storage, options, clear, style, crossfade, offline, "2 active"),
                onStyle = { style = it }, onCrossfade = { crossfade = it }, onConfigure = { options = it }, onClear,
                mode = { height -> SettingsSwitch(Setting.OFFLINE, offline, height) { offline = it } },
                account = { Text("Account details") }, tokens = tokens, updates = {}, reselect = reselect)
        }
    }
}
