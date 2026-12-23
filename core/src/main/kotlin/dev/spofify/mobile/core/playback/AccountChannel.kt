package dev.spofify.mobile.core.playback

import dev.spofify.mobile.core.cache.MusicRecording
import dev.spofify.mobile.core.auth.OnlineGrant
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

private object EmptyPlaybackLibrary : LocalPlaybackLibrary {
    override fun resolve(track: PlaybackTrackReference?, context: PlaybackContext?) = null
    override suspend fun hasAudio(track: PlaybackTrack, isAuthorized: () -> Boolean) = false
}

/** One account and one engine. The socket is a replaceable binding, not the output lifetime. All
 * state transitions are on the player looper; only the native operation guard is read off-looper. */
class AccountChannel(
    private val transport: PlaybackTransport, audio: AudioExecutor, private val scope: CoroutineScope,
    private val clock: PlaybackClock = SystemPlaybackClock, private val current: () -> Boolean = { true },
    private val library: LocalPlaybackLibrary = EmptyPlaybackLibrary,
    recordPlay: (QualifiedPlay) -> Unit = {},
    private val canPlaySharedPlaylist: (String) -> Boolean = { true },
    private val canRevalidateManualOccurrence: (String, String?, String) -> Boolean = { _, _, _ -> false },
    private val isStartGrantCurrent: (OnlineGrant?) -> Boolean = { true },
) : AutoCloseable {
    private val view = MutableStateFlow(PlaybackView(localOutput = true, offline = true))
    val state = view.asStateFlow()
    private var socket: PlaybackConnection? = null
    private var orderedTrackPlay = false
    var socketGrant: OnlineGrant? = null
        private set
    private var worker: Job? = null
    private var life = 0L
    private var connection = PlaybackConnectionState.DISCONNECTED
    private var manual = false
    private var connectionFailed = false
    private var superseded = false
    private var online = false
    private var retainedLocal = false
    // Only an interrupted shared visit can return. A pending stop or handoff must win.
    private enum class ReturnMode { PRIVATE, CONTINUE, FOLLOW }
    private var onReturn = ReturnMode.PRIVATE
    // An unmeasured detached successor is local only until it can make a measured hello.
    private val awaitingMeasurement get() = online && retainedLocal && onReturn == ReturnMode.CONTINUE
    @Volatile private var localAuthority = true
    private var deviceId = ""
    private var connectionId = ""
    private var sessionId = ""
    private var owner = AccountOwner(0)
    private var devices = emptyList<AccountDevice>()
    private var revision = 0L
    private var confirmed = AccountState.Empty
    private var actual: AccountObservation? = null
    // Like the room reducer, keep the last measured position through loading, failure and loss
    // of playing proof. It can predict Previous, never prove playback or authorize a seek.
    private var measured: AccountObservation? = null
    // A disconnected owner's last sample can still position the visit, but cannot prove sound.
    private var detachedPosition: Long? = null
    private var nativeCursor = AccountCursor.Empty
    private var displayedCursor: AccountCursor? = null
    private var exhaustedVisit: Pair<String, Long>? = null
    private var nativeFact: AccountObservation? = null
    private var reportedFailure: AccountObservation? = null
    private var carriedAudioBinding: AudioBinding? = null
    private var nativeRevision = 0L
    private var execution = 0L
    private data class AdvanceReport(val advance: AccountAdvance, var observation: AccountObservation? = null,
        var sentAt: Long? = null)
    private val advances = ArrayDeque<AdvanceReport>()
    private val advancing get() = advances.firstOrNull()?.advance
    private data class ConditionalExecution(val id: String, val cursor: AccountCursor, val claimDeadline: Long? = null)
    private var transportCommit: ConditionalExecution? = null
    private val handledExecutions = linkedSetOf<String>()
    private fun nativeAhead() = advancing != null || transportCommit != null
    private var personalSync = false
    private var syncEchoes = 0
    private var sequence = 0L
    private var commandCounter = 0L
    private var established = 0L
    private data class SyncRepair(val life: Long, val socket: PlaybackConnection, val deadline: Long, var revision: Long)
    private var syncRepair: SyncRepair? = null
    private var witnessedGeneration = 0L
    private val desynced get() = syncRepair != null
    private val sampleClock = SampleClock(clock)
    private val projection = AccountProjection(library)
    private val pending = linkedMapOf<String, AccountProjection.Pending>()
    private val timeouts = mutableMapOf<String, Long>()
    private var executing: String? = null
    private class PlayStart(val id: String, val trackId: String, val selection: PlayStartSelection?,
        val generation: Long, val revision: Long, val deadline: Long, val grant: OnlineGrant?, val localOnly: Boolean,
        val playlistRevision: Long?) {
        var verification: Job? = null
        var fallback: PlaybackQueueState? = null
    }
    private var playStart: PlayStart? = null
    private data class PauseOnEcho(val id: String, val generation: Long, val deadline: Long)
    private var pauseOnEcho: PauseOnEcho? = null
    private val retiredStarts = linkedSetOf<String>()
    private var startInterruptedOutput = false
    private val settlements = ArrayList<AccountSettlement>()
    private var error: String? = null
    private class PersonalListener(val ready: (OnlineGrant) -> Unit, val playbackSync: (OnlineGrant) -> Unit,
        val update: (JsonObject?, OnlineGrant?) -> Unit)
    private val listeners = mutableSetOf<PersonalListener>()
    private val history = PlaybackHistory(clock, recordPlay)
    private fun sampleHistory(facts: AudioFacts) {
        val q = engine.state.value
        val event = q.occurrence?.eventId ?: return history.discontinuity()
        // A shared visit can lose the socket before its first sample. The unchanged
        // traversal's detached successor can also be adopted by a measured return.
        val shared = isOwner() || !retainedLocal && event == confirmed.cursor.occurrence ||
            onReturn == ReturnMode.CONTINUE && localQueue().sameTraversal(confirmed)
        history.sample(q.current, event, sessionId.takeIf { shared && it.isNotEmpty() }, facts, !online || retainedLocal)
    }
    private val supportsLocalStart = audio.supportsLocalStart
    private val engine = LocalPlaybackController(audio, object : LocalPlaybackLibrary by library {
        override suspend fun hasAudio(track: PlaybackTrack, isAuthorized: () -> Boolean) =
            if (online && !retainedLocal) isAuthorized() else library.hasAudio(track, isAuthorized)
    }, scope, { localAuthority && current() }, onNaturalEnd = ::ended, onObserved = ::observed,
        onFailure = ::failed, outputVersion = { owner.generation })
    private val nativeView = scope.launch { engine.state.collect { if (!online || retainedLocal) publish() } }
    private val ticker = scope.launch {
        while (isActive) {
            delay(250)
            if (online) {
                val now = clock.monotonicMs()
                playStart?.let { if (!validStart(it)) discardPlayStart(restore = startOwner()) }
                if (pauseOnEcho?.let { now >= it.deadline } == true) pauseOnEcho = null
                val repair = syncRepair
                if (repair != null && repair.life == life && repair.socket === socket && now >= repair.deadline) {
                    // READY alone cannot wake reconnect. Retire only the binding which failed
                    // to repair, leaving detach to handle local authority and pending intent.
                    repair.socket.close()
                    continue
                }
                for (id in timeouts.filterValues { it <= now }.keys) {
                    val bound = pending[id]?.terminalAt
                    if (bound != null && bound > revision) {
                        // A confirmed result exposed a missing state revision. Keep its projection
                        // until the watermark arrives or the binding is retired by sync repair.
                        timeouts[id] = now + SETTLEMENT_MS
                        requestSync(minRevision = bound)
                        break
                    }
                    if (pending.remove(id)?.command?.action?.kind == "play") retireStart(id)
                    timeouts.remove(id)
                    error = "unavailable"
                }
                if (advances.firstOrNull()?.sentAt?.let { now - it >= ADVANCE_CONFIRM_MS } == true) socket?.close()
                if (!desynced && transportCommit?.claimDeadline?.let { now >= it } == true) requestSync()
                publish()
            }
        }
    }

    fun onPersonal(fn: (JsonObject?, OnlineGrant?) -> Unit): AutoCloseable = onPersonal({}, fn = fn)

    /** Start the initial personal read deadline even if its reply never arrives. */
    fun onPersonal(onReady: (OnlineGrant) -> Unit, onPlaybackSync: (OnlineGrant) -> Unit = {},
        fn: (JsonObject?, OnlineGrant?) -> Unit): AutoCloseable {
        val listener = PersonalListener(onReady, onPlaybackSync, fn)
        listeners += listener
        if (hasOpenPlaybackConnection && current()) socketGrant?.let(onReady)
        return AutoCloseable { listeners -= listener }
    }
    val hasOpenPlaybackConnection: Boolean get() = online && socket?.isOpen == true

    fun sendPersonal(command: JsonObject) = online && send(fields("type" to "personal", "command" to command))
    fun syncPersonal(afterTimeout: Boolean = false): Boolean {
        if (!hasOpenPlaybackConnection || !current()) return false
        // Playback repair has its own deadline and also sends a personal snapshot.
        if (desynced || personalSync && !afterTimeout) return true
        return sendCombinedSync()
    }

    /** Either side's repair requests both snapshots. Account for all outstanding echoes,
     * but let the first player reply release personal read coalescing. */
    private fun sendCombinedSync(): Boolean {
        if (!send(fields("type" to "sync"))) return false
        syncEchoes++
        personalSync = true
        return true
    }
    /** Map the unchanged native token to its published occurrence, never to a speculative one. */
    fun confirmedAudioEvent(binding: AudioBinding): String? =
        if (localAuthority) engine.confirmedEvent(binding) else null

    /** Player-looper checks for actions; a published fact may outlive native media by a frame. */
    fun liveLocalDecodedDurationSeconds(): Double? = view.value.snapshot?.state?.let(::displayAudio)?.decodedDuration()

    /** Null matches only a prepared unversioned source, not a missing or retired decoder. */
    private fun liveLocalAudioFor(recording: MusicRecording?): AudioFacts? =
        view.value.snapshot?.state?.let(::displayAudio)?.takeIf { it.localRecording == recording }
    fun matchesLiveLocalRecording(recording: MusicRecording?): Boolean = liveLocalAudioFor(recording) != null
    fun liveLocalDurationFor(recording: MusicRecording?): Double? = liveLocalAudioFor(recording)?.decodedDuration()

    private fun displayAudio(q: PlaybackQueueState): AudioFacts? {
        if (!current() || !localAuthority || superseded) return null
        val privateOutput = !online || retainedLocal
        if (!privateOutput && (!isOwner() || desynced || nativeAhead() || !nativeCursor.sameVisit(confirmed.cursor))) return null
        val row = q.current ?: return null
        val visit = q.occurrence ?: return null
        if (visit.key != row.key || visit.trackId != row.id ||
            !privateOutput && (row.key != nativeCursor.key || visit.eventId != nativeCursor.occurrence)) return null
        // The adopted trial still has its original native token; sample by the published visit.
        val facts = engine.samplePrepared(row.key, visit.eventId)
            ?.takeUnless { it.ended || it.error.isNotEmpty() } ?: return null
        val binding = facts.binding ?: return null
        if ((!privateOutput && binding.outputVersion != owner.generation && binding != carriedAudioBinding) ||
            binding.trackId != row.id) return null
        // A private output may be draining unversioned HTTP samples after loss. Do not bind extras to it.
        return facts.takeUnless { privateOutput && it.localRecording == null }
    }

    // displayAudio has already verified the prepared decoder. Media3 may still be
    // reading ahead while READY, including while paused. Only buffering blocks a seek.
    private fun AudioFacts.decodedDuration(): Double? =
        duration.takeIf { !isBuffering && it.isFinite() && it > 0 }

    private fun keepingDisplay(visit: PlaybackOccurrence, previous: LocalMediaDisplay): Boolean {
        if (engine.preparing(visit)) return true
        if (transportCommit == null) return false
        // The decoder can finish before the server echoes the seek. Don't carry
        // the old recording through that gap if a different file has opened.
        val prepared = engine.samplePrepared(visit.key, visit.eventId) ?: return false
        return prepared.localRecording == previous.recording && !prepared.ended && prepared.error.isEmpty()
    }

    private fun playable(id: String, roster: List<AccountDevice> = devices) = roster.any { it.deviceId == id && it.canPlay }
    private fun boundOwner() = owner.deviceId?.takeIf { online && owner.generation >= witnessedGeneration && playable(it) }
    private fun isOwner() = !retainedLocal && boundOwner() == deviceId
    private fun localQueue(): AccountState = AccountState.from(engine.state.value)
    private fun commandCursor() = if (nativeAhead() && isOwner()) nativeCursor else confirmed.cursor
    private fun displayBasis(): AccountState = if (isOwner() && nativeAhead() && confirmed.queue.any { it.key == nativeCursor.key })
        confirmed.copy(cursor = nativeCursor) else confirmed

    private fun pendingSeek(cursor: AccountCursor) = pending.values.any {
        !it.reflected && it.command.action.kind == "seek" && it.command.basis.occurrence == cursor.occurrence
    }

    private fun previousPositionMs(cursor: AccountCursor, seeking: Boolean = pendingSeek(cursor)): Long {
        val last = if (isOwner() && nativeAhead()) nativeFact else measured
        return last?.takeIf { !seeking && !desynced && it.measuresPosition && it.matches(cursor) }
            ?.positionMs ?: cursor.positionMs
    }

    private fun publish() {
        val v = view.value
        val selected = boundOwner().orEmpty()
        val sameOutput = v.sessionId == sessionId && v.connectionId == connectionId && v.established == established &&
            v.snapshot?.outputVersion == owner.generation && v.snapshot.selectedDeviceId == selected &&
            v.localOutput == localAuthority && v.offline == (!online && !superseded) && v.isolatedOutput == retainedLocal
        val q: PlaybackQueueState
        var fact: AccountObservation? = null
        var seeking = false
        var previousPosition: Long? = null
        if (!online && !superseded || retainedLocal) {
            q = engine.state.value
            displayedCursor = null
        } else {
            // Do not roll an owner UI back to the outgoing row while EOF is in flight.
            val basis = displayBasis()
            val projected = projection.project(basis, pending.values)
            val sample = if (isOwner()) nativeFact else actual
            val overlayChangesTransport = projected.cursor != basis.cursor ||
                pending.values.any { !it.reflected && it.command.action.kind in TRANSPORT_ACTIONS &&
                    it.command.basis.occurrence == projected.cursor.occurrence }
            val compatible = sample?.takeIf { !overlayChangesTransport && !desynced && selected.isNotEmpty() && it.matches(projected.cursor) }
            val now = if (isOwner()) clock.wallTimeMs() else sampleClock.serverNow()
            val age = compatible?.let { sample -> now?.minus(sample.sampledAtMs) }
            fact = compatible?.let { if (it.status == "playing" && (age == null || age !in -2_000..10_000)) it.copy(status = "stopped") else it }
            val extrapolate = if (!isOwner() && compatible?.status == "playing") (age ?: 0).coerceIn(0, 10_000) else 0
            // Play/pause can temporarily hide the report. An unchanged command cursor is
            // often at the beginning of the song, long behind the last observed position.
            val cursor = projected.cursor
            seeking = pendingSeek(cursor)
            previousPosition = previousPositionMs(cursor, seeking)
            val keepPosition = fact == null && !seeking && sameOutput && !desynced && !superseded &&
                displayedCursor?.let { it.sameVisit(cursor) && it.positionMs == cursor.positionMs } == true
            val pos = when {
                fact != null -> (fact.positionMs + extrapolate).coerceAtMost(MAX_SAFE_INTEGER)
                keepPosition -> secondsMs(requireNotNull(v.snapshot).state.elapsed)
                !seeking && cursor.sameVisit(confirmed.cursor) -> detachedPosition ?: cursor.positionMs
                else -> cursor.positionMs
            }
            displayedCursor = cursor
            q = projected.presentation(fact, pos).let { p ->
                if (isOwner() && fact?.status == "failed") p.copy(error = engine.state.value.error.ifEmpty { "output" }) else p
            }
        }
        val outputVersion = owner.generation
        val p = PlaybackStatus(outputVersion, revision, sequence, q.occurrence?.eventId.orEmpty(),
            if (!retainedLocal && (online || superseded)) fact != null else q.current != null, q.elapsed, q.duration,
            q.isPlaying, q.isBuffering, q.isLoading, q.error)
        val snap = PlaybackSnapshot(sessionId, revision, outputVersion, q, p,
            if (online) devices.map(AccountDevice::project) else emptyList(),
            selected, if (isOwner()) connectionId else "", null, 0)
        val displayAudio = displayAudio(q)
        // A seek or resume temporarily retires the decoder. Keep only the presentation
        // of this exact visit, never its execution authority or a different recording.
        val visit = q.occurrence
        val previous = v.localDisplay?.takeIf {
            sameOutput && localAuthority && current() && !desynced && !superseded && q.error.isEmpty() &&
                visit != null && visit.eventId == v.snapshot?.state?.occurrence?.eventId &&
                visit.key == v.current?.key && visit.trackId == v.current?.id
        }
        val display = when {
            displayAudio != null -> {
                val recording = displayAudio.localRecording
                val duration = displayAudio.duration.takeIf { it.isFinite() && it > 0 }
                    ?: previous?.takeIf { it.recording == recording }?.duration
                val elapsed = if (seeking) q.elapsed else displayAudio.elapsed.takeIf(::safeSeconds)
                LocalMediaDisplay(recording, duration, elapsed)
            }
            previous != null && visit != null && keepingDisplay(visit, previous) ->
                previous.copy(elapsed = q.elapsed)
            else -> null
        }
        val next = PlaybackView(connection, sessionId, connectionId, deviceId, snap, p, error,
            localAuthority, !online && !superseded, superseded, established,
            transferPending = online && pending.values.any { it.command.action.kind == "select" }, isolatedOutput = retainedLocal,
            localDecodedDurationSeconds = displayAudio?.decodedDuration(),
            localDecodedElapsedSeconds = displayAudio?.takeIf { it.localRecording != null }?.elapsed?.takeIf(::safeSeconds),
            localRecording = displayAudio?.localRecording, localContentReady = displayAudio != null,
            offlineConfirmed = manual || connectionFailed, localDisplay = display,
            preparingDownload = (!online || retainedLocal) && display == null && visit != null && engine.preparing(visit),
            failureReportPending = isOwner() && nativeFact.isFailure() && nativeFact !== reportedFailure,
            sharedPreviousPositionMs = previousPosition,
            speculativeVisit = displayedCursor?.sameVisit(commandCursor()) == false)
        if (next != v) view.value = next
    }

    /** Stop transport only; an owner keeps its prepared binding and can continue independently. */
    fun setOffline(manual: Boolean) {
        if (connection == PlaybackConnectionState.CLOSED || !current()) return
        val wasManual = this.manual
        this.manual = manual
        if (!manual) {
            val changed = wasManual || superseded
            if (superseded) { superseded = false; localAuthority = true }
            if (changed) publish()
            return
        }
        connectionFailed = false
        disconnect(flush = false)
    }

    /** The app is no longer available for shared starts. The lifecycle owner gates new
     * attempts until foreground. Flush final reports without changing offline policy. */
    fun finishConnection() {
        if (connection == PlaybackConnectionState.CLOSED || manual || superseded || !current()) return
        disconnect(flush = true)
    }

    private fun disconnect(flush: Boolean) {
        ++life
        val live = socket
        socket = null
        if (flush && online) live?.finish() else live?.close()
        worker?.cancel()
        worker = null
        detach(flush && live?.superseded == true)
    }

    /** A socket bound to the old route cannot migrate to the new default network. Its
     * existing reconnect loop owns the replacement, and detach preserves active output. */
    fun defaultNetworkLost() {
        // Admission can still be waiting on the old route before a socket exists.
        if (connection == PlaybackConnectionState.CONNECTING) worker?.cancel()
        else socket?.close()
    }

    /** The main-looper pulse may have been delayed while the phone was asleep. */
    fun foregroundReturned() {
        if (hasOpenPlaybackConnection) pulse()
    }

    private fun playbackReturn(): PlaybackReturn? {
        if (onReturn != ReturnMode.CONTINUE || owner.deviceId != deviceId) return null
        val local = localQueue()
        if (!local.sameTraversal(confirmed) || !local.cursor.desiredPlaying || local.cursor.occurrence == null) return null
        val sample = engine.sampleCurrent()?.takeIf { it.isPlaying } ?: return null
        val measured = sample.elapsed.takeIf(::safeSeconds)?.let(::secondsMs) ?: local.cursor.positionMs
        return PlaybackReturn(AccountBasis(sessionId, owner.generation, revision, confirmed.cursor.occurrence),
            local.cursor.copy(positionMs = sharedPosition(measured)))
    }

    private fun sharedPosition(position: Long): Long {
        val limit = engine.state.value.current?.duration?.takeIf { it > 0 }?.let(::secondsMs)
        return limit?.let { minOf(it, position) } ?: position
    }

    fun connect(name: String, deviceId: String, personalGrant: OnlineGrant? = null): Job {
        if (!current() || manual || superseded || connection == PlaybackConnectionState.CLOSED) return scope.launch { }
        val attempt = ++life
        worker?.cancel()
        socket?.close()
        socket = null
        orderedTrackPlay = false
        if (online) detach(false)
        this.deviceId = deviceId
        connection = PlaybackConnectionState.CONNECTING
        publish()
        if (attempt != life || !current() || manual) return scope.launch { }
        return scope.launch {
            if (attempt != life || !current() || manual) return@launch
            var conn: PlaybackConnection? = null
            var pulser: Job? = null
            var handshake: Job? = null
            try {
                val started = clock.monotonicMs()
                val offer = playbackReturn()
                val live = withTimeout(ATTEMPT_MS) { transport.connect(name, deviceId, offer) }
                conn = live
                if (attempt != life || !current()) return@launch
                socket = live
                socketGrant = personalGrant
                sampleClock.reset()
                sequence = 0
                commandCounter = 0
                handledExecutions.clear()
                var initial = true
                handshake = launch { delay((ATTEMPT_MS - (clock.monotonicMs() - started)).coerceAtLeast(0)); if (initial) live.close() }
                live.messages.collect { text ->
                    if (life != attempt || !current()) return@collect
                    val frame = playbackJson.parseToJsonElement(text).jsonObject
                    require(!initial || frame.kind == "snapshot")
                    when (frame.kind) {
                        "snapshot" -> {
                            snapshot(frame, initial, if (initial) offer else null)
                            if (initial) {
                                initial = false
                                handshake.cancel()
                                if (personalGrant != null && live === socket && hasOpenPlaybackConnection && current()) {
                                    listeners.toList().forEach { it.ready(personalGrant) }
                                }
                                pulser = launch {
                                    while (isActive && life == attempt && current()) {
                                        pulse()
                                        delay(2_000)
                                    }
                                }
                            }
                        }
                        "ownership" -> ownership(frame)
                        "state" -> stateUpdate(frame)
                        "execute" -> conditionalTransport(frame)
                        "playStart" -> playStartHint(frame)
                        "playStartCancel" -> cancelPlayStartHint(frame)
                        "observation" -> observation(frame)
                        "result" -> result(frame)
                        "offer" -> if (frame.long("generation") == owner.generation && online && !desynced && playable(deviceId))
                            send(fields("type" to "accept", "id" to frame.string("id"), "generation" to owner.generation))
                        "pong" -> { sampleClock.accept(frame.long("clientTimeMs"), frame.long("serverTimeMs")); publish() }
                        "personal" -> {
                            // A malformed personal envelope withdraws edit authority, not the player.
                            val update = frame["update"] as? JsonObject ?: JsonObject(emptyMap())
                            listeners.toList().forEach { it.update(update, personalGrant) }
                        }
                        else -> error("Unknown account frame")
                    }
                }
            } catch (_: TimeoutCancellationException) {
                // One deadline covers both transport and the first snapshot.
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Invalid transport or frame. Isolate this binding rather than mutating the next one.
            } finally {
                handshake?.cancel()
                pulser?.cancel()
                conn?.close()
                if (life == attempt && connection != PlaybackConnectionState.CLOSED) {
                    socket = null
                    // Retain a confirmed loss through retries. Cancelling an initial attempt
                    // before it connects is not evidence that the server is unreachable.
                    val replaced = superseded || conn?.superseded == true
                    if (online || isActive || replaced) connectionFailed = !replaced
                    detach(replaced)
                }
            }
        }.also { worker = it }
    }

    private fun detach(replaced: Boolean) {
        if (isOwner()) engine.state.value.occurrence?.let { history.detach(it.eventId, sessionId) }
        onReturn = when {
            replaced || manual -> ReturnMode.PRIVATE
            !online -> onReturn // A failed dial cannot turn a shared visit into a private one.
            stopOrHandoffPending() -> ReturnMode.FOLLOW
            (isOwner() || awaitingMeasurement) && confirmed.cursor.desiredPlaying -> ReturnMode.CONTINUE
            else -> ReturnMode.PRIVATE
        }
        discardPlayStart(restore = false)
        pauseOnEcho = null
        retiredStarts.clear()
        startInterruptedOutput = false
        orderedTrackPlay = false
        socketGrant = null
        personalSync = false
        syncEchoes = 0
        val fallback = if (!replaced && !retainedLocal && online && !isOwner()) {
            // One queue per account: a controller keeps the latest confirmed shared
            // traversal, never its old isolated queue or an optimistic prediction.
            val measured = actual?.takeIf { it.matches(confirmed.cursor) }
            confirmed.presentation(elapsedMs = measured?.positionMs ?: detachedPosition ?: confirmed.cursor.positionMs)
                .copy(desiredPlaying = false)
        } else null
        if (replaced || !retainedLocal && online && !isOwner()) {
            localAuthority = false
            engine.resetOutput()
            nativeCursor = AccountCursor.Empty
            nativeFact = null
        }
        online = false
        actual = null
        measured = null
        detachedPosition = null
        retainedLocal = false
        superseded = replaced
        localAuthority = !replaced
        advances.clear()
        syncRepair = null
        witnessedGeneration = 0L
        clearPending()
        clearExecution()
        error = null
        connectionId = ""
        connection = PlaybackConnectionState.DISCONNECTED
        fallback?.let { engine.adopt(it, execute = false) }
        publish()
        listeners.toList().forEach { it.update(null, null) }
    }

    private fun snapshot(m: JsonObject, initial: Boolean, offer: PlaybackReturn?) {
        // No part of a failed handshake can reset the reconnect budget or authorize audio.
        val nextSession = m.string("sessionId").also { require(it.isNotEmpty()) }
        val nextRevision = m.long("revision").also { require(it in 0..MAX_SAFE_INTEGER) }
        val nextOwner = m.decode<AccountOwner>("owner").also {
            require(it.generation in 0..MAX_SAFE_INTEGER && it.deviceId?.isEmpty() != true)
        }
        val next = m.decode<AccountState>("player").valid()
        val roster = m.decode<List<AccountDevice>>("devices")
        val serverTime = m.long("serverTimeMs").also { require(it in 0..MAX_SAFE_INTEGER) }
        val bindingId = m.string("connectionId").also { require(it.isNotEmpty()) }
        val sample = m.optional<AccountObservation>("observation")?.takeIf { it.matches(next.cursor) && it.valid() }
        val sameBinding = online && nextSession == sessionId && bindingId == connectionId
        val repair = syncRepair
        // Only a validated snapshot for this binding can fence its old authority. A late reply
        // still proves revocation, but must not be used to recover the expired binding.
        if (repair != null) require(repair.life == life && repair.socket === socket && sameBinding)
        // A phone can sleep through a lease even with its socket intact.
        // Re-enter through the same handshake as an ordinary network loss.
        if (sameBinding && repair == null && isOwner() && nextOwner.deviceId == null &&
            nextOwner.generation > owner.generation && confirmed.cursor.desiredPlaying &&
            (engine.state.value.desiredPlaying || engine.state.value.error == "connection") && !stopOrHandoffPending()) {
            socket?.close()
            return
        }
        // A changed or superseded first reply still consumes only one ordered sync echo.
        val echo = sameBinding && syncEchoes > 0
        syncEchoes = if (echo) syncEchoes - 1 else 0
        personalSync = false
        if (sameBinding) witnessGeneration(nextOwner.generation)
        if (repair != null && clock.monotonicMs() >= repair.deadline) { repair.socket.close(); return }
        if (online && nextSession == sessionId && (nextOwner.generation < witnessedGeneration ||
            nextRevision < (repair?.revision ?: revision))) {
            if (sameBinding && witnessedGeneration > owner.generation) requestSync(witnessedGeneration)
            return
        }
        val previouslyOnline = online
        val previouslyOwner = isOwner()
        val old = confirmed
        val generationChanged = nextSession != sessionId || nextOwner.generation != owner.generation
        val routineSync = echo && !desynced && !generationChanged &&
            nextRevision == revision && next == old && nextOwner == owner &&
            (nextOwner.deviceId != deviceId || playable(deviceId) == playable(deviceId, roster))
        orderedTrackPlay = m["orderedTrackPlay"] == JsonPrimitive(true)
        if (initial) engine.cancelOrderedPlay()
        if (routineSync) {
            // A personal freshness check also echoes the canonical player. The unchanged echo
            // does not reject a local EOF or conditional action still waiting to be reflected.
            devices = roster
            acceptSnapshotSample(sample, sameCursor = true)
            sampleClock.seed(serverTime)
            publish()
            return
        }
        discardPlayStart(restore = false)
        val interruptedByStart = startInterruptedOutput
        startInterruptedOutput = false
        val local = localQueue()
        val localFailure = engine.state.value.error
        // A brief transport loss does not create a private visit. Rejoin only when the
        // room still recognizes this output and both traversals still describe the same work.
        val sameTraversal = local.sameTraversal(next)
        val continuing = local.cursor.desiredPlaying || localFailure == "connection"
        val sameOutput = initial && onReturn == ReturnMode.CONTINUE && localAuthority && !interruptedByStart && sameTraversal &&
            nextSession == sessionId && owner.deviceId == deviceId && nextOwner.deviceId == deviceId && playable(deviceId, roster)
        val sameVisit = local.cursor.sameVisit(next.cursor)
        val rebind = sameOutput && continuing && !generationChanged && next.cursor.desiredPlaying &&
            old.cursor.sameVisit(next.cursor) && sameVisit &&
            (old.cursor.positionMs == next.cursor.positionMs || local.cursor.positionMs == next.cursor.positionMs)
        // The server decides whether an idle output can yield. A different
        // winner is authoritative, even when both devices have the same song.
        val acceptedReturn = sameOutput && offer?.cursor == next.cursor
        // Expiry checkpoints once and a successful return replaces that paused cursor.
        val openingRevision = revision + when {
            generationChanged -> 2L
            old.cursor != next.cursor -> 1L
            else -> 0L
        }
        val acceptedCursor = acceptedReturn && sameVisit && continuing
        // The hello was measured before the handshake finished. Publish a newer visit or
        // stop once, never an elapsed-time tick, local error, or an offline queue edit.
        val reconcile = acceptedReturn && nextRevision == openingRevision && localFailure.isEmpty() && local.cursor.occurrence != null &&
            (!sameVisit || local.cursor.desiredPlaying != next.cursor.desiredPlaying)
        // No measured hello means no reconciliation permit. Keep the successor (even if
        // paused while preparing) over the exact unchanged rebind. Only real playback
        // can trigger another measured hello; the old visit must not start on Pause.
        val unmeasuredSuccessor = sameOutput && offer == null && !sameVisit && local.cursor.occurrence != null
        val waitForSample = (unmeasuredSuccessor || awaitingMeasurement && sameBinding) &&
            !generationChanged && nextRevision == revision && next == old && playable(deviceId, roster)
        // A buffering or interrupted shared run may lack a measured return cursor. That
        // doesn't make it private or let it ignore a committed handoff during the outage.
        val follow = initial && (onReturn == ReturnMode.FOLLOW || offer != null ||
            onReturn == ReturnMode.CONTINUE && local.sameTraversal(old))
        val reattached = rebind || acceptedCursor
        retainedLocal = when {
            waitForSample -> true
            reattached || awaitingMeasurement -> false
            follow -> false
            !previouslyOnline -> localAuthority && continuing
            // A new grant on this socket, not the preceding offer, takes over the decoder.
            generationChanged && nextOwner.deviceId == deviceId && playable(deviceId, roster) -> false
            else -> retainedLocal
        }
        if (!waitForSample) onReturn = ReturnMode.PRIVATE
        val pausedAfterLoss = !reattached && !previouslyOnline && nextOwner.deviceId == deviceId &&
            local.cursor.occurrence != null && sameVisit && !continuing
        if (generationChanged) {
            pauseOnEcho = null
            if (!previouslyOnline || nextSession != sessionId) clearPending()
            else {
                // An accepted catalog choice stays live through handoff. Keep its projection,
                // not a replay of its old command or old owner's execution settlement.
                val unaccepted = pending.values.filterNot { it.accepted }.map { it.command.id }
                unaccepted.forEach { pending.remove(it); timeouts.remove(it) }
            }
            clearExecution()
            handledExecutions.clear()
            exhaustedVisit = null
            if (nextSession != sessionId) projection.resetCollections()
        }
        // A repair may have sought to the exact same cursor while this binding missed a delta.
        if (!sameBinding || generationChanged || nextRevision != revision || old.cursor != next.cursor || desynced) measured = null
        devices = roster
        confirmed = next
        sessionId = nextSession
        owner = nextOwner
        witnessedGeneration = nextOwner.generation
        revision = nextRevision
        connectionId = bindingId
        connection = PlaybackConnectionState.READY
        connectionFailed = false
        if (initial) ++established
        online = true
        acceptSnapshotSample(sample, sameCursor = !generationChanged && old.cursor == next.cursor)
        sampleClock.seed(serverTime)
        syncRepair = null
        projection.rememberCollection(confirmed.queue, confirmed.collectionFirst)
        retireSettled()
        val existingVisit = nativeCursor
        val awaitingTransport = transportCommit
        val committedTransport = awaitingTransport?.cursor == next.cursor
        transportCommit = null
        // The claim snapshot commits the source of the buffered EOF, not the current
        // decoder. Release that advance on the new revision without replaying its source.
        val head = advancing
        if (sameBinding && previouslyOwner && isOwner() && !generationChanged && committedTransport &&
            awaitingTransport?.claimDeadline != null && head != null && head.fromKey == next.cursor.key &&
            head.fromOccurrence == next.cursor.occurrence && old.sameTraversal(next)) {
            nativeRevision = revision
            sendAdvance()
            publish()
            return
        }
        advances.clear()
        if (retainedLocal) {
            // The socket is recovered (including personal updates) but this local visit
            // remains private. Do not replace its queue or report progress to the room.
            publish()
            if (awaitingMeasurement && engine.sampleCurrent()?.isPlaying == true) socket?.close()
            return
        }
        val own = isOwner()
        if (own && reconcile) {
            reconcileOpeningCursor(local.cursor.copy(positionMs = sharedPosition(local.cursor.positionMs)))
            return
        }
        if (own && generationChanged && next.cursor.desiredPlaying) {
            // Unlike Play/Jump, recovered Resume has no old-generation command echo.
            // Don't mask this grant's native reports until the terminal receipt arrives.
            pending.values.filter { it.accepted && it.command.action.kind == "resume" &&
                it.command.basis.occurrence == next.cursor.occurrence && it.command.basis.key == next.cursor.key
            }.forEach { it.reflected = true }
        }
        if (!own) {
            localAuthority = false
            // Revoke and pause isolated sound before projecting the remote snapshot.
            engine.resetOutput()
            nativeFact = null
            nativeCursor = AccountCursor.Empty
        } else {
            localAuthority = true
            val keep = reattached && localFailure.isEmpty() || !interruptedByStart && previouslyOwner && !generationChanged &&
                (if (awaitingTransport != null) committedTransport else old.cursor == next.cursor) &&
                existingVisit.sameVisit(next.cursor) && existingVisit.desiredPlaying == next.cursor.desiredPlaying
            if (!keep) {
                carriedAudioBinding = null
                nativeFact = null
                clearExecution()
            } else if (reattached) carriedAudioBinding = engine.sampleCurrent()?.binding
            nativeRevision = revision
            nativeCursor = next.cursor
            val operation = ++execution
            publish() // FGS admission must see this device as current before the native start.
            if (execution != operation || !isOwner()) return
            val display = next.presentation().let { if (pausedAfterLoss) it.copy(desiredPlaying = false,
                elapsed = local.cursor.positionMs.seconds(), error = localFailure) else if (reattached && localFailure == "connection") it.copy(elapsed = local.cursor.positionMs.seconds())
                else if (keep) it.copy(elapsed = local.cursor.positionMs.seconds(),
                isPlaying = engine.state.value.isPlaying, error = localFailure,
                desiredPlaying = it.desiredPlaying && localFailure.isEmpty()) else it }
            // A rejected/interrupted claim with a paused canonical cursor is not a request
            // to prepare audio. Stop the old visit without opening a different source.
            if ((follow || pausedAfterLoss) && !display.desiredPlaying) {
                engine.pauseAt(display)
                val stopped = AudioFacts(elapsed = display.elapsed)
                if (pausedAfterLoss && localFailure.isNotEmpty() && next.cursor.desiredPlaying) failed(localFailure, stopped)
                else observed(stopped)
            } else {
                engine.adopt(display, !keep)
                if (keep) syncLocalMeasurements()
            }
        }
        publish()
    }

    /** This transition already ran locally. Fence its observations like a conditional
     * Next until the owner's canonical snapshot commits it or repairs a rejected claim. */
    private fun reconcileOpeningCursor(cursor: AccountCursor) {
        val id = requireNotNull(newCommandId())
        val basis = AccountBasis(sessionId, owner.generation, revision, confirmed.cursor.occurrence)
        transportCommit = ConditionalExecution(id, cursor, clock.monotonicMs() + ADVANCE_CONFIRM_MS)
        nativeRevision = revision
        nativeCursor = cursor
        nativeFact = null
        carriedAudioBinding = engine.sampleCurrent()?.binding
        if (!send(fields("type" to "reconcileClaim", "id" to id, "basis" to playbackJson.encodeToJsonElement(basis),
                "cursor" to playbackJson.encodeToJsonElement(cursor)))) return
        syncLocalMeasurements()
        publish()
    }

    private fun stopOrHandoffPending() = pending.values.any {
        it.command.action.kind in setOf("pause", "close", "select")
    }

    private fun AccountState.sameTraversal(other: AccountState) =
        queue == other.queue && repeat == other.repeat && shuffle == other.shuffle

    private fun syncLocalMeasurements() {
        val q = engine.state.value
        val sample = engine.sampleCurrent()
        if (sample != null) observed(sample)
        else if (q.error.isNotEmpty()) failed(q.error, AudioFacts(elapsed = q.elapsed))
        else if (!q.desiredPlaying) observed(AudioFacts(elapsed = q.elapsed))
    }

    private fun acceptMeasurement(sample: AccountObservation?) {
        // A routine sync echo must not replace a newer native report with its server-normalized timestamp.
        val prior = measured
        if (sample != null && sample.measuresPosition &&
            (prior == null || !isOwner() && sample.sampledAtMs >= prior.sampledAtMs)) measured = sample
    }

    private fun acceptSnapshotSample(sample: AccountObservation?, sameCursor: Boolean) {
        acceptMeasurement(sample)
        val reachable = boundOwner() != null
        detachedPosition = if (reachable || owner.deviceId == null) null else sample?.positionMs ?:
            (actual?.positionMs ?: detachedPosition).takeIf { sameCursor }
        actual = sample.takeIf { reachable }
    }

    private fun ownership(m: JsonObject) {
        val received = m.decode<AccountOwner>("owner").also {
            require(it.generation in 0..MAX_SAFE_INTEGER && it.deviceId?.isEmpty() != true)
        }
        val roster = m.decode<List<AccountDevice>>("devices")
        if (received != owner) { requestSync(minGeneration = received.generation); return }
        val wasOwner = isOwner()
        devices = roster
        if (awaitingMeasurement && boundOwner() != deviceId) revokeSharedOutput()
        if (boundOwner() == null) {
            actual?.let { detachedPosition = it.positionMs }
            actual = null
        }
        if (wasOwner && !isOwner()) revokeSharedOutput()
        // A roster update can withdraw authority, never grant it to a new local run.
        if (!wasOwner && isOwner()) requestSync() else publish()
    }

    private fun stateUpdate(m: JsonObject) {
        val g = m.long("generation").also { require(it in 0..MAX_SAFE_INTEGER) }
        val r = m.long("revision").also { require(it in 0..MAX_SAFE_INTEGER) }
        if (g < owner.generation || g == owner.generation && r <= revision) return
        // A newer generation can revoke output even when its delta cannot be applied.
        if (g > owner.generation) {
            m.decode<AccountDelta>("delta") // Require a decodable state frame before using its authority fence.
            requestSync(g, r)
            return
        }
        if (r != revision + 1 || desynced) { requestSync(g, r); return }
        val delta = m.decode<AccountDelta>("delta")
        val routed = m.optional<AccountCommand>("command")
        val old = confirmed
        val next = confirmed.changed(delta).valid()
        val start = playStart
        val pauseBeforePlay = isOwner() && pauseOnEcho?.let { pause ->
            pause.generation == g && routed?.id == pause.id && routed.action.kind == "play" &&
                delta.queue?.kind == "replace" && delta.cursor?.desiredPlaying == true && clock.monotonicMs() < pause.deadline
        } == true
        val adoptStart = !pauseBeforePlay && start != null && validStart(start) && start.fallback != null && routed?.id == start.id &&
            delta.queue?.kind == "replace" && delta.cursor != null && next.cursor.desiredPlaying && next.cursor.positionMs == 0L &&
            !next.shuffle && routed.playStartSelection()?.let { selection ->
                selection.track.id == start.trackId && start.selection?.sameSelection(selection) != false &&
                    next.queue.firstOrNull { it.key == next.cursor.key }?.let(selection::matches) == true
            } == true
        if (!adoptStart) discardPlayStart(restore = delta.cursor == null)
        confirmed = next
        revision = r
        delta.queue?.let { projection.rememberCollection(it.rows, it.collectionFirst) }
        if (delta.cursor != null) {
            actual = null
            measured = null
            detachedPosition = null
            // Another device can seek back to the exact old command position
            // (often zero). Only pause/resume leave the displayed time alone.
            when (routed?.action?.kind) {
                "pause", "resume" -> Unit
                else -> displayedCursor = null
            }
        }
        routed?.let { pending[it.id]?.reflected = true }
        retireSettled()
        // An implicit rebind may have preserved a private download. It never inherits
        // shared playback, but a newly committed explicit start must be executable here.
        if (retainedLocal && boundOwner() == deviceId && delta.cursor != null &&
            (awaitingMeasurement || delta.cursor.desiredPlaying && routed?.action?.kind in setOf("play", "resume", "jump"))) {
            onReturn = ReturnMode.PRIVATE
            retainedLocal = false
            engine.resetOutput()
            nativeCursor = old.cursor
            nativeFact = null
        }
        if (isOwner()) {
            if (pauseBeforePlay) pauseCommittedPlay(requireNotNull(routed))
            else if (!adoptStart || !commitPlayStart(requireNotNull(start), requireNotNull(routed))) execute(old.cursor, delta, routed)
        }
        publish()
    }

    private fun startOwner() = current() && isOwner() && localAuthority && !desynced && !manual && !superseded &&
        connection == PlaybackConnectionState.READY && socket?.let { it.isOpen && !it.superseded } == true &&
        isStartGrantCurrent(socketGrant)

    private fun conflictingStart(id: String) = nativeAhead() || executing != null || pending.values.any {
        !it.reflected && it.command.id != id && it.command.action.kind in START_CONFLICTS
    }

    private fun validStart(start: PlayStart) = playStart === start && startOwner() && !conflictingStart(start.id) &&
        owner.generation == start.generation && revision == start.revision && socketGrant === start.grant &&
        clock.monotonicMs() < start.deadline && (!start.localOnly || start.selection?.context == null ||
            canPlaySharedPlaylist(start.selection.context.id) &&
            library.resolveStart(start.selection.track, start.selection.context)?.let {
                start.selection.matches(it) && it.playbackContext?.revision == start.playlistRevision
            } == true)

    private fun beginStart(id: String, trackId: String, selection: PlayStartSelection?, localOnly: Boolean,
        playlistRevision: Long? = null) = PlayStart(id, trackId, selection, owner.generation, revision,
        clock.monotonicMs() + PLAY_START_MS, socketGrant, localOnly, playlistRevision).also { playStart = it }

    private fun localPlayStart(id: String, selected: PlayStartSelection) {
        if (!startOwner() || selected.context?.let { !canPlaySharedPlaylist(it.id) } == true) return
        val row = library.resolveStart(selected.track, selected.context)?.takeIf(selected::matches) ?: return
        val start = beginStart(id, row.id, selected, localOnly = true, playlistRevision = row.playbackContext?.revision)
        val verify = scope.launch(start = CoroutineStart.LAZY) {
            val authorized = { current() && isStartGrantCurrent(start.grant) }
            val available = try {
                library.hasStartAudio(row, authorized)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (playStart !== start) return@launch
            start.verification = null
            if (available && validStart(start)) {
                executePlayStart(start, row)
            } else playStart = null // A subsequent server-verified hint can still start it normally.
        }
        start.verification = verify
        verify.start()
    }

    private fun playStartHint(frame: JsonObject) {
        if (!startOwner() || frame.long("generation") != owner.generation) return
        if (frame.long("revision") != revision) return
        val id = frame.string("commandId")
        val trackId = frame.string("trackId")
        if (id.isEmpty() || trackId.isEmpty() || id in retiredStarts || conflictingStart(id)) return
        val known = pending[id]
        if (known?.let { it.reflected || it.terminalAt != null } == true) return
        val selected = known?.command?.playStartSelection()
        if (known != null && selected?.track?.id != trackId) return
        val existing = playStart
        if (existing?.id == id) {
            if (existing.trackId != trackId || !validStart(existing)) { discardPlayStart(); return }
            if (existing.fallback != null) return // Neither a duplicate hint nor the local/hint race restarts audio.
            existing.verification?.cancel() // Go already verified selection, no need to wait for the local probe.
        } else discardPlayStart()
        if (engine.hasPendingStart) return
        val start = beginStart(id, trackId, selected, localOnly = false)
        // Metadata is optional for opening the verified selected audio. No provisional queue is published.
        val row = selected?.let { library.resolveStart(it.track, it.context)?.takeIf(it::matches) }
            ?: library.resolveStart(PlaybackTrackReference(trackId), null)?.takeIf { it.id == trackId }
            ?: PlaybackTrack(trackId, "", emptyList(), "", "", 0.0, 0, 0, "")
        executePlayStart(start, row)
    }

    private fun executePlayStart(start: PlayStart, row: PlaybackTrack) {
        // The native EOF latch can precede its observation. Never erase an outgoing visit's advance.
        engine.consumeNativeEnd(readyOnly = true)
        if (!validStart(start)) { if (playStart === start) discardPlayStart(); return }
        val live = socket ?: return
        val previous = engine.state.value
        start.fallback = previous.copy(elapsed = engine.sampleCurrent()?.elapsed ?: previous.elapsed)
        nativeFact = null
        history.discontinuity()
        engine.startTrial(row, start.localOnly) { live.isOpen && isStartGrantCurrent(start.grant) }
        publish()
    }

    private fun cancelPlayStartHint(frame: JsonObject) {
        if (!startOwner() || frame.long("generation") != owner.generation) return
        val id = frame.string("commandId")
        // Ordinary withdrawal preserves the confirmed visit. A handoff is
        // published as a new-generation snapshot, never this frame.
        if (playStart?.id == id) discardPlayStart() else retireStart(id)
    }

    private fun retireStart(id: String) {
        retiredStarts += id
        if (retiredStarts.size > MAX_PENDING) retiredStarts.remove(retiredStarts.first())
    }

    private fun discardPlayStart(restore: Boolean = true) {
        val start = playStart ?: return
        playStart = null
        retireStart(start.id)
        start.verification?.cancel()
        val fallback = start.fallback ?: return
        val resume = restore && startOwner()
        startInterruptedOutput = !resume
        engine.resetOutput()
        engine.adopt(if (resume) fallback else fallback.copy(desiredPlaying = false, isPlaying = false), execute = resume)
    }

    private fun commitPlayStart(start: PlayStart, command: AccountCommand): Boolean {
        playStart = null
        retireStart(start.id)
        if (!engine.adoptTrial(confirmed.presentation())) return false
        nativeRevision = revision
        nativeCursor = confirmed.cursor
        executing = command.id
        startInterruptedOutput = false
        publish()
        engine.publishAdoptedMetadata()
        syncLocalMeasurements()
        engine.consumeNativeEnd(readyOnly = true)
        return true
    }

    private fun pauseCommittedPlay(command: AccountCommand) {
        pauseOnEcho = null
        advances.clear()
        transportCommit = null
        nativeCursor = confirmed.cursor
        nativeRevision = revision
        startInterruptedOutput = false
        executing = command.id
        engine.adopt(confirmed.presentation().copy(desiredPlaying = false), execute = false)
        observed(AudioFacts(elapsed = nativeCursor.positionMs.seconds()))
        // This is now an addressable occurrence. Never start the just-committed decoder before its Pause.
        issue(fields("type" to "pause"))
    }

    private fun conditionalTransport(m: JsonObject) {
        if (!isOwner() || desynced || m.long("generation") != owner.generation) return
        val orderedAt = m.long("revision")
        if (orderedAt > revision) { requestSync(minRevision = orderedAt); return }
        val c = m.decode<AccountCommand>("command")
        val action = c.action.kind
        if (action !in CONDITIONAL_ACTIONS || c.id in handledExecutions) return
        handledExecutions += c.id
        if (handledExecutions.size > MAX_PENDING) handledExecutions.remove(handledExecutions.first())
        discardPlayStart()
        // Native facts can indicate EOF before the observation collector has resumed.
        engine.consumeNativeEnd()
        if (!isOwner() || desynced) return
        val old = nativeCursor
        val q = engine.state.value
        val row = if (action == "next") LocalPlaybackQueue.successor(q, naturalEnd = false)?.let(q.queue::get) else null
        if (old.key == 0L || c.basis.occurrence != old.occurrence || c.basis.key?.let { it != old.key } == true || nativeAhead() ||
            exhaustedVisit?.let { (visit, at) -> visit == old.occurrence && orderedAt < at } == true ||
            action == "next" && c.basis.successorKey != (row?.key ?: 0L)) {
            queueSettlement(c.id, "stale")
            report(nativeFact ?: newObservation(old, AudioFacts(elapsed = q.elapsed, isLoading = old.desiredPlaying)),
                reflectedRevision = revision, settlementOnly = true)
            return
        }
        val elapsed = engine.sampleCurrent()?.elapsed ?: q.elapsed
        val to = when {
            action == "seek" -> {
                val duration = q.current?.duration?.takeIf { it > 0 }?.let(::secondsMs)
                val requested = c.action.long("positionMs")
                old.copy(positionMs = duration?.let { minOf(requested, it) } ?: requested)
            }
            row == null -> old.copy(positionMs = secondsMs(elapsed), desiredPlaying = false)
            else -> AccountCursor(row.key, UUID.randomUUID().toString(), 0, true)
        }
        transportCommit = ConditionalExecution(c.id, to)
        nativeCursor = to
        nativeRevision = revision
        nativeFact = null
        executing?.let { queueSettlement(it, "stale") }
        executing = null
        queueSettlement(c.id, "applied", to)
        if (action == "next" && row == null) {
            engine.pauseAt(q.copy(desiredPlaying = false, elapsed = elapsed))
            nativeFact = newObservation(to, AudioFacts(elapsed = elapsed))
        } else {
            val next = confirmed.copy(cursor = to).presentation()
            engine.adopt(next, execute = true)
        }
        val sample = nativeFact ?: newObservation(to, AudioFacts(elapsed = to.positionMs.seconds(), isLoading = true))
        report(sample, settlementOnly = true)
        publish()
    }

    private fun adoptNativeState() {
        val p = confirmed.presentation(nativeFact)
        // An echo confirms the visit, not a successful start. Keep its local refusal
        // reason through publication and the subsequent lifecycle policy check.
        engine.adopt(if (nativeFact.isFailure()) p.copy(desiredPlaying = false, error = engine.state.value.error) else p,
            execute = false)
    }

    private fun execute(old: AccountCursor, delta: AccountDelta, command: AccountCommand?) {
        val next = confirmed.cursor
        val action = command?.action?.kind
        val source = command?.basis?.occurrence
        if (action in CONDITIONAL_ACTIONS && command != null) {
            // Only execute frames can move the owner for Next or Seek. Their state echo
            // publishes the committed transition without re-entering the native executor.
            if (transportCommit?.let { it.id == command.id && it.cursor == next } == true) {
                transportCommit = null
                nativeRevision = revision
                if (advances.isNotEmpty()) sendAdvance()
                else {
                    adoptNativeState()
                    nativeFact?.let { report(it) }
                }
            }
            return
        }
        val predicted = advancing
        val matchingAdvance = predicted != null && (next.key == predicted.toKey && next.occurrence == predicted.toOccurrence ||
            predicted.toKey == 0L && next.sameVisit(nativeCursor) && !next.desiredPlaying && next.positionMs == 0L)
        val stale = command != null && action in setOf("previous", "pause", "resume") && source != nativeCursor.occurrence
        if (matchingAdvance) {
            advances.removeFirst()
            if (predicted?.toKey == 0L) exhaustedVisit = predicted.fromOccurrence to revision
            nativeRevision = revision
            if (command != null && stale) queueSettlement(command.id, "stale")
            if (advances.isEmpty()) {
                nativeCursor = next
                adoptNativeState()
                nativeFact?.let { report(it) }
            } else sendAdvance()
            return
        }
        if (command != null && stale) {
            queueSettlement(command.id, "stale")
            // The owner assessed this revision but did not apply its transport change. The
            // matching old occurrence cannot be asserted here, so send the actual native visit;
            // Go fences that sample separately and can still accept this settlement.
            val fact = nativeFact ?: newObservation(nativeCursor, AudioFacts(elapsed = engine.state.value.elapsed,
                isLoading = nativeCursor.desiredPlaying))
            report(fact, reflectedRevision = revision, settlementOnly = true)
            return
        }
        if (delta.cursor == null || old == next && action !in setOf("play", "seek", "resume", "pause", "next", "previous", "jump", "close")) {
            nativeRevision = revision
            if (!nativeAhead()) adoptNativeState()
            return
        }
        // A new transport run supersedes suspended execution of an earlier command.
        executing?.let { queueSettlement(it, "stale") }
        executing = command?.id
        advances.clear()
        transportCommit = null
        nativeFact = null
        nativeRevision = revision
        nativeCursor = next
        startInterruptedOutput = false
        val operation = ++execution
        publish()
        if (operation != execution || !isOwner()) return
        val q = confirmed.presentation()
        if (next.key == 0L) {
            engine.adopt(q, execute = true)
            observedEmpty()
        } else if (!next.desiredPlaying && next.sameVisit(old) && action != "seek") {
            val tail = engine.sampleBeforePause()
            val elapsed = tail?.elapsed ?: q.elapsed
            engine.pauseAt(q.copy(elapsed = elapsed))
            observed(AudioFacts(elapsed = elapsed))
        } else engine.adopt(q, execute = true)
    }

    private fun observation(m: JsonObject) {
        if (m.long("generation") != owner.generation || m.long("revision") != revision || isOwner() || boundOwner() == null || desynced) return
        val next = m.decode<AccountObservation>("observation")
        if (!next.matches(confirmed.cursor) || !next.valid()) return
        if (actual?.let { it.sampledAtMs > next.sampledAtMs && it.matches(confirmed.cursor) } == true) return
        actual = next
        acceptMeasurement(next)
        detachedPosition = null
        publish()
    }

    private fun result(m: JsonObject) {
        val id = m.string("id")
        val status = m.string("status")
        if (status in setOf("applied", "satisfied", "stale", "failed", "unavailable")) {
            if (pauseOnEcho?.id == id) pauseOnEcho = null
            if (playStart?.id == id) discardPlayStart()
            else if (pending[id]?.command?.action?.kind == "play") retireStart(id)
        } else if (status != "accepted") return
        val p = pending[id] ?: return
        if (status == "accepted") { p.accepted = true; return }
        p.terminalAt = m.long("revision")
        if (status == "unavailable" || status == "failed") error = status
        retireSettled()
        publish()
    }

    private fun retireSettled() {
        val done = pending.values.filter { (it.terminalAt ?: Long.MAX_VALUE) <= revision }.map { it.command.id }
        done.forEach { pending.remove(it); timeouts.remove(it) }
    }
    private fun clearPending() { pending.clear(); timeouts.clear() }
    private fun clearExecution() {
        executing = null
        transportCommit = null
        settlements.clear()
        ++execution
    }
    private fun witnessGeneration(generation: Long) {
        if (generation <= witnessedGeneration) return
        val wasOwner = isOwner()
        witnessedGeneration = generation
        if (wasOwner && !isOwner() || awaitingMeasurement) revokeSharedOutput()
    }

    private fun revokeSharedOutput() {
        if (awaitingMeasurement) {
            retainedLocal = false
            onReturn = ReturnMode.PRIVATE
        }
        // Losing authority revokes the old shared run, not an already-private visit.
        // Keep the confirmed basis until a usable snapshot, but do not retain this audio on loss.
        localAuthority = false
        discardPlayStart(restore = false)
        pauseOnEcho = null
        advances.clear()
        clearExecution()
        nativeCursor = AccountCursor.Empty
        nativeFact = null
        engine.resetOutput()
    }

    private fun requestSync(minGeneration: Long = owner.generation, minRevision: Long = revision) {
        val live = socket ?: return
        val repair = syncRepair
        if (repair != null) {
            // Further state may establish a newer watermark, but cannot extend the deadline.
            repair.revision = maxOf(repair.revision, minRevision)
        } else {
            syncRepair = SyncRepair(life, live, clock.monotonicMs() + SYNC_REPAIR_MS, maxOf(revision, minRevision))
            actual = null
        }
        witnessGeneration(minGeneration)
        discardPlayStart(restore = false)
        if (repair == null && live === socket && sendCombinedSync()) {
            socketGrant?.let { grant -> listeners.toList().forEach { it.playbackSync(grant) } }
        }
        publish()
    }

    private fun newObservation(c: AccountCursor, f: AudioFacts, failed: Boolean = false) = AccountObservation(c.key,
        c.occurrence, secondsMs(f.elapsed), clock.wallTimeMs().coerceAtLeast(0), when {
            c.key == 0L -> "stopped"
            failed -> "failed"
            f.isPlaying -> "playing"
            f.isBuffering -> "buffering"
            f.isLoading -> "loading"
            c.desiredPlaying -> "stopped"
            else -> "paused"
        })

    private fun observed(f: AudioFacts) {
        if (localAuthority && !f.ended) sampleHistory(f)
        if (awaitingMeasurement && f.isPlaying && !f.ended) socket?.close()
        // A paused offline seek can finish without a queue or clock change.
        // Publish the new decoder even if StateFlow coalesces that equal queue.
        if ((!online || retainedLocal) && localAuthority && !f.ended &&
            (!view.value.localContentReady || view.value.localRecording != f.localRecording)) publish()
        if (!isOwner() || !localAuthority || f.ended || !safeSeconds(f.elapsed)) return
        val fact = newObservation(nativeCursor, f)
        nativeFact = fact
        if (!nativeAhead()) {
            executing?.let { queueSettlement(it, "applied") }
            executing = null
            report(fact)
        }
        publish()
    }

    private fun observedEmpty() = observed(AudioFacts())
    private fun failed(error: String, f: AudioFacts?) {
        history.discontinuity()
        if (!isOwner() || !localAuthority) return
        val fact = newObservation(nativeCursor, AudioFacts(elapsed = f?.elapsed ?: nativeCursor.positionMs.seconds(), error = error), failed = true)
        nativeFact = fact
        executing?.let { queueSettlement(it, "failed") }
        executing = null
        if (!nativeAhead()) report(fact)
        publish()
    }

    private fun ended(q: PlaybackQueueState, f: AudioFacts) {
        if (!localAuthority) return
        sampleHistory(f)
        if (!online || retainedLocal) {
            engine.advanceAvailable(q)
            publish()
            return
        }
        val i = LocalPlaybackQueue.successor(q, naturalEnd = true)
        val old = if (online) nativeCursor else localQueue().cursor
        val row = i?.let(q.queue::get)
        val visit = row?.let { UUID.randomUUID().toString() }
        val next = if (row == null) old.copy(positionMs = 0, desiredPlaying = false) else AccountCursor(row.key, visit, 0, true)
        val advance = if (isOwner() && old.occurrence != null) {
            if (advances.size >= MAX_UNCONFIRMED_ADVANCES) {
                // A broken peer never accumulates an unbounded chain of unreconciled audio.
                socket?.close()
                null
            } else AdvanceReport(AccountAdvance(old.occurrence, old.key, row?.key ?: 0L, visit, secondsMs(f.elapsed))).also {
                executing?.let { id -> queueSettlement(id, "applied") }
                executing = null
                advances.addLast(it)
                nativeCursor = next
                nativeFact = null
            }
        } else null
        if (row == null) engine.finishNaturalEnd(q)
        else {
            val chosen = LocalPlaybackQueue.select(q, i)
            engine.adopt(chosen.copy(occurrence = PlaybackOccurrence(row.key, row.id, requireNotNull(visit), 0.0, false)),
                execute = true, natural = true)
        }
        if (advance != null) {
            // EOF itself proves a stopped tail. Otherwise native promotion can supply an
            // actual sample; never infer that the successor is already playing.
            advance.observation = nativeFact ?: AccountObservation(next.key, next.occurrence, 0,
                clock.wallTimeMs().coerceAtLeast(0), if (row == null) "stopped" else "loading")
            nativeFact = advance.observation
            if (advances.firstOrNull() === advance && transportCommit == null) sendAdvance()
        }
        publish()
    }

    private fun queueSettlement(id: String, status: String, cursor: AccountCursor? = null) {
        if (settlements.none { it.id == id }) settlements.add(AccountSettlement(id, status, cursor))
    }
    private fun sendAdvance() {
        val head = advances.firstOrNull() ?: return
        if (head.sentAt != null) return
        head.observation?.let {
            head.sentAt = clock.monotonicMs()
            report(it, head.advance)
        }
    }
    private fun report(fact: AccountObservation, advance: AccountAdvance? = null, reflectedRevision: Long = nativeRevision,
        settlementOnly: Boolean = false) {
        if (!isOwner() || desynced || nativeAhead() && advance == null && !settlementOnly) return
        val frame = buildJsonObject {
            put("type", "report"); put("generation", owner.generation); put("revision", reflectedRevision)
            put("sequence", ++sequence)
            sampleClock.offset()?.let { put("clockOffsetMs", it) }
            put("observation", playbackJson.encodeToJsonElement(fact))
            advance?.let { put("advance", playbackJson.encodeToJsonElement(it)) }
            if (settlements.isNotEmpty()) put("settlements", playbackJson.encodeToJsonElement(settlements.toList()))
        }
        if (send(frame)) {
            settlements.clear()
            if (!settlementOnly && !nativeAhead() && fact.measuresPosition && fact.matches(confirmed.cursor)) measured = fact
            if (!nativeAhead() && fact.isFailure()) reportedFailure = fact
        }
    }

    private fun pulse() {
        if (isOwner() && localAuthority) send(fields("type" to "refresh", "generation" to owner.generation))
        ping()
    }

    private fun ping() {
        val stamp = sampleClock.ping()
        send(fields("type" to "ping", "clientTimeMs" to stamp))
    }

    private fun send(frame: JsonObject): Boolean {
        val live = socket?.takeIf { current() && it.isOpen } ?: return false
        return try { live.send(frame.toString()).also { if (!it) live.close() } }
        catch (_: Exception) { live.close(); false }
    }

    private fun newCommandId(): String? = if (commandCounter < MAX_SAFE_INTEGER) "$connectionId:${++commandCounter}" else null

    private fun issue(action: JsonObject, context: PlaybackContext? = null, track: PlaybackTrackReference? = null,
        localStart: Boolean = false, preview: PlaybackTrack? = null, offline: () -> Boolean = { false }): Boolean {
        if (!current() || superseded || connection == PlaybackConnectionState.CLOSED || !addressableAccountChoice(action)) return false
        if (!online || retainedLocal && action.kind !in setOf("play", "select")) {
            return offline()
        }
        if (context != null && context.kind in setOf("playlist", "derived") && !canPlaySharedPlaylist(context.id)) {
            if (context.kind != "playlist" || track == null || !canRevalidateManualOccurrence(context.id, track.entryId, track.id)) return false
        }
        if (desynced || pending.size >= MAX_PENDING) return false
        val c = commandCursor()
        var previousPosition: Long? = null
        val successor = if (action.kind in OCCURRENCE_ACTIONS) {
            val display = projection.project(displayBasis(), pending.values)
            // The displayed speculative visit has no shared occurrence ID. Never seek or navigate
            // the outgoing visit on its behalf, even if the preceding choice eventually fails.
            if (!display.cursor.sameVisit(c)) return false
            if (action.kind == "previous") previousPosition = previousPositionMs(display.cursor)
            if (action.kind == "next") LocalPlaybackQueue.successor(display.presentation(), false)
                ?.let { display.queue[it].key } ?: 0L else null
        } else null
        val id = newCommandId() ?: return false
        val cmd = AccountCommand(id, clock.wallTimeMs().coerceAtLeast(0),
            AccountBasis(sessionId, owner.generation, revision, c.occurrence, c.key.takeIf { it != 0L }, successor), action)
        val frame = JsonObject(playbackJson.encodeToJsonElement(cmd).jsonObject + fields("type" to "command"))
        val allowStart = localStart && supportsLocalStart && startOwner() && playStart == null && !conflictingStart(id) && !engine.hasPendingStart
        if (!send(frame)) return false
        if (action.kind in START_CONFLICTS) {
            pauseOnEcho = null
            pending.values.filter { !it.reflected && it.command.action.kind == "play" }.forEach { retireStart(it.command.id) }
            discardPlayStart(restore = action.kind !in setOf("pause", "close", "select"))
        }
        if (retainedLocal) {
            retainedLocal = false
            onReturn = ReturnMode.PRIVATE
            engine.resetOutput()
            localAuthority = isOwner()
            nativeCursor = confirmed.cursor
            nativeRevision = revision
        }
        pending[cmd.id] = projection.prepare(cmd, preview, previousPosition) {
            projection.project(confirmed, pending.values).queue
        }
        timeouts[cmd.id] = clock.monotonicMs() + SETTLEMENT_MS
        error = null
        publish()
        if (allowStart) cmd.playStartSelection()?.takeIf { it.localEligible }?.let { localPlayStart(cmd.id, it) }
        return true
    }

    private fun action(type: String, local: () -> Unit) = issue(fields("type" to type)) { local(); true }
    fun pause(): Boolean {
        // A pending Play cannot be addressed by the outgoing occurrence. Keep Pause bound
        // to that command until its exact echo supplies a published occurrence and queue key.
        if (current()) playStart?.let { start ->
            pauseOnEcho = PauseOnEcho(start.id, start.generation, clock.monotonicMs() + SETTLEMENT_MS)
            discardPlayStart(restore = false)
            publish()
            return true
        }
        if (pauseOnEcho != null && current()) return true
        return action("pause", engine::pause)
    }
    fun resume() = action("resume", engine::resume)
    fun toggle() = if (state.value.wantsPause) pause() else resume()
    fun next() = action("next", engine::next)
    fun previous() = action("previous", engine::previous)
    fun previousIfPreviewed(key: Long) = state.value.previousTarget()?.key == key &&
        issue(fields("type" to "previous")) { engine.previousIfMatching(key) }
    fun stop() = action("close", engine::stop)
    fun seek(seconds: Double) = safeSeconds(seconds) && issue(fields("type" to "seek", "positionMs" to secondsMs(seconds))) { engine.seek(seconds); true }
    fun jump(key: Long) = issue(fields("type" to "jump", "key" to key)) { engine.jump(key); true }
    fun remove(key: Long) = issue(fields("type" to "remove", "key" to key)) { engine.remove(key); true }
    fun moveUpcoming(key: Long, after: Long?) = issue(fields("type" to "move", "key" to key, "after" to (after ?: 0))) { engine.moveUpcoming(key, after); true }
    fun clearUpcoming() = action("clear", engine::clearUpcoming)
    fun setShuffle(enabled: Boolean) = issue(buildJsonObject {
        put("type", "shuffle"); put("shuffle", enabled)
        if (enabled) put("seed", kotlin.random.Random.nextLong(1L shl 32))
    }) { engine.setShuffle(enabled); true }
    fun toggleShuffle() = setShuffle(state.value.snapshot?.state?.shuffle != true)
    fun setRepeat(mode: String) = mode in setOf("off", "all", "one") && issue(fields("type" to "repeat", "repeat" to mode)) { engine.setRepeat(mode); true }
    fun cycleRepeat() = setRepeat(LocalPlaybackQueue.nextRepeat(state.value.snapshot?.state?.repeat))
    fun selectDevice(deviceId: String) = online && playable(deviceId) && issue(fields("type" to "select", "deviceId" to deviceId))
    fun renameDevice(name: String, deviceId: String) = online && send(fields("type" to "rename", "name" to name, "deviceId" to deviceId))
    private fun selection(track: PlaybackTrackReference?, ctx: PlaybackContext?) = buildJsonObject {
        put("kind", if (track == null) "collection" else "track")
        track?.let { put("track", playbackJson.encodeToJsonElement(it)) }
        ctx?.let { put("context", playbackJson.encodeToJsonElement(it.copy(revision = null))) }
    }
    fun playTrack(track: PlaybackTrackReference, context: PlaybackContext? = null, preview: PlaybackTrack? = null) =
        issue(fields("type" to "play", "selection" to selection(track, context)), context, track, localStart = true, preview = preview) {
            engine.playTrack(track, context)
        }
    /** Play an exact catalog row from an ordered list, with no collection identity. */
    fun playOrderedTrack(trackId: String, orderedTrackIds: List<String>, preview: PlaybackTrack? = null): Boolean {
        val ids = orderedTrackIds.toList()
        if (ids.size !in 1..100 || ids.any(String::isEmpty) || trackId !in ids || ids.toSet().size != ids.size) return false
        val track = PlaybackTrackReference(trackId)
        // The usual single-track preview identifies the requested row. Only the server
        // hydrates the online queue, and its canonical echo need not repeat these IDs.
        val selected = selection(track, null)
        val wireSelection = if (online && orderedTrackPlay && socket?.let { it.isOpen && !it.superseded } == true)
            JsonObject(selected + ("orderedTrackIds" to JsonArray(ids.map(::JsonPrimitive)))) else selected
        return issue(fields("type" to "play", "selection" to wireSelection), preview = preview) { engine.playOrderedTrack(trackId, ids) }
    }

    fun playCollection(context: PlaybackContext, shuffle: Boolean = false) = issue(buildJsonObject {
        put("type", "play"); put("selection", selection(null, context)); put("shuffle", shuffle)
        if (shuffle) put("seed", kotlin.random.Random.nextLong(1L shl 32))
    }, context) { engine.playCollection(context, shuffle) }
    fun queueTrack(track: PlaybackTrackReference, context: PlaybackContext? = null, next: Boolean = false, preview: PlaybackTrack? = null) =
        issue(fields("type" to "add", "selection" to selection(track, context), "placement" to if (next) "next" else "low"),
            context, track, preview = preview) { engine.queueTrack(track, context, next) }
    fun queueCollection(context: PlaybackContext, next: Boolean = false) =
        issue(fields("type" to "add", "selection" to selection(null, context), "placement" to if (next) "next" else "low"), context) { engine.queueCollection(context, next) }

    override fun close() {
        if (connection == PlaybackConnectionState.CLOSED) return
        connection = PlaybackConnectionState.CLOSED
        ++life
        localAuthority = false
        online = false
        worker?.cancel()
        socket?.close()
        socket = null
        orderedTrackPlay = false
        playStart?.verification?.cancel()
        playStart = null
        pauseOnEcho = null
        retiredStarts.clear()
        engine.retire()
        nativeView.cancel()
        ticker.cancel()
        listeners.toList().forEach { it.update(null, null) }
        listeners.clear()
        syncRepair = null
        witnessedGeneration = 0L
        clearPending()
        publish()
    }

    private companion object {
        const val ATTEMPT_MS = 10_000L
        const val MAX_PENDING = 64
        const val MAX_UNCONFIRMED_ADVANCES = 8
        const val ADVANCE_CONFIRM_MS = 5_000L
        const val SYNC_REPAIR_MS = 5_000L
        const val SETTLEMENT_MS = 15_000L
        const val PLAY_START_MS = 3_000L
        val CONDITIONAL_ACTIONS = setOf("next", "seek")
        val OCCURRENCE_ACTIONS = setOf("pause", "resume", "seek", "next", "previous")
        val TRANSPORT_ACTIONS = OCCURRENCE_ACTIONS + setOf("play", "jump", "close")
        val START_CONFLICTS = TRANSPORT_ACTIONS + setOf("select", "shuffle")
    }
}

private val AccountObservation.measuresPosition get() = key != 0L && status != "loading" && status != "failed"
private fun AccountObservation?.isFailure() = this?.status == "failed"
private fun AccountObservation.valid() = positionMs in 0..MAX_SAFE_INTEGER && sampledAtMs in 0..MAX_SAFE_INTEGER &&
    status in setOf("loading", "buffering", "playing", "paused", "stopped", "failed") &&
    (key != 0L || positionMs == 0L && status == "stopped")
private inline fun <reified T> JsonObject.decode(name: String): T = playbackJson.decodeFromJsonElement(getValue(name))
private inline fun <reified T> JsonObject.optional(name: String): T? = get(name)?.let { playbackJson.decodeFromJsonElement(it) }
