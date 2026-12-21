package dev.spofify.mobile.core.cache

import dev.spofify.mobile.core.auth.AuthFailure
import dev.spofify.mobile.core.offline.OfflineException
import dev.spofify.mobile.core.offline.OfflineFailure
import dev.spofify.mobile.core.offline.OfflineMediaDescriptor
import dev.spofify.mobile.core.offline.syncPlaylistDirectory
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal fun timedStore(dir: File, clock: TestTimeSource) =
    MusicBlobStore(dir, { dir.usableSpace }, Files::deleteIfExists, clock, ::syncPlaylistDirectory)

internal val bytes = "complete track".toByteArray()
internal fun descriptor(id: String): OfflineMediaDescriptor {
    val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    return OfflineMediaDescriptor(id, "sha256:$sha", sha, bytes.size.toLong(), "mp3", "audio/mpeg", "unused")
}

class MusicBlobStoreTest {
    @get:Rule val root = TemporaryFolder()
    private val owner = MusicOwner("https://one.example", "123")
    private val key = SongKey(owner, "a")
    private fun MusicBlobStore.open(k: SongKey, offset: Long, current: () -> Boolean) = pin(k, current)?.use { it.open(offset) }
    private suspend fun MusicBlobStore.put(k: SongKey = key, data: ByteArray = bytes) =
        fill(k, "same title", 3, listOf(k.id), { true }, { descriptor(k.id) }) { _, consume -> consume(data.inputStream()) }

    @Test fun seekableReopenAndSessionScopedReadsNeverUseDisplayNames() = runBlocking {
        MusicBlobStore(root.root).put()
        val store = MusicBlobStore(root.root)
        var live = true
        val stream = store.open(key, 4) { live }!!
        stream.use {
            assertEquals(bytes.size - 4L, it.length)
            assertEquals(bytes[4].toInt(), it.input.read())
            live = false
            assertThrows(IOException::class.java) { it.input.read() }
        }
        assertNull(store.open(key, 0) { false })
        for (other in listOf(owner.copy(origin = "http://one.example"), owner.copy(accountId = "456"))) {
            assertNull(store.open(key.copy(owner = other), 0) { true })
            store.put(key.copy(owner = other))
        }
        store.clearAuto(owner)
        assertEquals(2, store.songs.value.size)
    }

