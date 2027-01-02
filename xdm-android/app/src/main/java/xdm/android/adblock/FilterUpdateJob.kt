// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.adblock

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.Log
import xdm.android.AppServices
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Weekly filter list update, on an unmetered network. */
class FilterUpdateJob : JobService() {
    @Volatile
    private var worker: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        // A periodic job may first run right after it's scheduled; the bundled lists are new then.
        if (!AppServices.adBlocker.isUpdateDue()) return false
        worker = thread(name = "adblock-update") {
            val updated = try {
                AppServices.adBlocker.update()
            } catch (e: Exception) {
                0
            }
            jobFinished(params, updated == 0)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        worker?.interrupt()
        return true
    }

    companion object {
        private const val JOB_ID = 7101

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            // Keep a job already scheduled with this period; one from an older period is replaced.
            if (scheduler.getPendingJob(JOB_ID)?.intervalMillis == TimeUnit.DAYS.toMillis(1)) return
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, FilterUpdateJob::class.java))
                .setPeriodic(TimeUnit.DAYS.toMillis(1))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            if (Build.VERSION.SDK_INT >= 26) job.setRequiresBatteryNotLow(true)
            // Updates are a convenience; a refused schedule must never stop the app from starting.
            try {
                scheduler.schedule(job.build())
            } catch (e: RuntimeException) {
                Log.w("XDM.adblock", "Couldn't schedule filter list updates", e)
            }
        }
    }
}
