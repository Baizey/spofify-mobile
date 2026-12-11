package dev.spofify.mobile.playback

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import dev.spofify.mobile.SpofifyApplication
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** Keeps the account's existing downloader runnable in the background. The job carries no
 * account credentials or playlist data. A fresh process reads the current durable preferences. */
class PlaylistDownloadJob : JobService() {
    private val playback get() = (application as SpofifyApplication).playback
    private var completion: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (playback.pendingPlaylistDownloads.value == false) return false
        playback.setDownloadJobActive(true)
        completion = CoroutineScope(Dispatchers.Main).launch {
            playback.pendingPlaylistDownloads.first { it == false }
            playback.setDownloadJobActive(false)
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        completion?.cancel()
        playback.setDownloadJobActive(false)
        return playback.pendingPlaylistDownloads.value != false
    }

    override fun onDestroy() {
        completion?.cancel()
        super.onDestroy()
    }

    internal companion object {
        private const val JOB_ID = 6030

        fun schedule(context: Context, needed: Boolean) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (needed && scheduler.getPendingJob(JOB_ID) == null) {
                val job = JobInfo.Builder(JOB_ID, ComponentName(context, PlaylistDownloadJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .build()
                scheduler.schedule(job)
            } else if (!needed) scheduler.cancel(JOB_ID)
        }
    }
}
