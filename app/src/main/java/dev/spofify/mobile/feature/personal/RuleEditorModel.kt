package dev.spofify.mobile.feature.personal

import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.spofify.mobile.core.library.LibraryException
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.core.search.SearchException
import dev.spofify.mobile.playback.LivePersonal
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.IOException

/** A path identifies an occurrence, even if a sibling has exactly the same predicate. */
internal data class RulePath(val include: Boolean, val indices: List<Int> = emptyList()) {
    fun child(index: Int) = copy(indices = indices + index)
    fun replace(draft: RuleDefinition, value: RulePredicate?): RuleDefinition {
        fun visit(node: RulePredicate?, depth: Int): RulePredicate? {
            if (depth == indices.size) return value
            if (node is RulePredicate.Not) return visit(node.arg, depth + 1)?.let { RulePredicate.Not(it) }
            val group = checkNotNull(node?.children()).toMutableList()
            val index = indices[depth]
            val child = visit(group[index], depth + 1)
            if (child == null) group.removeAt(index) else group[index] = child
            return when {
                group.isEmpty() -> null
                node is RulePredicate.All -> RulePredicate.All(group)
                else -> RulePredicate.Any(group)
            }
        }
        return if (include) draft.copy(include = visit(draft.include, 0))
            else draft.copy(exclude = visit(draft.exclude, 0))
    }
}

internal fun RulePredicate.children(): List<RulePredicate>? = when (this) {
    is RulePredicate.All -> args
    is RulePredicate.Any -> args
    else -> null
}

internal fun RulePredicate?.appendCondition(value: RulePredicate): RulePredicate = when (this) {
    null -> value
    is RulePredicate.All -> RulePredicate.All(args + value)
    is RulePredicate.Any -> RulePredicate.Any(args + value)
    else -> RulePredicate.Any(listOf(this, value))
}

internal fun RuleDefinition.placeSource(from: Int?, to: Int, source: RuleSource) = copy(
    sources = sources.toMutableList().apply {
        if (from != null) removeAt(from)
        add(to, source)
    },
)

internal sealed interface RuleSheet {
    data class Source(val index: Int?) : RuleSheet
    data class Condition(val path: RulePath, val current: RulePredicate?, val add: Boolean) : RuleSheet
    data object Output : RuleSheet
}

internal suspend fun <T> readCatalogOption(read: suspend () -> T): T {
    repeat(2) { attempt ->
        try { return read() }
        catch (failure: Exception) {
            val transient = when (failure) {
                is LibraryException -> failure.transient
                is SearchException -> failure.transient
                is IOException -> true
                else -> false
            }
            if (!transient) throw failure
            delay(if (attempt == 0) 300 else 850)
        }
    }
    return read()
}

internal fun RulePredicate.catalogKey(): Pair<MusicKind, String>? = when (this) {
    is RulePredicate.Album -> MusicKind.ALBUM to albumId
    is RulePredicate.Artist -> MusicKind.ARTIST to artistId
    else -> null
}

internal data class RuleLabels(
    val playlists: List<PersonalPlaylistSummary> = emptyList(),
    val tracked: List<TrackedRuleSource> = emptyList(),
    val catalog: Map<Pair<MusicKind, String>, String> = emptyMap(),
    val genres: List<String> = emptyList(),
    val trackedError: String? = null,
) {
    fun source(kind: String, id: String?): String = when (kind) {
        "allSaved" -> "Library"
        "trackedPlaylist" -> tracked.find { it.playlistId == id }?.name ?: "Tracked playlist"
        else -> playlists.find { it.id == id }?.name ?: "Playlist"
    }
    fun label(rule: RulePredicate): String = when (rule) {
        is RulePredicate.Artist -> catalog[MusicKind.ARTIST to rule.artistId] ?: "Artist"
        is RulePredicate.Album -> catalog[MusicKind.ALBUM to rule.albumId] ?: "Album"
        is RulePredicate.Genre -> rule.value
        is RulePredicate.GenreKnown -> if (rule.value) "Has genre" else "No genre"
        is RulePredicate.Availability -> if (rule.value == "available") "Available" else "Unavailable"
        is RulePredicate.Membership -> source(rule.source.kind, rule.source.playlistId)
        else -> "Group"
    }
}

