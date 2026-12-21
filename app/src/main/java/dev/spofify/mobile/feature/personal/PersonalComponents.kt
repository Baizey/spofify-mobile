package dev.spofify.mobile.feature.personal

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.spofify.mobile.playback.project
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.personal.PersonalTrack
import dev.spofify.mobile.core.personal.validFolderName
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.feature.library.MusicArtwork
import dev.spofify.mobile.feature.library.MusicItemHeading
import dev.spofify.mobile.feature.library.MusicQueryField
import dev.spofify.mobile.feature.library.RowTiming
import dev.spofify.mobile.feature.library.MusicRow
import dev.spofify.mobile.feature.library.MusicCredits
import dev.spofify.mobile.feature.library.NavigateMusic
import dev.spofify.mobile.feature.library.TrackCoverPreference
import dev.spofify.mobile.feature.library.artistCredits
import dev.spofify.mobile.feature.library.albumCredit
import dev.spofify.mobile.feature.library.CreditSheetAction

@Composable
internal fun PersonalSongRow(
    track: PersonalTrack,
    loader: ImageLoader,
    onNavigate: NavigateMusic,
    onPlay: () -> Unit,
    onMore: () -> Unit,
    onQueue: (() -> Unit)? = null,
    gestureBinding: Any = track,
    availability: String?,
    showTiming: Boolean = false,
) {
    MusicRow(track.musicItem(), loader, onNavigate = onNavigate, onQueue = onQueue, onMore = onMore, gestureBinding = gestureBinding,
        availability = availability, stackAvailability = availability != null, cover = TrackCoverPreference.Retained(),
        timing = if (showTiming) RowTiming.Playlist else RowTiming.None, onOpen = onPlay)
}

/** No permanent refresh control or healthy-state helper prose. */
@Composable
internal fun PersonalStatus(loading: Boolean, error: String?) {
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(3.dp))
    if (error != null) Column(Modifier.padding(vertical = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
        Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun PersonalSongFilter(value: String, onChange: (String) -> Unit) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        MusicQueryField(value, onChange, label = "Filter songs", filter = true)
    }
}

@Composable
internal fun PersonalConfirmSheet(title: String, consequence: String, confirm: String, enabled: Boolean = true,
    onDismiss: () -> Unit, unavailable: String = "Playlist editing unavailable.", onConfirm: () -> Unit) {
    SpofifySheet(onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 22.dp)) {
            SheetHeading(title)
            Text(consequence, Modifier.padding(bottom = 20.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!enabled) PersonalStatus(false, unavailable)
            PersonalSheetButtons(confirm, enabled, onDismiss, onConfirm)
        }
    }
}

@Composable
private fun PersonalSheetButtons(label: String, enabled: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onDismiss, Modifier.weight(1f).heightIn(min = 52.dp), colors = ButtonDefaults.textButtonColors(
            contentColor = MaterialTheme.colorScheme.onSurface)) { Text("Cancel") }
        Button(onConfirm, Modifier.weight(1f).heightIn(min = 52.dp), enabled = enabled, shape = SpofifySurfaces.control) { Text(label) }
    }
}

/** The shared name sheet preserves an existing playlist's description. */
@Composable
internal fun PlaylistNameSheet(
    title: String,
    initialName: String = "",
    initialDescription: String = "",
    enabled: Boolean,
    onDismiss: () -> Unit,
    folder: Boolean = false,
    onSave: (String, String) -> Boolean,
) {
    var name by remember(initialName) { mutableStateOf(initialName) }
    var refused by remember(name, enabled) { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val requester = remember { FocusRequester() }
    val subject = if (folder) "Folder" else "Playlist"
    val value = if (folder) name.trim() else name
    val limit = if (folder) 60 else 100
    val problem = when {
        value.codePointCount(0, value.length) > limit -> "Use $limit characters or fewer."
        name.any(Char::isISOControl) -> "Remove line breaks and control characters."
        folder && value.isNotBlank() && !validFolderName(value) -> "Invalid folder name."
        else -> null
    }
    val valid = enabled && name.isNotBlank() && problem == null
    fun submit() {
        if (!valid) return
        if (onSave(value, initialDescription)) onDismiss() else refused = true
    }
    val colors = MaterialTheme.colorScheme
    val amount by animateFloatAsState(if (focused) 1f else 0f, tween(240), label = "name illumination")
    val glow = colors.tertiary.copy(alpha = .16f * amount)
    SpofifySheet(onDismiss) {
        LaunchedEffect(requester) { requester.requestFocus() }
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(bottom = 22.dp)) {
            Box(Modifier.padding(horizontal = 20.dp)) { SheetHeading(title) }
            Text("Name", Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 9.dp),
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.6.sp, fontWeight = FontWeight.Medium))
            BasicTextField(name, { name = it }, Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .focusRequester(requester).onFocusChanged { focused = it.isFocused }
                .spofifyField(focused, focusColor = colors.tertiary,
                    illumination = Brush.verticalGradient(0f to Color.Transparent, .2f to Color.Transparent, 1f to glow))
                .padding(horizontal = 20.dp, vertical = 14.dp).semantics { contentDescription = "$subject name" },
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface), singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                cursorBrush = SolidColor(colors.tertiary))
            val message = when {
                problem != null -> problem
                !enabled -> "$subject editing unavailable."
                refused -> "$subject couldn’t be sent."
                else -> null
            }
            if (message != null) Text(message, Modifier.padding(horizontal = 20.dp, vertical = 6.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }, color = colors.error, style = MaterialTheme.typography.bodySmall)
            Box(Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp)) {
                PersonalSheetButtons(if (initialName.isEmpty()) "Create" else "Save", valid, onDismiss, ::submit)
            }
        }
    }
}

