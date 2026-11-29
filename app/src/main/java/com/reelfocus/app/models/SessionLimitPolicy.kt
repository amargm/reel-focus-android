package com.reelfocus.app.models

/** Pure daily-session boundary rules, shared by runtime code and unit tests. */
object SessionLimitPolicy {
    fun isDailyLimitReached(currentSession: Int, maxSessions: Int, sessionCompleted: Boolean): Boolean {
        val cap = maxSessions.coerceAtLeast(1)
        return currentSession > cap || (sessionCompleted && currentSession >= cap)
    }

    /** Number shown to people is a completed-session count, never an internal sentinel. */
    fun displayedCompletedSessions(currentSession: Int, maxSessions: Int): Int =
        currentSession.coerceIn(0, maxSessions.coerceAtLeast(1))

    fun canStartNextSession(currentSession: Int, maxSessions: Int, sessionCompleted: Boolean): Boolean {
        val cap = maxSessions.coerceAtLeast(1)
        return sessionCompleted && currentSession >= 1 && currentSession < cap
    }
}
