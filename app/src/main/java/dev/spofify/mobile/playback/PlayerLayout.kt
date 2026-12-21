package dev.spofify.mobile.playback

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max
import kotlin.math.min

/** Breakpoints use the whole player window, not the height left after measuring the song. */
internal class PlayerMetrics(width: Dp, height: Dp) {
    val narrow = width < 380.dp
    private val compact = height < 780.dp
    private val medium = height < 860.dp
    private fun size(short: Int, regular: Int, tall: Int) = when {
        compact -> short
        medium -> regular
        else -> tall
    }

    val gutter = if (narrow) 16.dp else 20.dp
    val statusClearance = if (compact) 34.dp else 44.dp
    val bottom = if (compact) 5.dp else 10.dp
    val headerHeight = size(51, 55, 64).dp
    val headerGap = size(5, 8, 12).dp
    val artworkLimit = minOf(385.dp, width * (size(81, 85, 100) / 100f), height * (size(37, 38, 41) / 100f))
    val lyricHeight = if (compact) 67.dp else 84.dp
    val titleSize = size(24, 25, 29).sp
    val identityHeight = if (medium) 54.dp else 61.dp
    val identityGap = size(3, 5, 11).dp
    val timesGap = if (compact) 5.dp else 9.dp
    val transportHeight = size(68, 74, 80).dp
    val playDiameter = (width * .17f).coerceIn(48.dp, 68.dp)
    val footerGap = if (narrow) 7.dp else if (medium) 6.dp else 11.dp
    val footerHeight = if (compact) 48.dp else 54.dp
}

internal data class PlayerLayoutBudget(
    val artwork: Float,
    val gap: Float,
    val contentHeight: Float,
    val wholePlayerScrolls: Boolean,
)

/** Logical dp. Text metrics are supplied after native font scaling, not estimated from character counts. */
internal fun playerLayoutBudget(
    metrics: PlayerMetrics,
    width: Float,
    height: Float,
    header: Float,
    controls: Float,
    largeText: Boolean,
    lyricLineHeight: Float,
): PlayerLayoutBudget {
    require(listOf(width, height, header, controls, lyricLineHeight).all { it.isFinite() && it >= 0f })
    val artFloor = min(width, 164f)
    val artCap = if (largeText) artFloor else min(width, max(artFloor, metrics.artworkLimit.value))
    // Reserve this space even before lyrics settle so a read cannot resize the artwork.
    val minimumGap = max(metrics.lyricHeight.value, lyricLineHeight + 24f)
    val fixed = header + metrics.headerGap.value + controls
    val artwork = min(artCap, max(artFloor, height - fixed - minimumGap))
    val gap = max(minimumGap, height - fixed - artwork)
    val content = fixed + artwork + gap
    return PlayerLayoutBudget(artwork, gap, content, content > height + .01f)
}

/** Measures header/controls first in the same layout pass; lyric length never pushes transport down. */
@Composable
internal fun PlayerBodyLayout(
    metrics: PlayerMetrics,
    availableHeight: Dp,
    largeText: Boolean,
    modifier: Modifier = Modifier,
    header: @Composable () -> Unit,
    artwork: @Composable (Dp) -> Unit,
    gap: @Composable (Dp) -> Unit,
    controls: @Composable () -> Unit,
) {
    SubcomposeLayout(modifier) { constraints ->
        val width = constraints.maxWidth
        val natural = Constraints(minWidth = width, maxWidth = width, maxHeight = Constraints.Infinity)
        val headerPlaceable = subcompose("header") { Box(Modifier.fillMaxWidth()) { header() } }.single().measure(natural)
        val controlsPlaceable = subcompose("controls") { Box(Modifier.fillMaxWidth()) { controls() } }.single().measure(natural)
        val budget = playerLayoutBudget(metrics, width.toDp().value, availableHeight.value,
            headerPlaceable.height.toDp().value, controlsPlaceable.height.toDp().value,
            largeText, playerSupportingTextStyle.lineHeight.toDp().value)
        val artPixels = budget.artwork.dp.roundToPx()
        val headerGapPixels = metrics.headerGap.roundToPx()
        // Use the exact pixel remainder in a fitted layout; rounding must not create a one-pixel scroll.
        val gapPixels = if (budget.wholePlayerScrolls) budget.gap.dp.roundToPx() else
            (availableHeight.roundToPx() - headerPlaceable.height - controlsPlaceable.height - headerGapPixels - artPixels).coerceAtLeast(0)
        val art = subcompose("artwork") { artwork(artPixels.toDp()) }.single()
            .measure(Constraints.fixed(artPixels, artPixels))
        val gapPlaceable = subcompose("gap") { Box(Modifier.fillMaxWidth()) { gap(gapPixels.toDp()) } }.single()
            .measure(Constraints.fixed(width, gapPixels))
        val total = headerPlaceable.height + headerGapPixels + artPixels + gapPixels + controlsPlaceable.height
        layout(width, total) {
            headerPlaceable.placeRelative(0, 0)
            val artTop = headerPlaceable.height + headerGapPixels
            // The cover travels over the controls on its way to and from the mini player.
            art.placeRelative((width - artPixels) / 2, artTop, zIndex = 1f)
            gapPlaceable.placeRelative(0, artTop + artPixels)
            controlsPlaceable.placeRelative(0, artTop + artPixels + gapPixels)
        }
    }
}
