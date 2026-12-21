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
import dev.spofify.mobile.playback.PLAYBACK_ACTION_UNAVAILABLE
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
    verifiedDownloads: Set<String>?,
    notice: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val item = selection.item
    val player = controller?.observeRows()
    val playable = player?.canLoadTrack == true && item.canPlay()
    val queueable = item.canQueue(player, verifiedDownloads)
    fun played(sent: Boolean?) = notice(if (sent == true) null else PLAYBACK_ACTION_UNAVAILABLE)
    if (item.kind == MusicKind.TRACK) {
        val track = PlaybackTrackReference(item.id)
        PersonalSongActions(personal, item, loader, playable, queueable = queueable,
            onPlay = { played(controller?.playTrack(track, selection.context, item)) },
            onQueue = { queueMusicItem(item, controller, verifiedDownloads, notice, selection.context) },
            onPlayNext = { queueMusicItem(item, controller, verifiedDownloads, notice, selection.context, next = true) },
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
                played(controller?.playCollection(collection))
                onDismiss()
            }
            SheetAction("Add to queue", SpofifyGlyph.Queue, queueable) {
                queueMusicItem(item, controller, verifiedDownloads, notice, collection)
                onDismiss()
            }
            if (artists.isNotEmpty()) SheetGroup("Go to")
            artists.forEach { CreditSheetAction(it, SpofifyGlyph.Artist, openCredit) }
        }
    }
}
