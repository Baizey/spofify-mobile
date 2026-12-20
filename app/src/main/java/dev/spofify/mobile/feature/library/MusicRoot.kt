package dev.spofify.mobile.feature.library

import android.net.Uri
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.navArgument
import androidx.navigation.compose.*
import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.SessionRepository
import dev.spofify.mobile.core.content.TrackContentClient
import dev.spofify.mobile.core.library.*
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.designsystem.SpofifyIcon
import dev.spofify.mobile.designsystem.LocalActionNotice
import dev.spofify.mobile.designsystem.MusicNotices
import dev.spofify.mobile.feature.personal.PlaylistsScreen
import dev.spofify.mobile.feature.personal.PlaylistSortPreferences
import dev.spofify.mobile.feature.personal.PlaylistDetailScreen
import dev.spofify.mobile.feature.personal.RuleEditorScreen
import dev.spofify.mobile.feature.personal.HistoryScreen
import dev.spofify.mobile.feature.settings.*
import dev.spofify.mobile.core.search.SearchClient
import dev.spofify.mobile.playback.*
import dev.spofify.mobile.storage.SeekbarPreferences
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private const val PlayerCreditReturnKey = "playerCreditReturn"

internal enum class MusicTab(val route: String, val title: String, val glyph: SpofifyGlyph) {
    HISTORY("history", "History", SpofifyGlyph.History),
    SEARCH("search", "Search", SpofifyGlyph.Search),
    PLAYLISTS("playlists", "Playlists", SpofifyGlyph.Playlists),
    SETTINGS("settings", "Settings", SpofifyGlyph.Settings),
}

