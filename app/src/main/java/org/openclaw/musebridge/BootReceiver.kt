package org.openclaw.musebridge

import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat

/**
 * Restarts the relay service after a reboot, but only if the user enabled the
 * auto-start switch in the app. The switch is the only source of truth; a fresh
 * install never polls in the background on its own.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> Unit
            // Credential-encrypted storage (relay config, keys) is still locked here,
            // so the regular BOOT_COMPLETED pass does the work.
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> return
            else -> return
        }
        val prefs = context.getSharedPreferences(MainActivity.AUTO_START_PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(MainActivity.AUTO_START_KEY, false)) return
        val serviceIntent = Intent(context, RelayBridgeService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) startFromBoot31(context, serviceIntent)
        else runCatching { ContextCompat.startForegroundService(context, serviceIntent) }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun startFromBoot31(context: Context, serviceIntent: Intent) {
        try {
            ContextCompat.startForegroundService(context, serviceIntent)
        } catch (_: ForegroundServiceStartNotAllowedException) {
            // The platform denied a background start; the user can open the app instead.
        }
    }
}
