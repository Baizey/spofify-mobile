package dev.spofify.mobile.feature.library

/** Logical dp. A track's sequence number replaces the album artwork, never the action slot. */
internal data class MusicRowGeometry(val numbered: Boolean = false, val gutter: Int = EDGE_GUTTER) {
    val leadingWidth: Int get() = if (numbered) 22 else ARTWORK_SLOT
    val identityGap: Int get() = if (numbered) 10 else IDENTITY_GAP
    fun swipeEndExclusion(hasMore: Boolean): Int = if (hasMore) gutter + ACTION_SLOT else 0

    companion object {
        const val EDGE_GUTTER = 20
        const val RANK_GUTTER = 12
        const val ARTWORK_SLOT = 48
        const val ACTION_SLOT = 48
        const val IDENTITY_GAP = 13
        const val VERTICAL_PADDING = 7
        const val MIN_HEIGHT = ACTION_SLOT + 2 * VERTICAL_PADDING
    }
}
