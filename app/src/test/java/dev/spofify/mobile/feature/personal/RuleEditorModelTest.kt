package dev.spofify.mobile.feature.personal

import androidx.lifecycle.ViewModelStore
import dev.spofify.mobile.core.personal.*
import dev.spofify.mobile.playback.LivePersonal
import dev.spofify.mobile.playback.RecentHistoryView
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*

@OptIn(ExperimentalCoroutinesApi::class)
class RuleEditorModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    @Before fun init() { Dispatchers.setMain(dispatcher) }
    @After fun done() { store.clear(); Dispatchers.resetMain() }

    @Test fun pathsKeepNegationAndRemoveEmptyGroups() {
        val same = RulePredicate.Genre("folk")
        val nested = RulePredicate.Not(RulePredicate.Any(listOf(same, same)))
        val draft = RuleDefinition(include = RulePredicate.All(listOf(same, nested)), exclude = same)
        val changed = RulePath(true, listOf(1, 0, 0)).replace(draft, null)
        assertEquals(RulePredicate.All(listOf(same, RulePredicate.Not(RulePredicate.Any(listOf(same))))), changed.include)
        val single = RulePath(true, listOf(1, 0, 0)).replace(changed, null)
        assertEquals(RulePredicate.All(listOf(same)), single.include)
        assertEquals(same, single.exclude)
        assertNull(RulePath(true, listOf(0)).replace(single, null).include)
    }

    @Test fun movingAndLimitingOneRepeatedSourcePreservesItsSlot() {
        val a = RuleSource("playlist", "roads")
        val b = RuleSource("playlist", "roads")
        val edited = b.copy(take = RuleTake("last", 14))
        val moved = RuleDefinition(listOf(a, b)).placeSource(1, 0, edited)
        assertEquals(listOf(edited, a), moved.sources)
        assertEquals(b.slotId, moved.sources.first().slotId)
        assertTrue(moved.isValid())
    }

    private class Personal : LivePersonal {
        override val replica = AccountPersonalReplica().apply {
            restore(PersonalCacheSnapshot())
            availability(true, emptySet())
            receiveSnapshot(PersonalSnapshot(emptyList(), emptyList()))
        }
        val sent = mutableListOf<PersonalIntent>()
        override val recent = MutableStateFlow(RecentHistoryView())
        override fun watchRecent() = AutoCloseable {}
        override fun command(intent: PersonalIntent) = sent.add(intent)
        override fun watch(id: String) = AutoCloseable {}
        override fun refreshAccount() = Unit
    }

    private val summary = PersonalPlaylistSummary("list", "After dark", "", PersonalPlaylistKind.DERIVED,
        PersonalCountState.EXACT, 0, 0, PersonalPlaylistCapabilities(false, false, true, true, true, true, false),
        1, "", "", PersonalEvaluationState.READY)

    @Test fun createWaitsForAccountConfirmationAndNeverReplaysTheWrite() = runTest(dispatcher) {
        val api = Personal()
        val model = RuleEditorModel(api, null)
        store.put("model", model)
        runCurrent()
        model.name = summary.name
        val draft = requireNotNull(model.draft).copy(take = RuleTake("first", 7))
        assertTrue(model.change(draft))
        model.undo()
        assertNull(model.draft?.take)
        model.change(draft)
        model.save()
        model.save()
        runCurrent()
        assertTrue(model.saving)
        assertFalse(model.complete)
        assertEquals(listOf("createPlaylist"), api.sent.map { it.type })
        api.replica.receiveSnapshot(PersonalSnapshot(listOf(summary), emptyList()))
        runCurrent()
        assertFalse(model.complete)
        api.replica.replaceDetail(api.replica.version(summary.id), summary, emptyList(), Json.encodeToJsonElement(draft).jsonObject)
        runCurrent()
        assertTrue(model.complete)
        assertEquals(draft, api.sent.single().definition)
    }

    @Test fun existingDraftDoesNotOverwriteANewerDefinition() = runTest(dispatcher) {
        val api = Personal()
        api.replica.receiveSnapshot(PersonalSnapshot(listOf(summary), emptyList()))
        val draft = RuleDefinition()
        api.replica.replaceDetail(api.replica.version(summary.id), summary, emptyList(), Json.encodeToJsonElement(draft).jsonObject)
        val model = RuleEditorModel(api, summary.id)
        store.put("model", model)
        runCurrent()
        assertEquals(draft, model.draft)
        model.change(draft.copy(sort = "title"))
        api.replica.receiveSnapshot(PersonalSnapshot(listOf(summary.copy(revision = 2)), emptyList()))
        runCurrent()
        model.save()
        assertTrue(model.stale)
        assertTrue(api.sent.isEmpty())
    }
}
