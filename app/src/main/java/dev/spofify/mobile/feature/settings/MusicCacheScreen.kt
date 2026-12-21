package dev.spofify.mobile.feature.settings

import android.text.format.Formatter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.spofify.mobile.core.cache.CacheOptions
import dev.spofify.mobile.core.cache.MusicStorageUsage
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.designsystem.SpofifySurfaces
import dev.spofify.mobile.feature.personal.PersonalConfirmSheet
import dev.spofify.mobile.playback.CacheClearState
import dev.spofify.mobile.playback.MusicStorageStatus

@Composable
private fun storageSize(bytes: Long) = Formatter.formatShortFileSize(LocalContext.current, bytes)

private fun playlistCount(usage: MusicStorageUsage) = "${usage.offlinePlaylistCount} " +
    if (usage.offlinePlaylistCount == 1) "playlist" else "playlists"

@Composable
internal fun offlineSummary(usage: MusicStorageUsage) = "${storageSize(usage.offlineBytes)} · ${playlistCount(usage)}"

@Composable
internal fun cacheSummary(usage: MusicStorageUsage) = "${storageSize(usage.cacheBytes)} · ${usage.cachedSongCount} " +
    if (usage.cachedSongCount == 1) "song" else "songs"

@Composable
internal fun musicStorageSummary(status: MusicStorageStatus): String = when (status) {
    is MusicStorageStatus.Estimating -> status.total?.let { "${storageSize(it)} total" } ?: "Calculating…"
    is MusicStorageStatus.Unavailable -> status.lastTotal?.let { "${storageSize(it)} total · Storage unavailable" }
        ?: "Storage unavailable"
    is MusicStorageStatus.Ready -> "${storageSize(status.usage.totalBytes)} · ${playlistCount(status.usage)}"
}

@Composable
internal fun MusicCacheScreen(
    options: CacheOptions,
    status: MusicStorageStatus,
    clear: CacheClearState,
    onClear: () -> Unit,
    onConfigure: (CacheOptions) -> Unit,
    mode: @Composable (Dp) -> Unit,
) {
    val usage = (status as? MusicStorageStatus.Ready)?.usage
    val canClear = usage != null && (usage.cachedSongCount > 0 || usage.cacheBytes > 0) && clear != CacheClearState.CLEARING
    var confirming by remember(canClear) { mutableStateOf(false) }
    SettingsPage(SettingsSection.STORAGE.title) { layout ->
        val colors = MaterialTheme.colorScheme
        val gap = if (layout.compact) 16.dp else (layout.height * .04f).coerceIn(18.dp, 32.dp)
        val meterHeight = (layout.height * .093f).coerceIn(56.dp, 76.dp)
        val graphicHeight = (layout.bodyHeight - gap * 2 - 28.dp - 56.dp - 6.dp - meterHeight - 48.dp - layout.major - 2.dp)
            .coerceAtLeast(92.dp)
        Box(Modifier.fillMaxWidth().heightIn(min = graphicHeight).padding(top = 10.dp, bottom = gap),
            contentAlignment = Alignment.Center) {
            if (usage == null) {
                // A recovered total has no reliable breakdown. Do not draw a fabricated split.
                Text(musicStorageSummary(status), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                    modifier = Modifier.settingTarget(Setting.PLAYLISTS.label).settingTarget(Setting.CACHE.label)
                        .semantics { liveRegion = LiveRegionMode.Polite })
            } else UsageGraphic(usage, layout)
        }
        HorizontalDivider(color = colors.outlineVariant)
        Spacer(Modifier.height(gap))
        CacheSelector(options.cap, layout.width - layout.gutter * 2) { onConfigure(options.copy(cap = it)) }
        Spacer(Modifier.height(6.dp))
        SettingsSwitch(Setting.METERED, options.metered, meterHeight) { onConfigure(options.copy(metered = it)) }
        TextButton({ confirming = true }, modifier = Modifier.settingTarget(Setting.CLEAR.label, focusable = canClear)
            .heightIn(min = 48.dp), enabled = canClear, contentPadding = PaddingValues(0.dp),
            colors = ButtonDefaults.textButtonColors(contentColor = colors.error)) {
            SpofifyIcon(SpofifyGlyph.Trash, null, Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text(if (clear == CacheClearState.CLEARING) "Clearing…" else Setting.CLEAR.label,
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        }
        if (clear == CacheClearState.FAILED) {
            Text("Couldn’t clear cache", style = MaterialTheme.typography.bodySmall, color = colors.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        Spacer(Modifier.height(gap))
        HorizontalDivider(color = colors.outlineVariant)
        mode(layout.major)
    }
    if (confirming && usage != null) {
        PersonalConfirmSheet("Clear cache?", "${storageSize(usage.cacheBytes)} cached. Offline playlists stay on this device.",
            Setting.CLEAR.label, onDismiss = { confirming = false }) {
            confirming = false
            onClear()
        }
    }
}

@Composable
private fun UsageGraphic(usage: MusicStorageUsage, layout: SettingsLayout) {
    val fontScale = LocalDensity.current.fontScale
    val stacked = layout.width < 310.dp * fontScale
    val diameter = when {
        stacked -> 180.dp
        layout.width < 350.dp -> 108.dp
        else -> (layout.width * .37f).coerceIn(116.dp, 181.dp)
    }
    val gap = if (layout.width < 350.dp) 14.dp else (layout.width * .054f).coerceAtMost(30.dp)
    val total = storageSize(usage.totalBytes)
    @Composable fun Disc() {
        Box(Modifier.size(diameter).clearAndSetSemantics { contentDescription = "$total total" },
            contentAlignment = Alignment.Center) {
            StorageRing(usage, Modifier.fillMaxSize())
            val split = total.indexOfLast { it.isWhitespace() }
            val amount = if (split > 0) total.take(split) else total
            val unit = if (split > 0) total.drop(split + 1) else ""
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                val size = (diameter.value * .18f).coerceIn(21f, 32f)
                Text(amount, style = MaterialTheme.typography.headlineMedium, fontSize = size.sp,
                    lineHeight = (size * 1.2f).sp, letterSpacing = (-1.25).sp, textAlign = TextAlign.Center)
                if (unit.isNotBlank()) Text(unit, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium)
            }
        }
    }
    @Composable fun Legend() {
        Column(verticalArrangement = Arrangement.spacedBy((layout.height * .036f).coerceIn(17.dp, 29.dp))) {
            StorageStat(Setting.PLAYLISTS, offlineSummary(usage), MaterialTheme.colorScheme.primary)
            StorageStat(Setting.CACHE, cacheSummary(usage), MaterialTheme.colorScheme.tertiary)
        }
    }
    if (stacked) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(gap)) {
            Disc()
            Legend()
        }
    } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(gap)) {
        Disc()
        Legend()
    }
}

