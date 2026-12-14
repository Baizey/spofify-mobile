package dev.spofify.mobile.designsystem

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** Row actions report failures here without moving the list or holding an error in the row. */
internal val LocalActionNotice = staticCompositionLocalOf<(String?) -> Unit> { {} }

private suspend fun SnackbarHostState.showLatest(text: String) {
    currentSnackbarData?.dismiss()
    showSnackbar(text, withDismissAction = true, duration = SnackbarDuration.Short)
}

/** One host per account. Dismissal only affects presentation, never the recovery job. */
@Composable
internal fun BoxScope.MusicNotices(
    syncInterrupted: Boolean,
    playbackError: String?,
    action: String?,
    clearAction: () -> Unit,
    bottomAnchoredList: Boolean,
) {
    val host = remember { SnackbarHostState() }
    var announced by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(syncInterrupted) {
        if (!syncInterrupted) {
            // Brief recoveries during the same outage shouldn't produce a stream of notices.
            if (announced) {
                delay(30_000)
                announced = false
            }
        } else if (!announced) {
            // Give the first background repair a chance to finish silently.
            delay(3_000)
            announced = true
            host.showLatest("Can’t sync playlists and history. Trying again…")
        }
    }
    LaunchedEffect(playbackError) { if (playbackError != null) host.showLatest(playbackError) }
    val clear by rememberUpdatedState(clearAction)
    LaunchedEffect(action) {
        if (action != null) {
            host.showLatest(action)
            clear()
        }
    }
    // Keep the search field and the nearest rows of a reversed list accessible.
    val position = if (bottomAnchoredList) Modifier.align(Alignment.TopCenter).padding(top = 64.dp)
        else Modifier.align(Alignment.BottomCenter)
    SnackbarHost(host, position.padding(horizontal = 12.dp, vertical = 8.dp)) { data ->
        val colors = MaterialTheme.colorScheme
        Snackbar(
            containerColor = colors.surfaceVariant,
            contentColor = colors.onSurface,
            dismissAction = {
                IconButton(onClick = data::dismiss) {
                    SpofifyIcon(SpofifyGlyph.Close, "Dismiss", tint = colors.onSurfaceVariant)
                }
            },
        ) { Text(data.visuals.message) }
    }
}
