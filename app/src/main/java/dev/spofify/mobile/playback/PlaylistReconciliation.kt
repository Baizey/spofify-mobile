package dev.spofify.mobile.playback

import dev.spofify.mobile.core.auth.AuthFailure
import dev.spofify.mobile.core.cache.CacheNetwork
import dev.spofify.mobile.core.cache.InsufficientMusicSpace
import dev.spofify.mobile.core.offline.OfflineException
import dev.spofify.mobile.core.offline.OfflineFailure
import dev.spofify.mobile.core.offline.offlineCooldownMs
import java.io.IOException
import java.nio.file.AccessDeniedException
import javax.net.ssl.SSLException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/** Account-local deadlines, not jobs or grants. A new process must still observe a server cooldown. */
@Serializable
internal data class PlaylistRetry(val at: Long, val notBefore: Long, val nextDelay: Long) {
    val stopped get() = at == Long.MAX_VALUE

    companion object {
        private const val FIRST_DELAY = 30_000L
        private const val MAX_DELAY = 15 * 60_000L
        val Stopped = PlaylistRetry(Long.MAX_VALUE, Long.MAX_VALUE, 0)

        fun after(error: Exception, previous: PlaylistRetry?, now: Long): PlaylistRetry {
            if (!error.recoverablePlaylistFailure()) return Stopped
            val delay = previous?.nextDelay?.coerceIn(FIRST_DELAY, MAX_DELAY) ?: FIRST_DELAY
            val floor = error.offlineCooldownMs()
            if (floor >= Long.MAX_VALUE - now) return Stopped
            val notBefore = if (floor > 0) now + floor else 0L
            return PlaylistRetry(maxOf(now + delay, notBefore), notBefore, minOf(MAX_DELAY, delay * 2))
        }
    }
}

internal fun Exception.recoverablePlaylistFailure(): Boolean = when (this) {
    is OfflineException -> isTransientRead || failure in setOf(OfflineFailure.SOURCE_UNAVAILABLE, OfflineFailure.STALE_MANIFEST,
        OfflineFailure.CONFLICT_REPREPARE, OfflineFailure.MEDIA_CHANGED, OfflineFailure.INVALID_CURSOR)
    is AuthFailure -> kind == AuthFailure.Kind.UNAVAILABLE && transient
    is InsufficientMusicSpace, is SSLException, is AccessDeniedException -> false
    is IOException -> true
    else -> false
}

internal fun Exception.deferPlaylistFailure() = offlineCooldownMs() > 0 ||
    this is OfflineException && (isBackpressure || failure == OfflineFailure.SOURCE_UNAVAILABLE)

/** Independent Android constraints, but one account downloader and one foreground/background gate. */
internal enum class PlaylistJob(val id: Int) { Download(6030), Refresh(6031) }

internal data class PlaylistWork(val downloadAt: Long?, val refreshAt: Long?, val link: CacheNetwork?) {
    companion object { val Idle = PlaylistWork(null, null, null) }
    fun due(job: PlaylistJob) = if (job == PlaylistJob.Download) downloadAt else refreshAt
    fun eligible(job: PlaylistJob) = link != null && (job == PlaylistJob.Download || !link.metered)
}

/** Main-thread owner. Each lease suppresses scheduling only for its own slot. Null work means
 * startup; a known plan with a null deadline means the slot no longer has work. */
internal class PlaylistJobs(
    private val now: () -> Long = System::currentTimeMillis,
    private val schedule: (job: PlaylistJob, at: Long?, replace: Boolean) -> Unit,
) {
    private val active = mutableSetOf<PlaylistJob>()
    private val work = MutableStateFlow<PlaylistWork?>(null)
    private val allowed = MutableStateFlow(false)
    val downloadAllowed = allowed.asStateFlow()
    var foreground = false
        set(value) { field = value; publish() }

    private fun publish() { allowed.value = foreground || active.isNotEmpty() }

    fun update(plan: PlaylistWork?) {
        work.value = plan
        if (plan != null) for (job in PlaylistJob.entries) {
            if (job !in active) schedule(job, plan.due(job), false)
        }
    }

    fun start(job: PlaylistJob): Boolean {
        val plan = work.value
        if (plan != null && plan.due(job) == null) return false
        if (!active.add(job)) return false
        publish()
        return true
    }

    suspend fun awaitEnd(job: PlaylistJob) {
        fun PlaylistWork.running() = eligible(job) && (due(job) ?: Long.MAX_VALUE) <= now()
        val admitted = withTimeoutOrNull(30_000) {
            work.filterNotNull().first {
                val at = it.due(job)
                at == null || at > now() || it.eligible(job)
            }
        } ?: return
        if (admitted.running()) withTimeoutOrNull(10 * 60_000L) { work.first { it?.running() != true } }
    }

    /** Use the latest plan on normal completion, lease expiry and system stop. Android owns
     * retries for due work; replace a delayed wakeup only after finishing its old lease. */
    fun release(job: PlaylistJob, finish: (Boolean) -> Unit = {}): Boolean {
        if (!active.remove(job)) return false
        publish()
        val plan = work.value
        val at = plan?.due(job)
        val retry = plan == null || at != null && at <= now()
        finish(retry)
        if (!retry && at != null) schedule(job, at, true)
        return retry
    }
}
