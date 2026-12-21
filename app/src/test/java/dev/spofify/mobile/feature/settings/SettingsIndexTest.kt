package dev.spofify.mobile.feature.settings

import dev.spofify.mobile.core.cache.CacheOptions
import dev.spofify.mobile.playback.SeekbarStyle
import org.junit.Assert.*
import org.junit.Test

class SettingsIndexTest {
    private fun search(query: String, updates: Boolean = false): List<SettingsEntry> {
        val categories = listOf(SettingsEntry(SettingsSection.PLAYBACK, "Capsule bars", "audio player"),
            SettingsEntry(SettingsSection.STORAGE, "1.84 GB · 6 playlists", "disk space"))
        return settingsIndex(categories, "1.2.3", updates, SeekbarStyle.CAPSULE_BARS, crossfade = true,
            playlists = "1.54 GB · 6 playlists", cache = "300 MB · 48 songs", options = CacheOptions(100), offline = false)
            .matches(queryWords(query))
    }

    @Test fun categoryAndControlAliasesResolveToTheActualRows() {
        assertEquals(Setting.METERED.label, search("  STORaGE   cellular  ").single().target)
        assertEquals(Setting.CAP.label, search("maximum 1000").single().target)
        assertEquals(Setting.OFFLINE.label, search("offline").first().target)
        assertEquals("Music storage · Off", search("offline mode").first().caption)
        assertEquals("300 MB · 48 songs", search("clear cache").single().value)
        assertEquals(Setting.VERSION.label, search("1.2.3").single().target)
        assertTrue(search("no such setting").isEmpty())
    }

    @Test fun eachStyleHasAnExactLinkButCategorySearchDoesNotFloodTheResults() {
        for (style in SeekbarStyle.entries) {
            val match = search(style.label).first()
            assertEquals(SettingsSection.PLAYBACK, match.section)
            assertEquals(style.label, match.target)
        }
        val customization = search("customization")
        assertEquals(listOf("Customization", "Seekbar style", "Crossfade"), customization.map { it.title })
        assertEquals(customization, search("Playback"))
        assertEquals(Setting.CROSSFADE.label, search("playback fade").single().target)
        assertEquals("Sparse peaks", search("playback sparse").single().target)
        assertEquals("Threaded ribbon", search("waveform threaded").single().target)
        assertEquals(SettingsSection.LICENSE, search("ofl").single().section)
    }

    @Test fun debugSearchDoesNotOfferTheReleaseOnlyInstaller() {
        assertTrue(search("install").isEmpty())
        assertEquals(Setting.UPDATES.label, search("install", updates = true).single().target)
    }
}
