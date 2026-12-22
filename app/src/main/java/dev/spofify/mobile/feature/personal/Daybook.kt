package dev.spofify.mobile.feature.personal

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.TextAutoSize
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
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
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.spofify.mobile.R
import dev.spofify.mobile.designsystem.ListRowDivider
import dev.spofify.mobile.designsystem.Spacing
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.feature.library.HorizonEasing
import dev.spofify.mobile.feature.library.HorizonState
import dev.spofify.mobile.feature.library.MusicRowGeometry
import dev.spofify.mobile.feature.library.rememberHorizon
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

/** One Horizon and one pair of targets, even when the visible list or ranking changes. */
@Composable
internal fun Daybook(
    tab: HistoryTab, list: LazyListState, showRecent: (Boolean) -> Unit,
    totalPlays: Long?, days: List<LocalDate>?, filters: @Composable (Boolean) -> Unit,
    content: @Composable () -> Unit,
) {
    val recent = tab == HistoryTab.RECENT
    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        val horizon = rememberHorizon(list, maxHeight, reverseLayout = true)
        val short = maxHeight < 232.dp
        val available = constraints.maxHeight
        val height = with(LocalDensity.current) {
            val preferred = if (recent) 80.dp else 107.dp
            // Only extend the scenery below the fixed controls to fit whole rows.
            if (fontScale > 1.1f || horizon.constrained) preferred else {
                val artwork = MusicRowGeometry.ARTWORK_SLOT.dp.roundToPx() + 2 * MusicRowGeometry.VERTICAL_PADDING.dp.roundToPx()
                val row = maxOf(MusicRowGeometry.MIN_HEIGHT.dp.roundToPx(), artwork) + 1.dp.roundToPx()
                val toolbar = if (recent) 0 else DaybookToolbarHeight.roundToPx() + 1.dp.roundToPx()
                // Recent may need to fit a day heading as well as a track at the upper edge.
                val min = (preferred - 4.dp).roundToPx()
                val range = if (recent) 72.dp.roundToPx()..144.dp.roundToPx() else min..(min + row)
                fitDaybookHeading(available - toolbar - DaybookBottomPadding.roundToPx(), preferred.roundToPx(),
                    range, row, DaybookDayHeight.roundToPx(), days).toDp()
            }
        }
        val select: (Boolean) -> Unit = { requested ->
            if (requested != recent) showRecent(requested) else {
                list.requestScrollToItem(0)
                if (!horizon.constrained) horizon.folded = false
            }
        }
        // Keep the title and both targets stationary. Only the filters may scroll sideways.
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val headerWidth = maxOf(284.dp * scale, maxWidth * .45f)
        val filterWidth = 344.dp * scale
        val controlsWidth = maxOf(maxWidth, filterWidth)
        val sideBySide = short && maxWidth >= headerWidth + filterWidth
        val stackedToolbar = DaybookToolbarHeight + Spacing.target
        val roomForResults = MusicRowGeometry.MIN_HEIGHT.dp + DaybookBottomPadding + 1.dp
        val singleRow = horizon.constrained || maxHeight < height + stackedToolbar + roomForResults
        Column(Modifier.fillMaxSize()) {
            if (sideBySide) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(headerWidth)) { DaybookHeading(tab, totalPlays, height, horizon, short, select) }
                    if (!recent) Box(Modifier.weight(1f)) { filters(true) }
                }
            } else {
                DaybookHeading(tab, totalPlays, height, horizon, short, select)
                if (!recent) {
                    if (singleRow) {
                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                            Box(Modifier.width(controlsWidth)) { filters(true) }
                        }
                    } else filters(false)
                }
            }
            if (!recent) ListRowDivider()
            Box(Modifier.weight(1f).fillMaxWidth().nestedScroll(horizon)) { content() }
        }
    }
}

internal val DaybookToolbarHeight = 60.dp

