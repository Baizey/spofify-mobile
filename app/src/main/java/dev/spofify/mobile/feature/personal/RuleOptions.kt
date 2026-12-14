package dev.spofify.mobile.feature.personal

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.spofify.mobile.core.library.MusicItem
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.library.validSearchQuery
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.designsystem.*
import dev.spofify.mobile.playback.MusicSources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private enum class Field(val label: String) {
    GENRE("Genre"), ARTIST("Artist"), ALBUM("Album"), PLAYLIST("In playlist"), TAGS("Genre tags"),
    AVAILABILITY("Availability"),
}

private fun RulePredicate?.field(): Field = when (this) {
    is RulePredicate.Artist -> Field.ARTIST
    is RulePredicate.Album -> Field.ALBUM
    is RulePredicate.Membership -> Field.PLAYLIST
    is RulePredicate.GenreKnown -> Field.TAGS
    is RulePredicate.Availability -> Field.AVAILABILITY
    else -> Field.GENRE
}

private class LimitInput(take: RuleTake?) {
    var side by mutableStateOf(take?.side)
    var amount by mutableStateOf((take?.count ?: 25).toString())
    val valid get() = side == null || (amount.toIntOrNull() ?: 0) > 0
    fun result() = side?.let { RuleTake(it, amount.toIntOrNull() ?: 0) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Choices(label: String, current: T, values: List<Pair<T, String>>, select: (T) -> Unit) {
    if (label.isNotEmpty()) SheetGroup(label)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        values.forEach { (key, text) -> RuleButton(text, true, current == key) { select(key) } }
    }
}

@Composable
private fun LimitControls(limit: LimitInput) {
    Choices("Take", limit.side, listOf(null to "All", "first" to "First", "last" to "Last")) { limit.side = it }
    if (limit.side != null) OutlinedTextField(limit.amount, { value ->
        if (value.length <= 10 && value.all { it in '0'..'9' }) limit.amount = value
    }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Songs") }, isError = !limit.valid,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}

@Composable
private fun CheckOption(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Checkbox(checked, null)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun OptionSheet(
    title: String, action: String, next: RuleDefinition?, onDismiss: () -> Unit,
    onApply: (RuleDefinition) -> Unit, remove: (() -> Unit)? = null, content: LazyListScope.() -> Unit,
) {
    val valid = remember(next) { next?.isValid() == true }
    SpofifySheet(onDismiss) {
        Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = 20.dp).padding(bottom = 14.dp)) {
            SheetHeading(title)
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false),
                contentPadding = PaddingValues(bottom = 8.dp), content = content)
            if (next != null && !valid) Text("Check the value or simplify the group.",
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (remove != null) IconButton(remove) {
                    SpofifyIcon(SpofifyGlyph.Trash, "Remove rule", tint = MaterialTheme.colorScheme.error)
                }
                Spacer(Modifier.weight(1f))
                TextButton(onDismiss) { Text("Cancel") }
                Button({ if (next != null) onApply(next) }, enabled = valid, shape = SpofifySurfaces.control) { Text(action) }
            }
        }
    }
}

@Composable
private fun Find(query: String, hint: String, change: (String) -> Unit) {
    OutlinedTextField(query, { if (validSearchQuery(it)) change(it) }, Modifier.fillMaxWidth().padding(vertical = 6.dp),
        label = { Text(hint) }, singleLine = true, shape = SpofifySurfaces.control,
        leadingIcon = { SpofifyIcon(SpofifyGlyph.Search, null) })
}

@Composable
private fun Option(title: String, sub: String? = null, selected: Boolean, choose: () -> Unit) {
    Surface(choose, Modifier.fillMaxWidth(), shape = SpofifySurfaces.control,
        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = .10f) else MaterialTheme.colorScheme.surface) {
        Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyMedium)
                if (!sub.isNullOrBlank()) Text(sub, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (selected) SpofifyIcon(SpofifyGlyph.Check, "Selected", Modifier.size(20.dp), MaterialTheme.colorScheme.primary)
        }
    }
}

private data class Destination(val kind: String, val id: String? = null)

