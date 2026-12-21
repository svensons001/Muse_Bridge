package org.openclaw.musebridge

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/**
 * No-UI trampoline started only by RelayBridgeService for an explicit remote
 * prompt that found no Muse window. Wakes the screen and dismisses the keyguard
 * before bringing Muse to the foreground:
 * - non-secure keyguard: dismissed directly, then Muse launches;
 * - secure keyguard: the system bouncer is shown and Muse launches only after
 *   the user unlocks (bounded wait; fail-closed on cancel/error/timeout).
 * After a screen wake the keyguard may register slightly later than the
 * activity starts, so the keyguard state is re-checked for a bounded settle
 * period before deciding. Muse content is never shown over the lock screen
 * because Muse is started only after the keyguard dismiss succeeded (or no
 * keyguard exists). The trampoline itself is translucent, renders no content,
 * and deliberately does NOT set showWhenLocked: an occluding activity makes
 * SystemUI cancel the dismiss request (notifyDismissCancelled). The dismiss
 * request itself wakes the screen (TURN_ON:dismissKeyguard).
 */
class MuseLaunchActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var done = false
    private val timeout = Runnable { finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTurnScreenOn(true)
        handler.postDelayed(timeout, DISMISS_TIMEOUT_MS)
        attemptDismiss(0)
    }

    private fun attemptDismiss(attempt: Int) {
        if (done || isFinishing) return
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard.isKeyguardLocked) {
            keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() { launchMuse() }
                override fun onDismissCancelled() { finish() }
                override fun onDismissError() {
                    // The keyguard may have vanished meanwhile; only proceed when
                    // nothing is locked anymore, otherwise stay fail-closed.
                    if (!keyguard.isKeyguardLocked) launchMuse() else finish()
                }
            })
        } else if (attempt < KEYGUARD_SETTLE_ATTEMPTS) {
            handler.postDelayed({ attemptDismiss(attempt + 1) }, KEYGUARD_SETTLE_INTERVAL_MS)
        } else {
            launchMuse()
        }
    }

    private fun launchMuse() {
        if (done) return
        done = true
        handler.removeCallbacks(timeout)
        runCatching {
            packageManager.getLaunchIntentForPackage(MUSE_PACKAGE)?.let { intent ->
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
            }
        }
        finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        private const val MUSE_PACKAGE = "com.facebook.aura"
        private const val DISMISS_TIMEOUT_MS = 120_000L
        private const val KEYGUARD_SETTLE_ATTEMPTS = 10
        private const val KEYGUARD_SETTLE_INTERVAL_MS = 300L
    }
}
