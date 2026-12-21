package dev.spofify.mobile.playback

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import dev.spofify.mobile.designsystem.SpofifyDialogSystemBars
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** The activity and dialog have different roots. Keep their handoff scoped to this dock. */
internal class BloomOrigin {
    var card by mutableStateOf<Rect?>(null)
    var cover by mutableStateOf<Rect?>(null)
    var preview: BloomArt? = null
}

internal val LocalBloomOrigin = compositionLocalOf<BloomOrigin?> { null }

internal fun LayoutCoordinates.screenRect(): Rect? {
    val position = positionOnScreen()
    return if (position.isSpecified && size.width > 0 && size.height > 0) Rect(position, size.toSize()) else null
}

/** No platform fade/dim on top of the player reveal. The dialog still owns focus and system Back. */
@Composable
internal fun BloomDialog(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        SpofifyDialogSystemBars()
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(window) {
            window?.setDimAmount(0f)
            window?.setWindowAnimations(0)
            onDispose { }
        }
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface, content = content)
    }
}

@Composable
internal fun rememberBloomMotion(expanded: Boolean): BloomMotion {
    val origin = LocalBloomOrigin.current
    val scope = rememberCoroutineScope()
    val motion = remember(origin) { BloomMotion(origin, scope) }
    LaunchedEffect(motion, expanded) { motion.reveal(expanded) }
    return motion
}

/** The clip and the travelling cover use the same clock. No layout or transport work per frame. */
internal class BloomMotion(private val origin: BloomOrigin?, private val scope: CoroutineScope) {
    private val progress = Animatable(0f)
    private var leavingForCredit by mutableStateOf(false)
    val visible by derivedStateOf { !leavingForCredit && progress.value > 0f }
    // A held press or seek belongs to one settled opening, never the next opening.
    var inputSession by mutableStateOf<Any?>(null)
        private set
    private var pull by mutableFloatStateOf(0f)
    private var restore: Job? = null
    private var dialogPosition by mutableStateOf(Offset.Zero)
    private var destination by mutableStateOf<Rect?>(null)

    fun dismiss(forCredit: Boolean = false) {
        inputSession = null
        // The new destination must own system Back immediately, not after a modal exit animation.
        if (forCredit) leavingForCredit = true
    }

    suspend fun reveal(expanded: Boolean) {
        inputSession = null
        if (expanded) leavingForCredit = false
        val target = if (expanded) 1f else 0f
        if (leavingForCredit || target == progress.value || origin?.card == null ||
            scope.coroutineContext[MotionDurationScale]?.scaleFactor == 0f) {
            progress.snapTo(target)
        } else {
            val spec = if (expanded) tween<Float>(310, easing = CubicBezierEasing(.2f, .8f, .25f, 1f))
                else tween<Float>(238, easing = CubicBezierEasing(.35f, 0f, .32f, 1f))
            progress.animateTo(target, spec)
        }
        if (expanded) inputSession = Any() else pull = 0f
    }

    fun drag(distance: Float) {
        if (scope.coroutineContext[MotionDurationScale]?.scaleFactor == 0f) return
        restore?.cancel()
        pull = distance * .7f
    }

    fun cancelDrag() {
        if (pull == 0f) return
        restore?.cancel()
        restore = scope.launch { animate(pull, 0f, animationSpec = tween(160)) { value, _ -> pull = value } }
    }

    val frame = Modifier.onGloballyPositioned { it.screenRect()?.let { bounds -> dialogPosition = bounds.topLeft } }
        .graphicsLayer { alpha = .45f + .55f * progress.value }
        .drawWithContent {
            val amount = progress.value
            val card = origin?.card
            // Drawing, not laying out or moving the pointer coordinates, keeps the drag threshold stable.
            translate(top = pull * amount) {
                if (amount >= 1f || card == null) this@drawWithContent.drawContent()
                else {
                    val bounds = lerp(card.translate(-dialogPosition), size.toRect(), amount)
                    val corner = CornerRadius(16.dp.toPx() * (1f - amount))
                    val mask = Path().apply { addRoundRect(RoundRect(bounds, corner)) }
                    clipPath(mask) { this@drawWithContent.drawContent() }
                }
            }
        }

    // Measure the wrapper, never the translated layer inside it.
    val coverBounds = Modifier.onGloballyPositioned { destination = it.screenRect() }
    val coverTransform = Modifier.graphicsLayer {
        val from = origin?.cover
        val to = destination
        val remaining = 1f - progress.value
        if (from != null && to != null && remaining > 0f) {
            translationX = (from.center.x - to.center.x) * remaining
            translationY = (from.center.y - to.center.y) * remaining
            scaleX = 1f + (from.width / to.width - 1f) * remaining
            scaleY = scaleX
        }
    }
}
