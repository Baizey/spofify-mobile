package dev.spofify.mobile.feature.library

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.designsystem.TwoPaneWidth

internal enum class MusicTab(val route: String, val title: String, val glyph: SpofifyGlyph) {
    HISTORY("history", "History", SpofifyGlyph.History),
    SEARCH("search", "Search", SpofifyGlyph.Search),
    PLAYLISTS("playlists", "Playlists", SpofifyGlyph.Playlists),
    SETTINGS("settings", "Settings", SpofifyGlyph.Settings),
}

/** Navigation stays independent of playback. On wide displays neither takes a second row. */
@Composable
internal fun MusicDock(tab: MusicTab, select: (MusicTab) -> Unit, mini: (@Composable () -> Unit)?,
    showNavigation: Boolean = true) {
    BoxWithConstraints(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow)) {
        val landscape = maxHeight < 400.dp && maxWidth >= 560.dp
        if (showNavigation && mini != null && (maxWidth >= TwoPaneWidth || landscape)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(if (landscape) 1.25f else 1f)) { mini() }
                Box(Modifier.weight(1f)) { MusicNavigationBar(tab, select) }
            }
        } else {
            Column {
                if (mini != null) Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) { mini() }
                if (showNavigation) MusicNavigationBar(tab, select)
            }
        }
    }
}

@Composable
internal fun MusicNavigationBar(tab: MusicTab, select: (MusicTab) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().background(colors.surfaceContainerLow).selectableGroup()
        .padding(horizontal = 4.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        MusicTab.entries.forEach { destination ->
            val active = tab == destination
            val emphasis = animateFloatAsState(if (active) 1f else 0f, tween(150), label = "Active tab")
            val tint = if (active) colors.primary else colors.onSurfaceVariant
            Column(Modifier.weight(1f).heightIn(min = 56.dp)
                .selectable(active, role = Role.Tab) { select(destination) }
                .padding(vertical = 3.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)) {
                Box(Modifier.size(54.dp, 28.dp).drawBehind {
                    val amount = emphasis.value
                    val width = size.width * (.65f + .35f * amount)
                    drawRoundRect(colors.primary.copy(alpha = .14f * amount),
                        Offset((size.width - width) / 2f, 0f), Size(width, size.height),
                        CornerRadius(size.height / 2f))
                }, contentAlignment = Alignment.Center) {
                    SpofifyIcon(destination.glyph, null, Modifier.size(22.dp), tint)
                }
                Text(destination.title, color = tint, textAlign = TextAlign.Center, maxLines = 1,
                    autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = 12.sp),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
            }
        }
    }
}