    @Test fun joinedPlaylistInheritsTheRejectedTracksCooldownInsteadOfOpeningAnotherRequest() = runBlocking {
        val clock = TestTimeSource()
        val store = timedStore(root.root, clock)
        for (error in listOf(OfflineException(OfflineFailure.BUSY, 429, 120_000),
            AuthFailure(AuthFailure.Kind.UNAVAILABLE, transient = true, retryAfterMs = 45_000))) {
            val gate = CompletableDeferred<Unit>()
            var preparations = 0
            var opens = 0
            fun stage(id: String) = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching {
                    store.stage(id, key, "same", 3, { true }, prepare = {
                        preparations++
                        if (error is OfflineException) { gate.await(); throw error }
                        descriptor(key.id)
                    }) { _, _ -> opens++; gate.await(); throw error }
                }.exceptionOrNull()
            }
            val first = stage("first")
            val waiter = stage("waiter")
            assertTrue(first.isActive && waiter.isActive)
            gate.complete(Unit)
            assertSame(error, first.await()); assertSame(error, waiter.await())
            assertEquals(1, preparations)
            assertEquals(if (error is OfflineException) 0 else 1, opens)
            assertTrue(store.songs.value.isEmpty())
            assertTrue(root.root.listFiles()!!.isEmpty())
            clock += 120_000.milliseconds
        }
    }

    @Test fun queuedThirdPlaylistCannotRepeatTheRejectedRecordingRequest() = runBlocking {
        val clock = TestTimeSource()
        val store = timedStore(root.root, clock)
        val gate = CompletableDeferred<Unit>()
        val busy = OfflineException(OfflineFailure.BUSY, 429, 120_000)
        var admitted = 0
        var requests = 0
        fun save(id: String) = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                store.attemptPlaylist(owner, id, null) {
                    admitted++
                    store.stage(id, key, "same", 3, { true }, prepare = {
                        requests++; gate.await(); throw busy
                    }) { _, _ -> error("Rejected preparation") }
                }
            }.exceptionOrNull()
        }
        val first = save("first"); val waiter = save("waiter"); val queued = save("queued")
        assertEquals(2, admitted)
        gate.complete(Unit)
        assertSame(busy, first.await()); assertSame(busy, waiter.await())
        val rejection = queued.await() as OfflineException
        assertEquals(3, admitted)
        assertEquals(1, requests)
        assertTrue(rejection.isBackpressure)
        assertEquals(120_000L, rejection.retryAfterMs)

        val otherAccount = key.copy(owner = owner.copy(accountId = "456"))
        val otherRecording = key.copy(id = "b")
        store.put(otherAccount); store.put(otherRecording)
        clock += 119_999.milliseconds
        assertEquals(1L, (save("late").await() as OfflineException).retryAfterMs)
        assertEquals(1, requests)
        clock += 1.milliseconds
        store.put(key)
        assertEquals(setOf(key, otherAccount, otherRecording), store.songs.value.map { it.key }.toSet())
    }

    @Test fun cancellationOfOnePlaylistDoesNotPoisonItsSharedFillTicket() = runBlocking {
        val store = MusicBlobStore(root.root)
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            store.stage("first", key, "same", 3, { true }, prepare = { awaitCancellation() }) { _, _ -> error("retired") }
        }
        var opened = 0
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            store.stage("second", key, "same", 3, { true }, prepare = { descriptor(key.id) }) { _, consume ->
                opened++; consume(bytes.inputStream())
            }
        }
        assertEquals(0, opened)
        first.cancelAndJoin()
        second.await()
        assertEquals(1, opened)
        assertEquals(setOf("second"), store.retainedPlaylistIds(owner))
    }

    @Test fun largeRecordingIsAdmittedAndAnInterruptedTransferIsNeverPublished() = runBlocking {
        val store = MusicBlobStore(root.root) { 4L * 1024 * 1024 * 1024 }
        val media = descriptor(key.id).copy(byteLength = 513L * 1024 * 1024)
        val interrupted = IOException("Interrupted body")
        val failure = runCatching {
            store.fill(key, "Song", 3, listOf(key.id), { true }, { media }) { _, _ -> throw interrupted }
        }.exceptionOrNull()
        assertSame(interrupted, failure)
        assertTrue(store.songs.value.isEmpty())
    }

    @Test fun badCompleteShortAndLongBodiesNeverPublishOrLeaveStages() = runBlocking {
        val store = MusicBlobStore(root.root)
        for (bad in listOf(bytes.copyOf(bytes.size - 1), bytes.copyOf(bytes.size + 1), bytes.reversedArray())) {
            assertTrue(runCatching { store.put(data = bad) }.isFailure)
            assertNull(store.open(key, 0) { true })
            assertEquals(0, root.root.listFiles()!!.size)
        }
    }

    @Test fun explicitDownloadSurvivesReopenAndEvictionButMissingFileRevokesIt() = runBlocking {
        val store = MusicBlobStore(root.root)
        var commits = 0
        suspend fun download(data: ByteArray) = store.download(key, "Song", 3, { true }, { descriptor(key.id) },
            commit = { publish -> commits++; publish(); true }) { _, read ->
            read(data.inputStream())
        }
        for (invalid in listOf(bytes.copyOf(2), bytes.reversedArray(), bytes + 0.toByte())) {
            assertTrue(runCatching { download(invalid) }.isFailure)
            assertNull(store.pin(key, downloadOnly = true) { true })
        }
        assertEquals(0, commits)
        assertTrue(MusicBlobStore(root.root).songs.value.isEmpty())
        store.put()
        assertNull(store.pin(key, downloadOnly = true) { true })
        download(bytes)
        store.clearAuto(owner)
        assertTrue(store.songs.value.single().direct)
        val reopened = MusicBlobStore(root.root)
        reopened.pin(key, downloadOnly = true) { true }!!.use { assertNotNull(it.open(0)?.also { stream -> stream.close() }) }
        assertTrue(root.root.listFiles()!!.single { it.extension == "blob" }.delete())
        assertNull(reopened.pin(key, downloadOnly = true) { true })
        assertTrue(reopened.songs.value.isEmpty())
        assertTrue(MusicBlobStore(root.root).songs.value.isEmpty())
    }

    @Test fun existingAutoCannotBecomeDownloadedWhenGrantRetiresWhileCommitIsHeld() = runBlocking {
        val store = MusicBlobStore(root.root)
        store.put()
        val reachedCommit = CompletableDeferred<Unit>()
        val releaseCommit = java.util.concurrent.CountDownLatch(1)
        val live = java.util.concurrent.atomic.AtomicBoolean(true)
        try {
            withTimeout(5_000) {
                val promotion = launch(Dispatchers.IO) {
                    store.download(key, "Song", 3, live::get, { error("Must reuse verified bytes") }, commit = { publish ->
                        reachedCommit.complete(Unit)
                        check(releaseCommit.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        if (live.get()) { publish(); true } else false
                    }) { _, _ -> error("Must not transfer bytes") }
                }
                reachedCommit.await()
                live.set(false)
                releaseCommit.countDown()
                promotion.join()
            }
        } finally { releaseCommit.countDown() }
        assertFalse(store.songs.value.single().offline)
        val reopened = MusicBlobStore(root.root)
        assertTrue(reopened.songs.value.single().auto)
        assertNull(reopened.pin(key, downloadOnly = true) { true })
    }

    @Test fun failedDirectorySyncDuringAutoPromotionPreservesAutoAndNeverGrantsDownloadOnlyPins() = runBlocking {
        var fail = false
        val store = MusicBlobStore(root.root, { Long.MAX_VALUE }, java.nio.file.Files::deleteIfExists) { path ->
            if (fail) { fail = false; throw IOException("injected directory fsync failure") }
            dev.spofify.mobile.core.offline.syncPlaylistDirectory(path)
        }
        store.put()
        fail = true
        val error = runCatching {
            store.download(key, "Song", 3, { true }, { error("Must reuse AUTO") }, { publish -> publish(); true }) { _, _ ->
                error("Must not transfer")
            }
        }.exceptionOrNull()
        assertTrue(error is IOException)
        for (candidate in listOf(store, MusicBlobStore(root.root))) {
            assertTrue(candidate.songs.value.single().auto)
            assertFalse(candidate.songs.value.single().offline)
            assertFalse(candidate.hasOfflineReference(key))
            assertNull(candidate.pin(key, downloadOnly = true) { true })
            candidate.pin(key) { true }!!.use { pin -> pin.open(0).use { assertArrayEquals(bytes, it.input.readBytes()) } }
        }
    }

    @Test fun coldRecoveryTrustsCommittedSizeButDiscardsWrongSizesAndOrphanStages() = runBlocking {
        val store = MusicBlobStore(root.root)
        store.put()
        assertTrue(store.offlineReference(key, "saved", true, 3))
        val changed = bytes.reversedArray()
        val blob = root.root.listFiles()!!.single { it.extension == "blob" }.apply { writeBytes(changed) }
        val interrupted = File(root.root, "interrupted.tmp").apply { writeBytes(bytes) }
        val orphan = File(root.root, "orphan.blob").apply { writeBytes(bytes) }
        val reopened = MusicBlobStore(root.root)
        assertFalse(interrupted.exists()); assertFalse(orphan.exists())
        assertEquals(bytes.size.toLong(), reopened.storageUsage(owner).first().totalBytes)
        // If cold startup hashed the payload this would have been rejected. Opening checks
        // the committed size again but never falls back to network for a download-only pin.
        reopened.pin(key, downloadOnly = true) { true }!!.use { pin ->
            pin.open(0).use { assertArrayEquals(changed, it.input.readBytes()) }
        }
        blob.writeBytes(bytes.copyOf(2))
        val truncated = MusicBlobStore(root.root)
        assertTrue(truncated.songs.value.isEmpty())
        assertEquals(0L, truncated.storageUsage(owner).first().totalBytes)
        assertNull(truncated.pin(key, downloadOnly = true) { true })
    }

    @Test fun autoTwoPersistentReferencesAndAnActiveReaderShareOneBlob() = runBlocking {
        val store = MusicBlobStore(root.root)
        store.put(); store.offlineReference(key, "first", true, 3); store.offlineReference(key, "second", true, 3)
        store.clearAuto(owner, "a")
        val reopened = MusicBlobStore(root.root)
        val held = reopened.songs.value.single()
        assertFalse(held.auto); assertTrue(held.offline); assertEquals(bytes.size.toLong(), held.bytes)
        reopened.put() // adopt the shared bytes, no second fill
        val reader = reopened.open(key, 1) { true }!!
        reopened.clearAuto(owner); reopened.offlineReference(key, "first", false, 3)
        assertTrue(reopened.hasOfflineReference(key))
        reopened.offlineReference(key, "second", false, 3)
        assertNull(reopened.open(key, 0) { true }); assertFalse(reopened.songs.value.single().offline)
        assertEquals(1, root.root.listFiles()!!.count { it.extension == "blob" })
        reader.use { assertArrayEquals(bytes.drop(1).toByteArray(), it.input.readBytes()) }
        assertTrue(reopened.songs.value.isEmpty()); assertEquals(0, root.root.listFiles()!!.size)
    }

    @Test fun lruSurvivesReopenAndBudgetExcludesOfflineHolds() = runBlocking {
        var store = MusicBlobStore(root.root)
        for (id in listOf("a", "b", "c")) store.put(key.copy(id = id))
        store.open(key, 0) { true }!!.close(); store = MusicBlobStore(root.root)
        store.put(key.copy(id = "d"))
        assertEquals(setOf("a", "c", "d"), store.songs.value.map { it.key.id }.toSet())
        store.offlineReference(key, "playlist", true, 3)
        store.put(key.copy(id = "e")); assertEquals(4, store.songs.value.count { it.auto })
        store.offlineReference(key, "playlist", false, 3); assertEquals(3, store.songs.value.size)
    }

    @Test fun everyAdvertisedCapTrimsRealDistinctFiles() = runBlocking {
        val store = MusicBlobStore(root.root)
        for (i in 0..1000) {
            val id = i.toString()
            store.fill(key.copy(id = id), "title", 1000, listOf(id), { true }, { descriptor(id) }) { _, consume -> consume(bytes.inputStream()) }
        }
        for (cap in CacheOptions.caps.reversed()) {
            store.limit(owner, cap, emptyList())
            assertEquals(cap, store.songs.value.size)
            assertEquals(cap, root.root.listFiles()!!.count { it.extension == "blob" })
            assertEquals(1000.toString(), store.songs.value.last().key.id)
        }
    }

    @Test fun duplicateDemandCoalescesAndClearFencesBothDescriptorAndTransfer() = runBlocking {
        for (clearAtDescriptor in listOf(true, false)) {
            val store = MusicBlobStore(root.root)
            val entered = CompletableDeferred<Unit>(); val proceed = CompletableDeferred<Unit>()
            suspend fun gate() { entered.complete(Unit); proceed.await() }
            val fill = launch { store.fill(key, "one", 3, listOf("a"), { true }, {
                if (clearAtDescriptor) gate(); descriptor("a")
            }) { _, consume -> consume(bytes.inputStream()); if (!clearAtDescriptor) gate() } }
            entered.await()
            store.fill(key, "two", 3, listOf("a"), { true }, { error("duplicate prepare") }) { _, _ -> error("duplicate transfer") }
            store.clearAuto(owner, if (clearAtDescriptor) null else key.id)
            proceed.complete(Unit); fill.join()
            assertTrue(store.songs.value.isEmpty()); assertEquals(0, root.root.listFiles()!!.size)
        }
    }

    @Test fun diskCeilingsAndRetirementFailClosedWithoutDisturbingExistingBytes() = runBlocking {
        var space = Long.MAX_VALUE
        val store = MusicBlobStore(root.root) { space }
        store.put(); store.offlineReference(key, "keep", true, 3)
        val other = key.copy(id = "b")
        for ((free, length) in listOf(65_536L to 3L, Long.MAX_VALUE to Long.MAX_VALUE)) {
            space = free
            var opened = false
            val failure = runCatching {
                store.fill(other, "b", 3, listOf("b"), { true }, { descriptor("b").copy(byteLength = length) }) { _, _ -> opened = true }
            }.exceptionOrNull()
            assertTrue(failure is InsufficientMusicSpace)
            assertFalse(opened)
        }
        var live = true
        store.fill(other, "b", 3, listOf("b"), { live }, { descriptor("b") }) { _, consume -> consume(bytes.inputStream()); live = false }
        assertNull(store.open(other, 0) { true }); assertTrue(store.hasOfflineReference(key))
    }

    @Test fun truncatedPinnedFileFailsLocallyAndNeverBecomesANetworkMiss() {
        val file = root.newFile().apply { writeBytes(bytes) }
        var pins = 0
        var releases = 0
        MusicSourceChoice({ pins++; PinnedSong(file, bytes.size.toLong(), { true }) { releases++ } }).use { choice ->
            choice.openLocal("a", 0)!!.use { local ->
                file.writeBytes(byteArrayOf())
                // Local EOF is terminal, not an HTTP interruption that Media3 could retry.
                assertThrows(java.io.EOFException::class.java) { local.input.read() }
            }
            assertTrue(file.delete())
            assertThrows(IOException::class.java) { choice.openLocal("a", 0) }
            assertEquals(1, pins)
        }
        assertEquals(1, releases)
    }

    @Test fun retainedPinRejectsAppendedOrTruncatedFilesWhenReopeningARangeWithoutFallback() {
        for (replacement in listOf(bytes + 0.toByte(), bytes.copyOf(2))) {
            val file = root.newFile().apply { writeBytes(bytes) }
            var pins = 0
            var releases = 0
            MusicSourceChoice({ pins++; PinnedSong(file, bytes.size.toLong(), { true }) { releases++ } }).use { choice ->
                choice.openLocal("a", 0)!!.use { assertArrayEquals(bytes, it.input.readBytes()) }
                file.writeBytes(replacement)
                // The offset is valid even for the truncated file. Reject the descriptor's size,
                // rather than returning null (the signal to fall back to HTTP).
                assertThrows(IOException::class.java) { choice.openLocal("a", 1) }
                assertEquals(1, pins)
                assertEquals(0, releases)
            }
            assertEquals(1, releases)
        }
    }

    @Test fun firstRangeSizeMismatchReleasesThePinWithoutPublishingDownloadAuthority() {
        val file = root.newFile().apply { writeBytes(bytes + 0.toByte()) }
        var choices = 0
        var releases = 0
        MusicSourceChoice({ PinnedSong(file, bytes.size.toLong(), { true }, downloadRetained = { true }) { releases++ } }).use { choice ->
            assertNull(choice.openLocal("a", 0, onChoice = { choices++ }))
            assertEquals(0, choices)
            assertEquals(1, releases)
        }
        assertEquals(1, releases)
    }

    @Test fun interruptedPinAcquisitionDoesNotLatchAnHttpMiss() = runBlocking {
        val store = MusicBlobStore(root.root).also { it.put() }
        var first = true
        MusicSourceChoice({ id ->
            if (first) { first = false; throw InterruptedIOException("pin interrupted") }
            store.pin(key.copy(id = id)) { true }
        }).use { choice ->
            assertThrows(InterruptedIOException::class.java) { choice.openLocal(key.id, 0) }
            choice.openLocal(key.id, 1)!!.use { assertArrayEquals(bytes.copyOfRange(1, bytes.size), it.input.readBytes()) }
        }
    }

    @Test fun freshSourceHitsAtOffsetButAnExistingMissDoesNotSwitchRepresentation() = runBlocking {
        val store = MusicBlobStore(root.root)
        fun source() = MusicSourceChoice({ id -> store.pin(key.copy(id = id)) { true } })
        val first = source()
        assertNull(first.openLocal("a", 0))
        store.put()
        assertNull(first.openLocal("a", 3))
        val local = source()
        local.openLocal("a", 3)!!.use { assertArrayEquals(bytes.copyOfRange(3, bytes.size), it.input.readBytes()) }
        store.clearAuto(owner) // Between range opens: source hold survives, new sources cannot acquire it.
        assertNull(source().use { it.openLocal("a", 0) }); assertFalse(store.songs.value.single().auto)
        val last = local.openLocal("a", 5)!!
        local.close(); assertEquals(1, store.songs.value.size)
        last.use { assertArrayEquals(bytes.copyOfRange(5, bytes.size), it.input.readBytes()) }
        assertTrue(store.songs.value.isEmpty())
        assertThrows(IOException::class.java) { local.openLocal("a", 0) }
        first.close()
    }
}