private fun LazyListScope.destinations(labels: RuleLabels, query: String, library: Boolean, selected: Destination?,
    choose: (Destination) -> Unit) {
    val q = query.trim()
    val showLibrary = library && "Library".contains(q, true)
    val owned = labels.playlists.filter { it.name.contains(q, true) }
    val tracked = labels.tracked.filter { it.name.contains(q, true) }
    if (showLibrary) item {
        Option("Library", selected = selected?.kind == "allSaved") { choose(Destination("allSaved")) }
    }
    items(owned) { row ->
        val key = Destination("playlist", row.id)
        Option(row.name, playlistSubtitle(row), selected == key) { choose(key) }
    }
    if (tracked.isNotEmpty()) item { SheetGroup("Tracked playlists") }
    items(tracked) { row ->
        val key = Destination("trackedPlaylist", row.playlistId)
        Option(row.name, if (row.trackCount == 1L) "1 song" else row.trackCount.toString() + " songs",
            selected == key) { choose(key) }
    }
    if (labels.trackedError != null) item { PersonalStatus(false, labels.trackedError) }
    if (!showLibrary && owned.isEmpty() && tracked.isEmpty() && labels.trackedError == null)
        item { PersonalStatus(false, "No playlists found.") }
}

@Composable
internal fun RuleOptions(
    sheet: RuleSheet,
    draft: RuleDefinition,
    labels: RuleLabels,
    source: MusicSources,
    onDismiss: () -> Unit,
    onName: (Pair<MusicKind, String>, String) -> Unit,
    onApply: (RuleDefinition) -> Unit,
) {
    when (sheet) {
        RuleSheet.Output -> {
            val limit = remember { LimitInput(draft.take) }
            var sort by remember { mutableStateOf(draft.sort) }
            var copies by remember { mutableStateOf(draft.duplicates) }
            val next = if (limit.valid) draft.copy(sort = sort, duplicates = copies, take = limit.result()) else null
            OptionSheet("Result", "Apply", next, onDismiss, onApply) {
                item {
                    Choices("Order", sort, listOf("sourceOrder" to "Source order", "title" to "Title A–Z")) { sort = it }
                    Choices("Repeated songs", copies, listOf("unique" to "One copy", "keep" to "Keep repeats")) { copies = it }
                    LimitControls(limit)
                }
            }
        }
        is RuleSheet.Source -> {
            val old = sheet.index?.let { draft.sources[it] }
            val slot = remember { old ?: RuleSource("allSaved") }
            var pick by remember { mutableStateOf(old?.let { Destination(it.kind, it.playlistId) }) }
            var query by remember { mutableStateOf("") }
            val limit = remember { LimitInput(old?.take) }
            val count = draft.sources.size + if (old == null) 1 else 0
            var position by remember { mutableIntStateOf(sheet.index ?: count - 1) }
            val next = pick?.takeIf { limit.valid }?.let {
                draft.placeSource(sheet.index, position, slot.copy(kind = it.kind, playlistId = it.id, take = limit.result()))
            }
            OptionSheet(if (old == null) "Add source" else "Edit source",
                if (old == null) "Add source" else "Apply", next, onDismiss, onApply) {
                item {
                    if (count > 1) Choices("Position", position, List(count) { it to (it + 1).toString() }) { position = it }
                    LimitControls(limit)
                    Find(query, "Find a playlist") { query = it; pick = null }
                }
                destinations(labels, query, true, pick) { pick = it }
            }
        }
        is RuleSheet.Condition -> ConditionSheet(sheet, draft, labels, source, onDismiss, onName, onApply)
    }
}

