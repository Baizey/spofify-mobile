package dev.spofify.mobile.playback

import dev.spofify.mobile.core.content.LyricsState
import dev.spofify.mobile.core.content.MAX_LYRIC_DURATION_MS
import dev.spofify.mobile.core.content.TrackLyrics
import kotlin.math.roundToLong

internal data class LyricVisit(val context: PlaybackGestureContext, val established: Long, val binding: String)

internal fun PlayerPresentation.lyricVisit(): LyricVisit? {
    if (!onlineReady || view.isolatedOutput || view.transferPending || view.snapshot?.transfer != null) return null
    val selection = trackSelection() ?: return null
    val visit = queue?.occurrence ?: return null
    if (visit.eventId.isBlank() || visit.key != selection.track.key || visit.trackId != selection.track.id) return null
    return LyricVisit(gestureContext, view.established, selection.binding)
}

internal data class LyricClock(val durationMs: Long, val elapsedMs: Long?)

// Require a matching accepted playback report. PlayerPresentation's general-purpose duration
// and elapsed can fall back to queue metadata and speculative transport positions.
internal fun PlayerPresentation.lyricClock(): LyricClock? {
    val report = actual ?: return null
    if (!report.duration.isFinite() || report.duration <= 0 || report.duration > MAX_LYRIC_DURATION_MS / 1000.0) return null
    val durationMs = (report.duration * 1000).roundToLong().takeIf { it > 0 } ?: return null
    val output = view.snapshot?.let { s -> s.devices.any { it.deviceId == s.selectedDeviceId && it.available && it.canPlay } }
    val elapsedMs = report.elapsed.takeIf {
        (view.localOutput || output == true) && !report.isLoading && !report.isBuffering &&
            report.error.isEmpty() && it.isFinite() && it >= 0
    }?.let { (it.coerceAtMost(report.duration) * 1000).roundToLong() }
    return LyricClock(durationMs, elapsedMs)
}

internal fun TrackLyrics.hasTimeline(durationMs: Long): Boolean = state == LyricsState.TIMED &&
    withinDuration(durationMs) && lines.all { it.startMs in 0..durationMs } &&
    (1 until lines.size).all { lines[it - 1].startMs <= lines[it].startMs } && lines.any { it.text.isNotBlank() }

/** Snapshot identity of this executable row, not just its song or timestamp. */
internal data class LyricSeek(
    val visit: LyricVisit,
    val trackId: String,
    val read: Long,
    val lyrics: TrackLyrics,
    val index: Int,
) {
    fun secondsIfCurrent(playback: PlayerPresentation, content: TrackContentState?): Double? {
        if (playback.lyricVisit() != visit || content == null || content.trackId != trackId ||
            content.binding != visit.binding || content.lyricsRead != read || content.loadingLyrics ||
            content.lyrics !== lyrics || lyrics.trackId != trackId ||
            lyrics.recordingVersion.isBlank() || lyrics.sourceGeneration.isBlank()) return null
        val clock = playback.lyricClock()?.takeIf { it.elapsedMs != null } ?: return null
        if (!lyrics.hasTimeline(clock.durationMs)) return null
        val line = lyrics.lines.getOrNull(index)?.takeIf { it.text.isNotBlank() && it.startMs < clock.durationMs } ?: return null
        return line.startMs / 1000.0
    }
}

/** Center the measured row; if it is taller than the viewport, start with its leading text. */
internal fun lyricCenterOffset(rowOffset: Int, rowSize: Int, viewportSize: Int, edgePadding: Int): Int {
    val top = maxOf(edgePadding, (viewportSize - rowSize) / 2)
    return rowOffset - top
}
