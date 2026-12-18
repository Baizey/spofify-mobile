package dev.spofify.mobile.playback

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.spofify.mobile.core.content.*
import dev.spofify.mobile.core.cache.MusicRecording
import dev.spofify.mobile.core.offline.RetainedTrackContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Current account/occurrence presentation data; timing uses actual media duration and position. */
data class TrackContentState(
    val trackId: String? = null,
    val binding: String = "",
    val waveform: TrackWaveform? = null,
    val lyrics: TrackLyrics? = null,
    val loadingWaveform: Boolean = false,
    val loadingLyrics: Boolean = false,
    val waveformFailure: TrackContentFailure? = null,
    val lyricsFailure: TrackContentFailure? = null,
    val lyricsRead: Long = 0,
    val recording: MusicRecording? = null,
) {
    val loading: Boolean get() = loadingWaveform || loadingLyrics

    /** Null means use the ordinary accessible seek, not invented silence. */
    fun waveformForDuration(actualSeconds: Double): TrackWaveform? =
        waveform?.waveformForDuration(actualSeconds)

    fun currentLine(actualElapsedMs: Long, actualDurationMs: Long): LyricLine? =
        lyrics?.currentLine(actualElapsedMs, actualDurationMs)

    fun currentLineIndex(actualElapsedMs: Long, actualDurationMs: Long): Int? =
        lyrics?.currentLineIndex(actualElapsedMs, actualDurationMs)
}

