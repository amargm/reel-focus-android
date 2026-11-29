package com.reelfocus.app.models

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionLimitPolicyTest {
    @Test fun activeFinalSessionIsNotBlockedUntilCompleted() {
        assertFalse(SessionLimitPolicy.isDailyLimitReached(3, 3, false))
    }

    @Test fun completedFinalSessionIsBlocked() {
        assertTrue(SessionLimitPolicy.isDailyLimitReached(3, 3, true))
    }

    @Test fun overflowRemainsBlockedEvenIfCompletionFlagWasLost() {
        assertTrue(SessionLimitPolicy.isDailyLimitReached(4, 3, false))
    }

    @Test fun loweringDailyCapBlocksCompletedSession() {
        assertTrue(SessionLimitPolicy.isDailyLimitReached(2, 1, true))
    }

    @Test fun nextSessionRequiresCompletionAndRemainingAllowance() {
        assertTrue(SessionLimitPolicy.canStartNextSession(1, 3, true))
        assertFalse(SessionLimitPolicy.canStartNextSession(1, 3, false))
        assertFalse(SessionLimitPolicy.canStartNextSession(3, 3, true))
    }
}
