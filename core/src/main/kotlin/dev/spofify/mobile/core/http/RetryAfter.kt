package dev.spofify.mobile.core.http

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import okhttp3.Headers

/** Null is absent; an ambiguous or unusable header inhibits automatic replay. */
internal fun Headers.retryAfterMs(nowMs: Long = System.currentTimeMillis()): Long? {
    val values = values("Retry-After")
    if (values.isEmpty()) return null
    val value = values.singleOrNull()?.trim() ?: return Long.MAX_VALUE
    if (value.isNotEmpty() && value.all { it in '0'..'9' }) {
        val seconds = value.trimStart('0').ifEmpty { "0" }.toLongOrNull() ?: return Long.MAX_VALUE
        return if (seconds <= Long.MAX_VALUE / 1_000) seconds * 1_000 else Long.MAX_VALUE
    }
    val until = httpDateMs(value) ?: return Long.MAX_VALUE
    // A client clock ahead of the server must not shorten a date-based cooldown.
    val serverDate = this["Date"]?.let(::httpDateMs)
    return (until - minOf(nowMs, serverDate ?: nowMs)).coerceAtLeast(0L)
}

private fun httpDateMs(value: String): Long? = try {
    ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
} catch (_: DateTimeParseException) {
    null
}
