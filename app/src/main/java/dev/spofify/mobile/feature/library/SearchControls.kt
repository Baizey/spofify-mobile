package dev.spofify.mobile.feature.library

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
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
import dev.spofify.mobile.designsystem.FilterChoice
import dev.spofify.mobile.designsystem.FilterPills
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

private val searchKinds = listOf(
    MusicKind.TRACK to SpofifyGlyph.Note,
    MusicKind.ALBUM to SpofifyGlyph.Album,
    MusicKind.ARTIST to SpofifyGlyph.Artist,
).map { (kind, glyph) -> FilterChoice(kind, kind.plural.replaceFirstChar(Char::uppercase), glyph) }

@Composable
internal fun SearchFilters(filter: MusicKind?, inset: Dp, select: (MusicKind?) -> Unit) {
    FilterPills(searchKinds, filter, null, select, Modifier.padding(horizontal = inset))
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
