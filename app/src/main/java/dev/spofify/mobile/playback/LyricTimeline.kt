package dev.spofify.mobile.playback

import dev.spofify.mobile.core.content.LyricsState
import dev.spofify.mobile.core.cache.MusicRecording
import dev.spofify.mobile.core.content.MAX_LYRIC_DURATION_MS
import dev.spofify.mobile.core.content.TrackLyrics
import kotlin.math.roundToLong

internal data class LyricVisit(val context: PlaybackGestureContext, val established: Long, val binding: String)

internal fun PlayerPresentation.lyricVisit(): LyricVisit? {
    val selection = sharedTrackSelection() ?: return null
    return LyricVisit(gestureContext, view.established, selection.binding)
}

internal data class LyricClock(val throughMs: Long, val seekBeforeMs: Long, val elapsedMs: Long?)

/** Cached text may follow an isolated decoder; this clock does not grant transport actions. */
internal fun PlayerPresentation.savedLyricClock(recording: MusicRecording): LyricClock? {
    if (!view.localOutput || view.localRecording != recording) return null
    val report = actual ?: return null
    val duration = view.localDecodedDurationSeconds?.takeIf { it.isFinite() && it > 0 } ?: return null
    val through = (duration * 1000).toLong().takeIf { it in 1..MAX_LYRIC_DURATION_MS } ?: return null
    val elapsed = report.elapsed.takeIf { !report.isLoading && !report.isBuffering && report.error.isEmpty() && it.isFinite() && it >= 0 }
        ?.let { (it * 1000).roundToLong().coerceAtMost(through) }
    return LyricClock(through, through, elapsed)
}

// v3 reports elapsed/status, not decoded duration. Remote lyric seeks deliberately use the
// canonical queue's catalog duration (also the server's ordinary SeekCursor cap). The local
// owner additionally requires exact prepared-media facts and caps by the shorter duration.
internal fun PlayerPresentation.lyricClock(): LyricClock? {
    val report = actual ?: return null
    val catalog = queue?.current?.duration?.takeIf { it.isFinite() && it > 0 } ?: return null
    val decoded = if (view.localOutput) view.localDecodedDurationSeconds ?: return null else catalog
    val duration = minOf(catalog, decoded)
    if (!duration.isFinite() || duration <= 0 || duration > MAX_LYRIC_DURATION_MS / 1000.0) return null
    val floorMs = (duration * 1000).toLong()
    // Strict before EOF, including when a fractional millisecond follows an authored start.
    val seekBeforeMs = floorMs + if (floorMs / 1000.0 < duration) 1 else 0
    val output = view.snapshot?.let { s -> s.devices.any { it.deviceId == s.selectedDeviceId && it.available && it.canPlay } }
    val elapsedMs = report.elapsed.takeIf {
        (view.localOutput || output == true) && !report.isLoading && !report.isBuffering &&
            report.error.isEmpty() && it.isFinite() && it >= 0
    }?.let { (it * 1000).roundToLong().coerceAtMost(floorMs) }
    return LyricClock(floorMs, seekBeforeMs, elapsedMs)
}

internal fun TrackLyrics.hasTimeline(throughMs: Long): Boolean = state == LyricsState.TIMED &&
    throughMs in 0..MAX_LYRIC_DURATION_MS && lines.all { it.startMs in 0..MAX_LYRIC_DURATION_MS } &&
    (1 until lines.size).all { lines[it - 1].startMs <= lines[it].startMs } &&
    lines.any { it.startMs <= throughMs && it.text.isNotBlank() }

/** Called for validated timings only. Last equal timestamp wins, including clearing lines. */
internal fun TrackLyrics.timelineIndex(elapsedMs: Long): Int? {
    var from = 0
    var to = lines.size
    while (from < to) {
        val middle = (from + to) / 2
        if (lines[middle].startMs <= elapsedMs) from = middle + 1 else to = middle
    }
    return (from - 1).takeIf { it >= 0 }
}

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
            content.lyrics !== lyrics || (content.recording != null && playback.view.localRecording != content.recording) || lyrics.trackId != trackId ||
            lyrics.recordingVersion.isBlank() || lyrics.sourceGeneration.isBlank()) return null
        val clock = playback.lyricClock()?.takeIf { it.elapsedMs != null } ?: return null
        if (!lyrics.hasTimeline(clock.throughMs)) return null
        val line = lyrics.lines.getOrNull(index)?.takeIf { it.text.isNotBlank() && it.startMs < clock.seekBeforeMs } ?: return null
        return line.startMs / 1000.0
    }
}

/** Center the measured row; if it is taller than the viewport, start with its leading text. */
internal fun lyricCenterOffset(rowOffset: Int, rowSize: Int, viewportSize: Int, edgePadding: Int): Int {
    val top = maxOf(edgePadding, (viewportSize - rowSize) / 2)
    return rowOffset - top
}
