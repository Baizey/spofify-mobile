package dev.spofify.mobile.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal data class FilterChoice<out T>(val value: T, val label: String, val glyph: SpofifyGlyph)

/** A single optional filter. Unlike a radio group, the active button clears the selection. */
@Composable
internal fun <T> FilterPills(
    choices: List<FilterChoice<T>>, selection: T, unfiltered: T, onChange: (T) -> Unit, modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(modifier) {
        val gap = 6.dp
        val gaps = gap * (choices.size - 1)
        val minimum = Spacing.target * choices.size + gaps
        val row = if (maxWidth < minimum) Modifier.horizontalScroll(rememberScrollState()).width(minimum)
            else Modifier.fillMaxWidth()
        val width = (maxWidth.coerceAtLeast(minimum) - gaps) / choices.size
        // Budget for the longest selected label before laying out any button. Drop decoration
        // first, then use named glyphs at extreme scales. Selection never moves a neighbour.
        val measurer = rememberTextMeasurer()
        val density = LocalDensity.current
        val longest = choices.maxBy { it.label.length }.label
        fun labelWidth(style: TextStyle) = with(density) {
            measurer.measure(longest, style.copy(fontWeight = FontWeight.Bold)).size.width.toDp() + 8.dp
        }
        val regular = MaterialTheme.typography.bodyMedium
        val style = if (width >= labelWidth(regular)) regular
            else MaterialTheme.typography.bodySmall.copy(letterSpacing = (-.4).sp)
        val labelSpace = labelWidth(style)
        val showLabels = width >= labelSpace
        val showIcons = !showLabels || width >= labelSpace + 17.dp + gap
        Row(row.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(gap)) {
            for (choice in choices) {
                val active = selection == choice.value
                val tint = if (active) colors.onPrimary else colors.onSurfaceVariant
                Box(Modifier.weight(1f).heightIn(min = Spacing.target).clip(CircleShape)
                    .clickable(role = Role.Button, onClickLabel = if (active) "Clear filter" else null) {
                        onChange(if (active) unfiltered else choice.value)
                    }.semantics { selected = active }, contentAlignment = Alignment.Center) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 34.dp)
                        .background(if (active) colors.primary else colors.surfaceContainerLow, CircleShape)
                        .border(1.dp, if (active) colors.primary else colors.outline.copy(alpha = .3f), CircleShape)
                        .padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(gap, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (showIcons) SpofifyIcon(choice.glyph, if (showLabels) null else choice.label,
                            Modifier.size(if (showLabels) 17.dp else 21.dp), tint)
                        if (showLabels) Text(choice.label, color = tint, maxLines = 1, style = style,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
                    }
                }
            }
        }
    }
}
