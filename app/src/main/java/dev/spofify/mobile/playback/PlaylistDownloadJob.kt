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

/** Network wakeups only. The existing account owner still supplies all pins and grants. */
class PlaylistDownloadJob : JobService() {
    private val jobs get() = (application as SpofifyApplication).playback.playlistJobs
    private val completions = mutableMapOf<PlaylistJob, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val job = PlaylistJob.entries.firstOrNull { it.id == params.jobId } ?: return false
        if (!jobs.start(job)) return false
        completions[job] = CoroutineScope(Dispatchers.Main).launch {
            jobs.awaitEnd(job)
            completions.remove(job)
            jobs.release(job) { retry -> jobFinished(params, retry) }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val job = completions.keys.firstOrNull { it.id == params.jobId } ?: return false
        completions.remove(job)?.cancel()
        return jobs.release(job)
    }

    override fun onDestroy() {
        for ((job, task) in completions) {
            task.cancel()
            jobs.release(job)
        }
        completions.clear()
        super.onDestroy()
    }

    internal companion object {
        private const val DUE = "due"
        private const val UNMETERED = "unmetered"

        fun schedule(context: Context, job: PlaylistJob, at: Long?, replace: Boolean) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (at == null) {
                scheduler.cancel(job.id)
                return
            }
            val unmetered = job == PlaylistJob.Refresh
            val pending = scheduler.getPendingJob(job.id)?.extras
            if (!replace && pending?.getLong(DUE) == at && pending.getBoolean(UNMETERED) == unmetered) return
            val info = JobInfo.Builder(job.id, ComponentName(context, PlaylistDownloadJob::class.java))
                .setRequiredNetworkType(if (unmetered) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY)
                .setExtras(PersistableBundle().apply { putLong(DUE, at); putBoolean(UNMETERED, unmetered) })
                .setMinimumLatency((at - System.currentTimeMillis()).coerceAtLeast(0L))
                .build()
            scheduler.schedule(info)
        }
    }
}
