package dev.spofify.mobile.feature.personal

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.personal.PersonalHistoryEntry
import dev.spofify.mobile.core.playback.PlaybackTrackReference
import dev.spofify.mobile.designsystem.CivilClockEffect
import dev.spofify.mobile.designsystem.ListRowDivider
import dev.spofify.mobile.designsystem.LocalActionNotice
import dev.spofify.mobile.designsystem.Spacing
import dev.spofify.mobile.feature.library.MusicDestination
import dev.spofify.mobile.feature.library.MusicRow
import dev.spofify.mobile.feature.library.NavigateMusic
import dev.spofify.mobile.feature.library.TrackCoverPreference
import dev.spofify.mobile.feature.library.forRows
import dev.spofify.mobile.feature.library.observeRows
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.HistoryTab
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.playback.PLAYBACK_ACTION_UNAVAILABLE
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** History's Recent list: latest occurrence of each recording. */
@Composable
internal fun RecentScreen(
    api: LivePersonal,
    loader: ImageLoader,
    playback: AppPlayback?,
    onNavigate: NavigateMusic,
    access: HistoryTrackAccess = HistoryTrackAccess(),
    visible: Boolean = true,
    selectTab: (HistoryTab) -> Unit,
) {
    val owner = requireNotNull(LocalViewModelStoreOwner.current)
    val model: RecentViewModel = viewModel(owner, key = "recent-${System.identityHashCode(api)}",
        factory = viewModelFactory { initializer { RecentViewModel(api) } })
    val state by model.state.collectAsStateWithLifecycle()
    val player = playback?.observeRows()
    var menu by remember(model, state.items) { mutableStateOf<PersonalHistoryEntry?>(null) }
    val notice = LocalActionNotice.current
    val trackIds = remember(state.items) { state.items.orEmpty().map { it.track.id } }
    val play: (PersonalHistoryEntry) -> Unit = { entry ->
        playHistoryTrack(entry.track, trackIds, playback,
            openDetails = if (entry.metadataMissing) null else ({ onNavigate(MusicDestination.Detail(MusicKind.TRACK, entry.track.id)) }),
            notice = notice, access = access, shownPlayer = player)
    }
    fun queue(entry: PersonalHistoryEntry, next: Boolean = false) {
        if (access.canPlay(entry.track.id, entry.track.hasAudio, playback?.presentation?.forRows())) {
            notice(if (playback?.queueTrack(PlaybackTrackReference(entry.track.id), next = next, preview = entry.track.musicItem()) == true) null
                else PLAYBACK_ACTION_UNAVAILABLE)
        }
    }
    LifecycleResumeEffect(model) {
        val watch = model.watch()
        onPauseOrDispose { watch.close() }
    }
    val list = rememberDaybookList(trackIds.firstOrNull())
    val largeText = LocalDensity.current.fontScale > 1.3f
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    var zone by remember { mutableStateOf(ZoneId.systemDefault()) }
    var today by remember { mutableStateOf(LocalDate.now(zone)) }
    var clock24 by remember { mutableStateOf(DateFormat.is24HourFormat(context)) }
    CivilClockEffect(visible) {
        zone = ZoneId.systemDefault()
        today = LocalDate.now(zone)
        clock24 = DateFormat.is24HourFormat(context)
    }
    val rows = remember(state.items, zone, locale, clock24) {
        val time = DateTimeFormatter.ofPattern(if (clock24) "HH:mm" else "h:mm a", locale)
        recentPlays(state.items.orEmpty(), zone, time)
    }
    val days = remember(rows) { rows.map { it.day } }
    HistoryTabs(HistoryTab.RECENT, selectTab, list, days = days) {
        Column(Modifier.fillMaxSize()) {
            val error = state.error
            when {
                rows.isEmpty() && error != null -> DaybookStatus(error)
                state.items?.isEmpty() == true -> DaybookStatus("Nothing played yet")
                else -> Column(Modifier.padding(horizontal = Spacing.page)) { PersonalStatus(state.items == null, error) }
            }
            if (rows.isNotEmpty()) RecentList(rows, today, list) { row ->
                val entry = row.entry
                MusicRow(entry.track.musicItem(), loader, onNavigate = onNavigate, onOpen = { play(entry) }, onMore = { menu = entry },
                    onQueue = if (access.canPlay(entry.track.id, entry.track.hasAudio, player)) ({ queue(entry) }) else null,
                    gestureBinding = playback to personalGestureBinding(entry, null, player),
                    cover = TrackCoverPreference.Retained(access.workOffline || player?.requiresDownloadedRecording == true),
                    availability = row.time, stackAvailability = largeText,
                    availabilityNote = access.badge(entry.track.id, metadataKnown = !entry.metadataMissing))
            }
        }
    }
    menu?.let { entry ->
        PersonalSongActions(api, entry.track, loader, access.canPlay(entry.track.id, entry.track.hasAudio, player),
            metadataMissing = entry.metadataMissing, onPlay = { play(entry) }, onQueue = { queue(entry) },
            onNavigate = onNavigate, onDismiss = { menu = null }, onPlayNext = { queue(entry, next = true) })
    }
}

