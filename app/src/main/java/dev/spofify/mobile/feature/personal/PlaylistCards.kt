package dev.spofify.mobile.feature.personal

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import dev.spofify.mobile.core.personal.PersonalPlaylistKind
import dev.spofify.mobile.core.personal.PersonalPlaylistSummary
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.designsystem.SwipeActionSurface
import dev.spofify.mobile.playback.PlaylistOfflineStatus

internal enum class Placement { ABOVE, BELOW, INSIDE, PARENT }
internal data class CardFeedback(val lifted: Boolean = false, val drop: Placement? = null)

private val cardShape = RoundedCornerShape(13.dp)
private val shade = Brush.horizontalGradient(0f to Color(0xE6080C11), .45f to Color(0xA1080C11),
    .74f to Color(0x2B080C11), 1f to Color(0x91080C11))
private val floor = Brush.verticalGradient(.3f to Color.Transparent, 1f to Color(0x55040911))

/** A press on any action highlights the same complete card, as does keyboard focus. */
@Composable
private fun PlaylistCard(
    name: String,
    modifier: Modifier,
    feedback: CardFeedback,
    active: Boolean,
    onMore: (() -> Unit)?,
    onClick: () -> Unit,
    content: @Composable BoxScope.(MutableInteractionSource) -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val focused by source.collectIsFocusedAsState()
    val accent = MaterialTheme.colorScheme.primary
    val highlight = when {
        feedback.drop == Placement.INSIDE -> accent
        feedback.lifted -> accent.copy(alpha = .7f)
        pressed || focused -> Color(0xB89CF0D7)
        else -> null
    }
    val border = when {
        highlight != null -> Modifier.border(2.dp, highlight, cardShape)
        active -> Modifier.border(1.5.dp, accent, cardShape)
        else -> Modifier
    }
    Box(modifier.fillMaxWidth().clip(cardShape).then(border)
        .combinedClickable(source, indication = null, role = Role.Button, onClick = onClick,
            onLongClick = onMore, onLongClickLabel = onMore?.let { "More actions for $name" })
        .drawWithContent {
            drawContent()
            if (highlight != null) drawRect(highlight.copy(alpha = .17f))
            if (feedback.lifted) drawRect(Color.Black.copy(alpha = .42f))
            if (feedback.drop == Placement.ABOVE || feedback.drop == Placement.BELOW) {
                val y = if (feedback.drop == Placement.ABOVE) 2.dp.toPx() else size.height - 2.dp.toPx()
                drawLine(accent, Offset(8.dp.toPx(), y), Offset(size.width - 8.dp.toPx(), y),
                    strokeWidth = 4.dp.toPx(), cap = StrokeCap.Round)
            }
        }) { content(source) }
}

