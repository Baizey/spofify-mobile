package dev.spofify.mobile.feature.library

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.playback.AppPlayback
import dev.spofify.mobile.playback.project
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.feature.personal.PersonalSongActions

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
    val playable = ready && item.canPlay()
    if (item.kind == MusicKind.TRACK) {
        val track = PlaybackTrackReference(item.id)
        PersonalSongActions(personal, item, loader, playable,
            onPlay = { controller?.playTrack(track, selection.context, item) },
            onQueue = { controller?.queueTrack(track, selection.context, preview = item) },
            onPlayNext = { controller?.queueTrack(track, selection.context, next = true, preview = item) },
            onNavigate = onNavigate, onDismiss = onDismiss, cover = null, closeAfterPicker = true)
        return
    }
    val collection = selection.context ?: requireNotNull(item.collectionContext())
    val artists = item.artistCredits().filter { it.destination != null }
    val openCredit: NavigateMusic = { onDismiss(); onNavigate(it) }
    SpofifySheet(onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, bottom = 22.dp)) {
            SheetHeading(item.name)
            SheetAction("Play now", SpofifyGlyph.Play, playable) {
                controller?.playCollection(collection)
                onDismiss()
            }
            SheetAction("Add to queue", SpofifyGlyph.Queue, playable) {
                controller?.queueCollection(collection)
                onDismiss()
            }
            if (artists.isNotEmpty()) SheetGroup("Go to")
            artists.forEach { CreditSheetAction(it, SpofifyGlyph.Artist, openCredit) }
        }
    }
}
