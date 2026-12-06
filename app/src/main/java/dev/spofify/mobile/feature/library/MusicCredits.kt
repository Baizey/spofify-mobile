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
import dev.spofify.mobile.core.library.Artist
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.library.validSearchQuery
import dev.spofify.mobile.core.playback.PlaybackTrack
import dev.spofify.mobile.designsystem.SheetMetadataAction
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.metadataActionColor

internal sealed interface MusicDestination {
    data class Detail(val kind: MusicKind, val id: String) : MusicDestination
    data class ArtistSearch(val query: String) : MusicDestination
}

internal typealias NavigateMusic = (MusicDestination) -> Unit

internal data class MusicCredit(val label: String, val destination: MusicDestination?)

internal fun Artist.musicCredit(): MusicCredit = artistCredit(name, id)

internal fun PlaybackTrack.artistCredits(): List<MusicCredit> = artists.map { artistCredit(it.name, it.id) }

internal fun artistCredit(name: String, id: String?): MusicCredit {
    if (!id.isNullOrBlank()) return MusicCredit(name.ifBlank { "Unknown artist" }, MusicDestination.Detail(MusicKind.ARTIST, id))
    // Decide from the raw metadata, never from a generated label.
    if (name.isBlank()) return MusicCredit(name, null)
    val destination = run {
        // Metadata can contain newlines or exceed the search input limit. Keep a bounded name
        // query, with no syntactic filters, candidate lookup, or inferred entity identity.
        val normalized = name.replace(Regex("[\\p{Cc}]+"), " ").trim()
        val end = normalized.offsetByCodePoints(0, normalized.codePointCount(0, normalized.length).coerceAtMost(200))
        val query = normalized.take(end).trimEnd()
        query.takeIf { it.isNotBlank() && validSearchQuery(it) }?.let { MusicDestination.ArtistSearch(it) }
    }
    return MusicCredit(name, destination)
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

/** Inline links keep wrapping, ellipsis and baselines in one text layout. Each name owns its click. */
@Composable
internal fun MusicCredits(
    credits: List<MusicCredit>,
    onNavigate: NavigateMusic?,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodySmall,
    maxLines: Int = Int.MAX_VALUE,
    suffix: String = "",
) {
    val colors = MaterialTheme.colorScheme
    val active = SpanStyle(color = colors.primary)
    val styles = TextLinkStyles(focusedStyle = active, hoveredStyle = active, pressedStyle = active)
    val text = buildAnnotatedString {
        credits.filter { it.label.isNotBlank() }.forEachIndexed { index, credit ->
            if (index > 0) append(", ")
            val destination = credit.destination
            if (destination == null || onNavigate == null) append(credit.label)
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
            overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis)
    }
}
