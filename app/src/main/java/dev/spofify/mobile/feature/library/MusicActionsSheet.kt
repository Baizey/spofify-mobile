package dev.spofify.mobile.feature.library

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.project
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.feature.personal.AddTrackToPlaylistSheet
import java.util.Locale

internal data class MusicActionSelection(val item: MusicItem, val context: PlaybackContext? = null)

@Composable
internal fun MusicActionsSheet(
    selection: MusicActionSelection,
    controller: AppPlayback?,
    personal: LivePersonal,
    loader: ImageLoader,
    onNavigate: NavigateMusic,
    onDismiss: () -> Unit,
) {
    val item = selection.item
    val ready = controller?.observeState()?.project { it.canLoadTrack }?.value == true
    val playable = ready && if (item.kind == MusicKind.TRACK) item.hasAudio else item.availableTracks > 0
    val collection = selection.context ?: item.takeIf { it.kind != MusicKind.TRACK }?.let {
        PlaybackContext(it.kind.name.lowercase(Locale.ROOT), it.id, it.name)
    }
    var adding by remember(selection) { mutableStateOf(false) }
    if (adding) {
        AddTrackToPlaylistSheet(personal, item, onDismiss)
        return
    }
    val credits = item.artistCredits()
    val artists = credits.filter { it.destination != null }
    val album = if (item.kind == MusicKind.TRACK) albumCredit(item.albumName, item.albumId) else null
    val openCredit: NavigateMusic = { onDismiss(); onNavigate(it) }
    SpofifySheet(onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, bottom = 22.dp)) {
            if (item.kind == MusicKind.TRACK) {
                Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(15.dp)) {
                    MusicArtwork(item, loader)
                    Column(Modifier.weight(1f)) {
                        MusicItemHeading(item.kind, item.id, item.name, MaterialTheme.typography.titleLarge.copy(
                            fontSize = 22.5.sp, lineHeight = 26.sp))
                        MusicCredits(credits)
                    }
                }
                SheetGroup("Listen")
            } else SheetHeading(item.name)
            SheetAction("Play now", SpofifyGlyph.Play, playable) {
                if (item.kind == MusicKind.TRACK) controller?.playTrack(PlaybackTrackReference(item.id), collection, item)
                else collection?.let { controller?.playCollection(it) }
                onDismiss()
            }
            SheetAction("Queue", SpofifyGlyph.Queue, playable) {
                if (item.kind == MusicKind.TRACK) controller?.queueTrack(PlaybackTrackReference(item.id), collection, preview = item)
                else collection?.let { controller?.queueCollection(it) }
                onDismiss()
            }
            if (item.kind == MusicKind.TRACK) {
                val connected by personal.replica.view.collectAsStateWithLifecycle().project { it.connected }
                SheetGroup("Library")
                SheetAction("Add to playlist", SpofifyGlyph.Plus, connected && item.hasAudio) { adding = true }
            }
            if (artists.isNotEmpty() || album?.destination != null) SheetGroup("Go to")
            artists.forEach { CreditSheetAction(it, SpofifyGlyph.Artist, openCredit) }
            if (album?.destination != null) CreditSheetAction(album, SpofifyGlyph.Album, openCredit)
        }
    }
}
