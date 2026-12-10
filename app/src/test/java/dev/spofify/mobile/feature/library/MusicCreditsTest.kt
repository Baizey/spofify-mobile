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
            artistCredits(listOf(artistCredit("", "catalog-id")), null).single())
        val name = "Name & ゲスト / ?\n" + "🎶".repeat(205)
        assertEquals(MusicCredit(name, null), artistCredit(name, null))
        assertEquals(MusicCredit(name, null), artistCredit(name, " "))
    }

    @Test fun ownerSuppliesOnePlainArtistLinkWithoutDroppingGuestsOrMergingDistinctArtists() {
        val owner = AlbumArtist("owner", "Shared")
        val linkedOwner = artistCredit(owner.name, owner.id)
        val sameName = artistCredit("Shared", "other")
        val guest = artistCredit("Guest", null)
        val nameOnly = artistCredit("Shared", null)
        assertEquals(listOf(linkedOwner, sameName, guest), artistCredits(listOf(nameOnly, sameName, guest), owner))
        assertEquals(listOf(linkedOwner), artistCredits(emptyList(), owner))
        assertEquals(listOf(guest, linkedOwner), artistCredits(listOf(guest), owner))
        val alias = artistCredit("Alias", owner.id)
        assertEquals(listOf(alias), artistCredits(listOf(alias, linkedOwner), owner))
        assertEquals(listOf(guest, alias), artistCredits(listOf(nameOnly, guest, alias), owner))
        assertEquals(listOf(linkedOwner, sameName), artistCredits(listOf(artistCredit(" ", owner.id), sameName), owner))
        assertEquals(listOf(nameOnly, guest), artistCredits(listOf(nameOnly, guest), null))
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
