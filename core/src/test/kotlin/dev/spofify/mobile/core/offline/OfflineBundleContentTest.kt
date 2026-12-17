package dev.spofify.mobile.core.offline

import dev.spofify.mobile.core.cache.*
import dev.spofify.mobile.core.content.LyricsState
import dev.spofify.mobile.core.content.TrackContentParser
import kotlinx.coroutines.flow.first
import dev.spofify.mobile.core.personal.PersonalCoverage
import dev.spofify.mobile.core.personal.PersonalTrack
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.Base64

class OfflineBundleContentTest {
    @get:Rule val folder = TemporaryFolder()
    private val owner = MusicOwner("https://library.test", "first")
    private val key = SongKey(owner, "one")
    private val audio = byteArrayOf(1, 2, 3, 4)
    private val replacement = byteArrayOf(4, 3, 2, 1)
    private val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a0isAAAAASUVORK5CYII="
    private val artwork = """{"contentType":"image/png","base64":"$png"}"""
    private val waveform = """{"version":1,"trackId":"one","state":"ready","sourceGeneration":"src","algorithmVersion":"energy-u8-v1","productVersion":"prod","frames":2,"sampleRate":1,"channels":1,"durationSeconds":2,"bins":[0,255],"integratedLoudnessLufs":-24.75}"""
    private fun lyrics(text: String = "Synthetic line", transfer: Boolean = true) = """{"version":1,"trackId":"one","recordingVersion":"recording","sourceGeneration":"lyrics","state":"timed","offlineTransferAllowed":$transfer,"lines":[{"startMs":100,"text":"$text"}],"attribution":{"name":"Fixture","ownership":"library"}}"""
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun bundle(bytes: ByteArray = audio, content: String = """{"waveform":$waveform,"lyrics":${lyrics()},"artwork":$artwork}"""): OfflineTrackBundle {
        val digest = sha(bytes)
        val media = """{"version":1,"trackId":"one","mediaVersion":"sha256:$digest","sha256":"$digest","byteLength":${bytes.size},"format":"mp3","contentType":"audio/mpeg","downloadUrl":"/api/me/offline/v1/tracks/one/audio?version=sha256%3A$digest"}"""
        return OfflineParser.bundle("""{"media":$media,"content":$content}""".toByteArray(), "one") as OfflineTrackBundle
    }

    private suspend fun MusicBlobStore.fill(admission: OfflineTrackBundle = bundle(), data: ByteArray = audio) =
        fill(key, "Synthetic", 3, emptyList(), { true }, { admission }) { _, consume -> consume(data.inputStream()) }
    private fun MusicBlobStore.recording() = requireNotNull(songs.value.single().contentRecording)
    private fun MusicBlobStore.read(recording: MusicRecording = recording(), onlyDownload: Boolean = false) =
        retainedContent(key, recording, onlyDownload) { true }
    private fun File.sidecars() = listFiles()!!.filter { it.extension == "extras" }

    @Test fun validatesEachOptionalMemberAndNeverRetainsDisplayOnlyLyrics() {
        val good = bundle().content.display
        assertEquals(-24.75, good.waveform!!.integratedLoudnessLufs!!, 0.0)
        assertEquals(LyricsState.TIMED, good.lyrics!!.state)
        assertTrue(good.lyrics.offlineTransferAllowed)
        assertArrayEquals(Base64.getDecoder().decode(png), good.artwork)
        assertFalse(TrackContentParser.lyrics(lyrics(transfer = false).toByteArray(), "one").offlineTransferAllowed)

        val rejected = bundle(content = """{"waveform":${waveform.replace("[0,255]", "[0]")},"lyrics":${lyrics(transfer = false)},"artwork":$artwork}""").content.display
        assertNull(rejected.waveform)
        assertNull(rejected.lyrics)
        assertArrayEquals(good.artwork, rejected.artwork)
        val oversized = ByteArray(1024 * 1024 + 1).also { Base64.getDecoder().decode(png).copyInto(it) }
        for (invalid in listOf(png.trimEnd('='), png.replace("iVBO", "----"), Base64.getEncoder().encodeToString(oversized))) {
            val result = bundle(content = """{"waveform":$waveform,"artwork":{"contentType":"image/png","base64":"$invalid"}}""").content.display
            assertNotNull(result.waveform)
            assertNull(result.artwork)
        }
        assertThrows(IllegalArgumentException::class.java) {
            OfflineParser.bundle(ByteArray(OFFLINE_BUNDLE_BYTES + 1), "one")
        }
    }

    @Test fun audioOnlyInventoryIdentifiesThePinWithoutGrantingAnExtrasRead() = runBlocking {
        val store = MusicBlobStore(folder.root)
        store.download(key, "Synthetic", 3, { true }, { bundle(content = "{}") }, { it(); true }) { _, consume -> consume(audio.inputStream()) }
        val song = store.songs.value.single()
        assertNull(song.contentRecording)
        requireNotNull(store.pin(key, downloadOnly = true) { true }).use { pin ->
            assertEquals(pin.recording, song.recording)
            assertNull(store.read(requireNotNull(pin.recording), onlyDownload = true))
        }
        assertEquals(song.recording, MusicBlobStore(folder.root).songs.value.single().recording)
    }

    @Test fun obsoletePeakAlgorithmDropsOnlyTheWaveform() {
        val obsolete = waveform.replace("energy-u8-v1", "peak-u8-two-pass-v1-half-up")
        val content = bundle(content = """{"waveform":$obsolete,"lyrics":${lyrics()},"artwork":$artwork}""").content.display
        assertNull(content.waveform)
        assertEquals(LyricsState.TIMED, content.lyrics!!.state)
        assertArrayEquals(Base64.getDecoder().decode(png), content.artwork)
    }

