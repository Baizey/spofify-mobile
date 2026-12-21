package dev.spofify.mobile.feature.personal

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.spofify.mobile.R
import dev.spofify.mobile.designsystem.ListRowDivider
import dev.spofify.mobile.designsystem.Spacing
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.feature.library.MusicRowGeometry
import dev.spofify.mobile.playback.HistoryTab
import java.text.NumberFormat
import java.time.LocalDate
import kotlin.math.abs

internal val DaybookBottomPadding = 6.dp
internal val DaybookDayHeight = 44.dp

/** Snap the resting edge to whole rows using measured-pixel units so rounded dp don't accumulate. */
internal fun fitDaybookHeading(
    available: Int, preferred: Int, range: IntRange, rowHeight: Int, dayHeight: Int, days: List<LocalDate>?,
): Int {
    var remaining = available
    var best: Int? = null
    var i = 0
    while (remaining >= range.first + rowHeight && (days == null || i < days.size)) {
        if (days != null && (i == 0 || days[i] != days[i - 1])) remaining -= dayHeight
        remaining -= rowHeight
        if (remaining in range && (best == null || abs(remaining - preferred) < abs(best - preferred))) best = remaining
        i++
    }
    return best ?: preferred
}

/** Follow a new first place or play only at rest. Elsewhere, let stable keys anchor the reader. */
@Composable
internal fun rememberDaybookList(firstId: String?): LazyListState {
    val list = rememberLazyListState()
    val atEdge = remember(firstId) { list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0 }
    LaunchedEffect(firstId) { if (atEdge) list.requestScrollToItem(0) }
    return list
}

/** Keep the selector at the same edge even when a period, status or the player changes. */
@Composable
internal fun HistoryTabs(
    tab: HistoryTab, onSelect: (HistoryTab) -> Unit, list: LazyListState,
    totalPlays: Long? = null, days: List<LocalDate>? = null,
    filters: (@Composable () -> Unit)? = null, content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().background(colors.background)) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            // In short landscape windows, give the list priority over the decorative header.
            val showHeading = maxHeight >= with(LocalDensity.current) { 108.sp.toDp() } + 56.dp
            val narrow = maxWidth < 400.dp
            val preferred = (maxHeight * .16f).coerceIn(72.dp, 144.dp)
            val available = constraints.maxHeight
            val height = with(LocalDensity.current) {
                // At large sizes rows can wrap and grow. Never constrain them to a guessed height.
                if (fontScale > 1.1f) preferred else {
                    val artworkRow = MusicRowGeometry.ARTWORK_SLOT.dp.roundToPx() + 2 * MusicRowGeometry.VERTICAL_PADDING.dp.roundToPx()
                    val rowHeight = maxOf(MusicRowGeometry.MIN_HEIGHT.dp.roundToPx(), artworkRow) + 1.dp.roundToPx()
                    fitDaybookHeading(available - DaybookBottomPadding.roundToPx(), preferred.roundToPx(),
                        72.dp.roundToPx()..144.dp.roundToPx(), rowHeight, DaybookDayHeight.roundToPx(), days).toDp()
                }
            }
            Column(Modifier.fillMaxSize()) {
                if (showHeading) DaybookHeading(tab, totalPlays, height, narrow)
                Box(Modifier.weight(1f).fillMaxWidth()) { content() }
            }
        }
        ListRowDivider()
        if (filters != null) {
            filters()
            ListRowDivider()
        }
        val largeText = LocalDensity.current.fontScale > 1.3f
        Row(Modifier.fillMaxWidth().selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
            HistoryTab.entries.forEach { choice ->
                val selected = choice == tab
                val weight = if (largeText) choice.label.length.toFloat() else 1f
                Box(Modifier.weight(weight).heightIn(min = Spacing.action)
                    .selectable(selected, role = Role.Tab) {
                        if (selected) list.requestScrollToItem(0) else onSelect(choice)
                    }, contentAlignment = Alignment.Center) {
                    Text(choice.label, Modifier.padding(vertical = 8.dp), textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.labelLarge.copy(fontSize = if (largeText) 13.sp else 14.sp),
                        color = if (selected) colors.primary else colors.onSurfaceVariant)
                    if (selected) Spacer(Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp)
                        .size(46.dp, 2.dp).background(colors.primary))
                }
            }
        }
    }
}

@Composable
private fun DaybookHeading(tab: HistoryTab, totalPlays: Long?, height: Dp, narrow: Boolean) {
    val scene = when (tab) {
        HistoryTab.RECENT -> R.drawable.playlist_drive
        HistoryTab.TOP -> R.drawable.playlist_waves
        HistoryTab.YEAR -> R.drawable.playlist_forest
        HistoryTab.MONTH -> R.drawable.playlist_peaks
    }
    val colors = MaterialTheme.colorScheme
    val canvas = colors.background
    Box(Modifier.fillMaxWidth().heightIn(min = height), contentAlignment = Alignment.BottomStart) {
        Image(painterResource(scene), contentDescription = null, modifier = Modifier.matchParentSize(),
            alignment = BiasAlignment(.36f, 0f), contentScale = ContentScale.Crop)
        Spacer(Modifier.matchParentSize()
            .background(Brush.horizontalGradient(0f to canvas.copy(alpha = .73f), .74f to Color.Transparent))
            .background(Brush.verticalGradient(0f to canvas.copy(alpha = .5f), .45f to Color.Transparent, 1f to canvas)))
        Column(Modifier.padding(start = Spacing.page, end = Spacing.page, bottom = if (height < 90.dp) 9.dp else 15.dp)) {
            Text("History", Modifier.semantics { heading() }, color = colors.onBackground,
                style = MaterialTheme.typography.headlineMedium.copy(fontSize = if (narrow) 27.sp else 32.sp,
                    lineHeight = 36.sp, letterSpacing = (-1.5).sp))
            if (totalPlays != null && totalPlays > 0) {
                Text(playCount(totalPlays), Modifier.padding(top = 5.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = colors.onBackground)
            } else if (tab != HistoryTab.RECENT) {
                // Don't move the heading as a different bucket loads.
                Spacer(Modifier.height(with(LocalDensity.current) { 16.8.sp.toDp() } + 5.dp))
            }
        }
    }
}

@Composable
internal fun DaybookStatus(text: String) {
    Column(Modifier.fillMaxSize().padding(horizontal = Spacing.page).semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally) {
        SpofifyIcon(SpofifyGlyph.History, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.outline)
        Text(text, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun playCount(value: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    val format = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    return "${format.format(value)} ${if (value == 1L) "play" else "plays"}"
}

/** A resumed Daybook follows the device's civil clock, including manual date and zone changes. */
@Composable
internal fun HistoryClockEffect(visible: Boolean, onChange: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val update by rememberUpdatedState(onChange)
    LifecycleResumeEffect(visible, context) {
        val receiver = if (visible) object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { update() }
        } else null
        if (receiver != null) {
            ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_DATE_CHANGED)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            update()
        }
        onPauseOrDispose { if (receiver != null) context.unregisterReceiver(receiver) }
    }
}
