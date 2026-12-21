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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.auth.SessionRepository
import dev.spofify.mobile.core.origin.ServerOrigin
import dev.spofify.mobile.core.personal.ApiToken
import dev.spofify.mobile.core.personal.ApiTokenClient
import dev.spofify.mobile.core.personal.IssuedToken
import dev.spofify.mobile.core.personal.TokenLimitReached
import dev.spofify.mobile.designsystem.CivilClockEffect
import dev.spofify.mobile.designsystem.SpofifySurfaces
import dev.spofify.mobile.feature.personal.PersonalConfirmSheet
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** No polling or network requests. Expirations are epoch seconds; null means no deadline. */
@Composable
internal fun tokenClock(expirations: List<Long?>, readClock: () -> Instant = Instant::now): Long {
    var now by remember(expirations) { mutableStateOf(readClock()) }
    CivilClockEffect(expirations.any { it != null }) { now = readClock() }
    LaunchedEffect(now, expirations) {
        val next = expirations.filterNotNull().filter { it > now.epochSecond }.minOrNull() ?: return@LaunchedEffect
        delay((next - now.epochSecond) * 1000 - now.nano / 1_000_000)
        now = readClock()
    }
    return now.epochSecond
}

@Composable
internal fun ApiTokensScreen(
    identity: AccountIdentity,
    sessions: SessionRepository,
    mode: @Composable (Dp) -> Unit,
    onExpirations: (List<Long?>?) -> Unit,
) {
    // Manual offline retires the grant; a player socket interruption alone must not lose a secret.
    val current by sessions.onlineGrant.collectAsState()
    val grant = current?.takeIf { it.identity == identity }
    if (grant == null) {
        SettingsPage(SettingsSection.TOKENS.title) { layout ->
            Box(Modifier.fillMaxWidth().heightIn(min = (layout.bodyHeight - layout.major).coerceAtLeast(64.dp)),
                contentAlignment = Alignment.Center) { TokenCaption("Connect to manage MCP tokens.") }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            mode(layout.major)
        }
    } else key(grant) {
        // Forget all data, dialogs and work on navigation, sign-out or grant retirement.
        OnlineTokens(sessions, grant, onExpirations)
    }
}

@Composable
private fun OnlineTokens(sessions: SessionRepository, grant: OnlineGrant, onExpirations: (List<Long?>?) -> Unit) {
    val client = remember { ApiTokenClient(sessions, grant) }
    val setup = remember { McpSetup(ServerOrigin.parse(grant.identity.origin)) }
    val scope = rememberCoroutineScope()
    val formatter = remember { DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
        .withZone(ZoneId.systemDefault()) }
    fun date(seconds: Long) = formatter.format(Instant.ofEpochSecond(seconds))
    var tokens by remember { mutableStateOf<List<ApiToken>?>(null) }
    val expirations = remember(tokens) { tokens?.map { it.expiresAt } }
    val now = tokenClock(expirations.orEmpty())
    LaunchedEffect(expirations) {
        sessions.publishIfCurrent(grant) { onExpirations(expirations) }
    }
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
                error = listOfNotNull(error, "Couldn’t load MCP tokens.").joinToString(" ")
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

    SettingsPage(SettingsSection.TOKENS.title) {
        error?.let {
            Text(it, Modifier.padding(vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        tokens?.let { items ->
            Button({ creating = true }, Modifier.fillMaxWidth().padding(vertical = 8.dp),
                enabled = !busy, shape = SpofifySurfaces.control) { Text("Create token") }
            McpCopyActions(setup, current = { sessions.onlineGrant.value === grant })
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (items.isEmpty()) TokenCaption("No MCP tokens")
            items.forEach { token -> TokenRow(token, details[token.id], ::date, now, !busy) { revoking = token } }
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
        val done = { issued = null }
        Dialog(onDismissRequest = done,
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false)) {
            TokenCreatedPanel(setup, result, current = { issued === result && sessions.onlineGrant.value === grant }, done = done)
        }
    }
}

@Composable
private fun TokenRow(token: ApiToken, detail: String?, date: (Long) -> String, now: Long, enabled: Boolean, revoke: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(token.name, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) TokenCaption(detail)
            TokenCaption(token.permissions.joinToString(" · ") { it.replaceFirstChar(Char::uppercase) })
            TokenCaption(when (val expires = token.expiresAt) {
                null -> "Never expires"
                else -> if (expires <= now) "Expired ${date(expires)}" else "Expires ${date(expires)}"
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

internal fun sensitiveTokenClip(secret: String) = ClipData.newPlainText("MCP token", secret).apply {
    description.extras = PersistableBundle().apply {
        // ClipDescription.EXTRA_IS_SENSITIVE, including on versions before API 33.
        putBoolean("android.content.extra.IS_SENSITIVE", true)
    }
}

@Composable
internal fun TokenCreatedPanel(setup: McpSetup, issued: IssuedToken, current: () -> Boolean, done: () -> Unit) {
    Surface(shape = SpofifySurfaces.panel) {
        Column(Modifier.fillMaxWidth().padding(20.dp)) {
            Text("Token created", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("The configuration includes your token. It won’t be shown again.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(issued.secret, Modifier.clearAndSetSemantics { password(); contentDescription = "MCP token" },
                    style = MaterialTheme.typography.bodyMedium)
                McpCopyActions(setup, issued, current)
            }
            TextButton(done, Modifier.align(Alignment.End)) { Text("Done") }
        }
    }
}

@Composable
private fun McpCopyActions(setup: McpSetup, issued: IssuedToken? = null, current: () -> Boolean) {
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    var copied by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied != null) {
            delay(2_000)
            copied = null
        }
    }
    fun copy(label: String, clip: () -> ClipData) {
        if (!current()) return
        try {
            checkNotNull(clipboard).setPrimaryClip(clip())
            copied = label
        } catch (_: RuntimeException) { failed = true }
    }
    @Composable fun Label(action: String) {
        Text(if (copied == action) "Copied" else action, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            textAlign = TextAlign.Center)
    }
    Column {
        if (issued != null) {
            val action = "Copy configuration"
            Button({ copy(action) { sensitiveTokenClip(setup.configuration(issued)) } },
                Modifier.fillMaxWidth(), enabled = !failed && copied != action, shape = SpofifySurfaces.control) { Label(action) }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val endpoint = "Copy endpoint"
            TextButton({ copy(endpoint) { ClipData.newPlainText("MCP endpoint", setup.endpoint) } },
                Modifier.weight(1f), enabled = !failed && copied != endpoint) { Label(endpoint) }
            val other = if (issued == null) "Copy template" else "Copy token"
            TextButton({ copy(other) {
                if (issued == null) ClipData.newPlainText("MCP template", setup.template()) else sensitiveTokenClip(issued.secret)
            } }, Modifier.weight(1f), enabled = !failed && copied != other) { Label(other) }
        }
        if (failed) Text("Clipboard unavailable.", color = MaterialTheme.colorScheme.error)
    }
}