@Composable
internal fun MusicRoot(
    identity: AccountIdentity,
    sessions: SessionRepository,
    playbackOwner: PlaybackOwner,
    updates: @Composable () -> Unit,
    account: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val native by playbackOwner.state.collectAsStateWithLifecycle()
    val player = native?.takeIf { it.identity == identity } ?: return
    val seekbarPreferences = remember(context.applicationContext) { SeekbarPreferences(context.applicationContext) }
    val source by player.music.sources.collectAsStateWithLifecycle()
    val retained by player.music.retainedExtras.collectAsStateWithLifecycle()
    val loader = remember(player, source) {
        val grant = source.readOwner?.grant
        artworkLoader(context.applicationContext, source.library, source.local,
            playlistArtwork = { player.music.personal.artwork.load(it, grant) },
            offlineArtwork = { kind, id -> player.music.catalog.artwork(kind, id)?.takeIf { source.content.isCurrent } }
        ) { id, recording, downloadOnly ->
            player.music.readRetainedContent(id, recording, downloadOnly = downloadOnly || source.local) { source.content.isCurrent }?.artwork
        }
    }
    val stores = remember(source) { SourceModels() }
    DisposableEffect(loader, stores) { onDispose { stores.retire(); loader.shutdown() } }
    val currentStores by rememberUpdatedState(stores)
    val currentSource by rememberUpdatedState(source)
    val currentLoader by rememberUpdatedState(loader)
    val currentPlayer = rememberUpdatedState(player)
    val target = player.target.collectAsStateWithLifecycle().value
    val currentController = rememberUpdatedState(target)
    val navigation = rememberNavController()
    val currentAccount = rememberUpdatedState(account)
    val currentUpdates = rememberUpdatedState(updates)
    var tab by rememberSaveable { mutableStateOf(MusicTab.HISTORY) }
    var focusIntent by rememberSaveable { mutableIntStateOf(0) }
    val currentFocusIntent = rememberUpdatedState(focusIntent)
    var expanded by rememberSaveable { mutableStateOf(false) }
    var pendingPlayerReturn by rememberSaveable { mutableStateOf<PlayerCreditReturn?>(null) }
    var devices by rememberSaveable { mutableStateOf(false) }
    var actions by remember { mutableStateOf<MusicActionSelection?>(null) }
    val entry by navigation.currentBackStackEntryAsState()
    var actionNotice by remember(player, entry?.id) { mutableStateOf<String?>(null) }
    val notice: (String?) -> Unit = remember(player, entry?.id) { { text -> actionNotice = text } }
    val search = entry?.destination?.route == MusicTab.SEARCH.route
    val editingRules = entry?.destination?.route in setOf("new-rules", "rules/{id}")
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    val imeOpen by remember(ime, density) { derivedStateOf { ime.getBottom(density) > 0 } }
    val popMusic: () -> Unit = remember(navigation) {
        {
            val returnTo = navigation.currentBackStackEntry?.savedStateHandle?.get<PlayerCreditReturn>(PlayerCreditReturnKey)
            if (navigation.popBackStack() && returnTo?.placeFor(currentController.value?.presentation?.trackSelection()) != null) {
                pendingPlayerReturn = returnTo
                expanded = true
            }
        }
    }
    val openMusicRoute: (MusicDestination, Boolean) -> Unit = remember(navigation, focus, keyboard) {
        { destination, keepBackEntry ->
            val current = navigation.currentBackStackEntry
            val route = when (destination) {
                is MusicDestination.Detail -> {
                    val same = current?.destination?.route == "music/{kind}/{id}" &&
                        current.arguments?.getString("kind") == destination.kind.name &&
                        current.arguments?.getString("id") == destination.id
                    if (same && !keepBackEntry) null else "music/${destination.kind.name}/${Uri.encode(destination.id)}"
                }
            }
            if (route != null) {
                focus.clearFocus()
                keyboard?.hide()
                navigation.navigate(route)
            }
        }
    }
    val navigate: NavigateMusic = remember(openMusicRoute) { { openMusicRoute(it, false) } }
    val openActions: (MusicItem, PlaybackContext?) -> Unit = remember(focus, keyboard) {
        { item, collection ->
            focus.clearFocus()
            keyboard?.hide()
            actions = MusicActionSelection(item, collection)
        }
    }
    val playbackState = target?.observeState()
    val rowReadiness = playbackState?.project { it.canLoadTrack to it.onlineReady }?.value
    val open: (MusicItem) -> Unit = remember(navigate, focus, keyboard, target, rowReadiness, notice) {
        { item ->
            focus.clearFocus()
            keyboard?.hide()
            if (item.kind == MusicKind.TRACK) activateTrackRow(item.id, item.hasAudio && rowReadiness?.first == true,
                play = { target?.playTrack(it, preview = item) },
                connectionLost = { target?.lostConnectionSince(rowReadiness?.second == true) == true },
                openDetails = { navigate(MusicDestination.Detail(item.kind, item.id)) },
                notice = notice)
            else navigate(MusicDestination.Detail(item.kind, item.id))
        }
    }
    // The graph and its models must not be replaced by playback ticks or IME recomposition.
    val currentOpen by rememberUpdatedState(open)
    val historyVisible by rememberUpdatedState(entry?.destination?.route == "history" && !expanded && !devices && actions == null)
    val workOffline by sessions.manualOffline.collectAsStateWithLifecycle()
    val validation by sessions.onlineValidation.collectAsStateWithLifecycle()
    val accountOffline = isAccountOffline(workOffline, validation)
    val offline by rememberUpdatedState(accountOffline || playbackState?.project { it.view.offlineConfirmed }?.value == true)
    val graph: NavGraphBuilder.() -> Unit = remember(navigation, navigate, openActions, popMusic, seekbarPreferences) {
        {
            composable("history") {
                HistoryScreen(currentPlayer.value.music, currentLoader, currentController.value, workOffline, historyVisible, navigate)
            }
            composable("search") { owner ->
                val api = currentSource.search
                val model: SearchViewModel = viewModel(owner, factory = viewModelFactory { initializer { SearchViewModel(api) } })
                model.bind(api, currentSource.local, currentSource.readOwner)
                SearchScreen(model, currentLoader, currentFocusIntent.value, currentOpen, currentController.value,
                    onMore = { openActions(it, null) }, onNavigate = navigate,
                    quickAdd = if (currentSource.local) null else currentPlayer.value.music.quickAdd)
            }
            composable("playlists") {
                val sort = remember(identity) { PlaylistSortPreferences(context.applicationContext, identity) }
                PlaylistsScreen(currentSource.personal, currentController.value, currentPlayer.value.music, currentLoader,
                    preferences = sort,
                    onRules = { id -> navigation.navigate(if (id == null) "new-rules" else "rules/${Uri.encode(id)}") }) { id ->
                    navigation.navigate("playlist/${Uri.encode(id)}")
                }
            }
            composable("playlist/{id}", arguments = listOf(navArgument("id") { type = NavType.StringType })) { owner ->
                val music = currentPlayer.value.music
                val verified = key(music) { music.verifiedDownloads.collectAsStateWithLifecycle().value }
                PlaylistDetailScreen(currentSource.personal, requireNotNull(owner.arguments?.getString("id")), currentLoader,
                    currentController.value, music, { navigation.popBackStack() }, navigate,
                    offline = offline, verifiedDownloads = verified,
                    onRules = { id -> navigation.navigate("rules/${Uri.encode(id)}") })
            }
            composable("new-rules") {
                RuleEditorScreen(currentSource, null, currentLoader, currentOpen, navigate) { navigation.popBackStack() }
            }
            composable("rules/{id}", arguments = listOf(navArgument("id") { type = NavType.StringType })) { owner ->
                RuleEditorScreen(currentSource, requireNotNull(owner.arguments?.getString("id")), currentLoader,
                    currentOpen, navigate) { navigation.popBackStack() }
            }
            composable("music/{kind}/{id}", arguments = listOf(
                navArgument("kind") { type = NavType.StringType }, navArgument("id") { type = NavType.StringType },
            )) { owner ->
                val kind = MusicKind.valueOf(requireNotNull(owner.arguments?.getString("kind")))
                val id = requireNotNull(owner.arguments?.getString("id"))
                val source = currentSource
                currentStores.Content { models ->
                    val model: DetailViewModel = viewModel(models, key = "detail-${kind.name}-$id",
                        factory = viewModelFactory { initializer { DetailViewModel(source.library, kind, id, source.readOwner) } })
                    DetailScreen(model, currentLoader, popMusic, currentOpen,
                        playback = currentController.value, onNavigate = navigate, onMore = openActions,
                        music = currentPlayer.value.music, workOffline = workOffline)
                }
            }
            composable("settings") {
                SettingsScreen(identity, currentPlayer.value.cache.usage,
                    modeSetting = { ManualModeSetting(identity, sessions, playbackOwner) },
                    onCache = { navigation.navigate("music-cache") }, onAccount = { navigation.navigate("account") },
                    onCredits = { navigation.navigate("credits") }, onTokens = { navigation.navigate("api-tokens") },
                    playbackSetting = { CrossfadeSetting(currentPlayer.value) },
                    appearanceSetting = { SeekbarStyleSetting(seekbarPreferences) },
                    updates = { currentUpdates.value() })
            }
            composable("music-cache") { dev.spofify.mobile.feature.settings.MusicCacheScreen(currentPlayer.value.cache) }
            composable("api-tokens") { ApiTokensScreen(identity, sessions) }
            composable("credits") { CreditsScreen { navigation.navigate("font-license") } }
            composable("font-license") { FontLicenseScreen() }
            composable("account") { currentAccount.value() }
        }
    }
    val currentTrack = playbackState?.project { it.currentTrackCue }?.value
    val hasTrack = playbackState?.project { it.queue?.current != null }?.value == true
    LaunchedEffect(target, source) { devices = false; actions = null; actionNotice = null }
    LaunchedEffect(hasTrack) { if (!hasTrack) { expanded = false; pendingPlayerReturn = null } }
    CompositionLocalProvider(LocalRetainedTrackCovers provides retained, LocalCurrentTrackCue provides currentTrack) {
    Column(Modifier.fillMaxSize()) {
        PlayerConnectionStatus(if (accountOffline) "Offline" else playbackState?.project { playbackStatus(it.view) }?.value)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            CompositionLocalProvider(LocalActionNotice provides notice) {
                NavHost(navigation, startDestination = "history", modifier = Modifier.fillMaxSize(),
                    enterTransition = { fadeIn(tween(160)) }, exitTransition = { fadeOut(tween(110)) }, builder = graph)
            }
            key(player) {
                val syncIssue by remember(player) {
                    player.music.personal.replica.view.map { it.syncIssue }.distinctUntilChanged()
                }.collectAsStateWithLifecycle(initialValue = null)
                val failure = playbackState?.project { commandFailure(it.view) ?: it.error }?.value
                MusicNotices(syncIssue = syncIssue.takeUnless { workOffline },
                    playbackError = failure, action = actionNotice, clearAction = { actionNotice = null },
                    bottomAnchoredList = search || entry?.destination?.route in setOf("playlists", "playlist/{id}"),
                    playlistLibrary = entry?.destination?.route == "playlists")
            }
        }
        if (!(search || editingRules || entry?.destination?.route == "playlists") || !imeOpen) {
            target?.let {
                MiniPlayer(it, loader, {
                    focus.clearFocus()
                    keyboard?.hide()
                    expanded = true
                }, { devices = true }, navigate, quickAdd = if (source.local) null else player.music.quickAdd)
            }
            if (!editingRules) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (!editingRules) MusicNavigationBar(tab) { destination ->
                focus.clearFocus()
                keyboard?.hide()
                expanded = false
                pendingPlayerReturn = null
                actions = null
                actionNotice = null
                if (destination == MusicTab.SEARCH) focusIntent++
                // Never recreate a visible root or lose its scroll position on a second tap.
                if (destination == tab) {
                    if (navigation.currentDestination?.route != destination.route) {
                        navigation.popBackStack(destination.route, inclusive = false)
                    }
                } else {
                    tab = destination
                    navigation.navigate(destination.route) {
                        popUpTo(navigation.graph.id)
                        launchSingleTop = true
                    }
                }
            }
        }
    }
    stores.Content {
      target?.let { active ->
        FullPlayer(active, loader, source.content, source.local, expanded = expanded,
            creditReturn = pendingPlayerReturn, onCreditReturnUsed = { pendingPlayerReturn = null }, accountMusic = player.music,
            seekbarStyle = seekbarPreferences.style.collectAsStateWithLifecycle().value,
            onNavigate = { destination, returnTo ->
                val before = navigation.currentBackStackEntry
                pendingPlayerReturn = null
                expanded = false
                // Even if the entity is already underneath the player, Back must return to the panel.
                openMusicRoute(destination, true)
                navigation.currentBackStackEntry?.takeIf { it != before }?.savedStateHandle?.set(PlayerCreditReturnKey, returnTo)
            }) { expanded = false; pendingPlayerReturn = null }
        if (devices) DevicesSheet(active.controller) { devices = false }
      }
      actions?.let { selection ->
          MusicActionsSheet(selection, currentController.value, source.personal, loader, navigate) { actions = null }
      }
    }
    }
}

