package dev.spofify.mobile.feature.settings

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.designsystem.SpofifySwitchIndicator

@Composable
internal fun SettingsSwitch(setting: Setting, checked: Boolean, height: Dp, enabled: Boolean = true,
    onChange: (Boolean) -> Unit) {
    val change by rememberUpdatedState(onChange)
    Row(Modifier.fillMaxWidth().heightIn(min = height).settingTarget(setting.label, focusable = enabled)
        .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
        .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(13.dp)) {
        if (setting == Setting.OFFLINE) SpofifyIcon(SpofifyGlyph.Offline, null, Modifier.size(24.dp),
            MaterialTheme.colorScheme.onSurfaceVariant)
        Text(setting.label, Modifier.weight(1f), style = if (setting == Setting.METERED)
            MaterialTheme.typography.bodyLarge else MaterialTheme.typography.labelLarge)
        // Drag only on the switch itself; the whole row remains a single Android switch target.
        SpofifySwitchIndicator(checked, enabled, Modifier.pointerInput(checked, enabled) {
            if (!enabled) return@pointerInput
            var distance = 0f
            detectHorizontalDragGestures(onDragStart = { distance = 0f }, onDragEnd = {
                if (kotlin.math.abs(distance) >= 8.dp.toPx() && (distance > 0) != checked) change(!checked)
            }) { _, delta -> distance += delta }
        })
    }
}
