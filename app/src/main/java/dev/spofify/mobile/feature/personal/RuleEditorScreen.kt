package dev.spofify.mobile.feature.personal

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import coil3.ImageLoader
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.feature.library.MusicRow
import dev.spofify.mobile.feature.library.NavigateMusic
import dev.spofify.mobile.playback.MusicSources
import kotlinx.coroutines.*

@Composable
internal fun RuleEditorScreen(
    source: MusicSources,
    id: String?,
    loader: ImageLoader,
    onOpen: (MusicItem) -> Unit,
    onNavigate: NavigateMusic,
    onBack: () -> Unit,
) {
    val api = source.personal
    val model: RuleEditorModel = viewModel(key = "rules-" + System.identityHashCode(api),
        factory = viewModelFactory { initializer { RuleEditorModel(api, id) } })
    val snapshot by api.replica.view.collectAsStateWithLifecycle()
    val draft = model.draft
    val online = model.online && !source.local && !model.stale
    val rules = api.rules.takeIf { online }
    var discard by remember { mutableStateOf(false) }
    var sheet by remember(model) { mutableStateOf<RuleSheet?>(null) }
    var showPreview by rememberSaveable { mutableStateOf(false) }
    val back: () -> Unit = {
        when {
            showPreview -> showPreview = false
            model.changed && !model.saving && !model.stale -> discard = true
            else -> onBack()
        }
    }
    BackHandler(onBack = back)
    LaunchedEffect(model.complete) { if (model.complete) onBack() }
    if (discard) PersonalConfirmSheet("Discard changes?", "Your edits haven’t been saved.", "Discard",
        onDismiss = { discard = false }, onConfirm = onBack)

    var tracked by remember(rules) { mutableStateOf(emptyList<TrackedRuleSource>()) }
    var sourceProblem by remember(rules) { mutableStateOf<String?>(null) }
    LaunchedEffect(rules) {
        if (rules != null) try {
            tracked = rules.sources()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { sourceProblem = "Tracked playlists unavailable." }
    }
    val preview = remember(rules, draft, model.revision) { PreviewRows() }
    var match by remember(preview) { mutableStateOf<PersonalTrack?>(null) }
    LaunchedEffect(preview) {
        if (rules != null && draft != null) {
            delay(320)
            preview.read(rules, draft, id, model.revision)
        }
    }
    val playlists = remember(snapshot.playlists, id) {
        naturalPlaylistOrder(snapshot.playlists.filter { it.id != id && !it.invalidRecipe })
    }
    val genres = remember(preview.items) {
        preview.items.flatMap { it.genres }.distinctBy { normalizeRuleGenre(it) }.sorted()
    }
    val labels = RuleLabels(playlists, tracked, model.catalog, genres, sourceProblem)
    val status = when {
        model.problem != null -> model.problem
        model.stale -> "The playlist changed. Reopen it for the latest rules."
        snapshot.syncIssue == PersonalSyncIssue.UNAVAILABLE || id in snapshot.failedDetails -> "Playlist rules unavailable."
        !online && !snapshot.personalUnavailable -> "Connect to preview and save."
        else -> null
    }
    val blocked = model.stale || model.saving
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(back) { SpofifyIcon(SpofifyGlyph.Back, "Back") }
            Text(if (id == null) "New rule playlist" else model.name, Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Button({ model.save() }, Modifier.padding(start = 4.dp, end = 6.dp), shape = SpofifySurfaces.control,
                enabled = model.canSave && (id == null || id in snapshot.definitions) &&
                    rules != null && preview.total != null && preview.error == null,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
                Text(if (model.saving) "Saving…" else "Save")
            }
        }
        if (status != null || draft == null) Box(Modifier.padding(horizontal = 20.dp)) {
            PersonalStatus(draft == null && status == null, status)
        }
        if (draft == null) return@Column
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            val total = preview.total
            TextButton({ showPreview = !showPreview }, Modifier.weight(1f), enabled = total != null || showPreview) {
                Text(if (showPreview) "Back to rules" else if (total == null) "Preview" else "Preview · " + songCount(total),
                    Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite })
            }
            TextButton({ model.undo() }, enabled = model.canUndo && !blocked) { Text("Undo") }
        }
        if (preview.loading && rules != null) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
        else HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        preview.error?.let { problem ->
            Box(Modifier.padding(horizontal = 20.dp)) { PersonalStatus(false, problem) }
        }
        val editorScroll = rememberLazyListState()
        val previewScroll = rememberLazyListState()
        LazyColumn(Modifier.fillMaxSize(), state = if (showPreview) previewScroll else editorScroll,
            contentPadding = PaddingValues(vertical = 12.dp)) {
            if (!showPreview) {
                if (id == null) item("name") {
                    OutlinedTextField(model.name, { value ->
                        if (!value.any(Char::isISOControl) && value.codePointCount(0, value.length) <= 100) model.name = value
                    }, Modifier.fillMaxWidth().padding(horizontal = 14.dp).padding(bottom = 12.dp),
                        enabled = !blocked, label = { Text("Playlist name") }, singleLine = true,
                        shape = SpofifySurfaces.control)
                }
                item("filters") {
                    RuleFilters(draft, labels, enabled = !blocked,
                        open = { sheet = it }, change = { model.change(it) }, resolve = { kind, entity ->
                            if (online) readCatalogOption { source.library.detail(kind, entity) }.name.also {
                                model.catalog[kind to entity] = it
                            } else null
                        })
                }
            }
            if (preview.total != null) item("matches") {
                Text(if (preview.total == 0L) "No matching songs" else "Matches",
                    Modifier.padding(horizontal = 20.dp, vertical = 10.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium)
            }
            itemsIndexed(preview.items) { _, track ->
                val item = track.musicItem()
                MusicRow(item, loader, onNavigate = onNavigate, onOpen = { onOpen(item) },
                    onMore = if (blocked) null else ({ match = track }))
            }
            if (preview.more && preview.error == null && rules != null) item("next") {
                LaunchedEffect(preview, preview.items.size) { preview.read(rules, draft, id, model.revision) }
            }
        }
    }
    val selection = sheet
    val chosen = match
    if (chosen != null && draft != null && !blocked) {
        PreviewRuleSheet(chosen, onNavigate, onDismiss = { match = null }) { include, filter, label ->
            filter.catalogKey()?.let { model.catalog[it] = label }
            val current = if (include) draft.include else draft.exclude
            model.change(RulePath(include).replace(draft, current.appendCondition(filter)))
            match = null
        }
    }
    if (selection != null && draft != null && !blocked) {
        RuleOptions(selection, draft, labels, source, onDismiss = { sheet = null },
            onName = { key, name -> model.catalog[key] = name },
            onApply = { next -> if (model.change(next)) sheet = null })
    }
}

