package org.openclaw.musebridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MuseLaunchPolicyTest {
    @Test
    fun launchesOnlyOnWrongWindow() {
        assertTrue(MuseLaunchPolicy.shouldAutoLaunch("WRONG_WINDOW"))
    }

    @Test
    fun neverLaunchesOnOtherErrorsOrSuccess() {
        val others = listOf(
            "BUSY", "DRAFT_PRESENT", "COMPOSER_MISSING", "SET_TEXT_FAILED",
            "SEND_NOT_UNIQUE", "SEND_PARENT_MISSING", "CLICK_FAILED",
            "UI_EXCEPTION", "UI_TIMEOUT", "UI_REJECTED", "INVALID_REQUEST", null,
        )
        for (error in others) {
            assertFalse("must not launch on $error", MuseLaunchPolicy.shouldAutoLaunch(error))
        }
    }

    @Test
    fun keepsWaitingOnlyWhileWrongWindow() {
        assertTrue(MuseLaunchPolicy.shouldKeepWaiting("WRONG_WINDOW"))
        assertFalse(MuseLaunchPolicy.shouldKeepWaiting("SEND_NOT_UNIQUE"))
        assertFalse(MuseLaunchPolicy.shouldKeepWaiting("DRAFT_PRESENT"))
        assertFalse(MuseLaunchPolicy.shouldKeepWaiting(null))
    }

    @Test
    fun launchBudgetFitsPluginAskTimeout() {
        // Plugin muse_phone_ask waits 82 s; the launch wait must leave room for
        // the Muse answer flow itself.
        assertTrue(MuseLaunchPolicy.LAUNCH_WAIT_MS + 20_000L <= 150_000L)
        assertTrue(MuseLaunchPolicy.RETRY_INTERVAL_MS in 250L..5_000L)
    }
}
