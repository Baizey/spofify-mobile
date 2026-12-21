package dev.spofify.mobile.feature.settings

import dev.spofify.mobile.core.cache.CacheOptions
import dev.spofify.mobile.designsystem.SpofifyGlyph
import dev.spofify.mobile.playback.SeekbarStyle

internal enum class SettingsSection(val title: String, val icon: SpofifyGlyph, val aliases: String = "") {
    ACCOUNT("Account", SpofifyGlyph.Artist),
    TOKENS("MCP tokens", SpofifyGlyph.Key),
    ABOUT("About", SpofifyGlyph.Info),
    PLAYBACK("Customization", SpofifyGlyph.Headphones, "playback"),
    STORAGE("Music storage", SpofifyGlyph.Storage),
    CREDITS("Credits", SpofifyGlyph.Info),
    LICENSE("Font license", SpofifyGlyph.Info);

    val category get() = if (this == CREDITS || this == LICENSE) ABOUT else this
}

/** A result is a destination, never a command. The same labels identify the actual controls. */
internal enum class Setting(val section: SettingsSection, val label: String, val aliases: String = "") {
    VERSION(SettingsSection.ABOUT, "Version", "app build"),
    UPDATES(SettingsSection.ABOUT, "App updates", "install download"),
    SEEK(SettingsSection.PLAYBACK, "Seekbar style", "waveform seek bar appearance progress"),
    CROSSFADE(SettingsSection.PLAYBACK, "Crossfade", "transition fade"),
    PLAYLISTS(SettingsSection.STORAGE, "Offline playlists", "saved downloaded"),
    CACHE(SettingsSection.STORAGE, "Automatic cache", "size songs"),
    CAP(SettingsSection.STORAGE, "Keep cached songs", "cache limit maximum ${CacheOptions.caps.joinToString(" ")}"),
    METERED(SettingsSection.STORAGE, "Cache on metered networks", "cellular data mobile"),
    CLEAR(SettingsSection.STORAGE, "Clear cache", "delete remove free space"),
    OFFLINE(SettingsSection.STORAGE, "Offline mode", "online connection network"),
}

internal data class SettingsEntry(
    val section: SettingsSection,
    val value: String?,
    val aliases: String,
    val target: String? = null,
    val styleOption: Boolean = false,
) {
    constructor(setting: Setting, value: String?) : this(setting.section, value, setting.aliases, setting.label)
    val title get() = target ?: section.title
    val caption get() = listOfNotNull(section.title.takeIf { target != null }, value).joinToString(" · ")
}

internal fun settingsIndex(
    categories: List<SettingsEntry>,
    version: String?,
    hasUpdates: Boolean,
    style: SeekbarStyle,
    crossfade: Boolean,
    playlists: String?,
    cache: String?,
    options: CacheOptions,
    offline: Boolean,
): List<SettingsEntry> = buildList {
    fun state(enabled: Boolean) = if (enabled) "On" else "Off"
    addAll(categories)
    add(SettingsEntry(Setting.VERSION, version))
    if (hasUpdates) add(SettingsEntry(Setting.UPDATES, null))
    add(SettingsEntry(SettingsSection.CREDITS, "JetBrains Mono", "about font"))
    add(SettingsEntry(SettingsSection.LICENSE, "SIL Open Font License 1.1", "credits jetbrains mono ofl"))
    add(SettingsEntry(Setting.SEEK, style.label))
    for (option in SeekbarStyle.entries) {
        add(SettingsEntry(SettingsSection.PLAYBACK, Setting.SEEK.label, "waveform seek bar", option.label, styleOption = true))
    }
    add(SettingsEntry(Setting.CROSSFADE, state(crossfade)))
    add(SettingsEntry(Setting.PLAYLISTS, playlists))
    add(SettingsEntry(Setting.CACHE, cache))
    add(SettingsEntry(Setting.CAP, options.cap.toString()))
    add(SettingsEntry(Setting.METERED, state(options.metered)))
    add(SettingsEntry(Setting.CLEAR, cache))
    add(SettingsEntry(Setting.OFFLINE, state(offline)))
}

private val spaces = Regex("\\s+")
internal fun queryWords(query: String) = query.lowercase().trim().split(spaces).filter(String::isNotEmpty)

internal fun List<SettingsEntry>.matches(words: List<String>): List<SettingsEntry> {
    val phrase = words.joinToString(" ")
    return filter { entry ->
        val searchable = "${entry.title} ${entry.section.title} ${entry.section.aliases} ${entry.aliases} ${entry.value.orEmpty()}".lowercase()
        // A category search shouldn't bury the actual controls beneath six style samples.
        words.all { it in searchable } && (!entry.styleOption ||
            words.any { entry.title.contains(it, ignoreCase = true) })
    }.sortedByDescending { entry ->
        val name = entry.title.lowercase()
        when {
            name == phrase -> 10
            name.startsWith(phrase) -> 6
            phrase in name -> 4
            else -> 0
        } + if (entry.target == Setting.OFFLINE.label) 1 else 0
    }
}
