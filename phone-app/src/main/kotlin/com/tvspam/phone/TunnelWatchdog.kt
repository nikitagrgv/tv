package com.tvspam.phone

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log

/**
 * Every ~15 minutes: restarts the tunnel if the user left it on but it isn't running. Phones
 * with aggressive battery savers kill it, and Android's own restart is rate limited or
 * suppressed there. Doesn't help after a force stop, which cancels jobs too.
 */
class TunnelWatchdog : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        if (TunnelService.isWanted(this) && !TunnelService.running) {
            Log.i("tvspam", "the tunnel should be running, restarting it")
            try {
                TunnelService.resume(this)
            } catch (e: Exception) {
                // Android 12+ allows it from the background only with the battery exemption
                Log.w("tvspam", "can't restart the tunnel", e)
            }
        }
        return false
    }

    override fun onStopJob(params: JobParameters?) = false

    companion object {
        private const val JOB_ID = 1

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(JOB_ID) != null) return
            scheduler.schedule(
                JobInfo.Builder(JOB_ID, ComponentName(context, TunnelWatchdog::class.java))
                    .setPeriodic(15 * 60 * 1000L)
                    .build()
            )
        }

        fun cancel(context: Context) = context.getSystemService(JobScheduler::class.java).cancel(JOB_ID)
    }
}
