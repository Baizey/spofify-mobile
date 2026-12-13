package dev.spofify.mobile.feature.personal

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.icu.text.DateTimePatternGenerator
import android.icu.text.SimpleDateFormat
import android.icu.util.GregorianCalendar
import android.icu.util.TimeZone
import android.icu.util.ULocale
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.feature.library.*
import dev.spofify.mobile.playback.*
import java.text.NumberFormat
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
    val selection = rememberSaveable(saver = historySelectionSaver) { MutableStateFlow(TopSelection(tab = HistoryTab.RECENT)) }
    val selected by selection.collectAsStateWithLifecycle()
    val verified = key(music) { music.historyDownloads.collectAsStateWithLifecycle(initialValue = null).value }
    val access = HistoryTrackAccess(workOffline, verified)
    val source = music.personal.calendarHistory
    HistoryTabs(selected.tab, onSelect = { selection.value = selection.value.changeTab(it, source.snapshot(selection.value).currentMonth) }) {
        if (selected.tab == HistoryTab.RECENT) RecentScreen(music.personal, loader, playback, navigate, access)
        else CalendarTop(source, selection, loader, visible, navigate, playback, access)
    }
}

@Composable
internal fun HistoryTabs(tab: HistoryTab, onSelect: (HistoryTab) -> Unit, content: @Composable () -> Unit) {
    val largeText = LocalDensity.current.fontScale > 1.3f
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = gutter, vertical = 6.dp),
            contentAlignment = Alignment.CenterStart) {
            Text("History", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        }
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            HistoryTab.entries.forEach { choice ->
                val selected = choice == tab
                val colors = MaterialTheme.colorScheme
                Box(Modifier.weight(if (largeText) choice.label.length + 2f else 1f).heightIn(min = 48.dp)
                    .selectable(selected, role = Role.Tab, onClick = { onSelect(choice) })
                    .padding(horizontal = 4.dp, vertical = 2.dp), contentAlignment = Alignment.Center) {
                    Text(choice.label, style = MaterialTheme.typography.labelLarge, maxLines = if (largeText) 2 else 1,
                        textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis,
                        color = if (selected) colors.primary else colors.onSurfaceVariant)
                    if (selected) Box(Modifier.align(Alignment.BottomCenter).width(48.dp).height(2.dp).background(colors.primary))
                }
            }
        }
        ListRowDivider()
        content()
    }
}

@Composable
private fun CalendarTop(
    source: CalendarHistorySource, selection: MutableStateFlow<TopSelection>, loader: ImageLoader,
    visible: Boolean, navigate: NavigateMusic, playback: AppPlayback?, access: HistoryTrackAccess,
) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LifecycleResumeEffect(source, visible, context) {
        val receiver = if (visible) object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { source.clockChanged() }
        } else null
        if (receiver != null) {
            ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_DATE_CHANGED)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            source.clockChanged()
        }
        onPauseOrDispose { if (receiver != null) context.unregisterReceiver(receiver) }
    }
    val view by remember(source, selection) { source.view(selection) }
        .collectAsStateWithLifecycle(initialValue = source.snapshot(selection.value))
    LaunchedEffect(source, selection, lifecycle, visible) {
        if (visible) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { source.watch(selection) }
    }
    CalendarTopContent(view, loader, choose = { selection.value = it }, navigate = navigate, playback = playback, access = access)
}

