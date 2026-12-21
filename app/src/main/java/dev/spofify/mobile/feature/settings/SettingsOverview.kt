package dev.spofify.mobile.feature.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.designsystem.SpofifySurfaces
import dev.spofify.mobile.feature.library.MusicQueryField
import dev.spofify.mobile.playback.MusicStorageStatus

@Composable
internal fun SettingsOverview(
    values: SettingsValues,
    version: String?,
    query: String,
    onQuery: (String) -> Unit,
    onEditing: (Boolean) -> Unit,
    categoriesScroll: ScrollState,
    matchesScroll: ScrollState,
    mode: @Composable (Dp) -> Unit,
    wide: Boolean,
    current: SettingsSection?,
    target: String?,
    open: (SettingsEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val usage = (values.storage as? MusicStorageStatus.Ready)?.usage
    val categories = listOf(
        SettingsEntry(SettingsSection.ACCOUNT, "${values.identity.username} · ${values.identity.origin.substringAfter("://")}",
            "account and server username sign out logout"),
        SettingsEntry(SettingsSection.TOKENS, values.tokenSummary, "api create revoke permissions read write endpoint template"),
        SettingsEntry(SettingsSection.ABOUT, version, "app spofify"),
        SettingsEntry(SettingsSection.PLAYBACK, values.style.label, "audio player"),
        SettingsEntry(SettingsSection.STORAGE, musicStorageSummary(values.storage), "disk space"),
    )
    val words = remember(query) { queryWords(query) }
    val filtered = words.isNotEmpty()
    val entries = if (filtered) settingsIndex(categories, version, HAS_APP_UPDATES, values.style, values.crossfade,
        usage?.let { offlineSummary(it) }, usage?.let { cacheSummary(it) }, values.options, values.offline).matches(words)
        else categories
    val reverse = filtered && !wide
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier.fillMaxHeight().then(if (wide) Modifier.background(colors.surfaceContainerLow) else Modifier)) {
        val layout = SettingsLayout(maxWidth, maxHeight)
        val gutter = if (wide && maxWidth >= 260.dp) (maxWidth * .07f).coerceAtMost(23.dp) else layout.gutter
        val highlightInset = if (wide) 8.dp else 0.dp
        Column(Modifier.fillMaxSize().padding(horizontal = gutter - highlightInset).semantics { isTraversalGroup = true }) {
            Column(Modifier.padding(horizontal = highlightInset)) {
                // Leave room to type and choose a result even in landscape with the IME open.
                if (layout.height >= 210.dp * fontScale) SettingsHeading("Settings", layout.header)
                val onSearch = entries.firstOrNull()?.takeIf { filtered }?.let { match -> { open(match) } }
                MusicQueryField(query, onQuery, label = "Search settings", onSubmit = onSearch, onFocus = onEditing)
            }
            Spacer(Modifier.height(if (layout.compact) 6.dp else (layout.height * .024f).coerceIn(10.dp, 22.dp)))
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val bottom = (layout.height * .023f).coerceIn(8.dp, 21.dp)
                val gap = (layout.height * .019f).coerceIn(6.dp, 16.dp)
                val rowHeight = when {
                    filtered -> 68.dp
                    wide -> (layout.height * .121f).coerceIn(70.dp, 94.dp)
                    else -> ((maxHeight - bottom - gap - layout.major - 5.dp) / categories.size).coerceIn(64.dp, 116.dp)
                }
                val scroll = if (filtered) matchesScroll else categoriesScroll
                Column(Modifier.fillMaxWidth().verticalScroll(scroll, reverseScrolling = reverse).heightIn(min = maxHeight)
                    .padding(bottom = bottom), verticalArrangement = when {
                        entries.isEmpty() -> Arrangement.Center
                        wide -> Arrangement.Top
                        else -> Arrangement.Bottom
                    }) {
                    if (entries.isEmpty()) {
                        Text("No matching settings", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.CenterHorizontally).semantics { liveRegion = LiveRegionMode.Polite })
                    }
                    (if (reverse) entries.asReversed() else entries).forEachIndexed { index, entry ->
                        key(entry.section, entry.target) {
                            if (index > 0 && !wide) HorizontalDivider(Modifier.padding(start = if (filtered) 0.dp else 37.dp),
                                color = colors.outlineVariant)
                            val active = if (filtered) entry.section == current && target == entry.target
                                else entry.section == current?.category
                            OverviewRow(entry, wide, active, words, rowHeight, onClick = { open(entry) }) {
                                if (!wide && !filtered && fontScale <= 1.4f) when (entry.section) {
                                    SettingsSection.PLAYBACK -> SeekPreview(values.style,
                                        (layout.width * .21f).coerceIn(54.dp, 115.dp), compact = true)
                                    SettingsSection.STORAGE -> if (usage != null) StorageRing(usage, Modifier.size(35.dp), mini = true)
                                    else -> Unit
                                }
                            }
                        }
                    }
                    if (!wide && !filtered) {
                        Spacer(Modifier.height(gap))
                        HorizontalDivider(color = colors.outlineVariant)
                        mode(layout.major)
                    }
                }
            }
        }
    }
}

@Composable
private fun OverviewRow(entry: SettingsEntry, wide: Boolean, active: Boolean, words: List<String>,
    height: Dp, onClick: () -> Unit, preview: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val filtered = words.isNotEmpty()
    val selected = wide && active
    val small = wide || filtered
    val tint = if (selected) colors.primary else colors.onSurface
    val action = if (wide) Modifier.selectable(selected, role = Role.Button, onClick = onClick)
        else Modifier.clickable(role = Role.Button, onClick = onClick)
    val emphasis = SpanStyle(color = colors.primary, fontWeight = FontWeight.Bold)
    fun highlight(text: String) = buildAnnotatedString {
        append(text)
        for (word in words) {
            var start = text.indexOf(word, ignoreCase = true)
            while (start >= 0) {
                addStyle(emphasis, start, start + word.length)
                start = text.indexOf(word, start + word.length, ignoreCase = true)
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(vertical = if (wide) 2.dp else 0.dp).clip(SpofifySurfaces.panel)
        .then(if (selected) Modifier.background(colors.primary.copy(alpha = .16f)) else Modifier)
        .then(action).heightIn(min = if (wide) height - 4.dp else height)
        .padding(vertical = 10.dp, horizontal = if (wide) 8.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (small) 10.dp else 13.dp)) {
        if (!(wide && filtered)) SpofifyIcon(entry.section.icon, null, Modifier.size(24.dp),
            if (selected) tint else colors.onSurfaceVariant)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(highlight(entry.title), color = tint, style = MaterialTheme.typography.labelLarge,
                fontSize = if (filtered) 14.sp else if (wide) 15.sp else 16.sp, letterSpacing = (-.4).sp)
            if (entry.caption.isNotBlank()) Text(highlight(entry.caption), color = colors.onSurfaceVariant,
                style = if (small) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                letterSpacing = (-.28).sp)
        }
        preview()
        if (!wide) SpofifyIcon(SpofifyGlyph.Right, null, Modifier.size(18.dp), colors.outline)
    }
}
