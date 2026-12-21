package dev.spofify.mobile.feature.library

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.spofify.mobile.designsystem.CurrentTrackMarker
import dev.spofify.mobile.designsystem.ListRowDivider
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.designsystem.SpofifySurfaces
import dev.spofify.mobile.designsystem.SwipeActionSurface
import dev.spofify.mobile.designsystem.TrackArtworkCue
import dev.spofify.mobile.designsystem.TrackRowCue
import dev.spofify.mobile.designsystem.trackRowCue
import coil3.ImageLoader
import coil3.compose.AsyncImage
import coil3.decode.ImageSource
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.request.ImageRequest
import coil3.decode.DataSource
import dev.spofify.mobile.R
import dev.spofify.mobile.core.library.*
import dev.spofify.mobile.core.cache.MusicRecording
import dev.spofify.mobile.core.cache.StoredSong
import dev.spofify.mobile.core.personal.PlaylistArtworkRequest
import dev.spofify.mobile.playback.currentTrackCue
import java.io.IOException
import okio.Buffer

internal sealed interface TrackCoverPreference {
    val downloadOnly: Boolean
    data class Retained(override val downloadOnly: Boolean = false) : TrackCoverPreference
    data class Installed(val recording: MusicRecording?, override val downloadOnly: Boolean) : TrackCoverPreference
}

internal data class CoverRequest(val kind: MusicKind, val id: String, val recording: MusicRecording? = null,
    val downloadOnly: Boolean = false) {
    val memoryKey get() = recording?.let { "retained:${it.instance}:$downloadOnly" } ?: "${kind.name}:$id:$downloadOnly"

    suspend fun bytes(catalogue: suspend (MusicKind, String) -> ByteArray?,
        retained: suspend (String, MusicRecording, Boolean) -> ByteArray?): ByteArray =
        (if (recording == null) catalogue(kind, id) else retained(id, recording, downloadOnly))
            ?: throw IOException("Artwork unavailable")
}

internal data class CoverPlan(val primary: CoverRequest?, val fallback: CoverRequest? = null) {
    // Prefetch can finish while a row is visible. Keep its catalogue art only if still allowed.
    fun initialRequest(visible: CoverRequest?) = visible?.takeIf { it == fallback } ?: primary
}
internal val LocalRetainedTrackCovers = compositionLocalOf<Map<String, StoredSong>> { emptyMap() }

internal fun coverPlan(kind: MusicKind, id: String, song: StoredSong?, preference: TrackCoverPreference?): CoverPlan {
    val downloadOnly = preference?.downloadOnly == true
    val catalogue = CoverRequest(kind, id, downloadOnly = downloadOnly)
    if (kind != MusicKind.TRACK) return CoverPlan(catalogue)
    val installed = (preference as? TrackCoverPreference.Installed)?.recording
    val retained = song?.contentRecording?.takeIf {
        (!downloadOnly || song.offline) && (installed == null || it == installed)
    } ?: return CoverPlan(catalogue)
    return CoverPlan(CoverRequest(kind, id, retained, downloadOnly), fallback = catalogue)
}

/** A loader belongs to one account graph. No cookie headers or disk cache in presentation. */
internal fun artworkLoader(context: android.content.Context, api: LibraryApi, local: Boolean = false,
    offlineArtwork: suspend (MusicKind, String) -> ByteArray? = { _, _ -> null },
    playlistArtwork: suspend (PlaylistArtworkRequest) -> ByteArray? = { null },
    retained: suspend (String, MusicRecording, Boolean) -> ByteArray? = { _, _, _ -> null }): ImageLoader =
    ImageLoader.Builder(context).diskCache(null).components {
        add(object : Fetcher.Factory<PlaylistArtworkRequest> {
            override fun create(data: PlaylistArtworkRequest, options: Options, imageLoader: ImageLoader): Fetcher = Fetcher {
                val bytes = playlistArtwork(data) ?: throw IOException("Playlist artwork unavailable")
                SourceFetchResult(ImageSource(Buffer().write(bytes), options.fileSystem), "image/png",
                    if (local) DataSource.DISK else DataSource.NETWORK)
            }
        })
        add(object : Fetcher.Factory<CoverRequest> {
            override fun create(data: CoverRequest, options: Options, imageLoader: ImageLoader): Fetcher = Fetcher {
                val bytes = data.bytes(if (data.downloadOnly) offlineArtwork else api::artwork, retained)
                SourceFetchResult(ImageSource(Buffer().write(bytes), options.fileSystem), null,
                    if (data.recording != null || local || data.downloadOnly) DataSource.DISK else DataSource.NETWORK)
            }
        })
    }.build()

@Composable
internal fun MusicArtwork(item: MusicItem, loader: ImageLoader, modifier: Modifier = Modifier,
    cover: TrackCoverPreference? = null) = MusicArtwork(item.kind, item.id, loader, modifier, cover = cover)