private fun songCount(n: Long) = if (n == 1L) "1 song" else "$n songs"

/** Each draft has its own continuation and rows. Never mix two evaluated snapshots. */
private class PreviewRows {
    var items by mutableStateOf(emptyList<PersonalTrack>())
    var total by mutableStateOf<Long?>(null)
    var loading by mutableStateOf(true)
    var error by mutableStateOf<String?>(null)
    private var cursor by mutableStateOf<String?>(null)
    private var fence: String? = null
    val more get() = cursor != null

    suspend fun read(api: RulePlaylistApi, draft: RuleDefinition, id: String?, revision: Long?) {
        loading = true
        try {
            val response = api.preview(draft, id, revision, cursor)
            currentCoroutineContext().ensureActive()
            if (fence != null && (fence != response.fence || total != response.total)) {
                items = emptyList()
                error = "The preview changed. Reopen for the latest songs."
                return
            }
            fence = response.fence
            total = response.total
            items = items + response.items
            cursor = response.nextCursor
        } catch (e: CancellationException) { throw e }
        catch (failure: Exception) { error = ruleMessage(failure) }
        finally { loading = false }
    }
}

private fun RuleTake?.title() = when (this?.side) {
    "first" -> "First " + this.count
    "last" -> "Last " + this.count
    else -> "All songs"
}