@Composable
private fun ConditionSheet(
    sheet: RuleSheet.Condition, draft: RuleDefinition, labels: RuleLabels, source: MusicSources,
    onDismiss: () -> Unit, onName: (Pair<MusicKind, String>, String) -> Unit, onApply: (RuleDefinition) -> Unit,
) {
    val old = sheet.current.takeUnless { sheet.add }
    val initial = (old as? RulePredicate.Not)?.arg ?: old
    var field by remember { mutableStateOf(initial.field()) }
    var query by remember { mutableStateOf((initial as? RulePredicate.Genre)?.value.orEmpty()) }
    var pick by remember { mutableStateOf(initial) }
    var invert by remember { mutableStateOf(old is RulePredicate.Not) }
    var group by remember { mutableStateOf(false) }
    val kind = when (field) {
        Field.ARTIST -> MusicKind.ARTIST
        Field.ALBUM -> MusicKind.ALBUM
        else -> null
    }
    val results = remember(source, kind, query) { CatalogChoices() }
    LaunchedEffect(results) { if (kind != null && query.isNotBlank()) results.read(source, kind, query.trim()) }
    val chosen = if (field == Field.GENRE) normalizeRuleGenre(query).takeIf { it.isNotBlank() }?.let {
        RulePredicate.Genre(it)
    } else pick
    val next = chosen?.let { value ->
        val predicate = if (invert) RulePredicate.Not(value) else value
        val addition = if (group) RulePredicate.Any(listOf(predicate)) else predicate
        val change = when {
            !sheet.add -> addition
            group && sheet.current == null -> RulePredicate.Any(listOf(addition))
            else -> sheet.current.appendCondition(addition)
        }
        sheet.path.replace(draft, change)
    }
    val title = if (!sheet.add) "Edit rule" else if (sheet.path.include) "Include songs" else "Exclude songs"
    val remove: (() -> Unit)? = if (sheet.add) null else ({ onApply(sheet.path.replace(draft, null)) })
    OptionSheet(title, if (sheet.add) "Add rule" else "Apply", next, onDismiss, onApply, remove) {
        item {
            Choices("", field, Field.entries.filter { it != Field.AVAILABILITY || initial is RulePredicate.Availability }
                .map { it to it.label }) {
                if (it != field) { field = it; query = ""; pick = null }
            }
            CheckOption("Invert rule", invert) { invert = it }
            if (sheet.add && sheet.path.indices.size < 2)
                CheckOption("Start a group with this rule", group) { group = it }
            if (field != Field.TAGS && field != Field.AVAILABILITY) {
                Find(query, if (field == Field.GENRE) "Genre" else "Find by name") { query = it; pick = null }
            }
        }
        when (field) {
            Field.TAGS -> items(listOf(true, false)) { known ->
                val value = RulePredicate.GenreKnown(known)
                Option(labels.label(value), selected = value == pick) { pick = value }
            }
            Field.AVAILABILITY -> items(listOf("available", "unavailable")) { availability ->
                val value = RulePredicate.Availability(availability)
                Option(labels.label(value), selected = value == pick) { pick = value }
            }
            Field.GENRE -> items(labels.genres.filter { it.contains(query.trim(), true) }) { genre ->
                Option(genre, selected = genre.equals(query, true)) { query = genre }
            }
            Field.PLAYLIST -> {
                val dest = (pick as? RulePredicate.Membership)?.source?.let { Destination(it.kind, it.playlistId) }
                destinations(labels, query, false, dest) { pick = RulePredicate.Membership(RuleMembership(it.kind, requireNotNull(it.id))) }
            }
            Field.ARTIST, Field.ALBUM -> {
                if (query.isBlank() && chosen != null) item {
                    val key = chosen.catalogKey()
                    var label by remember { mutableStateOf(labels.label(chosen)) }
                    LaunchedEffect(key) {
                        if (key != null && key !in labels.catalog) try {
                            label = readCatalogOption { source.library.detail(key.first, key.second) }.name
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { /* The original ID remains intact if its name is unavailable. */ }
                    }
                    Option(label, selected = true) {}
                }
                items(results.items) { item ->
                    val value = if (field == Field.ARTIST) RulePredicate.Artist(item.id) else RulePredicate.Album(item.id)
                    Option(item.name, item.artists.joinToString { it.name }, pick == value) {
                        pick = value
                        onName(item.kind to item.id, item.name)
                    }
                }
                if (results.cursor != null && kind != null) item {
                    LaunchedEffect(results, results.items.size) { results.read(source, kind, query.trim()) }
                }
                item { PersonalStatus(results.loading, results.message) }
            }
        }
    }
}

private class CatalogChoices {
    var items by mutableStateOf(emptyList<MusicItem>())
    var cursor by mutableStateOf<String?>(null)
    var loading by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)
    suspend fun read(source: MusicSources, kind: MusicKind, query: String) {
        loading = true
        val after = cursor
        try {
            val page = readCatalogOption {
                if (after == null) source.search.search(query, kind) else source.search.next(after)
            }
            items = items + page.items.filter { it.kind == kind }
            cursor = page.nextCursor
            if (items.isEmpty()) message = "No matches"
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { message = "Search unavailable."; cursor = null }
        finally { loading = false }
    }
}
