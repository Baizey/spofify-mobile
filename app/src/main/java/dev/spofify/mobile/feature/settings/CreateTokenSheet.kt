package dev.spofify.mobile.feature.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.core.personal.TokenPermission
import dev.spofify.mobile.core.personal.validTokenName
import dev.spofify.mobile.designsystem.SheetHeading
import dev.spofify.mobile.designsystem.SpofifySheet
import dev.spofify.mobile.designsystem.SpofifySurfaces
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal enum class TokenLifetime(val label: String) {
    MONTH("30 days"), QUARTER("90 days"), YEAR("1 year"), CUSTOM("Custom date"), NEVER("Never");

    fun expiry(now: ZonedDateTime, custom: LocalDate?): Long? = when (this) {
        MONTH -> now.plusDays(30)
        QUARTER -> now.plusDays(90)
        YEAR -> now.plusYears(1)
        CUSTOM -> requireNotNull(custom).atStartOfDay(now.zone)
        NEVER -> null
    }?.toEpochSecond()
}

@Composable
internal fun CreateTokenSheet(dismiss: () -> Unit, create: (String, Set<TokenPermission>, Long?) -> Unit) {
    var name by remember { mutableStateOf("") }
    var permissions by remember { mutableStateOf(setOf(TokenPermission.READ)) }
    var lifetime by remember { mutableStateOf(TokenLifetime.MONTH) }
    var custom by remember { mutableStateOf<LocalDate?>(null) }
    var expanded by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    val valid = validTokenName(name)
    SpofifySheet(dismiss) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, bottom = 22.dp)) {
            SheetHeading("Create token")
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("Name") }, shape = SpofifySurfaces.control, isError = name.isNotEmpty() && !valid)
            if (name.isNotEmpty() && !valid) {
                Text("Use 1–80 characters without line breaks or control characters.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(20.dp))
            SettingsGroup("Permissions")
            TokenPermission.entries.forEach { permission ->
                val checked = permission in permissions
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox) { selected ->
                    permissions = if (selected) permissions + permission else permissions - permission
                }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Checkbox(checked, onCheckedChange = null)
                    Text(permission.wire.replaceFirstChar(Char::uppercase))
                }
            }
            if (permissions.isEmpty()) Text("Select at least one permission.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            Box {
                val value = if (lifetime == TokenLifetime.CUSTOM) {
                    val midnight = requireNotNull(custom).atStartOfDay(ZoneId.systemDefault())
                    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).format(midnight)
                } else lifetime.label
                SettingsLink("Lifetime", value) { expanded = true }
                val colors = MaterialTheme.colorScheme
                DropdownMenu(expanded, { expanded = false }, shape = SpofifySurfaces.panel,
                    containerColor = colors.surface, tonalElevation = 0.dp, border = BorderStroke(1.dp, colors.outlineVariant)) {
                    TokenLifetime.entries.forEach { option ->
                        DropdownMenuItem(text = { Text(option.label) }, onClick = {
                            expanded = false
                            if (option == TokenLifetime.CUSTOM) picking = true else lifetime = option
                        })
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 20.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(dismiss, Modifier.weight(1f).heightIn(min = 52.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurface)) { Text("Cancel") }
                Button({
                    val now = ZonedDateTime.now()
                    val expiry = lifetime.expiry(now, custom)
                    if (expiry != null && expiry <= now.toEpochSecond()) picking = true
                    else create(name.trim(), permissions, expiry)
                }, Modifier.weight(1f).heightIn(min = 52.dp), enabled = valid && permissions.isNotEmpty(),
                    shape = SpofifySurfaces.control) { Text("Create") }
            }
        }
    }
    if (picking) ExpiryPicker(custom, { picking = false }) {
        custom = it
        lifetime = TokenLifetime.CUSTOM
        picking = false
    }
}

// Material's picker encodes a calendar date at UTC midnight, not the user's expiration instant.
internal fun pickerDate(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExpiryPicker(initial: LocalDate?, dismiss: () -> Unit, select: (LocalDate) -> Unit) {
    val today = LocalDate.now()
    val state = rememberDatePickerState(
        initialSelectedDateMillis = initial?.takeIf { it > today }?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli(),
        selectableDates = remember(today) {
            object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = pickerDate(utcTimeMillis) > today
                override fun isSelectableYear(year: Int) = year >= today.year
            }
        })
    val date = state.selectedDateMillis?.let(::pickerDate)?.takeIf { it > today }
    DatePickerDialog(onDismissRequest = dismiss,
        confirmButton = { TextButton({ date?.let(select) }, enabled = date != null) { Text("Set date") } },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } }) {
        DatePicker(state, title = null, headline = null, showModeToggle = false)
    }
}