internal fun ruleMessage(failure: Exception) = when ((failure as? RulePlaylistFailure)?.code) {
    "REVISION_CONFLICT", "STALE_EVALUATION" -> "The playlist changed. Reopen it for the latest rules."
    "RECIPE_CYCLE" -> "A playlist can’t include itself."
    "SOURCE_UNAVAILABLE" -> "A source is no longer available."
    "RECIPE_LIMIT_EXCEEDED" -> "Use fewer conditions or groups."
    "INVALID_RECIPE" -> "Check the selected sources and filters."
    "PLAYLIST_QUOTA_EXCEEDED" -> "Your playlist library is full."
    else -> "Preview unavailable."
}

/** The editor owns its draft until the account confirms the matching definition. */
internal class RuleEditorModel(private val api: LivePersonal, val id: String?) : ViewModel() {
    private val watch = id?.let { api.watch(it) }
    private var original: RuleDefinition? = if (id == null) RuleDefinition() else null
    private var baseline: PersonalPlaylistSummary? = null
    val revision get() = baseline?.revision
    var draft by mutableStateOf(original)
        private set
    var name by mutableStateOf("")
    var problem by mutableStateOf<String?>(null)
        private set
    var saving by mutableStateOf(false)
        private set
    var complete by mutableStateOf(false)
        private set
    var stale by mutableStateOf(false)
        private set
    var online by mutableStateOf(false)
        private set
    val changed get() = draft != original || id == null && name.isNotBlank()
    private val prior = mutableStateListOf<RuleDefinition>()
    val canUndo get() = prior.isNotEmpty()
    val catalog = mutableStateMapOf<Pair<MusicKind, String>, String>()
    val canSave get() = online && !saving && !stale && draft?.isValid() == true &&
        name.isNotBlank() && name.codePointCount(0, name.length) <= 100 && (id == null || changed)

    init {
        viewModelScope.launch {
            api.replica.view.collect { snapshot ->
                online = snapshot.connected && !snapshot.personalUnavailable
                if (id == null || saving) return@collect
                val summary = snapshot.playlists.firstOrNull { it.id == id }
                val loaded = snapshot.definitions[id]
                if (baseline == null && summary?.capabilities?.editDefinition == true && loaded != null) {
                    baseline = summary
                    original = loaded
                    draft = loaded
                    name = summary.name
                }
                stale = id in snapshot.deletedPlaylists || online && (summary?.invalidRecipe == true ||
                    summary?.capabilities?.editDefinition == false ||
                    baseline != null && (summary?.revision != revision || loaded != null && loaded != original))
            }
        }
    }

    override fun onCleared() { watch?.close() }

    fun change(next: RuleDefinition): Boolean {
        val old = draft ?: return false
        if (saving || stale) return false
        problem = null
        if (old == next) return true
        if (!next.isValid()) {
            problem = "Check your sources and filters. Use up to 32 conditions in four levels."
            return false
        }
        if (prior.size == 50) prior.removeAt(0)
        prior.add(old)
        draft = next
        return true
    }

    fun undo() {
        if (canUndo && !saving && !stale) {
            draft = prior.removeAt(prior.lastIndex)
            problem = null
        }
    }

    fun save() {
        val sent = draft ?: return
        if (!canSave) return
        val title = name.trim()
        val known = api.replica.view.value.playlists.map { it.id }.toSet()
        saving = true
        problem = null
        if (!api.saveRules(sent, title, baseline?.description.orEmpty(), id, revision)) {
            saving = false
            problem = "Playlist couldn’t be sent."
            return
        }
        viewModelScope.launch {
            val result = withTimeoutOrNull(12_000) {
                val target = id ?: api.replica.view.mapNotNull { state ->
                    state.playlists.firstOrNull {
                        it.id !in known && it.kind == PersonalPlaylistKind.DERIVED && it.name == title
                    }?.id
                }.first()
                val pending = if (id == null) api.watch(target) else null
                try {
                    api.replica.view.first { state ->
                        state.definitions[target] == sent && (id == null ||
                            state.playlists.any { it.id == target && it.revision != revision })
                    }
                } finally { pending?.close() }
            }
            if (result != null) complete = true
            else {
                // A send may already have taken effect. Never replay a create on an uncertain outcome.
                stale = true
                saving = false
                problem = "Save unconfirmed. Check your playlists before making another change."
            }
        }
    }
}
