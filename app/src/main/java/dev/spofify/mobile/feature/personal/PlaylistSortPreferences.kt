package dev.spofify.mobile.feature.personal

import android.content.Context
import androidx.core.content.edit
import dev.spofify.mobile.core.auth.AccountIdentity

/** Local to this installation and account, not to the current session or socket. */
internal class PlaylistSortPreferences(context: Context, identity: AccountIdentity) {
    private val preferences = context.getSharedPreferences("playlist-sort", Context.MODE_PRIVATE)
    private val key = "${identity.origin.length}:${identity.origin}:${identity.accountId}"

    fun read(): PlaylistSort {
        val stored = preferences.getString(key, null)
        return PlaylistSort.entries.firstOrNull { it.name == stored } ?: PlaylistSort.NAME
    }

    fun save(sort: PlaylistSort) = preferences.edit { putString(key, sort.name) }
}
