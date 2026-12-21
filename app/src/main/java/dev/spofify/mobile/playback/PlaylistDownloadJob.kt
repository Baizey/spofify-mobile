package dev.spofify.mobile.playback

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import dev.spofify.mobile.SpofifyApplication
import kotlinx.coroutines.*

/** Keeps the account's existing downloader runnable in the background. The job carries no
 * account credentials or playlist data. A fresh process reads the current durable preferences. */
class PlaylistDownloadJob : JobService() {
    private val playback get() = (application as SpofifyApplication).playback
    private var completion: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val pending = playback.pendingPlaylistDownloads
        if (pending.value == PlaylistWork.Idle) return false
        playback.setDownloadJobActive(true)
        completion = CoroutineScope(Dispatchers.Main).launch {
            val reschedule = pending.awaitPlaylistJobEnd(System::currentTimeMillis)
            completion = null
            playback.setDownloadJobActive(false)
            jobFinished(params, reschedule)
            // Demand changes while active are not scheduled by PlaybackOwner. Replace even a
            // still-visible old job when the last running pin goes into a delayed retry.
            if (!reschedule) (pending.value as? PlaylistWork.Needed)?.let { schedule(this@PlaylistDownloadJob, it, replace = true) }
        }
        return true
    }

    private fun release() {
        completion?.cancel() ?: return
        completion = null
        playback.setDownloadJobActive(false)
    }

    override fun onStopJob(params: JobParameters): Boolean {
        release()
        return playback.pendingPlaylistDownloads.value != PlaylistWork.Idle
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }

    internal companion object {
        private const val JOB_ID = 6030
        private const val DUE = "due"
        private const val UNMETERED = "unmetered"

        fun schedule(context: Context, work: PlaylistWork, replace: Boolean = false) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (work !is PlaylistWork.Needed) {
                scheduler.cancel(JOB_ID)
                return
            }
            val type = if (work.unmetered) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY
            val pending = scheduler.getPendingJob(JOB_ID)?.extras
            if (!replace && pending?.getLong(DUE) == work.at && pending.getBoolean(UNMETERED) == work.unmetered) return
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, PlaylistDownloadJob::class.java))
                .setRequiredNetworkType(type)
                .setExtras(PersistableBundle().apply { putLong(DUE, work.at); putBoolean(UNMETERED, work.unmetered) })
                .setMinimumLatency((work.at - System.currentTimeMillis()).coerceAtLeast(0L))
                .build()
            scheduler.schedule(job)
        }
    }
}
