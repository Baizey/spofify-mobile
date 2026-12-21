package dev.spofify.mobile.feature.library

import android.net.Uri
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.NavHostController
import androidx.navigation.navArgument
import androidx.navigation.compose.*
import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.auth.SessionRepository
import dev.spofify.mobile.core.library.*
import dev.spofify.mobile.core.playback.*
import dev.spofify.mobile.designsystem.LocalActionNotice
import dev.spofify.mobile.designsystem.MusicNotices
import dev.spofify.mobile.feature.personal.PlaylistsScreen
import dev.spofify.mobile.feature.personal.PlaylistSortPreferences
import dev.spofify.mobile.feature.personal.PlaylistDetailScreen
import dev.spofify.mobile.feature.personal.RuleEditorScreen
import dev.spofify.mobile.feature.personal.HistoryScreen
import dev.spofify.mobile.feature.settings.*
import dev.spofify.mobile.playback.*
import dev.spofify.mobile.storage.SeekbarPreferences
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private const val PlayerCreditReturnKey = "playerCreditReturn"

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
    var settingsReselect by rememberSaveable { mutableIntStateOf(0) }
    val currentSettingsReselect = rememberUpdatedState(settingsReselect)
    var expanded by rememberSaveable { mutableStateOf(false) }
    var pendingPlayerReturn by rememberSaveable { mutableStateOf<PlayerCreditReturn?>(null) }
    var devices by rememberSaveable { mutableStateOf(false) }
    var actions by remember { mutableStateOf<MusicActionSelection?>(null) }
    val entry by navigation.currentBackStackEntryAsState()
    var actionNotice by remember(player, entry?.id) { mutableStateOf<String?>(null) }
    val notice: (String?) -> Unit = remember(player, entry?.id) { { text -> actionNotice = text } }
    val miniAdd = rememberMiniPlaylistAdd(player.music.quickAdd, entry?.id)
    val miniAddEnabled = target != null && !source.local
    val route = entry?.destination?.route
    val search = route == MusicTab.SEARCH.route
    val editingRules = route == "new-rules" || route == "rules/{id}"
    val playlistLibrary = route == MusicTab.PLAYLISTS.route
    val hideDockForInput = search || editingRules || playlistLibrary || route == "playlist/{id}" || route == MusicTab.SETTINGS.route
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
    val historyVisible by rememberUpdatedState(route == MusicTab.HISTORY.route && !expanded && !devices && actions == null)
    val workOffline by sessions.manualOffline.collectAsStateWithLifecycle()
    val validation by sessions.onlineValidation.collectAsStateWithLifecycle()
    val accountOffline = isAccountOffline(workOffline, validation)
    val offline by rememberUpdatedState(accountOffline || playbackState?.project { it.view.offlineConfirmed }?.value == true)
    val graph: NavGraphBuilder.() -> Unit = remember(navigation, navigate, openActions, popMusic, seekbarPreferences) {
        {
            composable(MusicTab.HISTORY.route) {
                HistoryScreen(currentPlayer.value.music, currentLoader, currentController.value, workOffline, historyVisible, navigate)
            }
            composable(MusicTab.SEARCH.route) { owner ->
                val api = currentSource.search
                val model: SearchViewModel = viewModel(owner, factory = viewModelFactory { initializer { SearchViewModel(api) } })
                model.bind(api, currentSource.local, currentSource.readOwner)
                SearchScreen(model, currentLoader, currentFocusIntent.value, currentOpen, currentController.value,
                    onMore = { openActions(it, null) }, onNavigate = navigate,
                    quickAdd = if (currentSource.local) null else currentPlayer.value.music.quickAdd,
                    verifiedDownloads = currentPlayer.value.music.observeVerifiedDownloads())
            }
            composable(MusicTab.PLAYLISTS.route) {
                val sort = remember(identity) { PlaylistSortPreferences(context.applicationContext, identity) }
                PlaylistsScreen(currentSource.personal, currentController.value, currentPlayer.value.music, currentLoader,
                    preferences = sort,
                    onRules = { id -> navigation.navigate(if (id == null) "new-rules" else "rules/${Uri.encode(id)}") }) { id ->
                    navigation.navigate("playlist/${Uri.encode(id)}")
                }
            }
            composable("playlist/{id}", arguments = listOf(navArgument("id") { type = NavType.StringType })) { owner ->
                val music = currentPlayer.value.music
                PlaylistDetailScreen(currentSource.personal, requireNotNull(owner.arguments?.getString("id")), currentLoader,
                    currentController.value, music, { navigation.popBackStack() }, navigate,
                    offline = offline, verifiedDownloads = music.observeVerifiedDownloads(),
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
            composable(MusicTab.SETTINGS.route) {
                SettingsRoute(identity, sessions, playbackOwner, currentPlayer.value, seekbarPreferences,
                    account = { currentAccount.value() }, updates = { currentUpdates.value() },
                    reselect = currentSettingsReselect.value)
            }
        }
    }
    val currentTrack = playbackState?.project { it.currentTrackCue }?.value
    val hasTrack = playbackState?.project { it.queue?.current != null }?.value == true
    LaunchedEffect(target, source) { devices = false; actions = null; actionNotice = null }
    LaunchedEffect(hasTrack) { if (!hasTrack) { expanded = false; pendingPlayerReturn = null } }
    val bloomOrigin = remember(target) { BloomOrigin() }
    CompositionLocalProvider(LocalRetainedTrackCovers provides retained, LocalCurrentTrackCue provides currentTrack,
        LocalBloomOrigin provides bloomOrigin) {
    Column(Modifier.fillMaxSize()) {
        PlayerConnectionStatus(when {
            search && source.local -> "Offline · On this device"
            accountOffline -> "Offline"
            else -> playbackState?.project { playbackStatus(it.view) }?.value
        })
        Box(Modifier.weight(1f).fillMaxWidth()) {
            CompositionLocalProvider(LocalActionNotice provides notice) {
                NavHost(navigation, startDestination = MusicTab.HISTORY.route, modifier = Modifier.fillMaxSize(),
                    enterTransition = { fadeIn(tween(160)) }, exitTransition = { fadeOut(tween(110)) }, builder = graph)
            }
            key(player) {
                val syncIssue by remember(player) {
                    player.music.personal.replica.view.map { it.syncIssue }.distinctUntilChanged()
                }.collectAsStateWithLifecycle(initialValue = null)
                val failure = playbackState?.project { commandFailure(it.view) ?: it.error }?.value
                MusicNotices(syncIssue = syncIssue.takeUnless { workOffline },
                    playbackError = failure, action = actionNotice, clearAction = { actionNotice = null },
                    bottomAnchoredList = search || playlistLibrary || route == "playlist/{id}" || route == MusicTab.HISTORY.route,
                    playlistLibrary = playlistLibrary)
            }
        }
        if (!hideDockForInput || !imeOpen) {
            val mini: (@Composable () -> Unit)? = if (target == null) null else {
                {
                    MiniPlayer(target, loader, {
                        focus.clearFocus()
                        keyboard?.hide()
                        expanded = true
                    }, { devices = true }, navigate, quickAdd = miniAdd.takeIf { miniAddEnabled })
                }
            }
            MusicDock(tab, mini = mini, showNavigation = !editingRules, select = { destination ->
                focus.clearFocus()
                keyboard?.hide()
                expanded = false
                pendingPlayerReturn = null
                actions = null
                actionNotice = null
                if (destination == MusicTab.SEARCH) focusIntent++
                if (destination == tab && destination == MusicTab.SETTINGS) settingsReselect++
                navigation.selectMusicTab(tab, destination)
                tab = destination
            })
        }
    }
    MiniAddPicker(miniAdd, enabled = miniAddEnabled)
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
          MusicActionsSheet(selection, currentController.value, source.personal, loader, navigate,
              player.music.observeVerifiedDownloads(), notice) { actions = null }
      }
    }
    }
}

/** A replacement source or controller within this account must not replace an open draft. */
@Composable
internal fun rememberMiniPlaylistAdd(quick: PlaylistQuickAdd, entryId: String?) =
    remember(quick, entryId) { MiniPlaylistAdd(quick) }

/** Only roots survive a tab change. Explicit Search always starts a new query. */
internal fun NavHostController.selectMusicTab(current: MusicTab, destination: MusicTab) {
    if (currentDestination?.route != current.route) popBackStack(current.route, inclusive = false)
    if (destination == current) return
    navigate(destination.route) {
        popUpTo(graph.id) { saveState = current != MusicTab.SEARCH }
        restoreState = destination != MusicTab.SEARCH
        launchSingleTop = true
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
