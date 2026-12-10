package dev.spofify.mobile.playback

internal enum class SeekbarStyle(val preferenceKey: String, val label: String) {
    PLAIN("plain", "Plain"),
    CAPSULE_BARS("capsule-bars", "Capsule bars"),
    RIBBON("ribbon", "Ribbon"),
    THREADED_RIBBON("threaded-ribbon", "Threaded ribbon"),
    INTENSITY("intensity", "Intensity"),
    SPARSE_PEAKS("sparse-peaks", "Sparse peaks");

    companion object {
        val default = CAPSULE_BARS
        fun fromPreference(key: String?) = entries.firstOrNull { it.preferenceKey == key } ?: default
    }
}
