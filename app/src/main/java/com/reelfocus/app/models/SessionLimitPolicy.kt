package com.reelfocus.app.models

/** Pure daily-session boundary rules, shared by runtime code and unit tests. */
object SessionLimitPolicy {
    fun isDailyLimitReached(currentSession: Int, maxSessions: Int, sessionCompleted: Boolean): Boolean {
        val cap = maxSessions.coerceAtLeast(1)
        return currentSession > cap || (sessionCompleted && currentSession >= cap)
    }

    fun canStartNextSession(currentSession: Int, maxSessions: Int, sessionCompleted: Boolean): Boolean {
        val cap = maxSessions.coerceAtLeast(1)
        return sessionCompleted && currentSession >= 1 && currentSession < cap
    }
}