@Composable
private fun StorageStat(setting: Setting, detail: String, tint: Color) {
    Column(Modifier.fillMaxWidth().settingTarget(setting.label).semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Spacer(Modifier.size(8.dp).background(tint, CircleShape))
            Text(setting.label, style = MaterialTheme.typography.labelLarge, letterSpacing = (-.4).sp)
        }
        Text(detail, Modifier.padding(start = 17.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, letterSpacing = (-.28).sp)
    }
}

@Composable
internal fun StorageRing(usage: MusicStorageUsage, modifier: Modifier, mini: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Canvas(modifier) {
        val diameter = size.minDimension
        val stroke = diameter * if (mini) .1f else .047f
        val inset = Offset(stroke / 2, stroke / 2)
        val bounds = Size(diameter - stroke, diameter - stroke)
        if (!mini) {
            drawCircle(colors.surface)
            for (i in 0..5) drawCircle(colors.outlineVariant, diameter * (.345f + i * .019f),
                style = Stroke(width = .8.dp.toPx()))
        }
        drawCircle(colors.surfaceVariant, (diameter - stroke) / 2, style = Stroke(stroke))
        if (usage.totalBytes > 0L) {
            val saved = (360.0 * usage.offlineBytes / usage.totalBytes).toFloat().coerceIn(0f, 360f)
            val gap = minOf(if (mini) 11f else 4f, saved / 2, (360f - saved) / 2)
            if (saved > 0f) drawArc(colors.primary, -90f, saved - gap, false, inset, bounds, style = Stroke(stroke))
            if (saved < 360f) drawArc(colors.tertiary, -90f + saved, 360f - saved - gap, false,
                inset, bounds, style = Stroke(stroke))
        }
    }
}

@Composable
private fun CacheSelector(value: Int, width: Dp, select: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val columns = if (width < 200.dp * LocalDensity.current.fontScale) 2 else CacheOptions.caps.size
    Column(Modifier.fillMaxWidth().settingTarget(Setting.CAP.label)) {
        SettingsGroup(Setting.CAP.label)
        Column(Modifier.fillMaxWidth().selectableGroup().background(lerp(colors.surface, colors.surfaceVariant, .4f),
            SpofifySurfaces.panel).padding(4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            CacheOptions.caps.chunked(columns).forEach { choices ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    choices.forEach { option ->
                        val selected = option == value
                        Box(Modifier.weight(1f).heightIn(min = 48.dp).clip(SpofifySurfaces.panel)
                            .then(if (selected) Modifier.background(colors.primary.copy(alpha = .2f)) else Modifier)
                            .selectable(selected, role = Role.RadioButton) { select(option) }, contentAlignment = Alignment.Center) {
                            Text(option.toString(), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                                color = if (selected) colors.primary else colors.onSurfaceVariant,
                                modifier = Modifier.semantics { contentDescription = "$option songs" })
                        }
                    }
                }
            }
        }
    }
}
