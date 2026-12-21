package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.AuthFailure
import dev.spofify.mobile.core.cache.CacheNetwork
import dev.spofify.mobile.core.cache.InsufficientMusicSpace
import dev.spofify.mobile.core.offline.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistOfflinePreferenceTest {
    private class Disk {
        var wanted: Set<String>? = null
        val manifests = linkedMapOf<String, OfflineManifest>()
        var removals = 0
        fun save(id: String) {
            val ref = OfflineCollectionRef(OfflineCollectionKind.PLAYLIST, id)
            manifests[id] = OfflineManifest(OfflineCollection(ref, id), "fence", emptyList(), 0, 0)
        }
        var retries = emptyMap<String, PlaylistRetry?>()
        fun owner(scope: CoroutineScope, diagnostics: OfflineDiagnostics? = null) =
            PlaylistOfflinePreference(scope, { wanted.orEmpty().associateWith { retries[it] } }, { retries = it; wanted = it.keys },
                { manifests.values.toList() }, { id, current -> if (current()) { removals++; manifests.remove(id) } },
                diagnostics = diagnostics, now = { scope.coroutineContext[TestCoroutineScheduler]!!.currentTime })
    }

    @Test fun switchRemainsOnWhileAnInterruptedDownloadRetriesWithoutAnotherTap() = runTest {
        val disk = Disk()
        val lines = mutableListOf<String>()
        val worker = disk.owner(backgroundScope, OfflineDiagnostics(lines::add))
        val id = "private-playlist-id"
        var attempts = 0
        backgroundScope.launch {
            worker.download { playlist, current, trace ->
                assertTrue(current())
                trace?.step(OfflineDiagnosticStage.MEDIA_BODY)
                when (++attempts) {
                    1 -> throw IOException("private-cookie and https://private.example/private/path")
                    2 -> throw OfflineException(OfflineFailure.UNAVAILABLE, 503)
                    else -> disk.save(playlist)
                }
            }
        }
        runCurrent()
        worker.set(id, true); runCurrent()
        assertEquals(setOf(id), disk.wanted)
        assertEquals(setOf(id), worker.wanted.value)
        assertTrue(worker.complete().isEmpty())
        advanceTimeBy(2_000); runCurrent()
        assertEquals(2, attempts)
        assertTrue(worker.complete().isEmpty())
        advanceTimeBy(4_000); runCurrent()
        assertEquals(3, attempts)
        assertEquals(disk.manifests.values.toList(), worker.complete())

        val intent = lines.single { it.startsWith("event=WORKER_INTENT ") }.substringAfter(' ')
        val attemptsLog = lines.filter { " $intent " in it }
        assertEquals(listOf("ATTEMPT", "STEP", "FAILED", "BACKOFF", "ATTEMPT", "STEP", "FAILED", "BACKOFF",
            "ATTEMPT", "STEP", "FINISHED"), attemptsLog.map { it.substringBefore(' ').substringAfter('=') })
        assertTrue(attemptsLog.any { "attempt=1 stage=MEDIA_BODY" in it && "failure=IO" in it })
        assertTrue(attemptsLog.any { "attempt=2 stage=MEDIA_BODY" in it && "failure=UNAVAILABLE http=503" in it })
        assertEquals(listOf("2000", "4000"), attemptsLog.filter { "wait_ms=" in it }.map { it.substringAfter("wait_ms=") })
        assertFalse(lines.any { "private" in it })
    }

    @Test fun overnightOnTheSameNetworkRecoversOnlyTransientFailures() = runTest {
        val disk = Disk().apply { wanted = setOf("gone", "io") }
        val worker = disk.owner(backgroundScope)
        val attempts = mutableMapOf<String, Int>()
        fun startWorker() = backgroundScope.launch {
            worker.download { id, _, _ ->
                attempts[id] = attempts.getOrDefault(id, 0) + 1
                if (id == "gone") throw OfflineException(OfflineFailure.NOT_FOUND, 404)
                if (attempts.getValue(id) <= 3) throw IOException("network unavailable")
                disk.save(id)
            }
        }
        val first = startWorker()
        runCurrent()
        assertEquals(setOf("gone"), worker.failed.value)
        advanceTimeBy(35_999); runCurrent()
        assertEquals(mapOf("gone" to 1, "io" to 3), attempts)
        assertEquals(setOf("gone", "io"), worker.failed.value)
        assertEquals(setOf("gone", "io"), disk.wanted)
        advanceTimeBy(86_400_000); runCurrent()
        assertEquals(mapOf("gone" to 1, "io" to 4), attempts)
        assertEquals(setOf("gone"), worker.failed.value)
        first.cancelAndJoin()
        worker.networkPolicyChanged(); runCurrent()
        assertEquals(setOf("gone"), worker.failed.value)
        backgroundScope.launch {
            worker.download(flowOf(setOf("io")), metered = true) { _, _, _ -> fail("Permanent or already saved") }
        }
        advanceTimeBy(86_400_000); runCurrent()
        assertEquals(mapOf("gone" to 1, "io" to 4), attempts)
        assertEquals(setOf("gone"), worker.failed.value)
        assertEquals(listOf("io"), worker.complete().map { it.collection.reference.id })
        assertEquals(PlaylistOfflineStatus.Failed, playlistOfflineStatuses(disk.wanted, emptySet(), emptyMap(), worker.failed.value)["gone"])
    }

    @Test fun exhaustedReadBackpressureDoesNotRestartThePlaylist() = runTest {
        val disk = Disk().apply { wanted = setOf("busy") }
        val lines = mutableListOf<String>()
        val worker = disk.owner(backgroundScope, OfflineDiagnostics(lines::add))
        var attempts = 0
        backgroundScope.launch {
            worker.download { _, _, trace ->
                attempts++
                trace?.step(OfflineDiagnosticStage.MEDIA_OPEN)
                throw OfflineException(OfflineFailure.BUSY, 429, 7_000)
            }
        }
        runCurrent()
        advanceTimeBy(10_000); runCurrent()
        assertEquals(1, attempts)
        assertEquals(setOf("busy"), worker.wanted.value)
        assertEquals(setOf("busy"), disk.wanted)
        assertTrue(worker.complete().isEmpty())
        assertTrue(lines.any { "stage=MEDIA_OPEN" in it && "failure=BUSY http=429" in it })
        assertEquals(PlaylistOfflineStatus.Failed,
            playlistOfflineStatuses(worker.wanted.value, emptySet(), emptyMap(), worker.failed.value)["busy"])
    }

    @Test fun prolongedOutageUsesSingleProbesCappedAtFifteenMinutesAndEventuallyRecovers() = runTest {
        val disk = Disk().apply { wanted = setOf("io") }
        val worker = disk.owner(backgroundScope)
        val calls = mutableListOf<Long>()
        backgroundScope.launch {
            worker.download { id, _, _ ->
                calls += currentTime
                if (currentTime < 12 * 3_600_000) throw IOException("outage")
                disk.save(id)
            }
        }
        advanceTimeBy(86_400_000); runCurrent()
        assertEquals(listOf(0L, 2_000, 6_000, 36_000, 96_000, 216_000, 456_000, 936_000), calls.take(8))
        assertTrue(calls.drop(7).zipWithNext().all { (a, b) -> b - a == 900_000L })
        assertTrue(calls.last() in 43_200_000L..44_100_000L)
        assertTrue(worker.failed.value.isEmpty())
        assertNull(disk.retries["io"])
        assertEquals(listOf("io"), worker.complete().map { it.collection.reference.id })
    }

    private fun TestScope.lease(jobs: PlaylistJobs, job: PlaylistJob = PlaylistJob.Download): Deferred<Boolean> {
        assertTrue(jobs.start(job))
        return async { jobs.awaitEnd(job); jobs.release(job) }
    }

    @Test fun backgroundJobYieldsDuringBackoffAndNextAdmissionResumesWithoutAnotherBurst() = runTest {
        val disk = Disk().apply { wanted = setOf("io") }
        val saved = MutableStateFlow(emptySet<String>())
        val link = MutableStateFlow<CacheNetwork?>(CacheNetwork(1, metered = false))
        val worker = disk.owner(backgroundScope)
        val work = worker.work(saved, link).stateIn(backgroundScope, SharingStarted.Eagerly, null)
        val replacements = mutableListOf<Long?>()
        val jobs = PlaylistJobs({ currentTime }) { job, at, replace -> if (replace && job == PlaylistJob.Download) replacements += at }
        backgroundScope.launch { work.collect(jobs::update) }
        var calls = 0
        backgroundScope.launch {
            jobs.downloadAllowed.collectLatest { allowed ->
                if (allowed) worker.download(saved) { id, _, _ ->
                    if (++calls < 5) throw IOException("interrupted")
                    disk.save(id); saved.value = setOf(id)
                }
            }
        }
        val end = lease(jobs)
        runCurrent()
        assertEquals(PlaylistWork(0, null, link.value), work.value)
        assertTrue(end.isActive)
        advanceTimeBy(6_000); runCurrent()
        assertFalse(end.await())
        assertEquals(PlaylistWork(36_000, null, link.value), work.value)
        assertFalse(jobs.downloadAllowed.value)
        advanceTimeBy(30_000); runCurrent()
        assertEquals(3, calls)
        val next = lease(jobs); runCurrent()
        assertFalse(next.await())
        assertEquals(4, calls)
        assertEquals(PlaylistWork(96_000, null, link.value), work.value)
        assertEquals(listOf(36_000L, 96_000L), replacements)
        advanceTimeBy(60_000); runCurrent()
        val final = lease(jobs); runCurrent()
        assertFalse(final.await())
        assertEquals(5, calls)
        assertEquals(PlaylistWork.Idle, work.value)
        assertEquals(setOf("io"), saved.value)
    }

    @Test fun reconnectWakesAnOrdinaryFailureButCannotBypassCooldownEvenAfterProcessRecreation() = runTest {
        val disk = Disk().apply { wanted = setOf("io", "busy", "gone") }
        val firstScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val worker = disk.owner(firstScope)
        val calls = mutableListOf<String>()
        val saved = MutableStateFlow(emptySet<String>())
        firstScope.launch {
            worker.download(saved) { id, _, _ ->
                calls += id
                when (id) {
                    "io" -> throw IOException("interrupted")
                    "gone" -> throw OfflineException(OfflineFailure.FORBIDDEN, 403, 1_000)
                    else -> throw OfflineException(OfflineFailure.BUSY, 429, 1_800_000)
                }
            }
        }
        advanceTimeBy(7_000); runCurrent()
        assertEquals(5, calls.size)
        firstScope.cancel(); runCurrent()
        val restarted = disk.owner(backgroundScope)
        fun start() = backgroundScope.launch {
            restarted.download(saved, metered = true) { id, _, _ ->
                calls += id; disk.save(id); saved.value += id
            }
        }
        val resumed = start(); runCurrent()
        assertEquals(5, calls.size)
        resumed.cancelAndJoin()
        restarted.networkPolicyChanged(); runCurrent()
        start(); runCurrent()
        assertEquals(6, calls.size)
        assertEquals("io", calls.last())
        advanceTimeBy(1_792_999); runCurrent()
        assertEquals(6, calls.size)
        advanceTimeBy(1); runCurrent()
        assertEquals(7, calls.size)
        assertEquals("busy", calls.last())
        assertEquals(setOf("gone"), restarted.failed.value)
        assertEquals(setOf("io", "busy"), saved.value)
    }

    @Test fun linkOrLeaseRetirementDuringPersistenceCannotDiscardTheObservedServerFloor() = runTest {
        val writing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var disk = mapOf<String, PlaylistRetry?>("busy" to null)
        val worker = PlaylistOfflinePreference(backgroundScope, { disk }, { records ->
            writing.complete(Unit); release.await(); disk = records
        }, { emptyList() }, { _, _ -> }, now = { currentTime })
        var authorized = true
        var calls = 0
        val old = backgroundScope.launch {
            worker.download(authorized = { authorized }) { _, _, _ ->
                calls++; throw OfflineException(OfflineFailure.BUSY, 429, 120_000)
            }
        }
        runCurrent()
        assertTrue(writing.isCompleted)
        authorized = false
        old.cancelAndJoin()
        // A foreground takeover can start before the old preference write returns.
        backgroundScope.launch { worker.download { _, _, _ -> calls++ } }
        runCurrent()
        assertEquals(1, calls)
        release.complete(Unit); runCurrent()
        assertEquals(120_000L, disk.getValue("busy")?.notBefore)
        worker.networkPolicyChanged()
        advanceTimeBy(119_999); runCurrent()
        assertEquals(1, calls)
        advanceTimeBy(1); runCurrent()
        assertEquals(2, calls)
        assertNull(disk.getValue("busy"))
    }

    @Test fun accountRetirementCancelsQueuedCooldownPersistence() = runTest {
        val owner = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val release = CompletableDeferred<Unit>()
        val writing = CompletableDeferred<Unit>()
        var commits = 0
        val worker = PlaylistOfflinePreference(owner, { mapOf("p" to null) }, {
            writing.complete(Unit); release.await(); commits++
        }, { emptyList() }, { _, _ -> }, now = { currentTime })
        owner.launch { worker.download { _, _, _ -> throw OfflineException(OfflineFailure.BUSY, 429, 90_000) } }
        runCurrent()
        assertTrue(writing.isCompleted)
        owner.cancel(); release.complete(Unit); runCurrent()
        assertEquals(0, commits)
    }

    @Test fun unpinDuringDelayedReconciliationDropsDemandAndNeverRetries() = runTest {
        val disk = Disk().apply { wanted = setOf("busy") }
        val worker = disk.owner(backgroundScope)
        var calls = 0
        backgroundScope.launch {
            worker.download { _, _, _ -> calls++; throw OfflineException(OfflineFailure.BUSY, 429, 30_000) }
        }
        runCurrent()
        assertEquals(setOf("busy"), worker.failed.value)
        worker.set("busy", false); runCurrent()
        advanceTimeBy(86_400_000); runCurrent()
        assertEquals(1, calls)
        assertTrue(disk.retries.isEmpty())
        assertTrue(worker.failed.value.isEmpty())
        assertEquals(PlaylistWork.Idle, worker.work(flowOf(emptySet()), flowOf(null)).first())
    }

    @Test fun lateFailureCannotRetireAnUnpinnedAndReselectedPlaylist() = runTest {
        val disk = Disk().apply { wanted = setOf("p") }
        val worker = disk.owner(backgroundScope)
        val release = CompletableDeferred<Unit>()
        var calls = 0
        backgroundScope.launch {
            worker.download { id, current, _ ->
                if (++calls == 1) {
                    withContext(NonCancellable) {
                        release.await()
                        assertFalse(current())
                        throw OfflineException(OfflineFailure.NOT_FOUND, 404)
                    }
                }
                assertTrue(current()); disk.save(id)
            }
        }
        runCurrent()
        worker.set("p", false); runCurrent()
        worker.set("p", true); runCurrent()
        release.complete(Unit); runCurrent()
        assertEquals(2, calls)
        assertTrue(worker.failed.value.isEmpty())
        assertNull(disk.retries["p"])
        assertEquals(setOf("p"), disk.manifests.keys)
    }

    @Test fun leaseExpiryReschedulesBackgroundWorkWithoutTimingOutHealthyForegroundTransfers() = runTest {
        val disk = Disk().apply { wanted = setOf("p") }
        val worker = disk.owner(backgroundScope)
        val work = worker.work(flowOf(emptySet()), flowOf(CacheNetwork(1, false)))
            .stateIn(backgroundScope, SharingStarted.Eagerly, null)
        val jobs = PlaylistJobs({ currentTime }) { _, _, _ -> }
        backgroundScope.launch { work.collect(jobs::update) }
        val end = lease(jobs)
        var calls = 0
        backgroundScope.launch {
            jobs.downloadAllowed.collectLatest { allowed ->
                if (allowed) worker.download { id, current, _ ->
                    calls++
                    repeat(12) { delay(60_000); assertTrue(current()) }
                    disk.save(id)
                }
            }
        }
        advanceTimeBy(500_000); runCurrent()
        jobs.foreground = true
        advanceTimeBy(100_000); runCurrent()
        assertTrue(end.isCompleted && end.await())
        assertTrue(worker.failed.value.isEmpty())
        assertTrue(disk.manifests.isEmpty())
        advanceTimeBy(120_000); runCurrent()
        assertEquals(1, calls)
        assertEquals(setOf("p"), disk.manifests.keys)
    }

    @Test fun startupWithNoGrantIsBoundedAndPolicyWithdrawalReleasesTheLease() = runTest {
        val jobs = PlaylistJobs({ currentTime }) { _, _, _ -> }
        val startup = lease(jobs)
        advanceTimeBy(30_000); runCurrent()
        assertTrue(startup.isCompleted && startup.await())
        jobs.update(PlaylistWork(0, null, CacheNetwork(1, false)))
        val active = lease(jobs); runCurrent()
        jobs.update(PlaylistWork(0, null, null)); runCurrent()
        assertTrue(active.isCompleted && active.await())
        jobs.update(PlaylistWork.Idle)
        assertFalse(jobs.start(PlaylistJob.Download))
        assertFalse(jobs.downloadAllowed.value)
    }

    @Test fun meteredLinkOnlyRunsIncompletePinsAndFailedRefreshRetainsTheLastGoodCopy() = runTest {
        val disk = Disk().apply { wanted = setOf("saved"); save("saved") }
        val worker = disk.owner(backgroundScope)
        val saved = MutableStateFlow(setOf("saved"))
        val link = MutableStateFlow<CacheNetwork?>(CacheNetwork(1, metered = false))
        val work = worker.work(saved, link).stateIn(backgroundScope, SharingStarted.Eagerly, null)
        val refresh = backgroundScope.launch {
            worker.download(saved) { _, _, _ -> throw OfflineException(OfflineFailure.BUSY, 429, 60_000) }
        }
        runCurrent(); refresh.cancelAndJoin()
        link.value = CacheNetwork(2, metered = true)
        worker.networkPolicyChanged(); runCurrent()
        assertEquals(PlaylistWork(null, 60_000, link.value), work.value)
        assertFalse(work.value!!.eligible(PlaylistJob.Refresh))
        val calls = mutableListOf<String>()
        backgroundScope.launch { worker.download(saved, metered = true) { id, _, _ -> calls += id; awaitCancellation() } }
        worker.set("new", true); runCurrent()
        assertEquals(PlaylistWork(0, 60_000, link.value), work.value)
        assertTrue(work.value!!.eligible(PlaylistJob.Download))
        advanceTimeBy(86_400_000); runCurrent()
        assertEquals(listOf("new"), calls)
        assertEquals(listOf("saved"), worker.complete().map { it.collection.reference.id })
        assertEquals(PlaylistOfflineStatus.Saved,
            playlistOfflineStatuses(worker.wanted.value, saved.value, emptyMap(), worker.failed.value)["saved"])
    }

    @Test fun processReclamationLeavesIndependentWakeupsForAnEarlyRefreshAndLaterDownload() = runTest {
        val disk = Disk().apply {
            wanted = setOf("new", "saved"); save("saved")
            retries = mapOf("new" to PlaylistRetry(3_600_000, 3_600_000, 60_000), "saved" to PlaylistRetry(45_000, 45_000, 60_000))
        }
        val worker = disk.owner(backgroundScope)
        val scheduled = mutableMapOf<PlaylistJob, Long?>()
        val jobs = PlaylistJobs({ currentTime }) { job, at, _ -> scheduled[job] = at }
        for (link in listOf(null, CacheNetwork(1, true))) {
            jobs.update(worker.work(flowOf(setOf("saved")), flowOf(link)).first())
            assertEquals(mapOf(PlaylistJob.Download to 3_600_000L, PlaylistJob.Refresh to 45_000L), scheduled)
        }
        advanceTimeBy(45_000)
        val cold = PlaylistJobs({ currentTime }) { _, _, _ -> }
        val refresh = lease(cold, PlaylistJob.Refresh)
        cold.update(worker.work(flowOf(setOf("saved")), flowOf(CacheNetwork(2, false))).first())
        runCurrent()
        assertTrue(refresh.isActive)
        cold.update(PlaylistWork(3_600_000, null, CacheNetwork(2, false))); runCurrent()
        assertFalse(refresh.await())
        assertFalse(cold.downloadAllowed.value)
    }

    @Test fun explicitSaveIsScheduledDuringRefreshAndOverlappingLeasesDoNotCancelOneAnother() = runTest {
        val wifi = CacheNetwork(1, false)
        for (systemStop in listOf(true, false)) {
            val scheduled = mutableMapOf<PlaylistJob, Long?>()
            val jobs = PlaylistJobs({ currentTime }) { job, at, _ -> scheduled[job] = at }
            jobs.update(PlaylistWork(null, 0, wifi))
            jobs.foreground = true
            val refresh = lease(jobs, PlaylistJob.Refresh); runCurrent()
            jobs.foreground = false
            assertTrue(jobs.downloadAllowed.value)
            jobs.update(PlaylistWork(0, 0, wifi))
            assertEquals(0L, scheduled[PlaylistJob.Download])
            assertTrue(jobs.start(PlaylistJob.Download))
            if (systemStop) {
                refresh.cancelAndJoin()
                assertTrue(jobs.release(PlaylistJob.Refresh))
            } else {
                advanceTimeBy(600_000); runCurrent()
                assertTrue(refresh.isCompleted && refresh.await())
            }
            assertTrue(jobs.downloadAllowed.value)
            assertEquals(0L, scheduled[PlaylistJob.Download])
            jobs.update(PlaylistWork(0, 0, CacheNetwork(2, true)))
            assertTrue(jobs.release(PlaylistJob.Download))
            assertFalse(jobs.downloadAllowed.value)
        }
    }

    @Test fun permanentAndInvalidCooldownFailuresNeverEnterReconciliation() = runTest {
        val failures = listOf(OfflineException(OfflineFailure.INVALID_RESPONSE), OfflineException(OfflineFailure.NOT_FOUND, 404),
            OfflineException(OfflineFailure.FORBIDDEN, 403, 5_000), OfflineException(OfflineFailure.BUSY, 429, Long.MAX_VALUE),
            OfflineException(OfflineFailure.UNAVAILABLE, transientTransport = false),
            AuthFailure(AuthFailure.Kind.UNAUTHORIZED), AuthFailure(AuthFailure.Kind.UNAVAILABLE), InsufficientMusicSpace(), IllegalArgumentException())
        val disk = Disk().apply { wanted = failures.indices.map { it.toString() }.toSet() }
        val worker = disk.owner(backgroundScope)
        val calls = mutableSetOf<String>()
        backgroundScope.launch { worker.download { id, _, _ -> assertTrue(calls.add(id)); throw failures[id.toInt()] } }
        advanceTimeBy(86_400_000); runCurrent()
        assertEquals(disk.wanted, calls)
        assertEquals(disk.wanted, worker.failed.value)
        assertEquals(PlaylistWork.Idle, worker.work(flowOf(emptySet()), flowOf(null)).first())
    }

    @Test fun cancellingBackoffDoesNotRetryAndDiagnosticSinkCannotCancelWorker() = runTest {
        val disk = Disk()
        val lines = mutableListOf<String>()
        val worker = disk.owner(backgroundScope, OfflineDiagnostics {
            lines += it
            throw CancellationException("from diagnostic sink only")
        })
        var calls = 0
        backgroundScope.launch {
            worker.download { _, current, _ ->
                assertTrue(current())
                calls++
                throw IOException("synthetic")
            }
        }
        runCurrent()
        worker.set("wanted", true); runCurrent()
        assertEquals(1, calls)
        worker.set("wanted", false); runCurrent()
        advanceTimeBy(10_000); runCurrent()
        assertEquals(1, calls)
        assertTrue(lines.any { it.startsWith("event=CANCELLED ") && "stage=BACKOFF" in it })
        assertTrue(lines.none { "from diagnostic sink" in it })
        assertTrue(worker.wanted.value!!.isEmpty())
    }

    @Test fun intentPublicationIsDistinguishedFromBlockedPreferenceWrite() = runTest {
        val lines = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        val worker = PlaylistOfflinePreference(backgroundScope, { emptyMap() }, { release.await() },
            { emptyList() }, { _, _ -> }, diagnostics = OfflineDiagnostics(lines::add))
        var calls = 0
        backgroundScope.launch { worker.download { _, _, _ -> calls++ } }
        runCurrent()
        worker.set("synthetic-id", true); runCurrent()
        fun writeEvents() = lines.filter { it.startsWith("event=INTENT_WRITE") || it.startsWith("event=INTENT_PUBLISHED") }
            .map { it.substringBefore(' ') }
        assertEquals(listOf("event=INTENT_WRITE_WAIT", "event=INTENT_WRITE"), writeEvents())
        assertEquals(emptySet<String>(), worker.wanted.value)
        assertEquals(0, calls)
        release.complete(Unit); runCurrent()
        assertEquals(listOf("event=INTENT_WRITE_WAIT", "event=INTENT_WRITE", "event=INTENT_PUBLISHED"), writeEvents())
        assertEquals(setOf("synthetic-id"), worker.wanted.value)
        assertEquals(1, calls)
        assertTrue(lines.none { "synthetic-id" in it })
    }

    @Test fun bothPlaylistIntentsRelaunchAfterRestartWithoutAnyCompletedDownload() = runTest {
        val disk = Disk()
        val ids = setOf("manual", "derived")
        val firstScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val first = disk.owner(firstScope)
        val started = mutableSetOf<String>()
        firstScope.launch {
            first.download { id, _, _ ->
                assertTrue(started.add(id))
                awaitCancellation()
            }
        }
        runCurrent()
        first.set("manual", true)
        first.set("derived", true)
        runCurrent()
        assertEquals(ids, started)
        assertEquals(ids, disk.wanted)
        assertTrue(disk.manifests.isEmpty())
        firstScope.cancel(); runCurrent()

        val next = disk.owner(backgroundScope)
        val relaunched = mutableSetOf<String>()
        backgroundScope.launch {
            next.download { id, current, _ ->
                assertTrue(current())
                assertTrue(relaunched.add(id))
                disk.save(id)
            }
        }
        runCurrent()
        assertEquals(ids, next.wanted.value)
        assertEquals(ids, relaunched)
        assertEquals(ids, next.complete().map { it.collection.reference.id }.toSet())
    }

    @Test fun secondPlaylistCompletesWhileFirstIsSuspendedAndClearingFirstOnlyFencesIt() = runTest {
        val disk = Disk()
        val worker = disk.owner(backgroundScope)
        val attempts = mutableListOf<String>()
        var manualCurrentOnCancellation: Boolean? = null
        backgroundScope.launch {
            worker.download { id, current, _ ->
                attempts += id
                assertTrue(current())
                if (id == "manual") {
                    try { awaitCancellation() }
                    finally { manualCurrentOnCancellation = current() }
                }
                disk.save(id)
            }
        }
        runCurrent()
        worker.set("manual", true); runCurrent()
        assertEquals(listOf("manual"), attempts)
        assertTrue(worker.complete().isEmpty())

        worker.set("derived", true); runCurrent()
        assertEquals(listOf("manual", "derived"), attempts)
        assertNull(manualCurrentOnCancellation)
        assertEquals(setOf("manual", "derived"), disk.wanted)
        val derived = disk.manifests.getValue("derived")
        assertEquals(listOf(derived), worker.complete())

        worker.set("manual", false); runCurrent()
        assertEquals(false, manualCurrentOnCancellation)
        assertEquals(setOf("derived"), disk.wanted)
        assertEquals(setOf("derived"), worker.wanted.value)
        advanceTimeBy(300_000); runCurrent()
        assertEquals(listOf("manual", "derived"), attempts)
        assertEquals(setOf("derived"), disk.manifests.keys)
        assertSame(derived, disk.manifests["derived"])
        assertEquals(listOf(derived), worker.complete())
    }

    @Test fun missingCurrentPreferenceDoesNotImportOrResaveManifests() = runTest {
        val disk = Disk().apply { save("one"); save("two") }
        val worker = disk.owner(backgroundScope)
        runCurrent()
        assertEquals(emptySet<String>(), worker.wanted.value)
        assertTrue(worker.complete().isEmpty())
        assertEquals(2, disk.removals)
    }

    @Test fun persistedIntentPermitsLocalRemovalForOnlyThatPlaylistWithoutNetwork() = runTest {
        val disk = Disk().apply { wanted = setOf("one", "two"); save("one"); save("two") }
        val worker = disk.owner(backgroundScope)
        runCurrent()
        assertEquals(setOf("one", "two"), worker.wanted.value)
        worker.set("one", false); runCurrent()
        assertEquals(setOf("two"), disk.wanted)
        assertEquals(setOf("two"), disk.manifests.keys)
        assertEquals(1, disk.removals)
        assertEquals(1, worker.complete().size)
        // Simulate a process stopping before it could finish local removal.
        disk.save("one")
        val restarted = disk.owner(backgroundScope)
        runCurrent()
        assertEquals(setOf("two"), restarted.wanted.value)
        assertEquals(setOf("two"), disk.manifests.keys)
        assertEquals(1, restarted.complete().size)
    }
}
