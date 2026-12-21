package dev.spofify.mobile.feature.library

import org.junit.Assert.*
import org.junit.Test

class MusicRowGeometryTest {
    @Test fun leadingSlotIsEitherACoverOrANumber() {
        val row = MusicRowGeometry()
        val album = MusicRowGeometry(numbered = true)
        assertEquals(20, row.gutter)
        assertEquals(48, row.leadingWidth)
        assertEquals(13, row.identityGap)
        assertEquals(22, album.leadingWidth)
        assertEquals(10, album.identityGap)
        assertEquals(row.gutter, album.gutter)
    }

    @Test fun artworkAndMoreFitInsideVerticalPadding() {
        assertEquals(62, MusicRowGeometry.MIN_HEIGHT)
        val slot = MusicRowGeometry.MIN_HEIGHT - 2 * MusicRowGeometry.VERTICAL_PADDING
        assertEquals(48, slot)
        assertEquals(slot, MusicRowGeometry.ARTWORK_SLOT)
        assertEquals(slot, MusicRowGeometry.ACTION_SLOT)
    }

    @Test fun swipeExcludesMoreAndTheGutterInEveryLayout() {
        for (numbered in listOf(false, true)) for (gutter in listOf(0, 12, 20)) {
            val row = MusicRowGeometry(numbered, gutter)
            assertEquals(48 + gutter, row.swipeEndExclusion(hasMore = true))
            assertEquals(0, row.swipeEndExclusion(hasMore = false))
        }
    }
}