@Composable
internal fun CalendarTopContent(
    view: CalendarHistoryView, loader: ImageLoader, choose: (TopSelection) -> Unit,
    navigate: NavigateMusic, playback: AppPlayback? = null, access: HistoryTrackAccess = HistoryTrackAccess(),
) {
    val locale = LocalConfiguration.current.locales[0]
    val largeText = LocalDensity.current.fontScale > 1.3f
    val result = view.result
    val selected = view.selection
    val listState = key(selected.tab, view.period, selected.kind, view.timeZone) { rememberLazyListState() }
    val player = playback?.observeRows()
    var actionError by remember(result, playback, access) { mutableStateOf<String?>(null) }
    var rankSheet by remember(selected.tab) { mutableStateOf(false) }
    var dateSheet by remember(selected.tab) { mutableStateOf(false) }
    val trackIds = remember(result) { result?.takeIf { it.key.kind == HistoryTopKind.TRACKS }?.items.orEmpty().map { it.id } }
    Column(Modifier.fillMaxSize()) {
        TopToolbar(view, locale, step = { earlier -> view.currentMonth?.let { choose(selected.move(earlier, it)) } },
            openDate = { dateSheet = true }, openRank = { rankSheet = true })
        actionError?.let { HistoryStatus(it) }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, contentPadding = PaddingValues(bottom = 8.dp)) {
            when (view.status) {
                TopStatus.LOADING -> item("loading") {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 10.dp))
                }
                TopStatus.UNAVAILABLE -> item("unavailable") { HistoryStatus(if (result == null) "Top unavailable" else "Couldn’t update Top") }
                TopStatus.OFFLINE -> if (result == null) item("offline") { HistoryStatus("Top not available offline") }
                TopStatus.READY -> Unit
            }
            if (result != null) {
                if (result.items.isEmpty()) item("empty") {
                    HistoryStatus(when {
                        result.totalPlays != 0L -> "No ${selected.kind.wire} attributed"
                        result.key.period == null -> "Nothing played yet"
                        else -> "No plays in this period"
                    })
                }
                items(result.items, key = { "row:${result.key.kind.wire}:${it.id}" }) { row ->
                    RankedMusicRow(row, result, trackIds, loader, navigate, playback, access, player, largeText, notice = { actionError = it })
                }
            }
        }
    }
    if (rankSheet) RankSheet(selected.kind, onDismiss = { rankSheet = false }) {
        rankSheet = false
        choose(selected.copy(kind = it))
    }
    val current = view.currentMonth
    val period = view.period
    if (dateSheet && current != null && period != null) DateSheet(period, current, locale, onDismiss = { dateSheet = false }) {
        dateSheet = false
        choose(selected.choosePeriod(it, current))
    }
}

@Composable
private fun TopToolbar(view: CalendarHistoryView, locale: Locale, step: (Boolean) -> Unit, openDate: () -> Unit, openRank: () -> Unit) {
    val unit = view.selection.tab.calendarUnit
    val rank: @Composable () -> Unit = { RankTrigger(view.selection.kind, openRank) }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 6.dp)) {
        val stack = maxWidth < 350.dp && LocalDensity.current.fontScale > 1.25f || LocalDensity.current.fontScale > 1.5f
        if (unit == null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { rank() }
        else if (stack) Column {
            CalendarStepper(view, locale, Modifier.fillMaxWidth(), step, openDate)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { rank() }
        } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CalendarStepper(view, locale, Modifier.weight(1f), step, openDate)
            rank()
        }
    }
    ListRowDivider()
}

@Composable
private fun RankTrigger(kind: HistoryTopKind, openRank: () -> Unit) {
    OutlinedButton(openRank, Modifier.heightIn(min = 48.dp).widthIn(min = 100.dp)
        .semantics { contentDescription = "Rank by: ${kind.label()}" }, shape = SpofifySurfaces.control,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
        Text(kind.label())
        Spacer(Modifier.width(10.dp))
        SpofifyIcon(SpofifyGlyph.Down, null, Modifier.size(16.dp))
    }
}