@Composable
internal fun MusicNavigationBar(tab: MusicTab, select: (MusicTab) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().background(colors.surfaceContainerLow).selectableGroup()
        .padding(horizontal = 4.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        MusicTab.entries.forEach { destination ->
            val active = tab == destination
            val emphasis = animateFloatAsState(if (active) 1f else 0f, tween(150), label = "Active tab")
            val tint = if (active) colors.primary else colors.onSurfaceVariant
            Column(Modifier.weight(1f).heightIn(min = 52.dp)
                .selectable(active, role = Role.Tab) { select(destination) }
                .padding(vertical = 3.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)) {
                Box(Modifier.size(48.dp, 28.dp).drawBehind {
                    val amount = emphasis.value
                    val width = size.width * (.65f + .35f * amount)
                    drawRoundRect(colors.primary.copy(alpha = .14f * amount),
                        Offset((size.width - width) / 2f, 0f), Size(width, size.height),
                        CornerRadius(size.height / 2f))
                }, contentAlignment = Alignment.Center) {
                    SpofifyIcon(destination.glyph, null, Modifier.size(22.dp), tint)
                }
                Text(destination.title, color = tint, textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun PlayerConnectionStatus(notice: String?) {
    if (!notice.isNullOrEmpty()) {
        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(horizontal = 20.dp, vertical = 5.dp).semantics { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically) {
            SelectionContainer(Modifier.weight(1f)) {
                Text(notice, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
