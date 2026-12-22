package dev.spofify.mobile.feature.personal

import android.icu.text.DateTimePatternGenerator
import android.icu.text.SimpleDateFormat
import android.icu.util.GregorianCalendar
import android.icu.util.TimeZone
import android.icu.util.ULocale
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.feature.library.*
import dev.spofify.mobile.playback.*
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow

private val gutter get() = MusicRowGeometry.EDGE_GUTTER.dp
internal val historySelectionSaver = Saver<MutableStateFlow<TopSelection>, Any>(
    save = { state -> state.value.let { arrayListOf(it.tab.name, it.unit.name, it.kind.name, it.fixedPeriod?.year ?: 0, it.fixedPeriod?.month ?: 0) } },
    restore = { value -> restoreTopSelection(value)?.let { MutableStateFlow(it) } },
)

private fun restoreTopSelection(value: Any): TopSelection? {
    val fields = (value as? List<*>)?.takeIf { it.size == 5 } ?: return null
    val tab = HistoryTab.entries.firstOrNull { it.name == fields[0] } ?: return null
    if (tab == HistoryTab.RECENT) return null
    val unit = HistoryUnit.entries.firstOrNull { it.name == fields[1] } ?: return null
    val kind = HistoryTopKind.entries.firstOrNull { it.name == fields[2] } ?: return null
    val year = fields[3] as? Int ?: return null
    val month = fields[4] as? Int ?: return null
    if (year == 0 && month != 0) return null
    return runCatching {
        TopSelection(tab, unit, if (year == 0) null else HistoryPeriod(year, month.takeUnless { it == 0 }), kind)
    }.getOrNull()
}

@Composable
internal fun HistoryScreen(
    music: AccountMusic, loader: ImageLoader, playback: AppPlayback?, workOffline: Boolean, visible: Boolean, navigate: NavigateMusic,
) {
    var recent by rememberSaveable { mutableStateOf(true) }
    val selection = rememberSaveable(saver = historySelectionSaver) { MutableStateFlow(TopSelection(tab = HistoryTab.MONTH)) }
    val access = HistoryTrackAccess(workOffline, music.observeVerifiedDownloads())
    val source = music.personal.calendarHistory
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val watchRanking = visible && !recent
    CivilClockEffect(watchRanking, source::clockChanged)
    val view by key(source, selection) {
        val initial = remember { source.snapshot(selection.value) }
        remember { source.view(selection) }.collectAsStateWithLifecycle(initial)
    }
    LaunchedEffect(source, selection, lifecycle, watchRanking) {
        if (watchRanking) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { source.watch(selection) }
    }
    HistoryContent(view, loader, music.personal, recent, showRecent = { recent = it }, choose = { selection.value = it },
        navigate = navigate, playback = playback, access = access, visible = visible)
}

@Composable
internal fun HistoryContent(
    view: CalendarHistoryView, loader: ImageLoader, personal: LivePersonal, recent: Boolean, showRecent: (Boolean) -> Unit,
    choose: (TopSelection) -> Unit, navigate: NavigateMusic, playback: AppPlayback? = null,
    access: HistoryTrackAccess = HistoryTrackAccess(), visible: Boolean = true,
) {
    val selected = view.selection
    val log = if (recent) rememberRecentDaybook(personal, visible) else null
    val days = remember(log?.rows) { log?.rows?.map { it.day } }
    val recentList = rememberDaybookList(log?.rows?.firstOrNull()?.entry?.track?.id)
    val rankedList = key(selected.tab, view.period, selected.kind, view.timeZone) {
        rememberDaybookList(view.result?.items?.firstOrNull()?.id)
    }
    val locale = LocalConfiguration.current.locales[0]
    var sheet by rememberSaveable(recent, selected.tab) { mutableStateOf<HistorySheet?>(null) }
    Daybook(if (recent) HistoryTab.RECENT else selected.tab, if (recent) recentList else rankedList, showRecent,
        totalPlays = if (recent) null else view.result?.totalPlays, days = days,
        filters = { singleRow ->
            TopToolbar(view, locale, singleRow,
                step = { earlier -> view.currentMonth?.let { choose(selected.move(earlier, it)) } },
                openDate = { sheet = HistorySheet.PERIOD }, openRank = { sheet = HistorySheet.RANK })
        }) {
        if (log != null) RecentContent(log, recentList, personal, loader, playback, navigate, access)
        else RankedContent(view, rankedList, loader, personal, navigate, playback, access)
    }
    when (sheet) {
        HistorySheet.RANK -> RankSheet(selected.kind, onDismiss = { sheet = null }) {
            sheet = null
            choose(selected.copy(kind = it))
        }
        HistorySheet.PERIOD -> view.currentMonth?.let { current ->
            DateSheet(selected, current, locale, onDismiss = { sheet = null }) {
                sheet = null
                choose(it)
            }
        }
        null -> Unit
    }
}