@Composable
internal fun MusicArtwork(
    kind: MusicKind, id: String, loader: ImageLoader, modifier: Modifier = Modifier,
    cue: TrackRowCue = currentTrackCue(kind, id),
    cover: TrackCoverPreference? = null,
    panoramic: Boolean = false,
    alignment: Alignment = Alignment.Center,
    onImage: ((CoverRequest, coil3.Image?) -> Unit)? = null,
) {
    val context = LocalContext.current
    val song = if (kind == MusicKind.TRACK) LocalRetainedTrackCovers.current[id] else null
    val plan = coverPlan(kind, id, song, cover)
    var visible by remember(kind, id, loader) { mutableStateOf<CoverRequest?>(null) }
    var data by remember(plan, loader) { mutableStateOf(plan.initialRequest(visible)) }
    val selected = data
    val request = remember(context, selected) { selected?.let {
        // Show the same cover's thumbnail while Coil decodes the larger player image.
        ImageRequest.Builder(context).data(it).memoryCacheKey(it.memoryKey).placeholderMemoryCacheKey(it.memoryKey).build()
    } }
    val shape = if (kind == MusicKind.ARTIST) CircleShape else SpofifySurfaces.artwork
    val frame = if (panoramic) modifier else modifier.size(48.dp).clip(shape)
    Box(frame.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        if (!panoramic && (selected == null || visible != selected)) {
            val glyph = when (kind) {
                MusicKind.ARTIST -> SpofifyGlyph.Artist
                MusicKind.ALBUM -> SpofifyGlyph.Album
                MusicKind.TRACK -> SpofifyGlyph.Note
            }
            SpofifyIcon(glyph, null, Modifier.size(22.dp), MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (request != null && selected != null) key(loader, selected) {
            AsyncImage(model = request, imageLoader = loader, contentDescription = null,
                contentScale = ContentScale.Crop, alignment = alignment, modifier = Modifier.matchParentSize(),
                onLoading = {
                    visible = if (it.painter == null) null else selected
                    if (it.painter == null) onImage?.invoke(selected, null)
                },
                onSuccess = { visible = selected; onImage?.invoke(selected, it.result.image) },
                onError = {
                    visible = null
                    onImage?.invoke(selected, null)
                    if (data == selected && selected == plan.primary && plan.fallback != null) data = plan.fallback
                })
        }
        if (!panoramic) TrackArtworkCue(cue, Modifier.align(Alignment.BottomEnd))
    }
}

@Composable
internal fun MusicItemHeading(kind: MusicKind, id: String, title: String, style: TextStyle) {
    val cue = currentTrackCue(kind, id)
    Text(title, Modifier.trackRowCue(cue).semantics { heading() }, color = cue.titleColor(), style = style)
}

internal enum class RowTiming { None, Duration, Playlist }

/** A rank describes the result, not the queue position. Never replace it with a playback cue. */
@Composable
internal fun MusicRank(rank: Int) {
    Text(rank.toString(), Modifier.widthIn(min = with(LocalDensity.current) { 24.sp.toDp() })
        .clearAndSetSemantics { contentDescription = "Rank $rank" },
        textAlign = TextAlign.Center, maxLines = 1, style = MaterialTheme.typography.bodySmall,
        color = if (rank == 1) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.width(8.dp))
}

@Composable
internal fun MusicRow(
    item: MusicItem,
    loader: ImageLoader,
    onQueue: (() -> Unit)? = null,
    onPlayNext: (() -> Unit)? = null,
    trackNumber: Int? = null,
    rank: Int? = null,
    onMore: (() -> Unit)? = null,
    gestureBinding: Any = item.key,
    containerColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.background,
    availability: String? = null,
    onNavigate: NavigateMusic,
    onMenuPlay: (() -> Unit)? = null,
    menuBinding: Any? = null,
    availabilityNote: String? = null,
    stackAvailability: Boolean = false,
    cover: TrackCoverPreference? = null,
    gutter: Int = MusicRowGeometry.EDGE_GUTTER,
    quickAction: (@Composable () -> Unit)? = null,
    timing: RowTiming = if (trackNumber != null) RowTiming.Duration else RowTiming.None,
    onOpen: () -> Unit,
) {
    var menu by remember(item.key, menuBinding) { mutableStateOf(false) }
    val geometry = MusicRowGeometry(numbered = trackNumber != null, gutter = gutter)
    val credits = item.artistCredits()
    val artistActions = if (onMore == null) {
        credits.filter { it.destination != null }
    } else emptyList()
    val hasMore = onMore != null || onQueue != null || onPlayNext != null || onMenuPlay != null || artistActions.isNotEmpty()
    val cue = currentTrackCue(item.kind, item.id)
    val excluded = geometry.swipeEndExclusion(hasMore) + if (quickAction != null) MusicRowGeometry.ACTION_SLOT else 0
    SwipeActionSurface(binding = gestureBinding, onRight = onQueue, excludeEnd = excluded.dp) {
        val highlight = cue != TrackRowCue.NONE
        val trailingCue = timing == RowTiming.Playlist && availability == null && highlight
        Surface(color = if (highlight) MaterialTheme.colorScheme.primary.copy(alpha = .11f).compositeOver(containerColor) else containerColor) {
            // Title and credits share one row target; trailing controls handle their own taps.
            Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onOpen).trackRowCue(cue)) {
                Row(Modifier.fillMaxWidth().heightIn(min = if (timing == RowTiming.Playlist) 66.dp else MusicRowGeometry.MIN_HEIGHT.dp)
                    .padding(horizontal = geometry.gutter.dp, vertical = MusicRowGeometry.VERTICAL_PADDING.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (rank != null) MusicRank(rank)
                    if (trackNumber != null) {
                        val numberWidth = with(LocalDensity.current) { geometry.leadingWidth.sp.toDp().coerceAtLeast(geometry.leadingWidth.dp) }
                        Box(Modifier.widthIn(min = numberWidth), contentAlignment = Alignment.Center) {
                            if (cue != TrackRowCue.NONE) CurrentTrackMarker(cue)
                            else Text(trackNumber.toString(), textAlign = TextAlign.Center, maxLines = 1,
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else {
                        MusicArtwork(item.kind, item.id, loader, Modifier.size(geometry.leadingWidth.dp), cover = cover,
                            cue = if (trailingCue) TrackRowCue.NONE else cue)
                    }
                    Spacer(Modifier.width(geometry.identityGap.dp))
                    Column(Modifier.weight(1f)) {
                        Text(item.name.ifBlank { "Unknown title" }, maxLines = if (stackAvailability) 2 else 1,
                            overflow = TextOverflow.Ellipsis, color = cue.titleColor(),
                            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 14.7.sp, lineHeight = 19.1.sp,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold))
                        val prefix = if (rank != null) "" else when (item.kind) {
                            MusicKind.ARTIST -> "Artist"
                            MusicKind.ALBUM -> if (credits.none { it.label.isNotBlank() }) "Album" else "Album · "
                            MusicKind.TRACK -> ""
                        }
                        if (prefix.isNotEmpty() || credits.isNotEmpty()) MusicCredits(credits, modifier = Modifier.padding(top = 3.dp),
                            style = MaterialTheme.typography.bodySmall.copy(lineHeight = 16.8.sp), maxLines = 1, prefix = prefix)
                        if (stackAvailability && availability != null) {
                            Text(availability, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        availabilityNote?.let {
                            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (trailingCue) CurrentTrackMarker(cue, Modifier.padding(horizontal = 10.dp))
                    else if (timing != RowTiming.None && item.kind == MusicKind.TRACK && item.durationMs > 0 &&
                        availability == null && quickAction == null &&
                        (timing == RowTiming.Playlist || LocalDensity.current.fontScale <= 1.3f)) {
                        Text(duration(item.durationMs), Modifier.padding(start = 8.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (!stackAvailability) availability?.let {
                        Text(it, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    quickAction?.invoke()
                    if (hasMore || !stackAvailability) Box(Modifier.size(MusicRowGeometry.ACTION_SLOT.dp)) {
                        if (hasMore) {
                            IconButton({ if (onMore != null) onMore() else menu = true }, Modifier.fillMaxSize()) {
                                SpofifyIcon(SpofifyGlyph.More, "More actions for ${item.name}")
                            }
                            val colors = MaterialTheme.colorScheme
                            DropdownMenu(menu, onDismissRequest = { menu = false },
                                shape = SpofifySurfaces.panel, containerColor = colors.surface, tonalElevation = 0.dp,
                                border = BorderStroke(1.dp, colors.outlineVariant)) {
                                onMenuPlay?.let { play -> DropdownMenuItem(text = { Text("Play now") }, onClick = { menu = false; play() }) }
                                onQueue?.let { queue -> DropdownMenuItem(text = { Text("Queue") }, onClick = { menu = false; queue() }) }
                                onPlayNext?.let { next -> DropdownMenuItem(text = { Text("Play next") }, onClick = { menu = false; next() }) }
                                if (artistActions.isNotEmpty()) {
                                    if (onMenuPlay != null || onQueue != null || onPlayNext != null) HorizontalDivider()
                                    Text("Go to", Modifier.padding(horizontal = 12.dp, vertical = 8.dp).semantics { heading() },
                                        style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                                }
                                artistActions.forEach { credit ->
                                    val destination = requireNotNull(credit.destination)
                                    DropdownMenuItem(
                                        text = { Text(credit.label) },
                                        leadingIcon = { SpofifyIcon(SpofifyGlyph.Artist, null) },
                                        onClick = { menu = false; onNavigate(destination) },
                                    )
                                }
                            }
                        }
                    }
                }
                ListRowDivider()
            }
        }
    }
}

@Composable
internal fun PageTitle(title: String) {
    Text(title, style = MaterialTheme.typography.headlineMedium,
        modifier = Modifier.padding(top = 20.dp, bottom = 12.dp).semantics { heading() })
}

internal fun duration(milliseconds: Long): String {
    val seconds = milliseconds / 1000
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}
