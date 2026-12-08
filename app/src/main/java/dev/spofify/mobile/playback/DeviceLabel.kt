package dev.spofify.mobile.playback

import android.content.ContentResolver
import android.os.Build
import android.provider.Settings
import dev.spofify.mobile.core.playback.isValidDeviceName

internal fun defaultOutputName(resolver: ContentResolver): String {
    // Public since API 25; some devices do not expose or populate this setting.
    val deviceName = try {
        Settings.Global.getString(resolver, Settings.Global.DEVICE_NAME)
    } catch (_: SecurityException) {
        null
    }
    return defaultOutputName(deviceName, Build.MODEL)
}

internal fun defaultOutputName(deviceName: String?, model: String?): String =
    sequenceOf(deviceName, model).filterNotNull().firstNotNullOfOrNull { candidate ->
        candidate.trim { it.isWhitespace() || it == '\uFEFF' }.takeIf {
            !it.equals("unknown", ignoreCase = true) && isValidDeviceName(it) &&
                // Ignore raw opaque identifiers, even if an OEM put one here.
                !(it.length >= 12 && it.all { c -> c in "0123456789abcdefABCDEF-" })
        }
    } ?: "Android"
