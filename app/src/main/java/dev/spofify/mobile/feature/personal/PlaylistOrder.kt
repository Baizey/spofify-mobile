package dev.spofify.mobile.feature.personal

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import dev.spofify.mobile.core.personal.PlaylistLayout
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import kotlin.math.roundToInt

internal data class OrderTarget(val node: PlaylistNode?, val placement: Placement) {
    val label get() = when (placement) {
        Placement.ABOVE -> "Above ${node?.name}"
        Placement.BELOW -> "Below ${node?.name}"
        Placement.INSIDE, Placement.PARENT -> "Into ${node?.name ?: "Playlists"}"
    }
}

/** One interaction, bound to the full confirmed order rather than mutable lazy-list indices. */
internal class PlaylistOrder(
    private val layout: PlaylistLayout,
    private val folder: PlaylistNode?,
    val parent: PlaylistNode?,
    private val siblings: List<PlaylistNode>,
    private val commit: (PlaylistLayout, String, String?) -> Unit,
) {
    var lifted by mutableStateOf<PlaylistNode?>(null)
        private set
    var pointer by mutableStateOf<Offset?>(null)
        private set
    var target by mutableStateOf<OrderTarget?>(null)
        private set
    private var slots = emptyList<OrderTarget?>()
    private var slot by mutableIntStateOf(0)
    val keyboard get() = lifted != null && pointer == null
    val canGoUp get() = slot > 0
    val canGoDown get() = slot < slots.lastIndex

    fun feedback(node: PlaylistNode) = CardFeedback(lifted?.key == node.key,
        target?.takeIf { it.node?.key == node.key }?.placement)

    private fun proposal(destination: OrderTarget): PlaylistLayout? {
        val key = lifted?.key ?: return null
        if (destination.node?.key == key) return null
        return when (destination.placement) {
            Placement.PARENT -> if (folder != null) layout.move(key, parent?.key) else null
            Placement.INSIDE -> layout.move(key, destination.node?.key ?: return null)
            // Android draws the first sibling at the bottom, so above means *after* in preorder.
            Placement.ABOVE, Placement.BELOW -> layout.move(key, folder?.key, destination.node?.key,
                after = destination.placement == Placement.ABOVE)
        }
    }

    fun lift(source: PlaylistNode, at: Offset? = null) {
        lifted = source
        pointer = at
        target = null
        if (at != null) return
        slots = buildList {
            if (folder != null) add(OrderTarget(parent, Placement.PARENT))
            // One keyboard stop per distinct insertion gap, plus the middle of every valid folder.
            var above = true
            for (node in siblings.asReversed()) {
                if (node.key == source.key) {
                    above = false
                    slot = size
                    add(null)
                } else {
                    if (above) add(OrderTarget(node, Placement.ABOVE))
                    if (node.folder) {
                        val inside = OrderTarget(node, Placement.INSIDE)
                        if (proposal(inside) != null) add(inside)
                    }
                    if (!above) add(OrderTarget(node, Placement.BELOW))
                }
            }
        }
    }

    fun aim(offset: Int) {
        if (!keyboard) return
        slot = (slot + offset).coerceIn(slots.indices)
        target = slots[slot]
    }

    fun select(node: PlaylistNode) {
        if (!keyboard) lift(node)
        else if (lifted?.key == node.key) cancel()
        else {
            val next = slots.indexOfFirst { it?.node?.key == node.key && (!node.folder || it.placement == Placement.INSIDE) }
            if (next >= 0) aim(next - slot)
        }
    }

    fun place(destination: OrderTarget? = target) {
        val source = lifted ?: return
        val next = destination?.let(::proposal)
        cancel()
        if (next == null) return
        val nested = destination.placement in setOf(Placement.INSIDE, Placement.PARENT)
        commit(next, if (nested) "Moved to ${destination.node?.name ?: "Playlists"}" else "Order updated",
            source.key.takeUnless { nested })
    }

    fun cancel() {
        lifted = null
        target = null
        pointer = null
        slots = emptyList()
    }

    fun key(event: KeyEvent): Boolean {
        if (lifted == null) return false
        if (event.key == Key.Tab) { cancel(); return false }
        if (event.type != KeyEventType.KeyDown) return event.key in setOf(Key.Spacebar, Key.Enter, Key.NumPadEnter)
        when (event.key) {
            Key.Escape -> cancel()
            Key.DirectionUp -> aim(-1)
            Key.DirectionDown -> aim(1)
            Key.MoveHome -> aim(-slots.size)
            Key.MoveEnd -> aim(slots.size)
            Key.Spacebar, Key.Enter, Key.NumPadEnter -> if (keyboard && event.nativeKeyEvent.repeatCount == 0) place()
            else -> return false
        }
        return true
    }

    fun rowModifier(node: PlaylistNode) = Modifier.onPreviewKeyEvent { event ->
        if (event.key != Key.Spacebar) return@onPreviewKeyEvent false
        if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) lift(node)
        true
    }.semantics {
        if (lifted?.key == node.key) stateDescription = "Lifted"
        else if (target?.node?.key == node.key) stateDescription = target?.label.orEmpty()
        customActions = when {
            lifted == null -> listOf(CustomAccessibilityAction("Lift ${node.name}") { lift(node); true })
            lifted?.key == node.key -> listOf(CustomAccessibilityAction("Cancel move") { cancel(); true })
            else -> listOf(Placement.ABOVE, Placement.INSIDE, Placement.BELOW).mapNotNull { placement ->
                if (placement == Placement.INSIDE && !node.folder) return@mapNotNull null
                val destination = OrderTarget(node, placement)
                if (proposal(destination) == null) return@mapNotNull null
                CustomAccessibilityAction("Place ${destination.label}") { place(destination); true }
            }
        }
    }

    /** Lazy layout offsets start at the bottom (before-content padding excluded). */
    fun hit(list: LazyListState, position: Offset, padding: Float): Pair<PlaylistNode, Float>? {
        val info = list.layoutInfo
        if (position.x !in padding..(info.viewportSize.width - padding) || position.y !in 0f..info.viewportSize.height.toFloat()) return null
        val y = info.viewportEndOffset - position.y
        for (item in info.visibleItemsInfo) {
            val margin = info.mainAxisItemSpacing / 2f
            if (y !in item.offset - margin..item.offset + item.size + margin) continue
            val node = siblings.getOrNull(item.index)?.takeIf { it.key == item.key } ?: return null
            return node to (1f - (y - item.offset) / item.size)
        }
        return null
    }

    fun drag(list: LazyListState, position: Offset, header: Int) {
        if (lifted == null) return
        pointer = position
        val destination = if (position.y < 0 && position.y >= -header && folder != null &&
            position.x in 0f..list.layoutInfo.viewportSize.width.toFloat()) OrderTarget(parent, Placement.PARENT)
        else hit(list, position, 0f)?.let { (node, fraction) ->
            OrderTarget(node, when {
                node.folder && fraction in 0.23f..0.77f -> Placement.INSIDE
                fraction < .5f -> Placement.ABOVE
                else -> Placement.BELOW
            })
        }
        if (destination != target) target = destination?.takeIf { proposal(it) != null }
    }
}

