package dev.spofify.mobile.feature.library

import androidx.compose.animation.*
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.spofify.mobile.designsystem.Spacing
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon

internal val HorizonEasing = CubicBezierEasing(.2f, .7f, .25f, 1f)

internal class HorizonState(
    private val scroll: ScrollableState,
    val constrained: Boolean,
    private val reverseLayout: Boolean,
    foldedState: MutableState<Boolean>,
) : NestedScrollConnection {
    var folded by foldedState

    // Folding can remove all scroll range. A pull back toward index zero should still
    // restore controls: down for a regular grid, up for a bottom-anchored playlist.
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        val returning = if (reverseLayout) available.y < 0 else available.y > 0
        if (!constrained && source == NestedScrollSource.UserInput && returning &&
            !scroll.canScrollForward && !scroll.canScrollBackward) folded = false
        return Offset.Zero
    }
}

@Composable
internal fun rememberHorizon(list: LazyListState, height: Dp, reverseLayout: Boolean = false) =
    rememberHorizon(list, height, reverseLayout) {
        list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
    }

@Composable
internal fun rememberHorizon(grid: LazyGridState, height: Dp) = rememberHorizon(grid, height, reverseLayout = false) {
    grid.firstVisibleItemIndex to grid.firstVisibleItemScrollOffset
}

/** Index zero is the resting edge, including the bottom of a reverse playlist. Observe the
 * anchor, not viewport height: manual expansion and swapping filter lists must not reset it. */
@Composable
private fun rememberHorizon(
    scroll: ScrollableState, height: Dp, reverseLayout: Boolean, position: () -> Pair<Int, Int>,
): HorizonState {
    val constrained = height < 300.dp
    // IME and split-screen overrides must not overwrite the regular presentation.
    val regular = rememberSaveable { mutableStateOf(false) }
    val folded = if (constrained) remember { mutableStateOf(true) } else regular
    val horizon = remember(scroll, folded, reverseLayout) { HorizonState(scroll, constrained, reverseLayout, folded) }
    val threshold = with(LocalDensity.current) { 9.dp.roundToPx() }
    LaunchedEffect(horizon, threshold) {
        var last = position()
        snapshotFlow(position).collect { current ->
            val (row, offset) = current
            val away = row > last.first || row == last.first && offset > last.second
            when {
                away && (row > 0 || offset > threshold) -> horizon.folded = true
                !constrained && current != last && row == 0 && offset == 0 && scroll.canScrollForward -> horizon.folded = false
            }
            last = current
        }
    }
    return horizon
}

@Composable
internal fun HorizonHeader(
    horizon: HorizonState,
    title: String,
    collection: String,
    short: Boolean,
    artwork: @Composable BoxScope.(folded: Boolean) -> Unit,
    topActions: @Composable RowScope.(button: Modifier) -> Unit = {},
    controls: @Composable () -> Unit,
) {
    val folded = horizon.folded
    val colors = MaterialTheme.colorScheme
    val inset by animateDpAsState(if (folded || short) 0.dp else 6.dp, tween(220, easing = HorizonEasing), label = "Banner inset")
    val button = Modifier.size(Spacing.target).padding(2.dp).background(Color.Black.copy(alpha = .46f), CircleShape)
    Box(Modifier.fillMaxWidth()) {
        artwork(folded)
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(
            0f to Color.Black.copy(alpha = .35f), .38f to Color.Black.copy(alpha = .12f),
            .68f to Color.Black.copy(alpha = .64f), 1f to colors.background)))
        Column {
            Row(Modifier.fillMaxWidth().background(if (folded) Color.Black.copy(alpha = .46f) else Color.Transparent)
                .padding(horizontal = Spacing.page, vertical = inset).heightIn(min = Spacing.target),
                verticalAlignment = Alignment.CenterVertically) {
                if (folded) {
                    Row(Modifier.weight(1f).heightIn(min = Spacing.target)
                        .clickable(onClickLabel = "Expand $collection controls", role = Role.Button) { horizon.folded = false },
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(title, Modifier.weight(1f).semantics { heading() }, color = Color.White,
                            style = MaterialTheme.typography.titleMedium.copy(fontSize = 20.sp, lineHeight = 24.sp,
                                letterSpacing = (-.7).sp, fontWeight = FontWeight.Bold),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        SpofifyIcon(SpofifyGlyph.Down, null, Modifier.size(20.dp), Color.White)
                    }
                } else {
                    if (horizon.constrained) IconButton({ horizon.folded = true }, button) {
                        SpofifyIcon(SpofifyGlyph.Up, "Collapse $collection controls", tint = Color.White)
                    }
                    Spacer(Modifier.weight(1f))
                    topActions(button)
                }
            }
            // Compose's animation clock applies the system motion duration scale, including 0.
            AnimatedVisibility(!folded,
                enter = expandVertically(tween(220, easing = HorizonEasing), expandFrom = Alignment.Top) + fadeIn(tween(160)),
                exit = shrinkVertically(tween(220, easing = HorizonEasing), shrinkTowards = Alignment.Top) + fadeOut(tween(110))) {
                controls()
            }
        }
    }
}
