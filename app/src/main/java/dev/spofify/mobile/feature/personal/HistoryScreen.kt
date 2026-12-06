package dev.spofify.mobile.feature.personal

import android.icu.text.DateTimePatternGenerator
import android.icu.text.SimpleDateFormat
import android.icu.util.TimeZone
import android.icu.util.ULocale
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.designsystem.ListRowDivider
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.designsystem.SpofifySurfaces
import dev.spofify.mobile.feature.library.*
import dev.spofify.mobile.playback.*
import java.text.NumberFormat
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

private val gutter get() = MusicRowGeometry.EDGE_GUTTER.dp
private val selectionSaver = listSaver<MutableStateFlow<TopSelection>, Any>(
    save = { state -> state.value.let { listOf(it.unit.name, it.kind.name, it.fixedPeriod?.year ?: 0, it.fixedPeriod?.month ?: 0) } },
    restore = {
        val year = it[2] as Int
        val month = (it[3] as Int).takeUnless { value -> value == 0 }
        MutableStateFlow(TopSelection(HistoryUnit.valueOf(it[0] as String),
            if (year == 0) null else HistoryPeriod(year, month), HistoryTopKind.valueOf(it[1] as String)))
    },
)

@Composable
internal fun HistoryScreen(
    music: AccountMusic, loader: ImageLoader, playback: AppPlayback?, workOffline: Boolean, visible: Boolean, navigate: NavigateMusic,
) {
    var top by rememberSaveable { mutableStateOf(false) }
    val selection = rememberSaveable(saver = selectionSaver) { MutableStateFlow(TopSelection()) }
    val verified = key(music) { music.historyDownloads.collectAsStateWithLifecycle(initialValue = null).value }
    val access = HistoryTrackAccess(workOffline, verified)
    HistoryTabs(top, onSelectTop = { top = it }) {
        if (top) CalendarTop(music.personal.calendarHistory, selection, loader, visible, navigate, playback, access)
        else RecentScreen(music.personal, loader, playback, navigate, access)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HistoryTabs(top: Boolean, onSelectTop: (Boolean) -> Unit, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.padding(horizontal = gutter)) { PageTitle("History") }
        PrimaryTabRow(selectedTabIndex = if (top) 1 else 0) {
            Tab(selected = !top, onClick = { onSelectTop(false) }, text = { Text("Recent") })
            Tab(selected = top, onClick = { onSelectTop(true) }, text = { Text("Top") })
        }
        content()
    }
}

@Composable
private fun CalendarTop(
    source: CalendarHistorySource, selection: MutableStateFlow<TopSelection>, loader: ImageLoader,
    visible: Boolean, navigate: NavigateMusic, playback: AppPlayback?, access: HistoryTrackAccess,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val edits = remember(source) { MutableSharedFlow<HistoryZoneEdit>(extraBufferCapacity = 1) }
    val view by remember(source, selection) { source.view(selection) }
        .collectAsStateWithLifecycle(initialValue = source.snapshot(selection.value))
    var chooseZone by remember(source) { mutableStateOf<HistoryPreferences?>(null) }
    LaunchedEffect(source, lifecycle, visible) {
        if (!visible) { chooseZone = null; return@LaunchedEffect }
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { source.watch(selection, edits) }
    }
    LaunchedEffect(view.canChangeZone) { if (!view.canChangeZone) chooseZone = null }
    CalendarTopContent(view, loader, choose = { selection.value = it }, openZone = { chooseZone = view.preferences },
        navigate = navigate, playback = playback, access = access)
    chooseZone?.let { expected ->
        HistoryZonePicker(expected.timeZone, onDismiss = { chooseZone = null }) { zone ->
            chooseZone = null
            edits.tryEmit(HistoryZoneEdit(zone, expected))
        }
    }
}

