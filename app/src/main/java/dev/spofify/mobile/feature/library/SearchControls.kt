package dev.spofify.mobile.feature.library

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.designsystem.Spacing
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.designsystem.SpofifySurfaces

@Composable
internal fun SearchHeading(kind: MusicKind?, gutter: Dp, short: Boolean, showPin: Boolean, enabled: Boolean, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = if (short) 56.dp else 69.dp).padding(start = gutter, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val style = MaterialTheme.typography.headlineMedium
        Text(if (kind == null) "Search" else "Search ${kind.plural}", Modifier.weight(1f).semantics { heading() },
            style = if (short) style.copy(fontSize = 26.sp) else style)
        if (showPin) TextButton(onClick = choose, enabled = enabled, modifier = Modifier.heightIn(min = Spacing.target),
            contentPadding = PaddingValues(horizontal = 12.dp)) {
            SpofifyIcon(SpofifyGlyph.PlaylistAdd, "Pin a playlist", Modifier.size(21.dp))
            if (LocalDensity.current.fontScale < 1.4f) {
                Spacer(Modifier.width(8.dp))
                Text("Quick add", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

private val searchKinds = listOf(null, MusicKind.TRACK, MusicKind.ALBUM, MusicKind.ARTIST)

@Composable
internal fun SearchFilters(filter: MusicKind?, select: (MusicKind?) -> Unit) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 400.dp
        val inset = if (compact) 11.dp else 13.dp
        val gap = if (maxWidth < 369.dp) 4.dp else if (compact) 5.dp else 6.dp
        val font = if (compact) 12.sp else 13.sp
        val icon = if (compact) 15.dp else 17.dp
        val iconGap = if (compact) 4.dp else 7.dp
        val usable = maxWidth - inset * 2 - gap * 3
        val all = (usable * .16f).coerceAtLeast(Spacing.target)
        val width = (usable - all) / 3
        // The longest monospaced label has seven glyphs. Drop decoration, then use named
        // glyphs at very large scales rather than clipping a label or moving a neighbour.
        val style = MaterialTheme.typography.bodyMedium.copy(fontSize = font)
        val pillHeight = with(LocalDensity.current) { (style.lineHeight.toDp() + 8.dp).coerceAtLeast(34.dp) }
        val label = with(LocalDensity.current) { font.toDp() * 4.2f } + 8.dp
        val showLabels = width >= label
        val showIcons = !showLabels || width >= label + icon + iconGap
        Row(Modifier.fillMaxWidth().padding(horizontal = inset).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
            for (kind in searchKinds) {
                val selected = filter == kind
                val tint = if (selected) colors.onPrimary else colors.onSurfaceVariant
                val title = kind?.plural?.replaceFirstChar { it.uppercase() } ?: "All"
                val glyph = when (kind) {
                    null -> null
                    MusicKind.TRACK -> SpofifyGlyph.Note
                    MusicKind.ALBUM -> SpofifyGlyph.Album
                    MusicKind.ARTIST -> SpofifyGlyph.Artist
                }
                val slot = if (kind == null) Modifier.width(all) else Modifier.weight(1f)
                Box(slot.heightIn(min = Spacing.target).clip(CircleShape)
                    .selectable(selected, role = Role.RadioButton) { select(kind) }, contentAlignment = Alignment.Center) {
                    Row(Modifier.fillMaxWidth().heightIn(min = pillHeight)
                        .background(if (selected) colors.primary else colors.surfaceContainerLow, CircleShape)
                        .border(1.dp, if (selected) colors.primary else colors.outline.copy(alpha = .3f), CircleShape)
                        .padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(iconGap, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (glyph != null && showIcons) SpofifyIcon(glyph, if (showLabels) null else title,
                            Modifier.size(if (showLabels) icon else 21.dp), tint)
                        if (kind == null || showLabels) Text(title, color = tint, maxLines = 1, style = style,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                    }
                }
            }
        }
    }
}

/** Keep focus animation in the field so it cannot recompose the results list. */
@Composable
internal fun MusicQueryField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    placeholder: String = label,
    filter: Boolean = false,
    requester: FocusRequester = remember { FocusRequester() },
    onFocus: (Boolean) -> Unit = {},
    onSubmit: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val style = if (filter) MaterialTheme.typography.bodyLarge else
        MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, lineHeight = 22.sp)
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var editing by remember { mutableStateOf(false) }
    val illumination by animateFloatAsState(if (editing) 1f else 0f, tween(150), label = "Query focus")
    val glow = colors.primary.copy(alpha = .1f * illumination)
    val gradient = if (filter) Brush.verticalGradient(0f to glow, .8f to Color.Transparent)
        else Brush.verticalGradient(.1f to Color.Transparent, 1f to glow)
    val finish: () -> Unit = { focus.clearFocus(); keyboard?.hide() }
    val shape = SpofifySurfaces.panel
    Row(Modifier.fillMaxWidth().background(colors.surfaceContainerHigh, shape).background(gradient, shape)
        .border(1.5.dp, colors.primary.copy(alpha = illumination), shape).padding(end = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(value, onChange, Modifier.weight(1f).heightIn(min = if (filter) Spacing.target else 53.dp)
            .focusRequester(requester).onFocusChanged { editing = it.isFocused; onFocus(it.isFocused) }
            .semantics { contentDescription = label },
            textStyle = style.copy(color = colors.onSurface), singleLine = true,
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = if (filter) ImeAction.Done else ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { finish(); onSubmit?.invoke() }, onDone = { finish() }),
            decorationBox = { input ->
                Row(Modifier.fillMaxWidth().padding(start = if (filter) 12.dp else 15.dp, end = 8.dp,
                    top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SpofifyIcon(SpofifyGlyph.Search, null, Modifier.size(if (filter) 19.dp else 21.dp),
                        if (editing) colors.primary else colors.onSurfaceVariant)
                    Spacer(Modifier.width(10.dp))
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) Text(placeholder, color = colors.onSurfaceVariant, style = style,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        input()
                    }
                }
            })
        if (value.isNotEmpty()) IconButton({
            onChange("")
            if (!filter || editing) {
                requester.requestFocus()
                keyboard?.show()
            }
        }, Modifier.size(Spacing.target)) {
            SpofifyIcon(SpofifyGlyph.Close, if (filter) "Clear filter" else "Clear search", Modifier.size(20.dp),
                colors.onSurfaceVariant)
        }
    }
}
