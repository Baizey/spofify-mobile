package dev.spofify.mobile.feature.personal

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.playback.PlaylistOfflineStatus

/** The gallery and detail header use the same verified progress and accessibility labels. */
@Composable
internal fun PlaylistOfflineIndicator(status: PlaylistOfflineStatus?, modifier: Modifier = Modifier, compact: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val icon = Modifier.size(if (compact) 16.dp else 20.dp)
    Box(modifier, contentAlignment = Alignment.Center) {
        when (status) {
            null -> Unit
            PlaylistOfflineStatus.Saved -> SpofifyIcon(if (compact) SpofifyGlyph.Saved else SpofifyGlyph.Downloaded,
                "Saved for offline", icon, colors.primary)
            PlaylistOfflineStatus.Pending -> SpofifyIcon(SpofifyGlyph.DownloadPending, "Offline download pending", icon, colors.onSurfaceVariant)
            PlaylistOfflineStatus.Failed -> SpofifyIcon(SpofifyGlyph.DownloadFailed, "Couldn’t save for offline", icon, colors.error)
            is PlaylistOfflineStatus.Downloading -> {
                val (verified, total) = status.progress
                val label = if (compact) "${if (total == 0) 100 else verified * 100 / total}%" else "$verified/$total"
                Text(label, Modifier.padding(horizontal = 2.dp).clearAndSetSemantics {
                    contentDescription = "Saving for offline: $verified of $total songs verified"
                }, style = MaterialTheme.typography.labelSmall, color = colors.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
