package dev.spofify.mobile.feature.library

import dev.spofify.mobile.core.library.Artist
import dev.spofify.mobile.core.library.MusicKind
import dev.spofify.mobile.core.library.validSearchQuery
import org.junit.Assert.*
import org.junit.Test

class MusicCreditsTest {
    @Test fun creditsResolveIndependentlyAndUseOnlyTheirOwnCatalogId() {
        val credits = listOf(Artist("provider:42", "The Artist"), Artist("", "The Artist"),
            Artist("opaque/id?", "Guest"), Artist("", " ")).map(Artist::musicCredit)
        assertEquals(listOf(MusicDestination.Detail(MusicKind.ARTIST, "provider:42"),
            MusicDestination.ArtistSearch("The Artist"), MusicDestination.Detail(MusicKind.ARTIST, "opaque/id?"), null),
            credits.map { it.destination })
        assertNull(artistCredit("", "").destination)
        assertEquals(MusicCredit("Unknown artist", MusicDestination.Detail(MusicKind.ARTIST, "catalog-id")),
            artistCredit("", "catalog-id"))
        assertEquals(MusicDestination.ArtistSearch("Name & ゲスト / ?"), artistCredit("Name & ゲスト / ?", null).destination)
    }

    @Test fun fallbackQueryRespectsSearchInputLimitsWithoutChangingTheDisplayedName() {
        val name = "A\n" + "🎶".repeat(205)
        val credit = artistCredit(name, "")
        val query = (credit.destination as MusicDestination.ArtistSearch).query
        assertEquals(name, credit.label)
        assertEquals("A " + "🎶".repeat(198), query)
        assertTrue(validSearchQuery(query))
    }

    @Test fun albumCreditUsesKnownIdsWithoutInventingActionsForMissingMetadata() {
        assertNull(albumCredit(" ", ""))
        val album = MusicDestination.Detail(MusicKind.ALBUM, "album-id")
        assertEquals(MusicCredit("Album", album), albumCredit(" ", "album-id"))
        assertEquals(MusicCredit("Open album", album), albumCredit(" ", "album-id", fallbackLabel = "Open album"))
        assertEquals(MusicCredit("A release", null), albumCredit("A release", ""))
        assertEquals(MusicDestination.Detail(MusicKind.ALBUM, "album-id"), albumCredit("A release", "album-id")?.destination)
    }
}
