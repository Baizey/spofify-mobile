package dev.spofify.mobile.designsystem

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.core.personal.PersonalSyncIssue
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
    syncIssue: PersonalSyncIssue?,
    playbackError: String?,
    action: String?,
    clearAction: () -> Unit,
    bottomAnchoredList: Boolean,
    playlistLibrary: Boolean = false,
) {
    val host = remember { SnackbarHostState() }
    var announced by rememberSaveable { mutableStateOf<PersonalSyncIssue?>(null) }
    LaunchedEffect(syncIssue) {
        when (syncIssue) {
            null -> if (announced != null) {
                // Brief recoveries during the same outage shouldn't produce a stream of notices.
                delay(30_000)
                announced = null
            }
            PersonalSyncIssue.RETRYING -> if (announced == null) {
                // Give the first background repair a chance to finish silently.
                delay(3_000)
                announced = syncIssue
                host.showLatest("Retrying playlist and history sync…")
            }
            PersonalSyncIssue.UNAVAILABLE -> if (announced != syncIssue) {
                announced = syncIssue
                host.showLatest("Playlist and history sync unavailable.")
            }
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
    // Leave room for the header, including the read-only status after recovery has stopped.
    val top = when {
        playlistLibrary -> if (syncIssue == PersonalSyncIssue.UNAVAILABLE) 172.dp else 128.dp
        syncIssue == PersonalSyncIssue.UNAVAILABLE -> 120.dp
        else -> 64.dp
    }
    val position = if (bottomAnchoredList) Modifier.align(Alignment.TopCenter).padding(top = top)
        else Modifier.align(Alignment.BottomCenter)
    SnackbarHost(host, position.padding(horizontal = 20.dp, vertical = 8.dp)) { data ->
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
