package org.openclaw.musebridge

import android.app.ForegroundServiceStartNotAllowedException
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat

/** JobScheduler entry point used after the task was removed from recents. */
class RelayRestartJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        if (RelayRestartScheduler.autoStartEnabled(this)) {
            val intent = Intent(this, RelayBridgeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) start31(intent) else startCompat(intent)
        }
        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    private fun startCompat(intent: Intent) {
        runCatching { ContextCompat.startForegroundService(this, intent) }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun start31(intent: Intent) {
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (_: ForegroundServiceStartNotAllowedException) {
            // Platform denied a background start; the alarm fallback may still succeed.
        }
    }
}