private enum class HistorySheet { PERIOD, RANK }

@Composable
private fun RankedContent(
    view: CalendarHistoryView, listState: LazyListState, loader: ImageLoader, personal: LivePersonal,
    navigate: NavigateMusic, playback: AppPlayback?, access: HistoryTrackAccess,
) {
    val largeText = LocalDensity.current.fontScale > 1.3f
    val result = view.result
    val selected = view.selection
    val player = playback?.observeRows()
    val notice = LocalActionNotice.current
    val trackIds = remember(result) { result?.takeIf { it.key.kind == HistoryTopKind.TRACKS }?.items.orEmpty().map { it.id } }
    var song by remember(personal, selected) { mutableStateOf<MusicItem?>(null) }
    Column(Modifier.fillMaxSize()) {
        when {
            result == null && view.status == TopStatus.OFFLINE -> DaybookStatus("Top not available offline")
            result == null && view.status == TopStatus.UNAVAILABLE -> DaybookStatus("Top unavailable")
            else -> Column(Modifier.padding(horizontal = gutter)) {
                PersonalStatus(view.status == TopStatus.LOADING, "Couldn’t update Top".takeIf { view.status == TopStatus.UNAVAILABLE })
            }
        }
        if (result != null && result.items.isEmpty()) {
            DaybookStatus(when {
                result.totalPlays != 0L -> "No ${selected.kind.wire} attributed"
                result.key.period == null -> "Nothing played yet"
                else -> "No plays in this period"
            })
        } else if (result != null) {
            // The response is already in rank and playback order. Only reverse the visual axis.
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, reverseLayout = true,
                contentPadding = PaddingValues(bottom = DaybookBottomPadding)) {
                itemsIndexed(result.items, key = { _, row -> "row:${result.key.kind.wire}:${row.id}" }) { index, row ->
                    RankedMusicRow(row, result, trackIds, loader, navigate, playback, access, player, largeText,
                        rank = index + 1, notice = notice, onMore = { song = it })
                }
            }
        }
    }
    song?.let { RankedSongActions(personal, it, result, loader, playback, access, navigate) { song = null } }
}

@Composable
private fun TopToolbar(view: CalendarHistoryView, locale: Locale, singleRow: Boolean, step: (Boolean) -> Unit,
    openDate: () -> Unit, openRank: () -> Unit) {
    val spacing = if (singleRow) 0.dp else (DaybookToolbarHeight - Spacing.target) / 2
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = spacing)) {
        val narrow = maxWidth < 400.dp
        val inset = if (narrow) 6.dp else 12.dp
        val density = LocalDensity.current
        // Reserve the longest labels at their actual text sizes (Android scales sp nonlinearly).
        val kindWidth = with(density) { 14.sp.toDp() * 4.25f } + 32.dp // seven mono glyphs, chevron and gap
        val rankWidth = maxOf(if (narrow) 94.dp else 115.dp, kindWidth)
        val dateWidth = maxWidth - inset * 2 - rankWidth - Spacing.target * 2
        val stack = !singleRow && view.selection.tab.calendarUnit != null && dateWidth < with(density) { 12.5.sp.toDp() * 8.8f }
        Column(Modifier.fillMaxWidth().padding(horizontal = inset)) {
            if (stack) CalendarStepper(view, locale, Modifier.fillMaxWidth(), step, openDate)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                when {
                    view.selection.tab.calendarUnit == null -> TextButton(openDate, Modifier.weight(1f).heightIn(min = Spacing.target),
                        enabled = view.currentMonth != null) {
                        Text("All time", style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp))
                        SpofifyIcon(SpofifyGlyph.Down, null, Modifier.padding(start = 6.dp).size(15.dp))
                    }
                    stack -> Spacer(Modifier.weight(1f))
                    else -> CalendarStepper(view, locale, Modifier.weight(1f), step, openDate)
                }
                RankTrigger(view.selection.kind, rankWidth, openRank)
            }
        }
    }
}

