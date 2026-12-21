package dev.spofify.mobile.core.playback

import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Canonical local rows in order, with the exact requested occurrence selected (not a track-ID match). */
data class LocalPlaybackRows(val tracks: List<PlaybackTrack>, val selectedIndex: Int = 0)

interface LocalPlaybackLibrary {
    /** Read a ready, account-scoped local index, without waiting or fetching. Exclude rows without local audio.
     * For a track request, return null if that exact reference cannot be resolved, including any selection token.
     * For a collection request track is null. Keep duplicates and preserve entry/target/occurrence metadata.
     */
    fun resolve(track: PlaybackTrackReference?, context: PlaybackContext?): LocalPlaybackRows?

    /** Display hints for a server command, never local playback authority. */
    fun resolveForProjection(track: PlaybackTrackReference?, context: PlaybackContext?): LocalPlaybackRows? = resolve(track, context)

    /** Ready local index for an exact, otherwise-eligible online start; no IO or traversal work. */
    fun resolveStart(track: PlaybackTrackReference, context: PlaybackContext?): PlaybackTrack? =
        resolve(track, context)?.let { it.tracks.getOrNull(it.selectedIndex) }

    /** Recheck local availability at time of use, without any network fallback. Honor authorization at each wait. */
    suspend fun hasAudio(track: PlaybackTrack, isAuthorized: () -> Boolean): Boolean

    /** The online owner may also pin locally cached audio that isn't an explicit download. */
    suspend fun hasStartAudio(track: PlaybackTrack, isAuthorized: () -> Boolean): Boolean = hasAudio(track, isAuthorized)
}

/**
 * One manual-offline account/mode lifetime. Commands, the supplied scope, and audio calls must share the
 * player looper. [isOutputAllowed] is a thread-safe mode/account check (native loading may check off-looper).
 * The supplied audio executor MUST only open local sources for these operations. Use [retire] synchronously
 * before cancelling this scope, rebinding a prepared source, or handing audio to another owner.
 */