@Composable
private fun Panel(title: String, action: @Composable () -> Unit = {}, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape = SpofifySurfaces.panel, color = colors.surfaceContainer,
        border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 10.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 46.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                action()
            }
            content()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RuleFilters(
    draft: RuleDefinition,
    labels: RuleLabels,
    enabled: Boolean,
    open: (RuleSheet) -> Unit,
    change: (RuleDefinition) -> Unit,
    resolve: suspend (dev.spofify.mobile.core.library.MusicKind, String) -> String?,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Panel("Sources", {
            if (draft.sources.size < 4) TextButton({ open(RuleSheet.Source(null)) }, enabled = enabled) {
                SpofifyIcon(SpofifyGlyph.Plus, null, Modifier.size(17.dp))
                Spacer(Modifier.width(4.dp))
                Text("Add source")
            }
        }) {
            draft.sources.forEachIndexed { index, source ->
                val label = labels.source(source.kind, source.playlistId)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Surface({ open(RuleSheet.Source(index)) }, Modifier.weight(1f).padding(vertical = 3.dp),
                        shape = SpofifySurfaces.control, color = MaterialTheme.colorScheme.background, enabled = enabled) {
                        Row(Modifier.heightIn(min = 46.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            SpofifyIcon(SpofifyGlyph.Playlists, null, Modifier.size(17.dp))
                            Text(label, Modifier.weight(1f).padding(horizontal = 8.dp), maxLines = 2,
                                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                            Text(source.take.title(), style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            SpofifyIcon(SpofifyGlyph.Down, null, Modifier.size(16.dp))
                        }
                    }
                    if (draft.sources.size > 1) IconButton({
                        change(draft.copy(sources = draft.sources.filterIndexed { i, _ -> i != index }))
                    }, enabled = enabled, colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                        SpofifyIcon(SpofifyGlyph.Close, "Remove $label", Modifier.size(18.dp))
                    }
                }
            }
        }
        for (include in listOf(true, false)) {
            val path = RulePath(include)
            val root = if (include) draft.include else draft.exclude
            Panel(if (include) "Include" else "Exclude", {
                if (root?.children() != null) MatchMode(root, enabled) { change(path.replace(draft, it)) }
            }) {
                RuleGroup(draft, path, root, labels, enabled, open, change, resolve)
            }
        }
        Panel("Result") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (text in listOf(if (draft.sort == "title") "Title A–Z" else "Source order",
                    if (draft.duplicates == "unique") "One copy" else "Keep repeats",
                    draft.take?.title() ?: "No limit")) {
                    RuleButton(text, enabled) { open(RuleSheet.Output) }
                }
            }
        }
    }
}

@Composable
internal fun RuleButton(label: String, enabled: Boolean, selected: Boolean = false, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, enabled = enabled, shape = SpofifySurfaces.control,
        label = { Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis) })
}

@Composable
private fun MatchMode(rule: RulePredicate, enabled: Boolean, change: (RulePredicate) -> Unit) {
    val args = rule.children() ?: return
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        RuleButton("Any", enabled, rule is RulePredicate.Any) { change(RulePredicate.Any(args)) }
        RuleButton("All", enabled, rule is RulePredicate.All) { change(RulePredicate.All(args)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuleGroup(
    draft: RuleDefinition,
    path: RulePath,
    root: RulePredicate?,
    labels: RuleLabels,
    enabled: Boolean,
    open: (RuleSheet) -> Unit,
    change: (RuleDefinition) -> Unit,
    resolve: suspend (dev.spofify.mobile.core.library.MusicKind, String) -> String?,
) {
    val args = root?.children()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        (args ?: listOfNotNull(root)).forEachIndexed { index, node ->
            val loc = if (args == null) path else path.child(index)
            val inner = if (node is RulePredicate.Not) node.arg else node
            if (inner.children() != null || inner is RulePredicate.Not) {
                val inside = if (node is RulePredicate.Not) loc.child(0) else loc
                Surface(Modifier.fillMaxWidth(), shape = SpofifySurfaces.control,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                    Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            RuleButton("Not", enabled, node is RulePredicate.Not) {
                                change(loc.replace(draft, if (node is RulePredicate.Not) inner else RulePredicate.Not(inner)))
                            }
                            MatchMode(inner, enabled) { change(inside.replace(draft, it)) }
                            IconButton({ change(loc.replace(draft, null)) }, enabled = enabled,
                                colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                                SpofifyIcon(SpofifyGlyph.Close, "Remove group", Modifier.size(18.dp))
                            }
                        }
                        RuleGroup(draft, inside, inner, labels, enabled, open, change, resolve)
                    }
                }
            } else {
                val entity = inner.catalogKey()
                var loaded by remember(entity) { mutableStateOf<String?>(null) }
                if (entity != null && entity !in labels.catalog) LaunchedEffect(entity) {
                    try { loaded = resolve(entity.first, entity.second) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { loaded = null }
                }
                val category = when (inner) {
                    is RulePredicate.Genre -> "Genre"
                    is RulePredicate.Artist -> "Artist"
                    is RulePredicate.Album -> "Album"
                    is RulePredicate.Membership -> "In playlist"
                    else -> ""
                }
                val name = loaded ?: labels.label(inner)
                val prefix = if (node is RulePredicate.Not) "Not " else ""
                RuleButton(prefix + (if (category.isBlank() || category == name) "" else "$category · ") + name, enabled) {
                    open(RuleSheet.Condition(loc, node, false))
                }
            }
        }
        RuleButton(if (path.indices.isEmpty() && !path.include) "+ Exclusion" else "+ Rule", enabled) {
            open(RuleSheet.Condition(path, root, true))
        }
    }
}
