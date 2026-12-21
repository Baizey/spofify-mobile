package dev.spofify.mobile.feature.settings

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.R
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon

internal data class SettingsLayout(val width: Dp, val height: Dp) {
    val compact = height < 600.dp
    val gutter = if (width < 350.dp) 14.dp else (width * .052f).coerceIn(17.dp, 30.dp)
    val header = if (compact) 60.dp else (height * .106f).coerceIn(64.dp, 86.dp)
    val bottom = (height * .03f).coerceIn(12.dp, 25.dp)
    val major = (height * .105f).coerceIn(60.dp, 86.dp)
    val bodyHeight = (height - header - bottom).coerceAtLeast(0.dp)
}

@Composable
internal fun SettingsHeading(title: String, height: Dp) {
    Box(Modifier.fillMaxWidth().heightIn(min = height).padding(top = 10.dp, bottom = 14.dp),
        contentAlignment = Alignment.CenterStart) {
        Text(title, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
    }
}

@Composable
internal fun SettingsPage(title: String, content: @Composable ColumnScope.(SettingsLayout) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().semantics { paneTitle = title; isTraversalGroup = true },
        contentAlignment = Alignment.TopCenter) {
        val layout = SettingsLayout(maxWidth.coerceAtMost(620.dp), maxHeight)
        Column(Modifier.width(layout.width).fillMaxHeight().verticalScroll(rememberScrollState())
            .heightIn(min = maxHeight).padding(horizontal = layout.gutter).padding(bottom = layout.bottom)) {
            SettingsHeading(title, layout.header)
            content(layout)
        }
    }
}

/** A new request, even for the same row, reveals it once; later preference changes never steal scroll. */
internal class SettingsJump(val target: String)
internal val LocalSettingsJump = compositionLocalOf<SettingsJump?> { null }

@Composable
internal fun Modifier.settingTarget(label: String, focusable: Boolean = false): Modifier {
    val jump = LocalSettingsJump.current?.takeIf { it.target == label } ?: return this
    val bring = remember { BringIntoViewRequester() }
    val focus = remember { FocusRequester() }
    val tint = MaterialTheme.colorScheme.primary
    val spotlight = remember(jump) { Animatable(.15f) }
    LaunchedEffect(jump) {
        withFrameNanos { }
        if (focusable) focus.requestFocus()
        bring.bringIntoView()
        spotlight.animateTo(0f, tween(950, delayMillis = 500))
    }
    return bringIntoViewRequester(bring).then(if (focusable) Modifier.focusRequester(focus) else Modifier)
        .drawBehind {
            if (spotlight.value > 0) drawRoundRect(tint.copy(alpha = spotlight.value),
                cornerRadius = CornerRadius(12.dp.toPx()))
        }
}

@Composable
internal fun SettingsGroup(label: String) {
    Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(bottom = 8.dp).semantics { heading() })
}

@Composable
internal fun SettingsLink(label: String, value: String?, onClick: () -> Unit) {
    SettingsRow(label, value, onClick)
}

@Composable
private fun SettingsRow(label: String, value: String?, onClick: (() -> Unit)? = null) {
    val action = if (onClick == null) Modifier.settingTarget(label) else Modifier.clickable(role = Role.Button, onClick = onClick)
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min = 66.dp).then(action)
            .padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyLarge)
                if (!value.isNullOrBlank()) Text(value, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (onClick != null) SpofifyIcon(SpofifyGlyph.Right, null, Modifier.size(20.dp),
                MaterialTheme.colorScheme.onSurfaceVariant)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
internal fun AboutScreen(version: String?, updates: @Composable () -> Unit, onCredits: () -> Unit) {
    SettingsPage(SettingsSection.ABOUT.title) { layout ->
        Row(Modifier.fillMaxWidth().heightIn(min = (layout.height * .22f).coerceIn(110.dp, 190.dp)),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_spofify_mark), null, Modifier.size(38.dp), MaterialTheme.colorScheme.primary)
            Text("Spofify", style = MaterialTheme.typography.headlineMedium)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SettingsRow(Setting.VERSION.label, version)
        Column(Modifier.fillMaxWidth().settingTarget(Setting.UPDATES.label)) { updates() }
        SettingsLink(SettingsSection.CREDITS.title, null, onCredits)
    }
}

@Composable
internal fun CreditsScreen(onFontLicense: () -> Unit) {
    SettingsPage(SettingsSection.CREDITS.title) { SettingsLink("JetBrains Mono", "SIL Open Font License 1.1", onFontLicense) }
}

@Composable
internal fun FontLicenseScreen() {
    val context = LocalContext.current
    val license = remember(context) {
        context.assets.open("licenses/JetBrainsMono-OFL.txt").bufferedReader().use { it.readText() }
    }
    SettingsPage(SettingsSection.LICENSE.title) {
        SelectionContainer { Text(license, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 16.dp)) }
    }
}
