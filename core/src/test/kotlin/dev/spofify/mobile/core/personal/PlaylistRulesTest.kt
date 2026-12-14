package dev.spofify.mobile.core.personal

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class PlaylistRulesTest {
    private val source = RuleSource("playlist", "my-favourites", RuleTake("last", 80))
    private val draft = RuleDefinition(
        sources = listOf(source, RuleSource("trackedPlaylist", "road-trip")),
        include = RulePredicate.All(listOf(
            RulePredicate.Any(listOf(RulePredicate.Artist("vera"), RulePredicate.Album("in-transit"))),
            RulePredicate.Not(RulePredicate.GenreKnown(false)),
        )),
        exclude = RulePredicate.Membership(RuleMembership("playlist", "overplayed")),
        take = RuleTake("first", 30),
    )

    @Test fun versionOneWireRoundTripRetainsSourceOrderSlotsAndNestedTypes() {
        val raw = Json.encodeToJsonElement(draft).jsonObject
        assertEquals(1, raw.getValue("version").jsonPrimitive.int)
        assertEquals("unique", raw.getValue("duplicates").jsonPrimitive.content)
        assertEquals("sourceOrder", raw.getValue("sort").jsonPrimitive.content)
        val sources = raw.getValue("sources").jsonArray
        assertEquals(source.slotId, sources.first().jsonObject.getValue("slotId").jsonPrimitive.content)
        assertFalse("take" in sources.last().jsonObject)
        val expected = Json.parseToJsonElement("""{"op":"all","args":[
            {"op":"any","args":[{"op":"artist","artistId":"vera"},{"op":"album","albumId":"in-transit"}]},
            {"op":"not","arg":{"op":"genreKnown","value":false}}]}""")
        assertEquals(expected, raw["include"])
        assertEquals(draft, readRuleDefinition(raw))
        assertEquals(draft.sources.last().slotId, draft.sources.last().copy(take = RuleTake("last", 1)).slotId)
        val unsupported = JsonObject(raw + ("include" to Json.parseToJsonElement("""{"op":"newCondition"}""")))
        assertNull(readRuleDefinition(unsupported))
        assertNull(readRuleDefinition(JsonObject(raw - "version")))
        assertNull(readRuleDefinition(JsonObject(raw + ("unfamiliar" to JsonPrimitive(true)))))
    }

    @Test fun slotsAreDistinctAndLimitsSpanBothFilterTrees() {
        assertTrue(draft.isValid())
        assertTrue(draft.copy(sources = List(4) { RuleSource("playlist", "p") }).isValid())
        assertFalse(draft.copy(sources = listOf(source, source)).isValid())
        assertFalse(draft.copy(sources = listOf(RuleSource("allSaved", "extra"))).isValid())
        assertFalse(draft.copy(sources = listOf(RuleSource("likes"))).isValid())
        assertFalse(draft.copy(sources = List(5) { RuleSource("allSaved") }).isValid())
        assertFalse(draft.copy(take = RuleTake("first", 0)).isValid())
        val genre = RulePredicate.Genre("art rock")
        val many = RulePredicate.Any(List(32) { genre })
        assertTrue(draft.copy(include = many, exclude = null).isValid())
        assertFalse(draft.copy(include = many).isValid())
        val deep = RulePredicate.Not(RulePredicate.Not(RulePredicate.Not(genre)))
        assertTrue(draft.copy(include = deep).isValid())
        assertFalse(draft.copy(include = RulePredicate.Not(deep)).isValid())
        assertFalse(draft.copy(include = RulePredicate.Genre("rock, pop")).isValid())
        assertEquals("art rock", normalizeRuleGenre("  ART   Rock "))
    }

    @Test fun previewPinsTheTargetAndPreservesRepeatedTracksByOccurrence() {
        val body = Json.parseToJsonElement(previewRequest(draft, "target", 2L, "next")).jsonObject
        assertEquals(setOf("definition", "limit", "targetPlaylistId", "expectedRevision", "cursor"), body.keys)
        assertEquals(2L, body.getValue("expectedRevision").jsonPrimitive.long)
        assertEquals(setOf("definition", "limit"),
            Json.parseToJsonElement(previewRequest(draft, null, null, null)).jsonObject.keys)
        assertThrows(IllegalArgumentException::class.java) { previewRequest(draft, "target", null, null) }

        val track = """{"kind":"track","id":"same","name":"Repeated","hasAudio":true,
            "coverage":{"albums":1,"inLibrary":1,"tracks":1}}"""
        val response = Json.parseToJsonElement("""{"items":[
            {"occurrenceId":"one","position":0,"track":$track,"selectionToken":null},
            {"occurrenceId":"two","position":1,"track":$track,"selectionToken":null}],
            "total":2,"availableTotal":2,"limit":40,"revision":2,"nextCursor":null,"fence":"v1","complete":true}""").jsonObject
        assertEquals(listOf("same", "same"), decodeRulePreview(response, 2L, null).items.map { it.id })
        assertThrows(IllegalArgumentException::class.java) { decodeRulePreview(response, 1L, null) }
        assertThrows(IllegalArgumentException::class.java) {
            decodeRulePreview(JsonObject(response + ("complete" to JsonPrimitive(false))), 2L, null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            decodeRulePreview(JsonObject(response + ("total" to JsonPrimitive(3))), 2L, null)
        }
    }
}