@Composable
internal fun PersonalSongActions(
    api: LivePersonal?,
    track: MusicItem,
    loader: ImageLoader,
    playable: Boolean,
    metadataMissing: Boolean = false,
    onPlay: () -> Unit,
    onQueue: () -> Unit,
    onPlayNext: () -> Unit,
    onNavigate: NavigateMusic,
    onRemove: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    downloadAction: Pair<String, () -> Unit>? = null,
    downloading: Boolean = false,
    queueable: Boolean = playable,
    cover: TrackCoverPreference? = TrackCoverPreference.Retained(),
    linkCredits: Boolean = false,
    closeAfterPicker: Boolean = false,
    addable: Boolean = !metadataMissing && track.hasAudio,
) {
    var adding by remember(api, track.id) { mutableStateOf(false) }
    val connected = api?.replica?.view?.collectAsStateWithLifecycle()?.project { it.connected }?.value == true
    val credits = track.artistCredits()
    val album = albumCredit(track.albumName, track.albumId)
    val openCredit: NavigateMusic = { onDismiss(); onNavigate(it) }
    if (adding && api != null) {
        AddTrackToPlaylistSheet(api, track, enabled = addable) {
            adding = false
            if (closeAfterPicker) onDismiss()
        }
    } else SpofifySheet(onDismiss) {
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 22.dp)) {
            item("heading") {
                Row(Modifier.padding(bottom = 16.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(15.dp)) {
                    MusicArtwork(track, loader, Modifier.size(48.dp), cover)
                    Column(Modifier.weight(1f)) {
                        MusicItemHeading(MusicKind.TRACK, track.id, track.name.ifBlank { "Unavailable track" },
                            MaterialTheme.typography.titleLarge.copy(fontSize = 22.5.sp, fontWeight = FontWeight(650), lineHeight = 26.1.sp))
                        if (credits.any { it.label.isNotBlank() }) MusicCredits(credits, openCredit.takeIf { linkCredits })
                    }
                }
                SheetGroup("Listen")
            }
            item("play") { SheetAction("Play now", SpofifyGlyph.Play, playable) {
                onDismiss()
                onPlay()
            } }
            item("queue") { SheetAction("Add to queue", SpofifyGlyph.Queue, queueable) {
                onDismiss()
                onQueue()
            } }
            item("play-next") { SheetAction("Play next", SpofifyGlyph.Next, queueable) {
                onDismiss()
                onPlayNext()
            } }
            item("library") { SheetGroup("Library") }
            if (downloading) item("downloading") { PersonalStatus(true, "Downloading…") }
            downloadAction?.let { (label, action) -> item("download") {
                SheetAction(label, SpofifyGlyph.Down, !downloading) { action() }
            } }
            item("add") { SheetAction("Add to playlist", SpofifyGlyph.Plus, connected && addable) { adding = true } }
            onRemove?.let { remove -> item("remove") { SheetAction("Remove this entry", SpofifyGlyph.Trash) {
                onDismiss()
                remove()
            } } }
            val artists = credits.filter { it.destination != null }
            if (!metadataMissing && (artists.isNotEmpty() || album?.destination != null)) {
                item("go-to") { SheetGroup("Go to") }
                items(artists.size, key = { "artist-$it" }) { index ->
                    CreditSheetAction(artists[index], SpofifyGlyph.Artist, openCredit)
                }
                if (album?.destination != null) item("album") { CreditSheetAction(album, SpofifyGlyph.Album, openCredit) }
            }
        }
    }
}
