package dev.spofify.mobile.storage

import android.content.Context
import androidx.core.content.edit
import dev.spofify.mobile.playback.SeekbarStyle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Installation appearance, independent of the current account and playback source. */
internal class SeekbarPreferences(context: Context) {
    private val preferences = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    private val current = MutableStateFlow(SeekbarStyle.fromPreference(preferences.getString("seekbar_style", null)))
    val style = current.asStateFlow()

    fun select(style: SeekbarStyle) {
        preferences.edit { putString("seekbar_style", style.preferenceKey) }
        current.value = style
    }
}
