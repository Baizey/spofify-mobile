package dev.spofify.mobile.feature.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.auth.SessionRepository
import dev.spofify.mobile.core.personal.ApiToken
import dev.spofify.mobile.core.personal.ApiTokenClient
import dev.spofify.mobile.core.personal.IssuedToken
import dev.spofify.mobile.core.personal.TokenLimitReached
import dev.spofify.mobile.designsystem.SpofifySurfaces
import dev.spofify.mobile.feature.personal.PersonalConfirmSheet
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ApiTokensScreen(identity: AccountIdentity, sessions: SessionRepository) {
    // Manual offline retires the grant; a player socket interruption alone must not lose a secret.
    val current by sessions.onlineGrant.collectAsState()
    val grant = current?.takeIf { it.identity == identity }
    if (grant == null) {
        SettingsPage("API tokens") { TokenCaption("Connect to manage API tokens.") }
    } else key(grant) {
        // Forget all data, dialogs and work on navigation, sign-out or grant retirement.
        OnlineTokens(sessions, grant)
    }
}

@Composable
private fun OnlineTokens(sessions: SessionRepository, grant: OnlineGrant) {
    val client = remember { ApiTokenClient(sessions, grant) }
    val scope = rememberCoroutineScope()
    val formatter = remember { DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
        .withZone(ZoneId.systemDefault()) }
    fun date(seconds: Long) = formatter.format(Instant.ofEpochSecond(seconds))
    var tokens by remember { mutableStateOf<List<ApiToken>?>(null) }
    val details = remember(tokens) {
        buildMap {
            for (group in tokens.orEmpty().groupBy { it.name }.values) {
                if (group.size == 1) continue
                for (token in group) {
                    val suffix = token.id.takeLast(8)
                    val unique = group.none { it.id != token.id && it.id.endsWith(suffix) }
                    val id = if (token.id.length > 8 && unique) "…$suffix" else token.id
                    put(token.id, "Created ${date(token.createdAt)} · ID $id")
                }
            }
        }
    }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }
    var revoking by remember { mutableStateOf<ApiToken?>(null) }
    // Never use saved state, a ViewModel or a route argument for the secret.
    var issued by remember { mutableStateOf<IssuedToken?>(null) }

    suspend fun load() {
        try {
            val result = client.list()
            sessions.publishIfCurrent(grant) { tokens = result }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            sessions.publishIfCurrent(grant) {
                error = listOfNotNull(error, "Couldn’t load API tokens.").joinToString(" ")
            }
        } finally {
            sessions.publishIfCurrent(grant) { busy = false }
        }
    }
    LaunchedEffect(client) { load() }

    fun write(failure: String, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        creating = false
        revoking = null
        scope.launch {
            try {
                action()
                sessions.publishIfCurrent(grant) { busy = false }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (problem: Exception) {
                // The server might have committed. Reconcile with a GET, never replay the write.
                sessions.publishIfCurrent(grant) {
                    error = if (problem is TokenLimitReached) "Token limit reached. Revoke an unused or expired token." else failure
                    tokens = null
                }
                load()
            }
        }
    }

    SettingsPage("API tokens") {
        error?.let {
            Text(it, Modifier.padding(vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        tokens?.let { items ->
            Button({ creating = true }, Modifier.fillMaxWidth().padding(vertical = 8.dp),
                enabled = !busy, shape = SpofifySurfaces.control) { Text("Create token") }
            if (items.isEmpty()) TokenCaption("No API tokens")
            items.forEach { token -> TokenRow(token, details[token.id], ::date, !busy) { revoking = token } }
        }
    }
    if (creating) CreateTokenSheet({ creating = false }) { name, permissions, expiry ->
        write("Couldn’t confirm creation. Revoke any token you didn’t copy.") {
            val result = client.create(name, permissions, expiry)
            sessions.publishIfCurrent(grant) {
                tokens = listOf(result.token) + tokens.orEmpty()
                issued = result
            }
        }
    }
    revoking?.let { token ->
        val detail = details[token.id]?.let { "$it\n\n" }.orEmpty()
        PersonalConfirmSheet("Revoke “${token.name}”?", detail + "Apps using this token will lose access immediately.", "Revoke",
            onDismiss = { revoking = null }) {
            write("Couldn’t confirm revocation.") {
                client.revoke(token.id)
                sessions.publishIfCurrent(grant) { tokens = tokens.orEmpty().filterNot { it.id == token.id } }
            }
        }
    }
    issued?.let { result ->
        TokenSecretDialog(result.secret, current = { sessions.onlineGrant.value === grant }) { issued = null }
    }
}

@Composable
private fun TokenRow(token: ApiToken, detail: String?, date: (Long) -> String, enabled: Boolean, revoke: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(token.name, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) TokenCaption(detail)
            TokenCaption(token.permissions.joinToString(" · ") { it.replaceFirstChar(Char::uppercase) })
            TokenCaption(when (val expires = token.expiresAt) {
                null -> "Never expires"
                else -> if (expires <= Instant.now().epochSecond) "Expired ${date(expires)}" else "Expires ${date(expires)}"
            })
            TokenCaption(token.lastUsedAt?.let { "Last used ${date(it)}" } ?: "Never used")
        }
        TextButton(revoke, enabled = enabled, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.semantics {
                contentDescription = listOfNotNull("Revoke ${token.name}", detail).joinToString(", ")
            }) { Text("Revoke") }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun TokenCaption(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

internal fun sensitiveTokenClip(secret: String) = ClipData.newPlainText("API token", secret).apply {
    description.extras = PersistableBundle().apply {
        // ClipDescription.EXTRA_IS_SENSITIVE, including on versions before API 33.
        putBoolean("android.content.extra.IS_SENSITIVE", true)
    }
}

@Composable
private fun TokenSecretDialog(secret: String, current: () -> Boolean, done: () -> Unit) {
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    var copied by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = done,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false),
        shape = SpofifySurfaces.panel, title = { Text("Token created") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Copy this token now. It won’t be shown again.")
                Text(secret, Modifier.clearAndSetSemantics { password(); contentDescription = "API token" },
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                if (failed) Text("Clipboard unavailable.", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(enabled = !copied && !failed, onClick = {
                if (!current()) return@TextButton
                try {
                    checkNotNull(clipboard).setPrimaryClip(sensitiveTokenClip(secret))
                    copied = true
                } catch (_: RuntimeException) { failed = true }
            }) { Text(if (copied) "Copied" else "Copy token") }
        },
        confirmButton = { TextButton(done) { Text("Done") } })
}