@Composable
internal fun CalendarTopContent(
    view: CalendarHistoryView, loader: ImageLoader, choose: (TopSelection) -> Unit, openZone: () -> Unit,
    navigate: NavigateMusic, playback: AppPlayback? = null, access: HistoryTrackAccess = HistoryTrackAccess(),
) {
    val locale = LocalConfiguration.current.locales[0]
    val result = view.result
    val selected = view.selection
    val player = playback?.observe()
    var actionError by remember(result, playback, access) { mutableStateOf<String?>(null) }
    val trackIds = remember(result) { result?.takeIf { it.key.kind == HistoryTopKind.TRACKS }?.items.orEmpty().map { it.id } }
    val count = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val playCount: (Long) -> String = { "${count.format(it)} ${if (it == 1L) "play" else "plays"}" }
    Column(Modifier.fillMaxSize()) {
        actionError?.let { HistoryStatus(it) }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 8.dp)) {
            item("filters") { TopFilters(view, locale, choose, openZone) }
            view.zoneNotice?.let { notice -> item("zone-notice") {
                HistoryStatus(if (notice == HistoryZoneNotice.CHANGED_ELSEWHERE) "Time zone changed elsewhere" else "Time zone change not confirmed")
            } }
            when (view.status) {
                TopStatus.LOADING -> item("loading") {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 10.dp))
                }
                TopStatus.UNAVAILABLE -> item("unavailable") { HistoryStatus(if (result == null) "Top unavailable" else "Couldn’t update Top") }
                TopStatus.OFFLINE -> if (result == null) item("offline") { HistoryStatus("Top not available offline") }
                TopStatus.READY -> Unit
            }
            if (result != null) {
                if (result.totalPlays > 0) item("total") { HistoryStatus(playCount(result.totalPlays)) }
                if (result.items.isEmpty()) item("empty") {
                    HistoryStatus(if (result.totalPlays == 0L) "No plays in this period" else "No ${selected.kind.wire} attributed")
                }
                items(result.items, key = { "row:${result.key.kind.wire}:${it.id}" }) { row ->
                    val item = row.item
                    if (item != null && !row.metadataMissing) {
                        val isTrack = item.kind == MusicKind.TRACK
                        val details = { navigate(MusicDestination.Detail(item.kind, item.id)) }
                        val playable = isTrack && access.canPlay(row.id, item.hasAudio, player)
                        val open: () -> Unit = if (isTrack) ({
                            playHistoryTrack(row.id, item.hasAudio, trackIds, playback, details, { actionError = it }, access)
                        }) else details
                        fun queue(next: Boolean) {
                            if (access.canPlay(row.id, item.hasAudio, playback?.presentation)) {
                                actionError = if (playback?.queueTrack(PlaybackTrackReference(row.id), next = next) == true) null
                                    else PLAYBACK_ACTION_UNAVAILABLE
                            }
                        }
                        MusicRow(item.copy(name = row.name), loader, availability = playCount(row.plays), onNavigate = navigate,
                            availabilityNote = if (isTrack) access.badge(row.id) else null,
                            onQueue = if (playable) ({ queue(false) }) else null,
                            onPlayNext = if (playable) ({ queue(true) }) else null,
                            onMenuPlay = open.takeIf { playable }, currentTrack = player?.currentTrackCue,
                            menuBinding = playback to result, gestureBinding = playback to personalGestureBinding(result, null, player?.view),
                            onOpen = open)
                    } else HistoryFact(row.name.ifBlank { if (row.metadataMissing) "Music unavailable" else "Unknown title" },
                        playCount(row.plays), selected.kind.musicKind)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TopFilters(view: CalendarHistoryView, locale: Locale, choose: (TopSelection) -> Unit, openZone: () -> Unit) {
    val selected = view.selection
    val month = selected.unit == HistoryUnit.MONTH
    val title = remember(view.period, locale, month) { view.period?.label(locale) ?: if (month) "This month" else "This year" }
    val unit = if (month) "month" else "year"
    Column(Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 4.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HistoryFilter(if (month) "Month" else "Year", "Calendar unit", HistoryUnit.entries, selected.unit,
                { if (it == HistoryUnit.MONTH) "Month" else "Year" }) { choose(selected.changeUnit(it, view.currentMonth)) }
            HistoryFilter(selected.kind.label(), "Rank by", HistoryTopKind.entries, selected.kind,
                HistoryTopKind::label) { choose(selected.copy(kind = it)) }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            PeriodStep(earlier = true, "Previous $unit", view.canGoEarlier) {
                view.currentMonth?.let { choose(selected.move(earlier = true, it)) }
            }
            Text(title, Modifier.weight(1f).padding(horizontal = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            PeriodStep(earlier = false, "Next $unit", view.canGoLater) {
                view.currentMonth?.let { choose(selected.move(earlier = false, it)) }
            }
        }
        view.preferences?.let { preferences ->
            TextButton(onClick = openZone, enabled = view.canChangeZone, shape = RectangleShape,
                contentPadding = PaddingValues(vertical = 8.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Time zone · ${preferences.timeZone}", Modifier.fillMaxWidth())
            }
        }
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
private fun <T> HistoryFilter(value: String, description: String, choices: List<T>, selected: T, label: (T) -> String, choose: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.heightIn(min = 48.dp)
            .semantics { contentDescription = "$description: $value" },
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
            Row(Modifier.clearAndSetSemantics { },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(value, maxLines = 1, overflow = TextOverflow.Ellipsis)
                SpofifyIcon(SpofifyGlyph.Down, null, Modifier.size(16.dp))
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = Modifier.selectableGroup()) {
            choices.forEach { choice ->
                DropdownMenuItem(text = { Text(label(choice)) }, onClick = { expanded = false; choose(choice) },
                    modifier = Modifier.semantics { this.selected = choice == selected })
            }
        }
    }
}

@Composable
internal fun HistoryZonePicker(current: String, onDismiss: () -> Unit, onSelect: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val matches = remember(query, current) {
        (listOf(current) + historyTimeZones.filterNot { it == current })
            .filter { it.replace('_', ' ').contains(query.trim().replace('_', ' '), ignoreCase = true) }
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Time zone") },
        text = {
            Column {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(),
                    label = { Text("Find time zone") }, singleLine = true)
                LazyColumn(Modifier.heightIn(max = 300.dp).selectableGroup()) {
                    items(matches, key = { it }) { zone ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(zone == current, onClick = { onSelect(zone) }, role = Role.RadioButton),
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = zone == current, onClick = null)
                            Text(zone, Modifier.padding(start = 10.dp, top = 8.dp, bottom = 8.dp))
                        }
                    }
                    if (matches.isEmpty()) item { Text("No matching time zones", Modifier.padding(vertical = 12.dp)) }
                }
            }
        }, confirmButton = { TextButton(onDismiss) { Text("Close") } })
}

@Composable
private fun HistoryStatus(text: String) {
    Text(text, Modifier.padding(horizontal = gutter, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun HistoryFact(name: String, plays: String, kind: MusicKind?) {
    Row(Modifier.fillMaxWidth().heightIn(min = MusicRowGeometry.MIN_HEIGHT.dp)
        .padding(horizontal = gutter, vertical = MusicRowGeometry.VERTICAL_PADDING.dp),
        verticalAlignment = Alignment.CenterVertically) {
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
            }
            Spacer(Modifier.width(MusicRowGeometry().identityGap.dp))
        }
        Text(name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyLarge)
        Text(plays, Modifier.padding(start = 8.dp, end = MusicRowGeometry.ACTION_SLOT.dp),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    ListRowDivider()
}

private fun HistoryPeriod.label(locale: Locale): String {
    val calendarLocale = ULocale.forLocale(locale).setKeywordValue("calendar", "gregorian")
    val pattern = DateTimePatternGenerator.getInstance(calendarLocale).getBestPattern(if (month == null) "y" else "yMMMM")
    return SimpleDateFormat(pattern, calendarLocale).apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date.from(firstDay.atStartOfDay(ZoneOffset.UTC).toInstant()))
}

private fun HistoryTopKind.label() = when (this) {
    HistoryTopKind.TRACKS -> "Tracks"
    HistoryTopKind.ARTISTS -> "Artists"
    HistoryTopKind.ALBUMS -> "Albums"
    HistoryTopKind.GENRES -> "Genres"
}
