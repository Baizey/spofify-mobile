package dev.spofify.mobile.feature.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.playback.PlaybackOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ManualModeSetting(identity: AccountIdentity, owner: PlaybackOwner, offline: Boolean, height: Dp) {
    val scope = rememberCoroutineScope()
    var writing by remember(identity) { mutableStateOf(false) }
    var failed by remember(identity) { mutableStateOf(false) }
    fun setOffline(next: Boolean) {
        if (!writing) {
            writing = true; failed = false
            scope.launch {
                try { owner.switch(identity, next) }
                catch (e: CancellationException) { throw e } catch (_: Exception) { failed = true }
                finally { writing = false }
            }
        }
    }
    SettingsSwitch(Setting.OFFLINE, offline, height, enabled = !writing, onChange = ::setOffline)
    if (failed) Text("Couldn’t save offline mode.", style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}