@Composable
private fun RankTrigger(kind: HistoryTopKind, width: Dp, openRank: () -> Unit) {
    Button(openRank, Modifier.heightIn(min = Spacing.target).width(width)
        .semantics { contentDescription = "Rank by: ${kind.label()}" }, shape = SpofifySurfaces.control,
        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurface), contentPadding = PaddingValues(0.dp)) {
        Text(kind.label(), style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp))
        Spacer(Modifier.width(if (width < 115.dp) 6.dp else 10.dp))
        SpofifyIcon(SpofifyGlyph.Down, null, Modifier.size(15.dp))
    }
}

@Composable
private fun CalendarStepper(view: CalendarHistoryView, locale: Locale, modifier: Modifier, step: (Boolean) -> Unit, openDate: () -> Unit) {
    val month = view.selection.tab == HistoryTab.MONTH
    val unit = if (month) "month" else "year"
    val title = remember(view.period, locale, month) { view.period?.label(locale) ?: if (month) "This month" else "This year" }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        PeriodStep(true, "Previous $unit", view.canGoEarlier) { step(true) }
        BoxWithConstraints(Modifier.weight(1f)) {
            val tight = maxWidth < with(LocalDensity.current) { 14.sp.toDp() * 8.5f } + 21.dp
            TextButton(openDate, Modifier.fillMaxWidth().heightIn(min = Spacing.target)
                .semantics { contentDescription = "Choose $unit: $title" }, enabled = view.period != null,
                contentPadding = PaddingValues(vertical = 4.dp)) {
                Text(title, Modifier.weight(1f, fill = false).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.labelLarge.copy(fontSize = if (tight) 12.5.sp else 14.sp,
                        letterSpacing = (-.5).sp), textAlign = TextAlign.Center)
                if (!tight) SpofifyIcon(SpofifyGlyph.Down, null, Modifier.padding(start = 6.dp).size(15.dp))
            }
        }
        PeriodStep(false, "Next $unit", view.canGoLater) { step(false) }
    }
}

@Composable
private fun PeriodStep(earlier: Boolean, description: String, enabled: Boolean, onClick: () -> Unit) {
    val pointsLeft = earlier != (LocalLayoutDirection.current == LayoutDirection.Rtl)
    IconButton(onClick, Modifier.size(48.dp).semantics { contentDescription = description }, enabled = enabled) {
        SpofifyIcon(SpofifyGlyph.Down, null, Modifier.rotate(if (pointsLeft) 90f else -90f))
    }
}

