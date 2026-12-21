package dev.spofify.mobile.playback

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.core.content.TrackLyrics
import kotlin.math.abs

internal val lyricHorizontalInset = 4.dp
internal val lyricCueLaneWidth = 48.dp

/** An ordinal scale on authored cue centers, not on milliseconds or the visible scroll range. */
internal class LyricCueScale(lyrics: TrackLyrics, seekBeforeMs: Long) {
    private val anchors = lyrics.lines.indices.filter { i ->
        val line = lyrics.lines[i]
        line.startMs < seekBeforeMs && line.text.isNotBlank()
    }
    val first = anchors.firstOrNull()
    val last = anchors.lastOrNull()

    operator fun contains(index: Int) = anchors.binarySearch(index) >= 0

    fun playedThrough(index: Int): Int? {
        val found = anchors.binarySearch(index)
        return anchors.getOrNull(if (found >= 0) found else -found - 2)
    }

    // Lazy rows supply their actual heights, even when wrapped or only partly visible.
    fun nearestVisible(layout: LazyListLayoutInfo, y: Float, starting: Boolean): Int? {
        val firstIndex = first ?: return null
        val lastIndex = last ?: return null
        if (starting && layout.visibleItemsInfo.none { item ->
                val top = item.offset - layout.viewportStartOffset
                item.index in firstIndex..lastIndex && y >= top && y < top + item.size
            }) return null
        return layout.visibleItemsInfo.asSequence().filter { it.index in this }
            .minByOrNull { abs(it.center(layout) - y) }?.index
    }
}

@Composable
internal fun LyricCueRail(list: LazyListState, scale: LyricCueScale, active: Int?, preview: Int?,
    enabled: Boolean, focused: Boolean, modifier: Modifier) {
    val first = scale.first ?: return
    val last = scale.last ?: return
    val previewCue = preview?.takeIf { enabled && it in scale }
    val railCue = previewCue ?: active
    val playedThrough = railCue?.let(scale::playedThrough)
    val hasThumb = railCue != null && railCue in scale
    val colors = MaterialTheme.colorScheme
    val rail = colors.onSurfaceVariant.copy(alpha = .32f)
    val accented = enabled && (focused || previewCue != null)
    val thumb = when {
        !enabled -> colors.onSurfaceVariant
        accented -> colors.tertiary
        else -> colors.primary
    }
    val fill = if (enabled) thumb else thumb.copy(alpha = .78f)
    Canvas(modifier.clipToBounds()) {
        val layout = list.layoutInfo
        val rows = layout.visibleItemsInfo
        if (rows.isEmpty()) return@Canvas
        fun position(index: Int): Float = when {
            index < rows.first().index -> 0f
            index > rows.last().index -> size.height
            else -> rows.first { it.index == index }.center(layout)
        }
        val x = center.x
        val start = position(first)
        val end = position(last)
        fun segment(color: Color, from: Float, to: Float) {
            if (from != to) drawLine(color, Offset(x, from), Offset(x, to), 2.dp.toPx(), StrokeCap.Round)
        }
        segment(rail, start, end)
        if (playedThrough != null) segment(fill, start, position(playedThrough))
        // Never clamp an off-screen playhead to the edge of the viewport.
        if (hasThumb) rows.firstOrNull { it.index == railCue }?.let { row ->
            drawCircle(thumb, (if (previewCue != null) 8.dp else 6.dp).toPx(), Offset(x, row.center(layout)))
        }
    }
}

private fun LazyListItemInfo.center(layout: LazyListLayoutInfo) = offset - layout.viewportStartOffset + size / 2f

// A captured pointer can leave and return. Keep auto-follow suspended even outside the lane.
internal data class LyricRailPress(val cue: Int?)

/** The rail owns its drag; the lyric text still scrolls and treats a tap as one exact cue. */
internal fun Modifier.lyricRailInput(
    list: LazyListState,
    rtl: Boolean,
    scale: () -> LyricCueScale?,
    targetAt: (Int) -> LyricSeek?,
    seek: (LyricSeek, Boolean) -> Boolean,
    epoch: () -> Int,
    onPress: (LyricRailPress?) -> Unit,
): Modifier = pointerInput(list, rtl) {
    awaitEachGesture {
        val down = awaitFirstDown(pass = PointerEventPass.Initial)
        val startSize = size
        val laneStart = lyricHorizontalInset.roundToPx()
        val laneEnd = laneStart + lyricCueLaneWidth.roundToPx()
        fun inRailViewport(point: Offset): Boolean {
            val x = if (rtl) startSize.width - point.x else point.x
            return point.x >= 0f && point.x < startSize.width && point.y >= 0f && point.y < startSize.height &&
                x >= laneStart && x < laneEnd
        }
        if (!inRailViewport(down.position) || list.isScrollInProgress) return@awaitEachGesture
        val boundScale = scale() ?: return@awaitEachGesture
        val startIndex = boundScale.nearestVisible(list.layoutInfo, down.position.y, starting = true) ?: return@awaitEachGesture
        val basis = targetAt(startIndex)?.takeIf { seek(it, false) } ?: return@awaitEachGesture
        val startEpoch = epoch()
        down.consume()
        onPress(LyricRailPress(startIndex))
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.singleOrNull()?.takeIf { it.id == down.id } ?: break
                if (change.isConsumed || event.type == PointerEventType.Scroll || epoch() != startEpoch ||
                    list.isScrollInProgress || size != startSize || scale() !== boundScale) break
                // Keep capture across moves, but never snap or commit an escaped release.
                val index = if (inRailViewport(change.position))
                    boundScale.nearestVisible(list.layoutInfo, change.position.y, starting = false) else null
                change.consume()
                if (!change.pressed) {
                    if (index != null) {
                        // A drag may change the cue but can never rebind to another read or playback visit.
                        val candidate = basis.copy(index = index)
                        val live = targetAt(index)
                        if (live != null && live == candidate && live.lyrics === basis.lyrics) seek(candidate, true)
                    }
                    break
                }
                onPress(LyricRailPress(index))
            }
        } finally {
            onPress(null)
        }
    }
}