class LocalPlaybackController(
    private val audio: AudioExecutor,
    private val library: LocalPlaybackLibrary,
    private val scope: CoroutineScope,
    private val isOutputAllowed: () -> Boolean,
    private val random: Random = Random.Default,
    private val onNaturalEnd: ((PlaybackQueueState, AudioFacts) -> Unit)? = null,
    private val onObserved: ((AudioFacts) -> Unit)? = null,
    private val onFailure: ((String, AudioFacts?) -> Unit)? = null,
    private val allowPreview: (PlaybackTrack) -> Boolean = { true },
    private val outputVersion: (() -> Long)? = null,
) {
    private val mutableState = MutableStateFlow(PlaybackQueueState())
    val state: StateFlow<PlaybackQueueState> = mutableState.asStateFlow()
    private val owner = nextOwner.incrementAndGet()
    private var generation = 0L
    private var nextKey = 0L
    @Volatile private var retired = false
    @Volatile private var active: Operation? = null
    @Volatile private var promotingFrom: Operation? = null
    private var orderedAdmission: Job? = null

    private class Operation(val binding: AudioBinding, var queueKey: Long, var eventId: String, @Volatile var trial: Boolean) {
        var job: Job? = null
        var ready = false
        var earlyEnd: AudioFacts? = null
        var endConsumed = false
    }

    private val observations = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        audio.observations.collect { observation ->
            val op = active ?: return@collect
            if (observation.binding != op.binding || observation.facts.binding != op.binding || !keep(op)) return@collect
            if (observation.facts.error == "blocked") {
                fail(op, "blocked", observation.facts)
            } else if (observation.facts.ended) {
                if (op.ready) ended(op, observation.facts) else if (!op.endConsumed) op.earlyEnd = observation.facts
            } else if (op.ready) {
                sampleReady(op, audio.facts())
            }
        }
    }
    private val sampler = scope.launch {
        while (isActive) {
            delay(250)
            val op = active ?: continue
            if (keep(op) && op.ready) sampleReady(op, audio.facts())
        }
    }

    /** Service retention only, on the player looper. A pending local start is not evidence of sound. */
    val hasPendingStart: Boolean get() = active?.let { !it.ready && state.value.desiredPlaying && authorized(it) } == true

    internal fun preparing(visit: PlaybackOccurrence): Boolean = active?.let {
        !it.ready && !it.trial && it.queueKey == visit.key && it.eventId == visit.eventId && authorized(it)
    } == true

    fun playTrack(track: PlaybackTrackReference, context: PlaybackContext? = null): Boolean =
        replace(track, context, shuffle = false)

    fun playCollection(context: PlaybackContext, shuffle: Boolean = false): Boolean =
        replace(null, context, shuffle)

    internal fun playOrderedTrack(trackId: String, ids: List<String>): Boolean {
        cancelOrderedPlay()
        val tracks = ids.mapNotNull { id ->
            val row = resolve(PlaybackTrackReference(id), null) ?: return@mapNotNull null
            row.tracks[row.selectedIndex].copy(entryId = null, targetId = null, occurrenceId = null, playbackContext = null)
        }
        val selected = tracks.indexOfFirst { it.id == trackId }
        if (selected < 0 || !allowed()) return false
        // The index is only a hint. Don't replace the old queue if the clicked file
        // disappeared; never try a neighboring row in its place.
        val admission = scope.launch(start = CoroutineStart.LAZY) {
            val job = coroutineContext[Job]!!
            val authorized = { job.isActive && allowed() }
            suspend fun verified(track: PlaybackTrack): Boolean = authorized() && try {
                library.hasAudio(track, authorized)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            val playable = if (verified(tracks[selected])) tracks.filterIndexed { index, track ->
                index == selected || verified(track)
            } else emptyList()
            val exactIndex = playable.indexOfFirst { it.id == trackId }
            // Neighbor checks can suspend. Recheck the exact selected file at the swap, not just at admission start.
            val selectedForSwap = exactIndex >= 0 && verified(playable[exactIndex])
            if (orderedAdmission !== job) return@launch
            orderedAdmission = null
            if (selectedForSwap && authorized()) replace(LocalPlaybackRows(playable, exactIndex), context = null, shuffle = false,
                selectedAudioChecked = true)
        }
        orderedAdmission = admission
        admission.start()
        return true
    }

    internal fun cancelOrderedPlay() {
        orderedAdmission?.cancel()
        orderedAdmission = null
    }

    fun queueTrack(track: PlaybackTrackReference, context: PlaybackContext? = null, next: Boolean = false): Boolean =
        enqueue(track, context, next)

    fun queueCollection(context: PlaybackContext, next: Boolean = false): Boolean = enqueue(null, context, next)

    fun pause() {
        cancelOrderedPlay()
        if (active == null) return
        // The native EOF may already be latched while its observation is still queued.
        // Honor Pause/tail Next without advancing, but leave the stopped visit replayable.
        val elapsed = currentElapsed(rewindEnded = true)
        pauseAt(state.value.copy(desiredPlaying = false, elapsed = elapsed))
    }

    fun resume() {
        cancelOrderedPlay()
        val previous = state.value
        if (previous.current == null || !allowed()) return
        start(previous.copy(desiredPlaying = true, elapsed = currentElapsed()))
    }

    fun toggle() { if (state.value.desiredPlaying) pause() else resume() }
    fun retry() = resume()

    fun stop() {
        cancelOrderedPlay()
        invalidate()
        if (!retired) mutableState.value = PlaybackQueueState(repeat = state.value.repeat)
    }

    fun seek(elapsed: Double) {
        cancelOrderedPlay()
        val previous = state.value
        if (previous.current != null && elapsed.isFinite() && elapsed >= 0 && allowed()) {
            start(previous.copy(elapsed = boundedElapsed(elapsed, previous.duration)))
        }
    }

    fun next() {
        if (!allowed()) return
        val previous = state.value
        LocalPlaybackQueue.successor(previous, naturalEnd = false)?.let(::select) ?: pause()
    }

    fun previous() { previousIfMatching(null) }

    /** Sample once on the player looper: a settling preview may lag the live decoder across three seconds. */
    internal fun previousIfMatching(expectedKey: Long?): Boolean {
        val current = state.value
        if (!allowed() || current.current == null) return false
        val target = LocalPlaybackQueue.predecessor(current, currentElapsed())
        if (expectedKey != null && current.queue[target].key != expectedKey) return false
        select(target)
        return true
    }

    fun jump(key: Long) {
        if (allowed()) state.value.queue.indexOfFirst { it.key == key }.takeIf { it >= 0 }?.let(::select)
    }

    fun setShuffle(enabled: Boolean) = edit(supersedesOrderedPlay = true) { LocalPlaybackQueue.shuffle(it, enabled, random) }
    fun toggleShuffle() = setShuffle(!state.value.shuffle)

    fun setRepeat(repeat: String) {
        if (repeat == "off" || repeat == "all" || repeat == "one") edit { LocalPlaybackQueue.withRepeat(it, repeat) }
    }

    fun cycleRepeat() = setRepeat(LocalPlaybackQueue.nextRepeat(state.value.repeat))

    fun clearUpcoming() = edit(supersedesOrderedPlay = true, change = LocalPlaybackQueue::clearUpcoming)
    fun remove(key: Long) = edit(supersedesOrderedPlay = true) { LocalPlaybackQueue.remove(it, key) }
    fun moveUpcoming(key: Long, afterKey: Long?) = edit(supersedesOrderedPlay = true) { LocalPlaybackQueue.move(it, key, afterKey) }

    /** Irreversible: no queued work or current media operation may be inherited by the incoming mode. */
    fun retire() {
        if (retired) return
        retired = true
        cancelOrderedPlay()
        invalidate()
        observations.cancel()
        sampler.cancel()
        mutableState.value = PlaybackQueueState()
    }

    private fun resolve(track: PlaybackTrackReference?, context: PlaybackContext?): LocalPlaybackRows? {
        if (!allowed()) return null
        val rows = library.resolve(track, context) ?: return null
        val selected = rows.tracks.getOrNull(rows.selectedIndex) ?: return null
        if (!allowed()) return null
        if (track != null && !track.matches(selected)) return null
        return rows
    }

    private fun replace(track: PlaybackTrackReference?, context: PlaybackContext?, shuffle: Boolean): Boolean {
        cancelOrderedPlay()
        val rows = resolve(track, context) ?: return false
        replace(rows, context, shuffle)
        return true
    }

    private fun replace(rows: LocalPlaybackRows, context: PlaybackContext?, shuffle: Boolean, selectedAudioChecked: Boolean = false) {
        val allocated = allocate(rows.tracks, context, "low")
        val order = if (shuffle) allocated.shuffled(random)
            else allocated.drop(rows.selectedIndex) + allocated.take(rows.selectedIndex)
        val next = PlaybackQueueState(queue = order, context = context, shuffle = shuffle, repeat = state.value.repeat)
        start(newVisit(next, 0), audioChecked = selectedAudioChecked)
    }

    private fun enqueue(track: PlaybackTrackReference?, context: PlaybackContext?, next: Boolean): Boolean {
        // Unlike a keyed edit of the displayed queue, Add could target either queue.
        // Refuse rather than claim success for an edit the pending replacement would erase.
        if (orderedAdmission != null) return false
        val rows = resolve(track, context) ?: return false
        val items = if (track != null) listOf(rows.tracks[rows.selectedIndex]) else rows.tracks
        val previous = state.value
        val updated = LocalPlaybackQueue.insert(previous, allocate(items, context, if (next) "next" else "low"), next)
        if (previous.current == null) start(newVisit(updated.copy(context = context), 0))
        else publishEdit(updated)
        return true
    }

    private fun allocate(tracks: List<PlaybackTrack>, context: PlaybackContext?, intent: String): List<PlaybackTrack> {
        nextKey = maxOf(nextKey, state.value.queue.maxOfOrNull { it.key } ?: 0)
        return tracks.map { track ->
            val key = ++nextKey
            track.copy(key = key, order = key, intent = intent, playbackContext = track.playbackContext ?: context)
        }
    }

    private inline fun edit(supersedesOrderedPlay: Boolean = false, change: (PlaybackQueueState) -> PlaybackQueueState) {
        if (!allowed()) return
        val old = state.value
        val edited = change(old)
        // These commands address the displayed queue. A later real edit wins over a Play still being verified.
        // Repeat is not queue-specific and the successful replacement already carries it forward.
        if (supersedesOrderedPlay && orderedAdmission != null && edited != old) cancelOrderedPlay()
        publishEdit(edited)
    }

    private fun publishEdit(next: PlaybackQueueState) {
        mutableState.value = next
        audio.recheckCrossfade()
    }

    // The online owner adopts an already-resolved traversal. A queue-only edit or
    // reconciliation of its current native binding must not restart that binding.
    internal fun adopt(next: PlaybackQueueState, execute: Boolean, natural: Boolean = false) {
        if (!allowed()) return
        if (execute && next.current != null) start(next, natural)
        else {
            if (execute) invalidate()
            publishEdit(next)
        }
    }

    /** The source already ended. Revoke it without opening another source until Play. */
    internal fun finishNaturalEnd(next: PlaybackQueueState) {
        if (!allowed()) return
        invalidate()
        mutableState.value = next.copy(desiredPlaying = false, isPlaying = false, elapsed = 0.0)
    }

    private fun select(position: Int) {
        cancelOrderedPlay()
        start(newVisit(state.value, position))
    }

    private fun newVisit(state: PlaybackQueueState, index: Int): PlaybackQueueState =
        LocalPlaybackQueue.select(state, index).let { next ->
            val row = next.queue[index]
            next.copy(occurrence = PlaybackOccurrence(row.key, row.id, UUID.randomUUID().toString(), 0.0, false))
        }

    internal fun resetOutput() {
        cancelOrderedPlay()
        invalidate()
        mutableState.value = PlaybackQueueState()
    }
    internal fun confirmedEvent(binding: AudioBinding) = active?.takeIf {
        !it.trial && it.binding == binding && authorized(it)
    }?.eventId

    internal fun startTrial(row: PlaybackTrack, localOnly: Boolean, isCurrent: () -> Boolean) {
        val q = PlaybackQueueState(queue = listOf(row.copy(key = 1)), position = 0)
        start(newVisit(q, 0), audioChecked = true, trial = true, localOnly = localOnly, trialCurrent = isCurrent)
    }

    /** Re-key the same native operation, including one still loading. Its callbacks keep their native token. */
    internal fun adoptTrial(next: PlaybackQueueState): Boolean {
        val op = active?.takeIf { it.trial && authorized(it) } ?: return false
        val visit = requireNotNull(next.occurrence)
        op.trial = false
        op.queueKey = visit.key
        op.eventId = visit.eventId
        val measured = state.value
        mutableState.value = next.copy(elapsed = measured.elapsed, isPlaying = measured.isPlaying,
            duration = measured.duration.takeIf { it > 0 } ?: next.duration)
        if (op.ready) arm(op)
        return true
    }

    internal fun publishAdoptedMetadata() {
        val op = active?.takeIf { !it.trial && authorized(it) } ?: return
        state.value.current?.let { audio.updateMetadata(op.binding, it) }
    }

    internal fun sampleCurrent(): AudioFacts? = active?.let { op ->
        audio.facts().takeIf { op.ready && authorized(op) && it.binding == op.binding }
    }

    // A settled transport pause revokes operational authority but can leave the very same
    // prepared media in the decoder. This binding is for read-only facts, never callbacks/start.
    private data class PausedMedia(val binding: AudioBinding, val queueKey: Long, val eventId: String)
    private var pausedMedia: PausedMedia? = null

    internal fun samplePrepared(queueKey: Long, eventId: String): AudioFacts? {
        if (active?.let { !it.trial && it.queueKey == queueKey && it.eventId == eventId } == true) return sampleCurrent()
        val paused = pausedMedia?.takeIf { it.queueKey == queueKey && it.eventId == eventId && allowed() } ?: return null
        return audio.facts().takeIf { it.binding == paused.binding && !it.isPlaying }
    }

    /** Read the native EOF latch before another action invalidates its binding.
     * AudioFacts.ended comes from an actual callback, never an elapsed-time comparison. */
    internal fun consumeNativeEnd(readyOnly: Boolean = false) {
        val op = active?.takeIf { authorized(it) && (!readyOnly || it.ready) } ?: return
        val facts = op.earlyEnd ?: audio.facts()
        if (facts.ended) ended(op, facts)
    }

    internal fun pauseAt(next: PlaybackQueueState) {
        val visit = next.occurrence
        val prepared = visit?.let {
            samplePrepared(it.key, it.eventId)?.takeUnless { facts -> facts.ended || facts.error.isNotEmpty() }?.binding
                ?.takeIf { binding -> binding.trackId == it.trackId }
                ?.let { binding -> PausedMedia(binding, it.key, it.eventId) }
        }
        invalidate()
        pausedMedia = prepared
        mutableState.value = next.copy(isPlaying = false, isBuffering = false, isLoading = false)
    }

    private fun allowed(): Boolean = !retired && scope.isActive && isOutputAllowed()
    private fun authorized(op: Operation): Boolean = active === op && allowed()
    // Only loader/native handoff callbacks can bridge the outgoing operation; events recognize only active.
    private fun loaderAuthorized(op: Operation): Boolean = (active === op || promotingFrom === op) && allowed()

    private fun invalidate(pauseNative: Boolean = true) {
        pausedMedia = null
        val op = active ?: return
        active = null // Revoke the callback before any synchronous native or cancellation callback.
        if (pauseNative) audio.pause()
        op.job?.cancel()
    }

    private fun keep(op: Operation): Boolean {
        if (authorized(op)) return true
        if (active === op) pause()
        return false
    }

    private fun arm(op: Operation) {
        audio.armCrossfade(op.binding) {
            val q = state.value
            if (!authorized(op) || !q.desiredPlaying) null else
                LocalPlaybackQueue.successor(q, true)?.let(q.queue::get)
                    ?.takeIf { it.key != q.current?.key && allowPreview(it) }
        }
    }

    private class NaturalAdvance(val originKey: Long, val originVisit: PlaybackOccurrence?, val originDuration: Double) {
        val tried = mutableSetOf<Long>()
        var deferredHighKeys = emptyList<Long>()
    }

    /** Each occurrence is considered at most once, including repeat-one/all. */
    internal fun advanceAvailable(previous: PlaybackQueueState) {
        val originKey = previous.current?.key ?: return finishNaturalEnd(state.value)
        advanceAvailable(NaturalAdvance(originKey, previous.occurrence, previous.duration))
    }

    private fun advanceAvailable(advance: NaturalAdvance) {
        // Missing-audio checks suspend. Start from the live candidate and honor edits to its
        // upcoming rows; neither old indices nor track IDs identify an occurrence.
        val live = state.value
        fun originIndex() = live.queue.indexOfFirst { it.key == advance.originKey }
        val candidates = when (live.repeat) {
            "one" -> sequenceOf(originIndex()).filter { it >= 0 }
            "all" -> (1..live.queue.size).asSequence().map { (live.position + it) % live.queue.size }
            else -> (live.position + 1..live.queue.lastIndex).asSequence()
        }
        val index = candidates.firstOrNull { advance.tried.add(live.queue[it].key) }
        // Priority pruned by a tentative selection belongs to its current/past rows, which
        // upcoming edits cannot change. Keep those keys separately until a candidate commits.
        val highKeys = (live.highKeys + advance.deferredHighKeys).toHashSet()
        fun priorityAfter(position: Int) = live.queue.drop(position + 1).mapNotNull { it.key.takeIf(highKeys::contains) }
        if (index != null) {
            val selected = newVisit(live, index).copy(highKeys = priorityAfter(index))
            // A wrap may return some of those keys to upcoming. Once visible there, edits
            // to live priority (including removal) win; do not keep a second copy.
            advance.deferredHighKeys = live.queue.take(index + 1).mapNotNull { it.key.takeIf(highKeys::contains) }
            start(selected, natural = true, onUnavailable = { advanceAvailable(advance) })
        } else {
            // Rewind the completed visit if it still exists, but do not restore an old queue.
            val rewind = originIndex()
            finishNaturalEnd(if (rewind < 0) live else live.copy(position = rewind, duration = advance.originDuration,
                occurrence = advance.originVisit, highKeys = priorityAfter(rewind)))
        }
    }

    private fun start(next: PlaybackQueueState, natural: Boolean = false, audioChecked: Boolean = false,
        onUnavailable: (() -> Unit)? = null, trial: Boolean = false, localOnly: Boolean = false,
        trialCurrent: () -> Boolean = { true }) {
        val track = next.current ?: return
        if (!allowed()) return
        val outgoing = active.takeIf { natural }
        if (outgoing == null) invalidate()
        val serial = ++generation
        val id = "local-$owner-$serial"
        val event = next.occurrence?.eventId ?: id
        val op = Operation(AudioBinding(id, outputVersion?.invoke() ?: serial, event, track.id), track.key, event, trial)
        promotingFrom = outgoing
        active = op
        if (outgoing != null) {
            val promoted = try {
                audio.promoteCrossfade(outgoing.binding, op.binding, track) { loaderAuthorized(op) }
            } finally {
                promotingFrom = null
                outgoing.job?.cancel()
            }
            if (promoted) {
                mutableState.value = next
                arm(op)
                val facts = audio.facts()
                // The caller must finish reporting its transition to this binding before
                // this binding's own EOF can trigger another transition.
                if (facts.binding == op.binding && facts.ended) {
                    if (op.earlyEnd == null) op.earlyEnd = facts
                } else sample(op, facts)
                op.ready = true
                return
            }
            audio.pause()
        }
        op.job = scope.launch(start = CoroutineStart.LAZY) {
            val permitted = { loaderAuthorized(op) && (!op.trial || trialCurrent()) }
            try {
                if (!keep(op)) return@launch
                // Ordered Play already admitted its selected file before replacing the queue.
                // The native executor still pins the source under this operation's own guard.
                val available = audioChecked || library.hasAudio(track, permitted)
                if (!keep(op)) return@launch
                if (!available) {
                    if (onUnavailable != null) onUnavailable() else fail(op, "unavailable")
                    return@launch
                }
                // execute also handles a paused seek; prepare() lacks a per-step authorization callback.
                // A zero-latency echo can adopt the operation before its coroutine gets to run.
                val selected = if (trial && !op.trial) state.value.current ?: track else track
                val result = if (localOnly) audio.executeLocal(op.binding, selected, permitted, permitted)
                    else audio.execute(op.binding, selected, next.elapsed, next.desiredPlaying, permitted)
                if (!keep(op)) return@launch
                if (localOnly && !op.trial && (result == AudioResult.REJECTED || result == AudioResult.MEDIA)) {
                    // The pin can vanish after adoption while the first prepare is still pending.
                    // Execute the now-authoritative Play once using the regular source policy.
                    start(state.value.copy(elapsed = next.elapsed))
                    return@launch
                }
                when (result) {
                    AudioResult.OK -> {
                        op.ready = true
                        if (next.desiredPlaying && !op.trial) arm(op)
                        sampleReady(op, audio.facts())
                    }
                    AudioResult.BLOCKED -> fail(op, "blocked")
                    AudioResult.MEDIA -> {
                        if (onUnavailable != null && !library.hasAudio(track, permitted)) {
                            if (keep(op)) onUnavailable()
                        } else if (keep(op)) {
                            val facts = audio.facts()
                            fail(op, failureOf(op, facts), facts)
                        }
                    }
                    // Refusal says nothing about the recording. Do not skip to another row.
                    AudioResult.REJECTED -> fail(op, "output")
                }
            } catch (cancelled: CancellationException) {
                if (scope.isActive && keep(op)) failFromNative(op)
                throw cancelled
            } catch (_: Exception) {
                if (keep(op)) failFromNative(op)
            }
        }
        mutableState.value = next.copy(isPlaying = false, error = "")
        op.job?.start()
    }

    internal fun sampleBeforePause(): AudioFacts? {
        val op = active?.takeIf { it.ready && authorized(it) } ?: return null
        return audio.facts().takeIf { it.binding == op.binding && (it.isPlaying || state.value.isPlaying) && !it.isBuffering &&
            !it.ended && it.error.isEmpty() && safeSeconds(it.elapsed) }
    }

    private fun currentElapsed(rewindEnded: Boolean = false): Double {
        val previous = state.value
        val op = active?.takeIf { it.ready || rewindEnded } ?: return previous.elapsed
        val facts = audio.facts().takeIf { it.binding == op.binding } ?: return previous.elapsed
        if (rewindEnded && facts.ended && facts.error.isEmpty()) return 0.0
        // Metadata is display-only here; it is not a bound on the measured pause position.
        return facts.elapsed.takeIf { op.ready && it.isFinite() && it >= 0 } ?: previous.elapsed
    }

    private fun sampleReady(op: Operation, facts: AudioFacts) {
        // The native EOF latch survives a dropped or delayed observation.
        val current = op.earlyEnd ?: facts
        if (current.ended) ended(op, current) else sample(op, current)
    }

    private fun sample(op: Operation, facts: AudioFacts) {
        if (facts.binding != op.binding || !keep(op)) return
        val previous = state.value
        val duration = duration(facts, previous)
        val elapsed = facts.elapsed.takeIf { it.isFinite() && it >= 0 } ?: previous.elapsed
        if (facts.error.isNotEmpty()) {
            fail(op, facts.error, facts)
            return
        }
        // Local IO may have native buffering but we do not publish request/spinner state.
        mutableState.value = previous.copy(elapsed = boundedElapsed(elapsed, duration), duration = duration, isPlaying = facts.isPlaying)
        if (!facts.ended && !op.trial) onObserved?.invoke(facts)
    }

    private fun ended(op: Operation, facts: AudioFacts) {
        if (op.endConsumed || facts.binding != op.binding || !keep(op)) return
        if (op.trial) { op.earlyEnd = facts; return }
        op.endConsumed = true
        op.earlyEnd = null
        sample(op, facts)
        val previous = state.value
        if (!keep(op) || !previous.desiredPlaying || facts.error.isNotEmpty()) return
        if (onNaturalEnd != null) onNaturalEnd.invoke(previous, facts)
        else advanceAvailable(previous)
    }

    private fun failureOf(op: Operation, facts: AudioFacts) =
        facts.error.takeIf { facts.binding == op.binding && it.isNotEmpty() } ?: "output"

    private fun failFromNative(op: Operation) {
        val facts = audio.facts()
        fail(op, failureOf(op, facts), facts)
    }

    private fun fail(op: Operation, error: String, native: AudioFacts = audio.facts()) {
        if (active !== op) return
        val observed = native.takeIf { it.binding == op.binding }
        val stoppedByRefusal = observed?.let { error == "blocked" && it.error == "blocked" && it.stoppedByRefusal } == true
        val failure = when (error) {
            "media", "unavailable", "blocked", "connection" -> error
            else -> "output"
        }
        invalidate(pauseNative = !stoppedByRefusal)
        val previous = state.value
        val duration = observed?.let { duration(it, previous) } ?: previous.duration
        val elapsed = observed?.elapsed?.takeIf(::safeSeconds) ?: previous.elapsed
        mutableState.value = previous.copy(desiredPlaying = false, isPlaying = false, error = failure,
            elapsed = boundedElapsed(elapsed, duration), duration = duration)
        if (!op.trial) onFailure?.invoke(failure, observed)
    }

    private fun duration(facts: AudioFacts, previous: PlaybackQueueState): Double =
        facts.duration.takeIf { it.isFinite() && it > 0 } ?: previous.duration

    private fun boundedElapsed(elapsed: Double, duration: Double): Double =
        if (duration > 0) elapsed.coerceAtMost(duration) else elapsed

    private companion object { val nextOwner = AtomicLong() }
}
