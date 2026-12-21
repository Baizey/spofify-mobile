package dev.spofify.mobile.feature.personal

import dev.spofify.mobile.core.personal.PersonalHistoryEntry
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

internal data class RecentPlay(val entry: PersonalHistoryEntry, val day: LocalDate, val time: String)

/** Project the listening instant, not the sync time. Keep server tie order and the device's civil day. */
internal fun recentPlays(entries: List<PersonalHistoryEntry>, zone: ZoneId, time: DateTimeFormatter): List<RecentPlay> =
    entries.map { entry ->
        val local = Instant.parse(entry.playedAt).atZone(zone)
        RecentPlay(entry, local.toLocalDate(), time.format(local))
    }

internal data class DayLabel(val title: String, val stamp: String)

internal fun LocalDate.dayLabel(today: LocalDate, locale: Locale, date: DateTimeFormatter): DayLabel {
    val relative = when (this) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> null
    }
    val stamp = date.format(this)
    return if (relative != null) DayLabel(relative, "${dayOfWeek.getDisplayName(TextStyle.SHORT, locale)} · $stamp")
        else DayLabel(dayOfWeek.getDisplayName(TextStyle.FULL, locale), stamp)
}