/** One playback visit. Neither resource waits for the other's lookup, download or publication. */
class TrackContentViewModel(
    private val api: TrackContentApi,
    private val saved: SavedTrackContent? = null,
) : ViewModel() {
    private val mutable = MutableStateFlow(TrackContentState())
    val state = mutable.asStateFlow()
    private var generation = 0L
    private var lyricReads = 0L
    private var waveformRequest: Job? = null
    private var lyricsRequest: Job? = null
    private var retired = false
    private var useLive = false
    private var duration: Double? = null
    private var bundle: Deferred<RetainedTrackContent?>? = null
    private var bundleRecording: MusicRecording? = null

    init {
        viewModelScope.launch { api.active.collect { active -> if (!active) retire() } }
    }

    fun select(trackId: String?, binding: String) = select(trackId, binding, null, true, null)

    internal fun select(trackId: String?, binding: String, recording: MusicRecording?, allowLive: Boolean,
        readRetained: (suspend () -> RetainedTrackContent?)?, expanded: Boolean = true,
        retainedRecording: MusicRecording? = recording.takeIf { readRetained != null },
        durationSeconds: Double? = null) {
        if (!api.isCurrent || retired) { retire(); return }
        val existing = mutable.value
        val previousDuration = duration
        duration = durationSeconds?.takeIf { it.isFinite() && it > 0 }
        if (trackId != null && existing.trackId == trackId && existing.binding == binding &&
            useLive == allowLive && bundleRecording == retainedRecording && (bundle == null) == (readRetained == null)) {
            // The decoder can resolve after the first frame. Do not restart the same song's reads.
            if (existing.recording != recording) mutable.value = existing.copy(recording = recording)
            if (previousDuration != duration) {
                if (useLive && existing.waveform?.state == WaveformState.READY && !existing.waveform.usable()) loadWaveform()
            } else if (expanded && useLive && existing.recording == recording) {
                loadWaveform()
                loadLyrics()
            }
            return
        }
        cancelRequests()
        useLive = allowLive
        mutable.value = TrackContentState(trackId = trackId, binding = if (trackId == null) "" else binding, recording = recording)
        if (trackId == null) return
        // A verified sidecar is one physical read. Its individual members are optional.
        bundleRecording = retainedRecording
        bundle = readRetained?.let { read -> viewModelScope.async { optional { read() } } }
        loadWaveform()
        loadLyrics()
    }

    internal fun liveLyrics(): TrackContentState? = mutable.value.takeIf { api.isCurrent && !retired }

    fun refresh() {
        if (!api.isCurrent || retired) { retire(); return }
        if (useLive) {
            loadWaveform(force = true)
            loadLyrics(force = true)
        }
    }

    private fun TrackWaveform.usable() = state == WaveformState.READY &&
        (duration?.let { waveformForDuration(it) != null } ?: true)

    private fun loadWaveform(force: Boolean = false) {
        val id = mutable.value.trackId ?: return
        val prior = mutable.value.waveform
        if (waveformRequest?.isActive == true || !force && prior?.usable() == true) return
        val token = generation
        mutable.value = mutable.value.copy(loadingWaveform = true, waveformFailure = null)
        waveformRequest = viewModelScope.launch {
            try {
                val bundled = if (force) null else bundle?.await()?.waveform?.takeIf { it.usable() }
                val cached = if (force || bundled != null) bundled else optional { saved?.savedWaveform(id) }
                if (!current(token)) return@launch
                val wave = cached?.takeIf { it.usable() } ?: if (useLive) api.waveform(id) else null
                if (!current(token)) return@launch
                if (wave != null) {
                    check(wave.trackId == id)
                    if (prior?.usable() == true) {
                        check(wave.usable() && prior.sourceGeneration == wave.sourceGeneration && prior.productVersion == wave.productVersion)
                    }
                }
                mutable.value = mutable.value.copy(waveform = wave, loadingWaveform = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (current(token)) mutable.value = mutable.value.copy(loadingWaveform = false,
                    waveformFailure = failure.safeFailure())
            }
        }
    }

    private fun loadLyrics(force: Boolean = false) {
        val id = mutable.value.trackId ?: return
        val prior = mutable.value.lyrics?.takeIf { it.usable }
        if (lyricsRequest?.isActive == true || !force && prior?.state == LyricsState.TIMED) return
        val token = generation
        mutable.value = mutable.value.copy(loadingLyrics = true, lyricsFailure = null, lyricsRead = ++lyricReads)
        lyricsRequest = viewModelScope.launch {
            try {
                var best = prior ?: bundle?.await()?.lyrics
                if (!current(token)) return@launch
                if (best != null) mutable.value = mutable.value.copy(lyrics = best)
                if (!force && best?.state != LyricsState.TIMED) {
                    val cached = optional { saved?.savedLyrics(id) }
                    if (!current(token)) return@launch
                    best = best.betterLyrics(cached)
                    mutable.value = mutable.value.copy(lyrics = best)
                }
                if (useLive && (force || best?.state != LyricsState.TIMED)) {
                    val result = api.lyrics(id)
                    if (!current(token)) return@launch
                    check(result.trackId == id)
                    best = best.betterLyrics(result) ?: result
                }
                mutable.value = mutable.value.copy(lyrics = best, loadingLyrics = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (current(token)) mutable.value = mutable.value.copy(loadingLyrics = false,
                    lyricsFailure = if (mutable.value.lyrics?.usable == true) null else failure.safeFailure())
            }
        }
    }

    private fun current(token: Long): Boolean {
        if (!api.isCurrent) { retire(); return false }
        return !retired && generation == token
    }

    private fun retire() {
        retired = true
        cancelRequests()
        mutable.value = TrackContentState()
    }

    private fun cancelRequests() {
        generation++
        waveformRequest?.cancel()
        lyricsRequest?.cancel()
        bundle?.cancel()
        waveformRequest = null
        lyricsRequest = null
        bundle = null
        bundleRecording = null
    }

    private fun Exception.safeFailure(): TrackContentFailure =
        (this as? TrackContentException)?.failure ?: TrackContentFailure.INVALID_RESPONSE
}

private val TrackLyrics.usable get() = state == LyricsState.PLAIN || state == LyricsState.TIMED

private fun TrackLyrics?.betterLyrics(candidate: TrackLyrics?): TrackLyrics? = when {
    candidate == null || !candidate.usable -> this
    this == null -> candidate
    recordingVersion != candidate.recordingVersion -> this
    state == LyricsState.TIMED && candidate.state != LyricsState.TIMED -> this
    else -> candidate
}

private suspend fun <T> optional(read: suspend () -> T?): T? = try {
    read()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) { null }
