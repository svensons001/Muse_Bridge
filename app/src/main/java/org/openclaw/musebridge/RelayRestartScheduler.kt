package org.openclaw.musebridge

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Brings the relay back after the user swipes the app out of the recents screen.
 * MIUI and similar ROMs kill the process and ignore START_STICKY in that case, so we
 * schedule a short job plus an alarm as a fallback. Both paths only start the service
 * when the auto-start preference is enabled.
 */
object RelayRestartScheduler {
    private const val JOB_ID = 4219
    private const val REQUEST_CODE = 4219

    fun schedule(context: Context) {
        scheduleJob(context)
        scheduleAlarm(context)
    }

    private fun scheduleJob(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        val component = ComponentName(context, RelayRestartJobService::class.java)
        val info = JobInfo.Builder(JOB_ID, component)
            .setOverrideDeadline(3_000L)
            .setPersisted(true)
            .build()
        runCatching { scheduler.schedule(info) }
    }

    private fun scheduleAlarm(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(context, RelayRestartReceiver::class.java)
            .setAction(RelayRestartReceiver.ACTION_RESTART_RELAY)
        val pending = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val triggerAt = System.currentTimeMillis() + if (canScheduleExact(alarmManager)) 2_000L else 3_000L
        runCatching {
            if (canScheduleExact(alarmManager)) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            }
        }
    }

    private fun canScheduleExact(alarmManager: AlarmManager): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()

    /** True when the user opted into background running. */
    fun autoStartEnabled(context: Context): Boolean =
        context.getSharedPreferences(MainActivity.AUTO_START_PREFS, Context.MODE_PRIVATE)
            .getBoolean(MainActivity.AUTO_START_KEY, false)
}
