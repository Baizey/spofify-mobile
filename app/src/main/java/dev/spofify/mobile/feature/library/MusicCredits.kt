package dev.spofify.mobile.feature.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.DpSize
import dev.spofify.mobile.core.library.AlbumArtist
import dev.spofify.mobile.core.library.Artist
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.playback.PlaybackTrack
import dev.spofify.mobile.designsystem.SheetMetadataAction
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.metadataActionColor

internal sealed interface MusicDestination {
    data class Detail(val kind: MusicKind, val id: String) : MusicDestination
}

internal typealias NavigateMusic = (MusicDestination) -> Unit

internal data class MusicCredit(val label: String, val destination: MusicDestination?)

internal fun Artist.musicCredit(): MusicCredit = artistCredit(name, id)

internal fun MusicItem.artistCredits(): List<MusicCredit> = if (kind == MusicKind.ARTIST) emptyList()
    else artistCredits(artists.map(Artist::musicCredit), albumArtist)

internal fun PlaybackTrack.artistCredits(): List<MusicCredit> =
    artistCredits(artists.map { artistCredit(it.name, it.id) }, albumArtist)

internal fun artistCredit(name: String, id: String?): MusicCredit = MusicCredit(name,
    id?.takeIf { it.isNotBlank() }?.let { MusicDestination.Detail(MusicKind.ARTIST, it) })

/** Combine supplied artist destinations for display without changing stored performer credits. */
internal fun artistCredits(credits: List<MusicCredit>, owner: AlbumArtist?): List<MusicCredit> {
    val ownerCredit = owner?.let { artistCredit(it.name, it.id) }
    val hasLinkedOwner = ownerCredit != null && credits.any { it.destination == ownerCredit.destination }
    val seen = mutableSetOf<MusicDestination>()
    return buildList {
        for (credit in credits) {
            val display = when {
                ownerCredit != null && credit.destination == null && credit.label == ownerCredit.label -> {
                    if (hasLinkedOwner) continue
                    ownerCredit
                }
                credit.destination != null && credit.label.isBlank() -> {
                    val label = ownerCredit?.takeIf { it.destination == credit.destination }?.label ?: "Unknown artist"
                    credit.copy(label = label)
                }
                else -> credit
            }
            if (display.destination == null || seen.add(display.destination)) add(display)
        }
        if (ownerCredit != null && ownerCredit.destination !in seen) add(ownerCredit)
    }
}

internal fun albumCredit(name: String, id: String, fallbackLabel: String = "Album"): MusicCredit? = when {
    id.isNotBlank() -> MusicCredit(name.ifBlank { fallbackLabel }, MusicDestination.Detail(MusicKind.ALBUM, id))
    name.isNotBlank() -> MusicCredit(name, null)
    else -> null
}

@Composable
internal fun CreditSheetAction(credit: MusicCredit, glyph: SpofifyGlyph, onNavigate: NavigateMusic) {
    val destination = credit.destination ?: return
    SheetMetadataAction(credit.label, glyph) { onNavigate(destination) }
}

/** A standalone credit retains the existing space and touch target of the heading or header. */
@Composable
internal fun MusicCreditLabel(
    credit: MusicCredit, onNavigate: NavigateMusic, modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodySmall, contentModifier: Modifier = Modifier,
) {
    val source = remember { MutableInteractionSource() }
    val destination = credit.destination
    val action = if (destination == null) Modifier else Modifier.clickable(interactionSource = source, role = Role.Button) {
        onNavigate(destination)
    }
    Box(modifier.then(action), contentAlignment = Alignment.CenterStart) {
        Text(credit.label, contentModifier, style = style, color = metadataActionColor(source))
    }
}

/** A single text layout, either a passive subtitle or standalone inline links. */
@Composable
internal fun MusicCredits(
    credits: List<MusicCredit>,
    onNavigate: NavigateMusic? = null,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodySmall,
    maxLines: Int = Int.MAX_VALUE,
    suffix: String = "",
) {
    val colors = MaterialTheme.colorScheme
    val overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis
    if (onNavigate == null || credits.none { it.destination != null }) {
        val labels = credits.filter { it.label.isNotBlank() }.joinToString(", ") { it.label }
        Text(labels + suffix, modifier, style = style, color = colors.onSurfaceVariant, maxLines = maxLines, overflow = overflow)
        return
    }
    val active = SpanStyle(color = colors.primary)
    val styles = TextLinkStyles(focusedStyle = active, hoveredStyle = active, pressedStyle = active)
    val text = buildAnnotatedString {
        credits.filter { it.label.isNotBlank() }.forEachIndexed { index, credit ->
            if (index > 0) append(", ")
            val destination = credit.destination
            if (destination == null) append(credit.label)
            else withLink(LinkAnnotation.Clickable("credit-$index", styles) { onNavigate(destination) }) {
                append(credit.label)
            }
        }
        append(suffix)
    }
    val configuration = LocalViewConfiguration.current
    // Expanding an inline link to 48 dp would overlap the song title and adjacent links.
    // Keep the text-range hit boxes here; standalone and sheet actions have full-sized targets.
    val inlineConfiguration = remember(configuration) {
        object : ViewConfiguration by configuration {
            override val minimumTouchTargetSize: DpSize = DpSize.Zero
        }
    }
    CompositionLocalProvider(LocalViewConfiguration provides inlineConfiguration) {
        Text(text, modifier, style = style, color = colors.onSurfaceVariant, maxLines = maxLines,
            overflow = overflow)
    }
}
