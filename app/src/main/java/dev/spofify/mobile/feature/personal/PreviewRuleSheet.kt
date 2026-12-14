package dev.spofify.mobile.feature.personal

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.personal.PersonalTrack
import dev.spofify.mobile.core.personal.RulePredicate
import dev.spofify.mobile.core.personal.normalizeRuleGenre
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.feature.library.*

/** Names stay navigable. A separate tap adds a filter to the draft. */
@Composable
internal fun PreviewRuleSheet(
    track: PersonalTrack, onNavigate: NavigateMusic, onDismiss: () -> Unit,
    add: (Boolean, RulePredicate, String) -> Unit,
) {
    val song = track.musicItem()
    val open: NavigateMusic = { onDismiss(); onNavigate(it) }
    val credits = song.artistCredits() + listOfNotNull(albumCredit(song.albumName, song.albumId))
    SpofifySheet(onDismiss) {
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 22.dp)) {
            item { MusicItemHeading(MusicKind.TRACK, song.id, song.name, MaterialTheme.typography.titleLarge) }
            credits.forEach { credit ->
                val destination = credit.destination as? MusicDestination.Detail
                if (destination != null) item {
                    val filter = if (destination.kind == MusicKind.ARTIST) RulePredicate.Artist(destination.id)
                        else RulePredicate.Album(destination.id)
                    FilterFromMatch(credit, filter, open, add)
                }
            }
            track.genres.distinctBy(::normalizeRuleGenre).forEach { genre ->
                item { FilterFromMatch(MusicCredit(genre, null), RulePredicate.Genre(normalizeRuleGenre(genre)), open, add) }
            }
            item { SheetAction("Song details", SpofifyGlyph.Note) { open(MusicDestination.Detail(MusicKind.TRACK, track.id)) } }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilterFromMatch(
    credit: MusicCredit, filter: RulePredicate, open: NavigateMusic, add: (Boolean, RulePredicate, String) -> Unit,
) {
    SheetGroup(when (filter) {
        is RulePredicate.Artist -> "Artist"
        is RulePredicate.Album -> "Album"
        else -> "Genre"
    })
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MusicCreditLabel(credit, open, Modifier.heightIn(min = 48.dp), style = MaterialTheme.typography.bodyLarge)
        RuleButton("Include", true) { add(true, filter, credit.label) }
        RuleButton("Exclude", true) { add(false, filter, credit.label) }
    }
}
