package dev.spofify.mobile.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpofifySheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val windowHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        modifier = Modifier.heightIn(max = windowHeight * .94f),
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        scrimColor = MaterialTheme.colorScheme.scrim.copy(alpha = .5f),
        tonalElevation = 0.dp,
        properties = ModalBottomSheetProperties(isAppearanceLightStatusBars = false, isAppearanceLightNavigationBars = false),
        dragHandle = {
            Box(Modifier.fillMaxWidth().height(48.dp).clickable(role = Role.Button, onClick = onDismiss)
                .semantics { contentDescription = "Dismiss sheet" }, contentAlignment = Alignment.Center) {
                Box(Modifier.size(36.dp, 4.dp).background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .65f),
                    RoundedCornerShape(2.dp)))
            }
        },
        content = content,
    )
}

@Composable
fun SheetHeading(title: String, modifier: Modifier = Modifier, color: Color = Color.Unspecified) {
    Text(title, modifier.padding(bottom = 16.dp).semantics { heading() },
        color = color, style = MaterialTheme.typography.titleLarge.copy(fontSize = 19.5.sp, lineHeight = 26.sp))
}

@Composable
internal fun SheetFormActions(
    label: String, enabled: Boolean, onDismiss: () -> Unit, modifier: Modifier = Modifier,
    destructive: Boolean = false, onConfirm: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onDismiss, Modifier.weight(1f).heightIn(min = 52.dp),
            colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurface)) { Text("Cancel") }
        Button(onConfirm, Modifier.weight(1f).heightIn(min = 52.dp), enabled = enabled, shape = SpofifySurfaces.control,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            colors = if (destructive) ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError)
                else ButtonDefaults.buttonColors()) {
            Text(label, textAlign = TextAlign.Center)
        }
    }
}

@Composable
fun SheetAction(label: String, glyph: SpofifyGlyph, enabled: Boolean = true, onClick: () -> Unit) {
    val color = if (glyph == SpofifyGlyph.Trash) MaterialTheme.colorScheme.error else LocalContentColor.current
    Column {
        CompositionLocalProvider(LocalContentColor provides color) {
            SheetActionContent(label, glyph, enabled, Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick))
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
internal fun SheetMetadataAction(label: String, glyph: SpofifyGlyph, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    Column {
        SheetActionContent(label, glyph, true,
            Modifier.clickable(interactionSource = source, indication = null, role = Role.Button, onClick = onClick),
            textColor = metadataActionColor(source))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
internal fun metadataActionColor(source: InteractionSource): Color {
    val pressed by source.collectIsPressedAsState()
    val colors = MaterialTheme.colorScheme
    return if (pressed) colors.primary else colors.onSurfaceVariant
}

@Composable
internal fun SheetListAction(label: String, glyph: SpofifyGlyph, enabled: Boolean, onClick: () -> Unit) {
    Column {
        ListRowIndication(onClick, enabled, Role.Button) { target ->
            SheetActionContent(label, glyph, enabled, target, Modifier.padding(horizontal = 20.dp))
        }
        ListRowDivider()
    }
}

@Composable
private fun SheetActionContent(
    label: String, glyph: SpofifyGlyph, enabled: Boolean, target: Modifier, modifier: Modifier = Modifier,
    textColor: Color = Color.Unspecified,
) {
    Row(modifier.fillMaxWidth().heightIn(min = 54.dp).alpha(if (enabled) 1f else .5f)
        .then(target).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        SpofifyIcon(glyph, null, Modifier.size(22.dp))
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = textColor)
    }
}

@Composable
fun SheetGroup(title: String) {
    Text(title, Modifier.padding(top = 20.dp, bottom = 5.dp),
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
