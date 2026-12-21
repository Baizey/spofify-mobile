package dev.spofify.mobile.feature.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.spofify.mobile.playback.SeekTrack
import dev.spofify.mobile.playback.SeekbarStyle

// One fixed contour rendered by the actual player painter, not a player or a second seek control.
private val previewBins = listOf(35, 59, 39, 49, 61, 44, 74, 85, 66, 92, 55, 43, 47, 24, 17, 28,
    40, 52, 81, 69, 55, 46, 74, 50, 27, 42, 63, 82, 76, 45, 33, 21).map { it * 255 / 100 }

@Composable
internal fun SeekPreview(style: SeekbarStyle, width: Dp, compact: Boolean = false, focused: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.width(width).graphicsLayer {
        if (compact && style != SeekbarStyle.PLAIN) scaleY = .65f
        if (style == SeekbarStyle.SPARSE_PEAKS) translationY = 9.dp.toPx() * scaleY
    }) {
        SeekTrack(style, previewBins, progress = .44f, seeking = false,
            played = if (focused) colors.tertiary else colors.primary)
    }
}

@Composable
internal fun PlaybackSettings(style: SeekbarStyle, crossfade: Boolean, onStyle: (SeekbarStyle) -> Unit,
    onCrossfade: (Boolean) -> Unit) {
    SettingsPage(SettingsSection.PLAYBACK.title) { layout ->
        val top = if (layout.compact) 9.dp else (layout.height * .03f).coerceIn(10.dp, 27.dp)
        val bottom = if (layout.compact) 9.dp else (layout.height * .034f).coerceIn(10.dp, 32.dp)
        val rowHeight = ((layout.bodyHeight - top - bottom - 28.dp - layout.major - 1.dp) / SeekbarStyle.entries.size)
            .coerceAtLeast(50.dp)
        val width = layout.width - layout.gutter * 2
        val largeText = LocalDensity.current.fontScale > 1.35f
        val preview = (width * when {
            largeText -> .30f
            layout.width < 350.dp -> .36f
            layout.width < 400.dp -> .4f
            else -> .43f
        }).coerceAtMost(210.dp)
        Spacer(Modifier.height(top))
        Box(Modifier.fillMaxWidth().settingTarget(Setting.SEEK.label)) { SettingsGroup(Setting.SEEK.label) }
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            SeekbarStyle.entries.forEach { option ->
                val selected = option == style
                var focused by remember { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth().heightIn(min = rowHeight).settingTarget(option.label, focusable = true)
                    .onFocusChanged { focused = it.isFocused }
                    .selectable(selected, role = Role.RadioButton) { onStyle(option) },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (layout.width < 400.dp) 9.dp else 13.dp)) {
                    RadioButton(selected, onClick = null)
                    Text(option.label, Modifier.weight(1f).padding(vertical = 6.dp), style = MaterialTheme.typography.bodyLarge,
                        fontSize = if (layout.width < 400.dp) 14.sp else 15.sp, letterSpacing = (-.4).sp,
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                    SeekPreview(option, preview, focused = focused)
                }
            }
        }
        Spacer(Modifier.height(bottom))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SettingsSwitch(Setting.CROSSFADE, crossfade, layout.major, onChange = onCrossfade)
    }
}
