package org.openclaw.musebridge

/**
 * Fail-closed auto-launch policy for explicit remote prompts only.
 *
 * A Muse launch is attempted exclusively when the dispatch of an explicit,
 * peer-authenticated remote muse_request failed with WRONG_WINDOW (Muse not
 * visible or not running). Background polling, timers, auto-start and every
 * other dispatch error never launch anything. Retries while waiting for the
 * Muse window are bounded and stop on any non-WRONG_WINDOW outcome.
 */
object MuseLaunchPolicy {
    /** Bounded wait for the Muse window after a launch (fits the 150 s plugin ask budget). */
    const val LAUNCH_WAIT_MS = 125_000L
    const val RETRY_INTERVAL_MS = 1_000L

    fun shouldAutoLaunch(dispatchError: String?): Boolean = dispatchError == "WRONG_WINDOW"

    fun shouldKeepWaiting(dispatchError: String?): Boolean = dispatchError == "WRONG_WINDOW"
}
