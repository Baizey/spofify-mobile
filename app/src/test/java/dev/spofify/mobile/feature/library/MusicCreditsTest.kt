package dev.spofify.mobile.feature.library

import dev.spofify.mobile.core.library.AlbumArtist
import dev.spofify.mobile.core.library.Artist
import dev.spofify.mobile.core.library.MusicKind
import org.junit.Assert.*
import org.junit.Test

class MusicCreditsTest {
    @Test fun creditsResolveIndependentlyAndUseOnlyTheirOwnCatalogId() {
        val credits = listOf(Artist("provider:42", "The Artist"), Artist("", "The Artist"),
            Artist("opaque/id?", "Guest"), Artist("", " ")).map(Artist::musicCredit)
        assertEquals(listOf(MusicDestination.Detail(MusicKind.ARTIST, "provider:42"),
            null, MusicDestination.Detail(MusicKind.ARTIST, "opaque/id?"), null),
            credits.map { it.destination })
        assertNull(artistCredit("", "").destination)
        assertEquals(MusicCredit("Unknown artist", MusicDestination.Detail(MusicKind.ARTIST, "catalog-id")),
            artistCredit("", "catalog-id"))
        val name = "Name & ゲスト / ?\n" + "🎶".repeat(205)
        assertEquals(MusicCredit(name, null), artistCredit(name, null))
        assertEquals(MusicCredit(name, null), artistCredit(name, " "))
    }

    @Test fun albumArtistOnlyDuplicatesAnExactActionableIdAndLabelsCollisions() {
        val owner = AlbumArtist("owner", "Shared")
        val credits = listOf(Artist("", "Shared"), Artist("other", "Shared")).map(Artist::musicCredit)
        val destination = MusicDestination.Detail(MusicKind.ARTIST, owner.id)
        assertEquals(MusicCredit("Shared · Album artist", destination), albumArtistAction(owner, credits))
        assertNull(credits.first().destination)
        assertEquals(MusicCredit("Shared", destination), albumArtistAction(owner, emptyList()))
        assertNull(albumArtistAction(owner, credits + artistCredit("Alias", owner.id)))
        assertNull(albumArtistAction(null, credits))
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
