package org.openclaw.musebridge

import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat

/** AlarmManager fallback that restarts the relay after the task was removed from recents. */
class RelayRestartReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_RESTART_RELAY = "org.openclaw.musebridge.RESTART_RELAY"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RESTART_RELAY) return
        if (!RelayRestartScheduler.autoStartEnabled(context)) return
        val serviceIntent = Intent(context, RelayBridgeService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) start31(context, serviceIntent)
        else runCatching { ContextCompat.startForegroundService(context, serviceIntent) }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun start31(context: Context, serviceIntent: Intent) {
        try {
            ContextCompat.startForegroundService(context, serviceIntent)
        } catch (_: ForegroundServiceStartNotAllowedException) {
            // Ignore: the user can start the relay from the app.
        }
    }
}