    @Test fun coldSharedRetentionPromotionAndDuplicateResumeKeepOneSidecarUntilFinalUnpin() = runBlocking {
        val dir = folder.root
        var store = MusicBlobStore(dir).also { it.fill() }
        val recording = store.recording()
        assertEquals(audio.size.toLong() + dir.sidecars().single().length(), store.storageUsage(owner).first().cacheBytes)
        val row = PersonalTrack("track", key.id, "Fixture", true, PersonalCoverage(0, 0, 0), emptyList())
        val manifest = OfflineManifest(OfflineCollection(OfflineCollectionRef(OfflineCollectionKind.PLAYLIST, "p"),
            "Fixture", OfflinePlaylistKind.MANUAL, "", 1), "fence", listOf(OfflineOccurrence("a", 0, row),
            OfflineOccurrence("b", 1, row)), 2, 2)
        fun repo() = OfflinePlaylistRepository(store, owner, { manifest }, { error("No re-preparation") }, { error("No transfer") })
        store.download(key, "Synthetic", 3, { true }, { error("AUTO promotion must not prepare") }, { it(); true }) { _, _ -> error("Already verified") }
        assertEquals(manifest, repo().refresh("p", 3) { true })
        assertEquals(manifest, repo().refresh("p", 3) { true })
        store.clearAuto(owner)
        store = MusicBlobStore(dir)
        assertEquals(manifest, repo().select("p"))
        assertEquals(recording, store.recording())
        assertTrue(requireNotNull(store.read(onlyDownload = true)?.lyrics).offlineTransferAllowed)
        assertNull(store.retainedContent(key.copy(owner = owner.copy(accountId = "second")), recording, true) { true })
        assertNull(store.retainedContent(key.copy(owner = owner.copy(origin = "https://other.test")), recording, true) { true })
        assertTrue(store.removeDownload(key, 3) { it(); true })
        assertNotNull(store.read(onlyDownload = true))
        val pin = requireNotNull(store.pin(key, downloadOnly = true) { true })
        assertTrue(repo().remove("p", 3) { true })
        assertNull(store.read(recording))
        assertThrows(java.io.IOException::class.java) { pin.open(0) }
        assertEquals(1, dir.sidecars().size)
        pin.close()
        assertTrue(dir.sidecars().isEmpty())
    }

    @Test fun automaticClearRevokesExtrasWithoutBreakingAnAlreadyOpenedAudioRange() = runBlocking {
        val store = MusicBlobStore(folder.root).also { it.fill() }
        val recording = store.recording()
        store.pin(key) { true }!!.use { pin ->
            pin.open(0).use { stream ->
                assertEquals(1, stream.input.read())
                store.clearAuto(owner)
                assertNull(store.pin(key) { true })
                assertNull(store.read(recording))
                assertEquals(1, folder.root.sidecars().size)
                assertArrayEquals(byteArrayOf(2, 3, 4), stream.input.readBytes())
            }
        }
        assertTrue(folder.root.sidecars().isEmpty())
    }

    @Test fun replacementOfIdenticalLengthAndReadditionOfIdenticalBytesCannotBorrowOldExtras() = runBlocking {
        val store = MusicBlobStore(folder.root)
        store.fill()
        val original = store.recording()
        val oldSidecar = folder.root.sidecars().single().readBytes()
        store.clearAuto(owner)
        store.fill(bundle(replacement, """{"lyrics":${lyrics("Replacement")}}"""), replacement)
        assertNotEquals(original.sha256, store.recording().sha256)
        assertNull(store.read(original))
        assertEquals("Replacement", store.read()!!.lyrics!!.lines.single().text)
        store.clearAuto(owner)
        store.fill()
        val readded = store.recording()
        assertEquals(original.sha256, readded.sha256)
        assertNotEquals(original.instance, readded.instance)
        assertNull(store.read(original))
        folder.root.sidecars().single().writeBytes(oldSidecar)
        assertNull(store.read(readded))
        assertArrayEquals(audio, store.pin(key) { true }!!.use { it.open(0).use { stream -> stream.input.readBytes() } })
    }

    @Test fun clearedOrRejectedAdmissionsCannotPublishExtrasAndBadSidecarDoesNotKillSavedAudio() = runBlocking {
        var store = MusicBlobStore(folder.root)
        store.fill(key, "Synthetic", 3, emptyList(), { true }, {
            store.clearAuto(owner)
            bundle()
        }) { _, _ -> error("No late transfer") }
        store.download(key, "Synthetic", 3, { true }, { bundle() }, { false }) { _, consume -> consume(audio.inputStream()) }
        assertTrue(store.songs.value.isEmpty())
        assertTrue(folder.root.sidecars().isEmpty())
        store.download(key, "Synthetic", 3, { true }, { bundle() }, { it(); true }) { _, consume -> consume(audio.inputStream()) }
        val sidecar = folder.root.sidecars().single()
        sidecar.writeText("{broken")
        File(folder.root, "orphan.extras").writeText("orphan")
        store = MusicBlobStore(folder.root)
        assertNull(store.read(onlyDownload = true))
        assertEquals(listOf(sidecar), folder.root.sidecars())
        assertArrayEquals(audio, store.pin(key, downloadOnly = true) { true }!!.use { it.open(0).use { stream -> stream.input.readBytes() } })
        sidecar.outputStream().use { it.channel.position(OFFLINE_BUNDLE_BYTES.toLong()); it.write(1) }
        assertNull(store.read(onlyDownload = true))
    }
}
