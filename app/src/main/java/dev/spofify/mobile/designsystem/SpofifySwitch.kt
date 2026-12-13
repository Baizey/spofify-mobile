package dev.spofify.mobile.designsystem

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp

/** Reference-sized decoration. Its enclosing 48dp-or-larger toggleable row owns input and semantics. */
@Composable
internal fun SpofifySwitchIndicator(checked: Boolean, enabled: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(20.dp)
    val position = animateFloatAsState(if (checked) 1f else 0f, tween(150), label = "Switch").value
    Box(modifier.size(width = 44.dp, height = 26.dp).alpha(if (enabled) 1f else .45f)
        .background(lerp(colors.surfaceVariant, colors.primary, position), shape)
        .border(1.dp, lerp(colors.outline, colors.primary, position), shape)
        .padding(4.dp), contentAlignment = Alignment.CenterStart) {
        Box(Modifier.offset(x = 18.dp * position).size(18.dp)
            .background(lerp(colors.onSurfaceVariant, colors.onPrimary, position), CircleShape))
    }
}
