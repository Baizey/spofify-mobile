package dev.spofify.mobile.feature.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.SessionRepository
import dev.spofify.mobile.core.cache.CacheOptions
import dev.spofify.mobile.designsystem.TwoPaneWidth
import dev.spofify.mobile.playback.CacheClearState
import dev.spofify.mobile.playback.MusicStorageStatus
import dev.spofify.mobile.playback.NativePlayer
import dev.spofify.mobile.playback.PlaybackOwner
import dev.spofify.mobile.playback.SeekbarStyle
import dev.spofify.mobile.storage.SeekbarPreferences

@Composable
internal fun SettingsRoute(
    identity: AccountIdentity,
    sessions: SessionRepository,
    playbackOwner: PlaybackOwner,
    player: NativePlayer,
    preferences: SeekbarPreferences,
    account: @Composable () -> Unit,
    updates: @Composable () -> Unit,
    reselect: Int = 0,
) {
    val storage by player.cache.usage.collectAsStateWithLifecycle()
    val options by player.cache.options.collectAsStateWithLifecycle()
    val clearing by player.cache.clearState.collectAsStateWithLifecycle()
    val style by preferences.style.collectAsStateWithLifecycle()
    val crossfade by player.crossfadeEnabled.collectAsStateWithLifecycle()
    val offline by sessions.manualOffline.collectAsStateWithLifecycle()
    val grant by sessions.onlineGrant.collectAsState()
    // Never prefetch or retain token records on the overview. Only deadlines live with this grant.
    var expirations by remember(grant) { mutableStateOf<List<Long?>?>(null) }
    val tokenSummary = if (grant?.identity != identity) "Offline" else expirations?.let { deadlines ->
        val now = tokenClock(deadlines)
        "${deadlines.count { it == null || it > now }} active"
    }
    val mode: @Composable (Dp) -> Unit = { height -> ManualModeSetting(identity, playbackOwner, offline, height) }
    SettingsScreen(
        SettingsValues(identity, storage, options, clearing, style, crossfade, offline, tokenSummary),
        onStyle = preferences::select, onCrossfade = player::setCrossfadeEnabled,
        onConfigure = player.cache::configure, onClear = player.cache::clearAutomaticCache,
        mode = mode, account = account, updates = updates, reselect = reselect,
        tokens = { ApiTokensScreen(identity, sessions, mode) { expirations = it } },
    )
}

internal data class SettingsValues(
    val identity: AccountIdentity,
    val storage: MusicStorageStatus,
    val options: CacheOptions,
    val clearing: CacheClearState,
    val style: SeekbarStyle,
    val crossfade: Boolean,
    val offline: Boolean,
    val tokenSummary: String?,
)

@Composable
internal fun SettingsScreen(
    values: SettingsValues,
    onStyle: (SeekbarStyle) -> Unit,
    onCrossfade: (Boolean) -> Unit,
    onConfigure: (CacheOptions) -> Unit,
    onClear: () -> Unit,
    mode: @Composable (Dp) -> Unit,
    account: @Composable () -> Unit,
    tokens: @Composable () -> Unit,
    updates: @Composable () -> Unit,
    reselect: Int = 0,
) {
    val context = LocalContext.current
    val version = remember(context) {
        // Read the packaged version, including any release output override from Gradle.
        @Suppress("DEPRECATION") // The flags overload also supports API levels below 33.
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    var query by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    val categoriesScroll = rememberScrollState()
    val matchesScroll = key(query) { rememberScrollState() }
    val pages = rememberSaveableStateHolder()
    var path by rememberSaveable { mutableStateOf(emptyList<SettingsSection>()) }
    var target by rememberSaveable { mutableStateOf<String?>(null) }
    var jump by remember { mutableStateOf<SettingsJump?>(null) }
    var handled by rememberSaveable { mutableIntStateOf(reselect) }
    fun finishSearch() {
        focus.clearFocus()
        keyboard?.hide()
        editing = false
    }
    LaunchedEffect(reselect) {
        if (handled != reselect) {
            handled = reselect
            finishSearch()
            path = emptyList()
            target = null
            jump = null
            query = ""
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= TwoPaneWidth
        val section = path.lastOrNull() ?: SettingsSection.STORAGE.takeIf { wide }
        val showIndex = wide || section == null
        val clearSearch = showIndex && (editing || query.isNotEmpty())
        BackHandler(enabled = clearSearch || path.size > (if (wide) 1 else 0)) {
            if (clearSearch) {
                finishSearch()
                query = ""
            } else {
                path = path.dropLast(1)
                jump = null
            }
        }
        fun open(entry: SettingsEntry) {
            finishSearch()
            if (section != entry.section) pages.removeState(entry.section.name)
            path = listOf(entry.section)
            target = entry.target
            jump = target?.let(::SettingsJump)
        }
        fun push(next: SettingsSection) {
            pages.removeState(next.name)
            path = path + next
            jump = null
        }
        val width = if (wide) (maxWidth * .36f).coerceIn(240.dp, 342.dp) else maxWidth
        Row(Modifier.fillMaxSize()) {
            if (showIndex) {
                SettingsOverview(values, version, query, onQuery = { query = it }, onEditing = { editing = it },
                    categoriesScroll, matchesScroll, mode, wide, section, target, ::open, Modifier.width(width))
                if (wide) VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            // Keep the detail subtree in the same slot while resizing across the breakpoint.
            if (section != null) Box(Modifier.weight(1f).fillMaxHeight()) {
                pages.SaveableStateProvider(section.name) {
                    CompositionLocalProvider(LocalSettingsJump provides jump) {
                        when (section) {
                            SettingsSection.ACCOUNT -> account()
                            SettingsSection.TOKENS -> tokens()
                            SettingsSection.ABOUT -> AboutScreen(version, updates) { push(SettingsSection.CREDITS) }
                            SettingsSection.CREDITS -> CreditsScreen { push(SettingsSection.LICENSE) }
                            SettingsSection.LICENSE -> FontLicenseScreen()
                            SettingsSection.PLAYBACK -> PlaybackSettings(values.style, values.crossfade, onStyle, onCrossfade)
                            SettingsSection.STORAGE -> MusicCacheScreen(values.options, values.storage, values.clearing,
                                onClear, onConfigure, mode)
                        }
                    }
                }
            }
        }
    }
}