@Composable
private fun RecentList(rows: List<RecentPlay>, today: LocalDate, list: LazyListState, song: @Composable (RecentPlay) -> Unit) {
    val minimumHeight = with(LocalDensity.current) { 120.dp.roundToPx() }
    val oldestVisible by remember(list, minimumHeight) {
        derivedStateOf {
            val info = list.layoutInfo
            if (info.viewportEndOffset < minimumHeight) null else info.visibleItemsInfo.lastOrNull()?.index
        }
    }
    LazyColumn(Modifier.fillMaxSize(), state = list, reverseLayout = true, contentPadding = PaddingValues(bottom = DaybookBottomPadding)) {
        itemsIndexed(rows, key = { _, row -> row.entry.track.id }) { index, row ->
            val startsDay = rows.getOrNull(index + 1)?.day != row.day
            val endsDay = rows.getOrNull(index - 1)?.day != row.day
            Box(Modifier.fillMaxWidth()) {
                Column {
                    if (startsDay) RecentDay(row.day, today, list, index, endsDay)
                    song(row)
                }
                if (!startsDay && index == oldestVisible) Box(Modifier.matchParentSize()) {
                    RecentDay(row.day, today, list, index, endsDay)
                }
            }
        }
    }
}

@Composable
private fun RecentDay(day: LocalDate, today: LocalDate, list: LazyListState, index: Int, endsDay: Boolean) {
    val locale = LocalConfiguration.current.locales[0]
    val label = remember(day, today, locale) {
        val skeleton = if (day.year == today.year) "MMMd" else "yMMMd"
        day.dayLabel(today, locale, DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale))
    }
    // Lazy stickyHeader pins to the bottom in reverse layout. Pin the oldest visible row's
    // heading to the visual top instead, until the next day pushes it away.
    val pin = Modifier.zIndex(1f).layout { measurable, constraints ->
        val header = measurable.measure(constraints)
        layout(header.width, header.height) {
            val info = list.layoutInfo
            val top = info.visibleItemsInfo.lastOrNull()
            val offset = if (top != null && top.index == index && info.viewportEndOffset > header.height * 2) {
                val clipped = (top.offset + top.size - info.viewportEndOffset).coerceAtLeast(0)
                if (endsDay) minOf(clipped, top.size - header.height) else clipped
            } else 0
            header.placeRelative(0, offset)
        }
    }
    val dayStyle = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp)
    val stampColor = MaterialTheme.colorScheme.onSurfaceVariant
    val header = pin.fillMaxWidth().background(MaterialTheme.colorScheme.background)
        .pointerInput(Unit) { awaitEachGesture { awaitFirstDown().consume() } }
        .semantics(mergeDescendants = true) { heading() }
        .heightIn(min = DaybookDayHeight).padding(horizontal = Spacing.page, vertical = 5.dp)
    if (LocalDensity.current.fontScale > 1.3f) Column(header) {
        Text(label.title, style = dayStyle)
        Text(label.stamp, style = MaterialTheme.typography.bodySmall, color = stampColor)
    } else Row(header, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Text(label.title, style = dayStyle)
            ListRowDivider(Modifier.padding(start = 12.dp))
        }
        Text(label.stamp, style = MaterialTheme.typography.bodySmall, color = stampColor)
    }
}