@Composable
private fun DaybookHeading(
    tab: HistoryTab, totalPlays: Long?, height: Dp, horizon: HorizonState, short: Boolean, select: (Boolean) -> Unit,
) {
    val scene = when (tab) {
        HistoryTab.RECENT -> R.drawable.playlist_drive
        HistoryTab.TOP -> R.drawable.playlist_waves
        HistoryTab.YEAR -> R.drawable.playlist_forest
        HistoryTab.MONTH -> R.drawable.playlist_peaks
    }
    val folded = horizon.folded || short
    val canvas = MaterialTheme.colorScheme.background
    val bannerHeight by animateDpAsState(if (folded) Spacing.target else height,
        tween(220, easing = HorizonEasing), label = "History scenery")
    // Never center this row in the banner: only Top has a play count beneath it.
    val inset by animateDpAsState(if (folded) 0.dp else 24.dp,
        tween(220, easing = HorizonEasing), label = "History controls")
    BoxWithConstraints(Modifier.fillMaxWidth().heightIn(min = bannerHeight)) {
        Image(painterResource(scene), contentDescription = null, modifier = Modifier.matchParentSize(),
            alignment = BiasAlignment(.36f, 0f), contentScale = ContentScale.Crop)
        Spacer(Modifier.matchParentSize()
            .background(Brush.horizontalGradient(0f to canvas.copy(alpha = .73f), .74f to Color.Transparent))
            .background(Brush.verticalGradient(0f to canvas.copy(alpha = .5f), .45f to Color.Transparent, 1f to canvas))
            .background(if (folded) Color.Black.copy(alpha = .46f) else Color.Transparent))
        val compact = maxWidth < 380.dp
        val start = if (compact) 12.dp else Spacing.page
        val switchWidth = minOf(maxWidth * .54f, maxOf(156.dp, with(LocalDensity.current) { 14.sp.toDp() * 7.4f + 36.dp }))
        Column(Modifier.padding(start = start, end = if (compact) 8.dp else 16.dp, top = inset)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val toggle = !short && (folded || horizon.constrained)
                val action = if (!toggle) Modifier else Modifier.clickable(role = Role.Button,
                    onClickLabel = if (folded) "Expand History" else "Collapse History") { horizon.folded = !folded }
                Row(Modifier.weight(1f).heightIn(min = Spacing.target).then(action),
                    verticalAlignment = Alignment.CenterVertically) {
                    val size = when { folded -> 20; compact -> 27; else -> 32 }
                    Text("History", Modifier.weight(1f, fill = false).semantics { heading() },
                        style = MaterialTheme.typography.headlineMedium.copy(lineHeight = 1.12.em,
                            letterSpacing = if (folded) (-.7).sp else (-1.5).sp),
                        fontWeight = FontWeight.Bold, maxLines = 1, color = Color.White,
                        autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = size.sp))
                    if (toggle) SpofifyIcon(if (folded) SpofifyGlyph.Down else SpofifyGlyph.Up, null,
                        Modifier.padding(start = 6.dp).size(20.dp), Color.White)
                }
                DaybookSelector(tab == HistoryTab.RECENT, switchWidth, select)
            }
            if (!folded && totalPlays != null && totalPlays > 0) {
                Text(playCount(totalPlays), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = Color.White)
            }
        }
    }
}

@Composable
private fun DaybookSelector(recent: Boolean, width: Dp, select: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.width(width)) {
        Spacer(Modifier.matchParentSize().padding(vertical = 3.dp).background(Color.Black.copy(alpha = .72f), CircleShape))
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp).selectableGroup()) {
            for (choice in listOf(HistoryTab.RECENT, HistoryTab.TOP)) {
                val selected = recent == (choice == HistoryTab.RECENT)
                Box(Modifier.weight(1f).height(Spacing.target).clip(CircleShape)
                    .selectable(selected, role = Role.Tab) { select(choice == HistoryTab.RECENT) },
                    contentAlignment = Alignment.Center) {
                    if (selected) Spacer(Modifier.matchParentSize().padding(vertical = 7.dp).background(colors.primary, CircleShape))
                    Text(choice.label, Modifier.padding(horizontal = 5.dp), style = MaterialTheme.typography.labelLarge.copy(lineHeight = 1.2.em),
                        autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 14.sp),
                        fontWeight = FontWeight.SemiBold, maxLines = 1, color = if (selected) colors.onPrimary else Color.White)
                }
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
