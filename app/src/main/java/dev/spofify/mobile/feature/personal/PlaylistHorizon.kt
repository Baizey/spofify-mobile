package dev.spofify.mobile.feature.personal

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import dev.spofify.mobile.core.personal.PersonalPlaylistKind
import dev.spofify.mobile.designsystem.Spacing
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.feature.library.HorizonHeader
import dev.spofify.mobile.feature.library.rememberHorizon
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.PlaylistOfflineStatus
import dev.spofify.mobile.playback.project

private data class HorizonTransport(val current: Boolean, val pause: Boolean, val shuffle: Boolean, val ready: Boolean)

@Composable
internal fun PlaylistHorizon(
    state: PlaylistDetailState, list: LazyListState, height: Dp, loader: ImageLoader,
    playback: AppPlayback?, playable: Boolean, save: PlaylistSaveControl?, status: PlaylistOfflineStatus?,
    onPlay: () -> Unit, onMore: () -> Unit,
) {
    val summary = state.summary
    val title = summary?.name ?: "Playlist"
    val transport = playback?.observeState()?.project {
        val current = summary != null && it.currentPlaylistId() == summary.id
        HorizonTransport(current, current && it.wantsPause, it.queue?.shuffle == true, it.ready)
    }?.value
    val colors = MaterialTheme.colorScheme
    val short = height < 420.dp
    HorizonHeader(rememberHorizon(list, height), title, "playlist", short,
        artwork = {
            if (summary != null) PlaylistPanorama(summary, loader, Modifier.matchParentSize(),
                alignment = BiasAlignment(.32f, 0f))
        },
        topActions = { button ->
            if (save != null) IconToggleButton(save.checked, save.change, button, enabled = save.enabled) {
                if (status != null) PlaylistOfflineIndicator(status, compact = true)
                else SpofifyIcon(SpofifyGlyph.Download, "Save for offline")
            }
            IconButton(onMore, button) {
                SpofifyIcon(SpofifyGlyph.More, "More actions for $title", tint = Color.White)
            }
        },
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = (height * .24f - 60.dp).coerceIn(64.dp, 134.dp))
            .padding(start = Spacing.page, end = Spacing.page, bottom = if (short) 6.dp else 14.dp),
            verticalAlignment = Alignment.Bottom) {
            Column(Modifier.weight(1f)) {
                val size = if (short || LocalDensity.current.fontScale > 1.25f) 22 else 29
                Text(title, Modifier.semantics { heading() }, color = Color.White,
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = size.sp, lineHeight = (size + 5).sp,
                        letterSpacing = (-1).sp, fontWeight = FontWeight.Bold),
                    maxLines = if (short) 1 else 2, overflow = TextOverflow.Ellipsis)
                if (summary != null) Row(Modifier.padding(top = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (summary.kind == PersonalPlaylistKind.DERIVED) {
                        SpofifyIcon(SpofifyGlyph.Rules, "Rules", Modifier.size(16.dp), Color.White)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(listOfNotNull(playlistCount(summary), state.duration).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = Color(0xFFE0E5E9),
                        maxLines = if (short) 1 else 2, overflow = TextOverflow.Ellipsis)
                }
            }
            IconToggleButton(transport?.shuffle == true, { playback?.setShuffle(it) },
                enabled = transport?.ready == true) {
                SpofifyIcon(SpofifyGlyph.Shuffle, "Shuffle", tint =
                    if (transport?.shuffle == true) colors.primary else LocalContentColor.current)
            }
            val pause = transport?.pause == true
            FilledIconButton(onClick = onPlay, enabled = playable || transport?.current == true,
                modifier = Modifier.size(50.dp)) {
                SpofifyIcon(if (pause) SpofifyGlyph.Pause else SpofifyGlyph.Play,
                    if (pause) "Pause $title" else "Play $title", Modifier.size(26.dp))
            }
        }
    }
}