@Composable
private fun CalendarStepper(view: CalendarHistoryView, locale: Locale, modifier: Modifier, step: (Boolean) -> Unit, openDate: () -> Unit) {
    val month = view.selection.tab == HistoryTab.MONTH
    val unit = if (month) "month" else "year"
    val title = remember(view.period, locale, month) { view.period?.label(locale) ?: if (month) "This month" else "This year" }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        PeriodStep(true, "Previous $unit", view.canGoEarlier) { step(true) }
        TextButton(openDate, Modifier.weight(1f).heightIn(min = 48.dp), enabled = view.period != null,
            contentPadding = PaddingValues(vertical = 4.dp)) {
            Text(title, Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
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
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(SpofifySurfaces.control)
                    .background(if (active) colors.primary.copy(alpha = .14f) else colors.surface)
                    .selectable(active, role = Role.RadioButton, onClick = { choose(kind) })
                    .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(kind.label(), Modifier.weight(1f), color = if (active) colors.primary else colors.onSurface)
                    if (active) SpofifyIcon(SpofifyGlyph.Check, null, tint = colors.primary)
                }
                if (!active && kind != HistoryTopKind.GENRES) ListRowDivider(Modifier.padding(horizontal = 8.dp))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DateSheet(period: HistoryPeriod, currentMonth: HistoryPeriod, locale: Locale, onDismiss: () -> Unit, choose: (HistoryPeriod) -> Unit) {
    var year by remember { mutableStateOf(period.year.toString()) }
    var month by remember { mutableIntStateOf(period.month ?: 1) }
    val pickedYear = year.toIntOrNull()?.takeIf { it in 1..currentMonth.year }
    val monthMode = period.month != null
    val latestMonth = if (pickedYear == currentMonth.year) requireNotNull(currentMonth.month) else 12
    val valid = pickedYear != null && (!monthMode || month <= latestMonth)
    SpofifySheet(onDismiss) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(start = gutter, end = gutter, bottom = 12.dp)) {
            SheetHeading(if (monthMode) "Choose month" else "Choose year")
            OutlinedTextField(year, { text ->
                year = text.mapNotNull { it.digitToIntOrNull() }.take(4).joinToString("")
                if (year.toIntOrNull() == currentMonth.year) month = minOf(month, requireNotNull(currentMonth.month))
            }, Modifier.fillMaxWidth(), label = { Text("Year") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            if (monthMode) {
                FlowRow(Modifier.padding(top = 8.dp).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (candidate in 1..12) FilterChip(selected = candidate == month, onClick = { month = candidate },
                        label = { Text(remember(candidate, locale) { HistoryPeriod(2000, candidate).label(locale, "MMM") }) },
                        enabled = pickedYear != null && candidate <= latestMonth, modifier = Modifier.heightIn(min = 48.dp))
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
                TextButton(onDismiss) { Text("Cancel") }
                Button(onClick = { pickedYear?.let { choose(HistoryPeriod(it, month.takeIf { monthMode })) } }, enabled = valid) { Text("Done") }
            }
        }
    }
}

@Composable
private fun HistoryStatus(text: String) {
    Text(text, Modifier.padding(horizontal = gutter, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun RankedMusicRow(
    row: HistoryTopRow, result: HistoryTopResult, trackIds: List<String>, loader: ImageLoader,
    navigate: NavigateMusic, playback: AppPlayback?, access: HistoryTrackAccess, player: RowPlayback?,
    largeText: Boolean, rowGutter: Int = MusicRowGeometry.EDGE_GUTTER, notice: (String?) -> Unit,
) {
    val locale = LocalConfiguration.current.locales[0]
    val count = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val plays = "${count.format(row.plays)} ${if (row.plays == 1L) "play" else "plays"}"
    val item = row.item
    if (item != null && !row.metadataMissing) {
        val isTrack = item.kind == MusicKind.TRACK
        val details = { navigate(MusicDestination.Detail(item.kind, item.id)) }
        val playable = isTrack && access.canPlay(row.id, item.hasAudio, player)
        val open: () -> Unit = if (isTrack) ({
            playHistoryTrack(row.id, item.hasAudio, trackIds, playback, details, notice, access, player)
        }) else details
        fun queue(next: Boolean) {
            if (access.canPlay(row.id, item.hasAudio, playback?.presentation?.forRows())) {
                notice(if (playback?.queueTrack(PlaybackTrackReference(row.id), next = next) == true) null
                    else PLAYBACK_ACTION_UNAVAILABLE)
            }
        }
        MusicRow(item.copy(name = row.name), loader, gutter = rowGutter, availability = plays, onNavigate = navigate,
            availabilityNote = if (isTrack) access.badge(row.id) else null, stackAvailability = largeText,
            cover = TrackCoverPreference.Retained(access.workOffline || player?.requiresDownloadedRecording == true),
            onQueue = if (playable) ({ queue(false) }) else null,
            onPlayNext = if (playable) ({ queue(true) }) else null,
            onMenuPlay = open.takeIf { playable },
            menuBinding = playback to result, gestureBinding = playback to personalGestureBinding(result, null, player),
            onOpen = open)
    } else HistoryFact(row.id, row.name.ifBlank { if (row.metadataMissing) "Music unavailable" else "Unknown title" },
        plays, result.key.kind.musicKind, stackAvailability = largeText)
}

@Composable
private fun HistoryFact(id: String, name: String, plays: String, kind: MusicKind?, stackAvailability: Boolean) {
    val cue = currentTrackCue(kind, id)
    Row(Modifier.fillMaxWidth().trackRowCue(cue).heightIn(min = MusicRowGeometry.MIN_HEIGHT.dp)
        .padding(horizontal = gutter, vertical = MusicRowGeometry.VERTICAL_PADDING.dp), verticalAlignment = Alignment.CenterVertically) {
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
            Text(name, it, color = cue.titleColor(), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
        }
        val count: @Composable (Modifier) -> Unit = {
            Text(plays, it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (stackAvailability) Column(Modifier.weight(1f)) {
            title(Modifier)
            count(Modifier)
        } else {
            title(Modifier.weight(1f))
            count(Modifier.padding(start = 8.dp, end = MusicRowGeometry.ACTION_SLOT.dp))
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
