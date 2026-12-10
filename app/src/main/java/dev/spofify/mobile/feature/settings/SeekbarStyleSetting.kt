package dev.spofify.mobile.feature.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.spofify.mobile.designsystem.SheetHeading
import dev.spofify.mobile.designsystem.SpofifySheet
import dev.spofify.mobile.playback.SeekbarStyle
import dev.spofify.mobile.storage.SeekbarPreferences

@Composable
internal fun SeekbarStyleSetting(preferences: SeekbarPreferences) {
    val style by preferences.style.collectAsStateWithLifecycle()
    var choosing by rememberSaveable { mutableStateOf(false) }
    SettingsLink("Seekbar style", style.label) { choosing = true }
    if (choosing) SpofifySheet({ choosing = false }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, bottom = 22.dp)) {
            SheetHeading("Seekbar style")
            Column(Modifier.selectableGroup()) {
                SeekbarStyle.entries.forEach { option ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(option == style, role = Role.RadioButton, onClick = {
                            preferences.select(option)
                            choosing = false
                        }).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        RadioButton(selected = option == style, onClick = null)
                        Text(option.label, Modifier.weight(1f))
                    }
                }
            }
        }
    }
}
