package dev.spofify.mobile.playback

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.spofify.mobile.core.content.*
import dev.spofify.mobile.core.cache.MusicRecording
import dev.spofify.mobile.core.offline.RetainedTrackContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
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
    /** An identified bundle has no waveform. A pending or failed read is not absence. */
    val retainedWaveformAbsent: Boolean = false,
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

/**
 * One account-bound API, one immutable current occurrence. No per-row reads, persistence,
 * automatic polling or offline fetches. Dispose this owner when retiring the account.
 *
 * Ordinary audio exposes no matching incarnation: a same-duration media replacement
 * between stream-open and the FIRST metadata read cannot be independently detected.
 * Occurrence/version fences do not establish cross-response atomicity.
 */
class TrackContentViewModel(private val api: TrackContentApi, private val local: Boolean = false) : ViewModel() {
    private val mutable = MutableStateFlow(TrackContentState())
    val state = mutable.asStateFlow()
    private var generation = 0L
    private var lyricReads = 0L
    private var waveformRequest: Job? = null
    private var lyricsRequest: Job? = null
    private var retired = false
    private var waveformSource: String? = null
    private var waveformProduct: String? = null
    private var lyricRecording: String? = null
    private var useLive = true
    private var cached: (suspend () -> RetainedTrackContent?)? = null

    init {
        viewModelScope.launch {
            api.active.collect { active -> if (!active) retire() }
        }
    }

    /** binding must change for occurrence, output, mode, or recording changes, not clock ticks. */
    fun select(trackId: String?, binding: String) = select(trackId, binding, null, true, null)

    internal fun select(trackId: String?, binding: String, recording: MusicRecording?, allowLive: Boolean,
        readRetained: (suspend () -> RetainedTrackContent?)?, expanded: Boolean = true) {
        if (!api.isCurrent || retired) { retire(); return }
        val existing = mutable.value
        if (trackId != null && existing.trackId == trackId && existing.binding == binding && existing.recording == recording &&
            useLive == allowLive && (cached == null) == (readRetained == null)) {
            if (!expanded) return
            if (cached != null) {
                if (!existing.loading && existing.waveform == null && existing.lyrics == null) fetch()
            } else if (useLive) {
                // Opening can start lyrics while the mini player's waveform is still in flight.
                val wave = waveformRequest?.isActive != true && (existing.waveformFailure != null || existing.waveform?.state in setOf(
                    WaveformState.QUEUED, WaveformState.RUNNING, WaveformState.STALE, WaveformState.ERROR, WaveformState.TIMEOUT))
                val lines = lyricsRequest?.isActive != true && (existing.lyrics == null || existing.lyrics.state in setOf(LyricsState.PENDING, LyricsState.ERROR))
                if (wave || lines) fetch(wave, lines)
            }
            return
        }
        useLive = allowLive
        cached = readRetained
        cancelRequests()
        waveformSource = null
        waveformProduct = null
        lyricRecording = null
        // Clearing happens synchronously, before a successor job can start.
        mutable.value = TrackContentState(trackId = trackId, binding = if (trackId == null) "" else binding, recording = recording)
        if (trackId != null) fetch(readLyrics = expanded)
    }

    /** Action-time check against the live API owner, not the lifecycle-collected UI snapshot. */
    internal fun liveLyrics(): TrackContentState? = mutable.value.takeIf { api.isCurrent && !retired }

    /** Explicit content re-read only. This never starts a fetching/import job. */
    fun refresh() {
        if (!api.isCurrent || retired) { retire(); return }
        if (mutable.value.trackId == null || waveformRequest?.isActive == true || lyricsRequest?.isActive == true) return
        fetch()
    }

    private fun fetch(readWaveform: Boolean = true, readLyrics: Boolean = true) {
        val trackId = mutable.value.trackId ?: return
        // Only replacing the selection retires requests. Each lyric read has
        // its own identity so a refresh still invalidates an old lyric tap.
        val token = generation
        val binding = mutable.value.binding
        val read = cached
        if (read != null) {
            mutable.value = mutable.value.copy(loadingWaveform = true, loadingLyrics = true, lyricsRead = ++lyricReads)
            waveformRequest = viewModelScope.launch {
                val result = try { read() } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
                if (current(token, trackId, binding)) mutable.value = mutable.value.copy(
                    waveform = result?.waveform, lyrics = result?.lyrics,
                    retainedWaveformAbsent = result != null && result.waveform == null,
                    loadingWaveform = false, loadingLyrics = false)
            }
            return
        }
        if (!useLive) return
        if (readWaveform) mutable.value = mutable.value.copy(loadingWaveform = !local, waveformFailure = null)
        if (readLyrics) mutable.value = mutable.value.copy(loadingLyrics = !local, lyricsFailure = null, lyricsRead = ++lyricReads)
        if (readWaveform) waveformRequest = viewModelScope.launch {
            try {
                if (!current(token, trackId, binding)) return@launch
                val result = api.waveform(trackId)
                if (!current(token, trackId, binding)) return@launch
                check(result.trackId == trackId)
                check(waveformSource == null || result.sourceGeneration == waveformSource)
                check(waveformProduct == null || result.productVersion == waveformProduct)
                if (result.sourceGeneration.isNotEmpty()) waveformSource = result.sourceGeneration
                result.productVersion?.let { waveformProduct = it }
                mutable.value = mutable.value.copy(waveform = result, loadingWaveform = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (current(token, trackId, binding)) mutable.value = mutable.value.copy(
                    waveform = null, loadingWaveform = false,
                    waveformFailure = failure.safeFailure())
            }
        }
        if (readLyrics) lyricsRequest = viewModelScope.launch {
            try {
                if (!current(token, trackId, binding)) return@launch
                val result = api.lyrics(trackId)
                if (!current(token, trackId, binding)) return@launch
                check(result.trackId == trackId)
                check(lyricRecording == null || lyricRecording == result.recordingVersion)
                // Jobs may add or replace lyrics without replacing the audio.
                // Pin the recording, not the lyric source or its cache history.
                lyricRecording = result.recordingVersion
                mutable.value = mutable.value.copy(lyrics = result, loadingLyrics = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (current(token, trackId, binding)) mutable.value = mutable.value.copy(
                    lyrics = null, loadingLyrics = false,
                    lyricsFailure = failure.safeFailure())
            }
        }
    }

    private fun current(token: Long, trackId: String, binding: String): Boolean {
        if (!api.isCurrent) { retire(); return false }
        return !retired && generation == token && mutable.value.trackId == trackId && mutable.value.binding == binding
    }

    private fun retire() {
        retired = true
        cancelRequests()
        waveformSource = null
        waveformProduct = null
        lyricRecording = null
        cached = null
        mutable.value = TrackContentState()
    }

    private fun cancelRequests() {
        generation++
        waveformRequest?.cancel()
        lyricsRequest?.cancel()
        waveformRequest = null
        lyricsRequest = null
    }

    private fun Exception.safeFailure(): TrackContentFailure =
        (this as? TrackContentException)?.failure ?: TrackContentFailure.INVALID_RESPONSE
}
