package dev.spofify.mobile.feature.personal

import androidx.compose.animation.*
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import dev.spofify.mobile.core.personal.PersonalPlaylistKind
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.feature.library.MusicRowGeometry
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.PlaylistOfflineStatus
import dev.spofify.mobile.playback.project
import kotlinx.coroutines.flow.drop

private data class HorizonTransport(val current: Boolean, val pause: Boolean, val shuffle: Boolean, val ready: Boolean)

/** A reverse list grows above the same bottom anchor. Observe movement, not viewport height:
 * expanding by hand must not immediately collapse again, nor should a filter reset the banner. */
@Composable
private fun rememberFolded(list: LazyListState, constrained: Boolean): MutableState<Boolean> {
    // The IME or split screen can temporarily leave less space than the expanded controls.
    // Restore the regular presentation when that inset goes away.
    val regular = rememberSaveable { mutableStateOf(false) }
    val folded = if (constrained) remember { mutableStateOf(true) } else regular
    val threshold = with(LocalDensity.current) { 9.dp.roundToPx() }
    LaunchedEffect(list, threshold, folded) {
        snapshotFlow { list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset }.drop(1).collect { (row, offset) ->
            when {
                row > 0 || offset > threshold -> folded.value = true
                !constrained && offset == 0 && list.canScrollForward -> folded.value = false
            }
        }
    }
    return folded
}

@Composable
internal fun PlaylistHorizon(
    state: PlaylistDetailState, list: LazyListState, height: Dp, loader: ImageLoader,
    playback: AppPlayback?, playable: Boolean, save: PlaylistSaveControl?, status: PlaylistOfflineStatus?,
    onBack: () -> Unit, onPlay: () -> Unit, onMore: () -> Unit,
) {
    val summary = state.summary
    val title = summary?.name ?: "Playlist"
    val transport = playback?.observeState()?.project {
        val current = summary != null && it.currentPlaylistId() == summary.id
        HorizonTransport(current, current && it.wantsPause, it.queue?.shuffle == true, it.ready)
    }?.value
    val constrained = height < 300.dp
    var folded by rememberFolded(list, constrained)
    val colors = MaterialTheme.colorScheme
    val gutter = MusicRowGeometry.EDGE_GUTTER.dp
    val button = Modifier.size(48.dp).padding(2.dp).background(Color.Black.copy(alpha = .46f), CircleShape)
    val short = height < 420.dp
    val inset by animateDpAsState(if (folded || short) 0.dp else 6.dp, tween(220), label = "Banner inset")
    Box(Modifier.fillMaxWidth()) {
        if (summary != null) PlaylistPanorama(summary, loader, Modifier.matchParentSize(),
            alignment = BiasAlignment(.32f, 0f))
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(
            0f to Color.Black.copy(alpha = .35f), .38f to Color.Black.copy(alpha = .12f),
            .68f to Color.Black.copy(alpha = .64f), 1f to colors.background)))
        Column {
            Row(Modifier.fillMaxWidth().background(if (folded) Color.Black.copy(alpha = .46f) else Color.Transparent)
                .padding(horizontal = gutter, vertical = inset),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onBack, button) { SpofifyIcon(SpofifyGlyph.Back, "Back", tint = Color.White) }
                if (folded) {
                    Row(Modifier.weight(1f).heightIn(min = 48.dp)
                        .clickable(onClickLabel = "Expand playlist controls", role = Role.Button) { folded = false }
                        .padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f).semantics { heading() }, color = Color.White,
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        SpofifyIcon(SpofifyGlyph.Down, null, Modifier.size(20.dp), Color.White)
                    }
                } else {
                    if (constrained) IconButton({ folded = true }, button) {
                        SpofifyIcon(SpofifyGlyph.Up, "Collapse playlist controls", tint = Color.White)
                    }
                    Spacer(Modifier.weight(1f))
                    if (save != null) IconToggleButton(save.checked, save.change, button, enabled = save.enabled) {
                        if (status != null) PlaylistOfflineIndicator(status, compact = true)
                        else SpofifyIcon(SpofifyGlyph.Download, "Save for offline")
                    }
                    IconButton(onMore, button) {
                        SpofifyIcon(SpofifyGlyph.More, "More actions for $title", tint = Color.White)
                    }
                }
            }
            AnimatedVisibility(!folded,
                enter = expandVertically(tween(220), expandFrom = Alignment.Top) + fadeIn(tween(160)),
                exit = shrinkVertically(tween(220), shrinkTowards = Alignment.Top) + fadeOut(tween(110))) {
                Row(Modifier.fillMaxWidth().heightIn(min = (height * .24f - 60.dp).coerceIn(64.dp, 134.dp))
                    .padding(start = gutter, end = gutter, bottom = if (short) 6.dp else 14.dp),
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
    }
}