@Composable
private fun CardAction(source: MutableInteractionSource, enabled: Boolean = true, onClick: () -> Unit,
    content: @Composable () -> Unit) {
    Box(Modifier.size(48.dp).clickable(source, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
        .alpha(if (enabled) 1f else .5f), contentAlignment = Alignment.Center) { content() }
}

@Composable
private fun MoreAction(source: MutableInteractionSource, name: String, onMore: () -> Unit) {
    CardAction(source, onClick = onMore) {
        SpofifyIcon(SpofifyGlyph.More, "More actions for $name", Modifier.size(22.dp), Color.White)
    }
}

@Composable
internal fun PlaylistSummaryRow(
    summary: PersonalPlaylistSummary,
    loader: ImageLoader,
    offlineStatus: PlaylistOfflineStatus? = null,
    modifier: Modifier = Modifier,
    duration: String? = null,
    compact: Boolean = false,
    height: Dp = 94.dp,
    active: Boolean = false,
    pause: Boolean = false,
    loading: Boolean = false,
    editing: Boolean = false,
    feedback: CardFeedback = CardFeedback(),
    onPlay: (() -> Unit)? = null,
    onQueue: (() -> Unit)? = null,
    onMore: (() -> Unit)? = null,
    gestureBinding: Any = summary,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography
    val name = summary.name
    SwipeActionSurface(binding = gestureBinding, onRight = onQueue.takeUnless { editing },
        modifier = Modifier.clip(cardShape), excludeEnd = 100.dp) {
        val caption = playlistCount(summary) + (duration?.let { " · $it" } ?: "")
        PlaylistCard(name, modifier.semantics {
            contentDescription = "$name, $caption"
            if (active) stateDescription = if (pause) "Playing" else "Current playlist"
        }, feedback, active, onMore.takeUnless { editing }, onClick) { source ->
            PlaylistPanorama(summary, loader, Modifier.matchParentSize())
            Box(Modifier.matchParentSize().background(shade).background(floor))
            Row(Modifier.fillMaxWidth().heightIn(min = height)
                .padding(start = if (compact) 12.dp else 17.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = if (active) colors.primary else colors.onSurface,
                        style = style.titleMedium.copy(fontSize = if (compact) 16.sp else 18.sp, lineHeight = 23.sp,
                            fontWeight = FontWeight.SemiBold, letterSpacing = (-.65).sp,
                            shadow = Shadow(Color(0x66000000), Offset(0f, 1f), 6f)))
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp)) {
                        if (offlineStatus != null) PlaylistOfflineIndicator(offlineStatus, compact = true)
                        if (summary.kind == PersonalPlaylistKind.DERIVED) {
                            SpofifyIcon(SpofifyGlyph.Rules, "Rule playlist", Modifier.size(15.dp), colors.onSurfaceVariant)
                        }
                        Text(caption, maxLines = 2, overflow = TextOverflow.Ellipsis, color = Color(0xFFEEF2F6),
                            style = style.bodySmall.copy(fontSize = if (compact) 11.5.sp else 12.sp,
                                shadow = Shadow(Color.Black, Offset(0f, 1f), 4f)))
                    }
                }
                PlaylistLogo(summary, loader, Modifier.padding(end = 6.dp).size(if (compact) 36.dp else 44.dp))
                if (!editing) {
                    CardAction(source, enabled = onPlay != null && !loading, onClick = { onPlay?.invoke() }) {
                        val button = if (active) Modifier.background(colors.primary, CircleShape)
                        else Modifier.background(Color(0xB8101618), CircleShape).border(1.dp, Color(0x36FFFFFF), CircleShape)
                        Box(Modifier.size(40.dp).then(button), contentAlignment = Alignment.Center) {
                            if (loading) CircularProgressIndicator(Modifier.size(20.dp).semantics {
                                contentDescription = "Loading $name"
                            }, strokeWidth = 2.dp)
                            else SpofifyIcon(if (pause) SpofifyGlyph.Pause else SpofifyGlyph.Play,
                                if (pause) "Pause $name" else "Play $name", Modifier.size(23.dp),
                                if (active) colors.onPrimary else Color.White)
                        }
                    }
                    if (onMore != null) MoreAction(source, name, onMore)
                }
            }
        }
    }
}

@Composable
internal fun FolderRow(node: PlaylistNode, modifier: Modifier, compact: Boolean, height: Dp,
    feedback: CardFeedback, onMore: (() -> Unit)?, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val count = if (node.playlistCount == 1) "1 playlist" else "${node.playlistCount} playlists"
    PlaylistCard(node.name, modifier.semantics { contentDescription = "${node.name}, $count" },
        feedback, false, onMore, onClick) { source ->
        Row(Modifier.fillMaxWidth().heightIn(min = maxOf(62.dp, height - 24.dp)).background(Color(0xFF202627))
            .padding(start = if (compact) 12.dp else 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            SpofifyIcon(SpofifyGlyph.Folder, "Folder", Modifier.size(25.dp), Color(0xFF8FD6BF))
            Column(Modifier.weight(1f).padding(start = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(node.name, maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.onSurface,
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp, lineHeight = 20.sp,
                        letterSpacing = (-.32).sp, fontWeight = FontWeight.SemiBold))
                Text(count, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            SpofifyIcon(SpofifyGlyph.Right, null, Modifier.width(36.dp).height(19.dp), colors.onSurfaceVariant)
            if (onMore != null) MoreAction(source, node.name, onMore)
        }
    }
}