/** Own the gesture above the lazy items so scrolling the original row off-screen cannot abort a drag. */
internal fun Modifier.orderGestures(order: PlaylistOrder?, list: LazyListState, header: Int, gutter: Float): Modifier {
    if (order == null) return this
    return pointerInput(order, list, header, gutter) {
        try {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val (source, fraction) = order.hit(list, down.position, gutter) ?: return@awaitEachGesture
                if (fraction !in 0f..1f) return@awaitEachGesture
                var dragging = false
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val pointer = event.changes.singleOrNull()?.takeIf { it.id == down.id && !it.isConsumed }
                    if (pointer == null) {
                        if (dragging) order.cancel()
                        break
                    }
                    if (!dragging && pointer.pressed && (pointer.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                        order.lift(source, pointer.position)
                        dragging = true
                    }
                    if (dragging) {
                        pointer.consume()
                        order.drag(list, pointer.position, header)
                        if (!pointer.pressed) order.place()
                    }
                    if (!pointer.pressed) break
                }
            }
        } finally {
            // A remeasured header can restart pointer input during a keyboard or TalkBack lift.
            if (order.pointer != null) order.cancel()
        }
    }
}

@Composable
internal fun BoxScope.OrderDrag(order: PlaylistOrder, library: PlaylistLibrary, list: LazyListState, header: Int, loader: ImageLoader) {
    val source = library.nodes[order.lifted?.key] ?: return
    if (order.pointer == null) return
    val density = LocalDensity.current
    LaunchedEffect(order, list, header, density) {
        val edge = with(density) { 32.dp.toPx() }
        val speed = with(density) { 6.dp.toPx() }
        while (true) {
            withFrameNanos { }
            val at = order.pointer ?: break
            val height = list.layoutInfo.viewportSize.height
            val dy = when {
                at.y !in 0f..height.toFloat() -> 0f
                at.y < edge -> speed
                at.y > height - edge -> -speed
                else -> 0f
            }
            if (dy != 0f && list.scrollBy(dy) != 0f) order.drag(list, at, header)
        }
    }
    val shape = RoundedCornerShape(11.dp)
    Row(Modifier.align(Alignment.TopCenter).offset {
        IntOffset(0, (order.pointer?.y ?: 0f).roundToInt() - 64.dp.roundToPx())
    }.widthIn(max = 245.dp).height(52.dp).background(Color(0xF71F3630), shape)
        .border(1.dp, MaterialTheme.colorScheme.primary, shape).padding(horizontal = 13.dp).clearAndSetSemantics {},
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        if (source.summary != null) PlaylistPanorama(source.summary, loader, Modifier.size(34.dp))
        else SpofifyIcon(SpofifyGlyph.Folder, null, Modifier.size(22.dp), MaterialTheme.colorScheme.primary)
        Text(source.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
    }
}
