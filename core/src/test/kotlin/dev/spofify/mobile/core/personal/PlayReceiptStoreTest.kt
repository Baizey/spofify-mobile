package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.AccountIdentity
import dev.spofify.mobile.core.offline.OfflinePlayReceipt
import dev.spofify.mobile.core.playback.QualifiedPlay
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlayReceiptStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val owner = AccountIdentity("https://one.example", "account", "Listener", 1)
    private val play = QualifiedPlay(OfflinePlayReceipt("mobile:one", "one", 100_000, 30_001, 30_001),
        PersonalTrack("track", "one", "Song", true, PersonalCoverage(1, 1, 0)))
    private val commit: (() -> Unit) -> Boolean = { it(); true }

    @Test fun reloadBindsToServerAndAccountNotLoginGenerationAndNeverReplacesEvidence() {
        fun store(account: AccountIdentity) = PlayReceiptStore(folder.root, account)
        assertFalse(store(owner).save(play) { false })
        assertTrue(store(owner).read().isEmpty())
        assertTrue(store(owner).save(play, commit))
        assertFalse(store(owner).save(play.copy(receipt = play.receipt.copy(occurredAtMs = 110_000)), commit))
        assertTrue(store(owner.copy(origin = "https://two.example")).read().isEmpty())
        assertTrue(store(owner.copy(accountId = "other")).read().isEmpty())
        val reopened = store(owner.copy(username = "Renamed", incarnation = 2))
        assertEquals(listOf(play), reopened.read())
        assertTrue(reopened.markObserved(play.receipt.eventId, commit))
        val observed = mutableListOf<String>()
        assertEquals(listOf(play), store(owner).read { observed += it })
        assertEquals(listOf(play.receipt.eventId), observed)
        assertFalse(reopened.finish(play.receipt, true) { false })
        assertEquals(listOf(play), store(owner).read())
        assertTrue(reopened.finish(play.receipt, true, commit))
        assertTrue(store(owner).read().isEmpty())
    }

    @Test fun corruptIncompleteAndMisnamedRecordsCannotCancelRestorationOrInjectAPlay() {
        val store = PlayReceiptStore(folder.root, owner)
        val other = play.copy(receipt = play.receipt.copy(eventId = "mobile:two"))
        assertTrue(store.save(play, commit))
        assertTrue(store.save(other, commit))
        val directory = folder.root.resolve("history-outbox-v1/${owner.personalCacheKey}")
        directory.resolve("${personalCacheKey(other.receipt.eventId)}.json").writeText("{")
        directory.resolve(".receipt-incomplete.tmp").writeText("{")
        directory.resolve("wrong.json").writeText(kotlinx.serialization.json.Json.encodeToString(other))
        assertEquals(listOf(play), store.read())
    }
}