@Composable
private fun RankSheet(selectedKind: HistoryTopKind, onDismiss: () -> Unit, choose: (HistoryTopKind) -> Unit) {
    SpofifySheet(onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = gutter, end = gutter, bottom = 16.dp)
            .selectableGroup()) {
            SheetHeading("Rank by")
            HistoryTopKind.entries.forEach { kind ->
                val active = kind == selectedKind
                val colors = MaterialTheme.colorScheme
                Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).clip(SpofifySurfaces.control)
                    .background(if (active) colors.primary.copy(alpha = .14f) else colors.surface)
                    .selectable(active, role = Role.RadioButton, onClick = { choose(kind) })
                    .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(kind.label(), Modifier.weight(1f), color = if (active) colors.primary else colors.onSurface)
                    if (active) SpofifyIcon(SpofifyGlyph.Check, null, tint = colors.primary)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DateSheet(selection: TopSelection, currentMonth: HistoryPeriod, locale: Locale,
    onDismiss: () -> Unit, choose: (TopSelection) -> Unit) {
    val period = selection.period(currentMonth)
    var range by rememberSaveable { mutableStateOf(selection.tab) }
    var year by rememberSaveable { mutableStateOf(period.year.toString()) }
    var month by rememberSaveable { mutableIntStateOf(period.month ?: if (period.year == currentMonth.year) requireNotNull(currentMonth.month) else 12) }
    val pickedYear = year.toIntOrNull()?.takeIf { it in 1..currentMonth.year }
    val monthMode = range == HistoryTab.MONTH
    val latestMonth = if (pickedYear == currentMonth.year) requireNotNull(currentMonth.month) else 12
    val valid = range == HistoryTab.TOP || pickedYear != null && (!monthMode || month <= latestMonth)
    fun changeYear(text: String) {
        year = text.mapNotNull { it.digitToIntOrNull() }.take(4).joinToString("")
        if (year.toIntOrNull() == currentMonth.year) month = minOf(month, requireNotNull(currentMonth.month))
    }
    SpofifySheet(onDismiss) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(start = gutter, end = gutter, bottom = 12.dp)) {
            SheetHeading("Period")
            val colors = MaterialTheme.colorScheme
            Row(Modifier.fillMaxWidth().padding(bottom = 12.dp).selectableGroup()
                .background(colors.background, SpofifySurfaces.control).padding(4.dp)) {
                for (choice in listOf(HistoryTab.TOP, HistoryTab.YEAR, HistoryTab.MONTH)) {
                    val active = choice == range
                    Box(Modifier.weight(1f).heightIn(min = Spacing.target).clip(SpofifySurfaces.control)
                        .background(if (active) colors.primary.copy(alpha = .14f) else Color.Transparent)
                        .selectable(active, role = Role.RadioButton) { range = choice }, contentAlignment = Alignment.Center) {
                        Text(if (choice == HistoryTab.TOP) "All time" else choice.label, textAlign = TextAlign.Center,
                            color = if (active) colors.primary else colors.onSurface, style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
            if (range != HistoryTab.TOP) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    PeriodStep(true, "Previous year", pickedYear != null && pickedYear > 1) {
                        pickedYear?.let { changeYear((it - 1).toString()) }
                    }
                    OutlinedTextField(year, ::changeYear, Modifier.weight(1f), label = { Text("Calendar year") }, singleLine = true,
                        isError = year.isNotEmpty() && pickedYear == null, shape = SpofifySurfaces.control,
                        textStyle = MaterialTheme.typography.titleMedium.copy(textAlign = TextAlign.Center),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    PeriodStep(false, "Next year", pickedYear != null && pickedYear < currentMonth.year) {
                        pickedYear?.let { changeYear((it + 1).toString()) }
                    }
                }
            }
            if (monthMode) {
                FlowRow(Modifier.fillMaxWidth().padding(top = 14.dp).selectableGroup(), maxItemsInEachRow = 3,
                    horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    for (candidate in 1..12) {
                        val enabled = pickedYear != null && candidate <= latestMonth
                        val active = candidate == month
                        val label = remember(candidate, locale) { HistoryPeriod(2000, candidate).label(locale, "MMM") }
                        Box(Modifier.weight(1f).heightIn(min = Spacing.target).clip(SpofifySurfaces.control)
                            .background(if (active && enabled) colors.primary else colors.surfaceVariant)
                            .selectable(active, enabled, role = Role.RadioButton, onClick = { month = candidate })
                            .padding(4.dp), contentAlignment = Alignment.Center) {
                            Text(label, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = when {
                                    !enabled -> colors.onSurface.copy(alpha = .38f)
                                    active -> colors.onPrimary
                                    else -> colors.onSurface
                                })
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onDismiss, Modifier.weight(1f).heightIn(min = Spacing.target)) { Text("Cancel") }
                Button(onClick = {
                    val next = selection.changeTab(range, currentMonth)
                    if (range == HistoryTab.TOP) choose(next)
                    else pickedYear?.let { choose(next.choosePeriod(HistoryPeriod(it, month.takeIf { monthMode }), currentMonth)) }
                },
                    modifier = Modifier.weight(1f).heightIn(min = Spacing.target), enabled = valid) { Text("Done") }
            }
        }
    }
}

@Composable
internal fun RankedSongActions(
    personal: LivePersonal?, selection: MusicItem, result: HistoryTopResult?, loader: ImageLoader,
    playback: AppPlayback?, access: HistoryTrackAccess, navigate: NavigateMusic, onDismiss: () -> Unit,
) {
    val rows = result?.takeIf { it.key.kind == HistoryTopKind.TRACKS }?.items.orEmpty()
    val row = rows.firstOrNull { it.id == selection.id }
    HistorySongActions(personal, selection, row?.item, row?.metadataMissing == true, rows.map { it.id },
        loader, playback, access, navigate, onDismiss)
}

@Composable
internal fun RankedMusicRow(
    row: HistoryTopRow, result: HistoryTopResult, trackIds: List<String>, loader: ImageLoader,
    navigate: NavigateMusic, playback: AppPlayback?, access: HistoryTrackAccess, player: RowPlayback?,
    largeText: Boolean, rank: Int? = null, notice: (String?) -> Unit, onMore: (MusicItem) -> Unit,
) {
    val plays = playCount(row.plays)
    val stack = largeText || plays.length > 13
    val item = row.item?.copy(name = row.name)
    if (item != null && !row.metadataMissing) {
        val isTrack = item.kind == MusicKind.TRACK
        val details = { navigate(MusicDestination.Detail(item.kind, item.id)) }
        val queueable = isTrack && access.canQueue(item.id, item.hasAudio, player)
        val open: () -> Unit = if (isTrack) ({
            playHistoryTrack(item, trackIds, playback, details, notice, access, player)
        }) else details
        MusicRow(item, loader, rank = rank, availability = plays, onNavigate = navigate,
            availabilityNote = if (isTrack) access.badge(row.id) else null, stackAvailability = stack,
            cover = TrackCoverPreference.Retained(access.workOffline || player?.requiresDownloadedRecording == true),
            onQueue = if (queueable) ({ queueHistoryTrack(item, playback, access, notice) }) else null,
            onMore = if (isTrack) ({ onMore(item) }) else null,
            menuBinding = playback to result, gestureBinding = playback to personalGestureBinding(result, null, player),
            onOpen = open)
    } else HistoryFact(row.id, row.name.ifBlank { if (row.metadataMissing) "Music unavailable" else "Unknown title" },
        plays, result.key.kind.musicKind, stack, rank)
}

@Composable
private fun HistoryFact(id: String, name: String, plays: String, kind: MusicKind?, stackAvailability: Boolean, rank: Int?) {
    val cue = currentTrackCue(kind, id)
    val highlight = if (cue != TrackRowCue.NONE) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = .11f)) else Modifier
    Row(Modifier.fillMaxWidth().then(highlight).trackRowCue(cue).heightIn(min = MusicRowGeometry.MIN_HEIGHT.dp)
        .padding(start = if (rank == null) gutter else MusicRowGeometry.RANK_GUTTER.dp, end = gutter)
        .padding(vertical = MusicRowGeometry.VERTICAL_PADDING.dp), verticalAlignment = Alignment.CenterVertically) {
        if (rank != null) MusicRank(rank)
        if (kind != null) {
            val glyph = when (kind) {
                MusicKind.TRACK -> SpofifyGlyph.Note
                MusicKind.ALBUM -> SpofifyGlyph.Album
                MusicKind.ARTIST -> SpofifyGlyph.Artist
            }
            Box(Modifier.size(MusicRowGeometry.ARTWORK_SLOT.dp)
                .clip(if (kind == MusicKind.ARTIST) CircleShape else SpofifySurfaces.artwork)
                .background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                SpofifyIcon(glyph, null, Modifier.size(22.dp), MaterialTheme.colorScheme.onSurfaceVariant)
                TrackArtworkCue(cue, Modifier.align(Alignment.BottomEnd))
            }
            Spacer(Modifier.width(MusicRowGeometry().identityGap.dp))
        }
        val title: @Composable (Modifier) -> Unit = {
            Text(name, it, color = cue.titleColor(), maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
        }
        val count: @Composable (Modifier) -> Unit = {
            Text(plays, it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (stackAvailability) Column(Modifier.weight(1f)) {
            title(Modifier)
            count(Modifier)
        } else {
            title(Modifier.weight(1f))
            count(Modifier.padding(start = 8.dp, end = if (kind == null) 8.dp else MusicRowGeometry.ACTION_SLOT.dp))
        }
    }
    ListRowDivider()
}

internal fun HistoryPeriod.label(locale: Locale, skeleton: String = if (month == null) "y" else "yMMMM"): String {
    val calendarLocale = ULocale.forLocale(locale).setKeywordValue("calendar", "gregorian")
    val pattern = DateTimePatternGenerator.getInstance(calendarLocale).getBestPattern(skeleton)
    // Periods are proleptic civil dates. Do not shift them by a zone or apply ICU's historical Julian cutover.
    val civilCalendar = GregorianCalendar(TimeZone.getTimeZone("UTC"), calendarLocale).apply {
        gregorianChange = Date(Long.MIN_VALUE)
    }
    return SimpleDateFormat(pattern, calendarLocale).apply { calendar = civilCalendar }
        .format(Date.from(firstDay.atStartOfDay(ZoneOffset.UTC).toInstant()))
}

private fun HistoryTopKind.label() = when (this) {
    HistoryTopKind.TRACKS -> "Tracks"
    HistoryTopKind.ARTISTS -> "Artists"
    HistoryTopKind.ALBUMS -> "Albums"
    HistoryTopKind.GENRES -> "Genres"
}
