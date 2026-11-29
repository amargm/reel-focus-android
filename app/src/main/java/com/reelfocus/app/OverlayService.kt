package com.reelfocus.app

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.reelfocus.app.models.OverlayPosition
import com.reelfocus.app.models.SessionState
import com.reelfocus.app.models.SessionHistory
import com.reelfocus.app.models.DetectionResult
import com.reelfocus.app.utils.AppUsageMonitor
import com.reelfocus.app.utils.DetectionManager
import com.reelfocus.app.utils.PreferencesHelper
import com.reelfocus.app.utils.HistoryManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * SESSION & TIMER MANAGEMENT LOGIC
 * =================================
 * 
 * TIMER BEHAVIOR (Simple):
 * - Monitored app in foreground → Timer runs (secondsElapsed++)
 * - App in background → Timer pauses
 * 
 * SESSION CONCEPT:
 * - A "session" = one period of usage from start until limit reached
 * - Timer (secondsElapsed) is CUMULATIVE across all monitored apps
 * - When timer hits limit → Session completes → Show interrupt screen
 * 
 * GLOBAL vs PER-APP:
 * - Sessions (currentSession/maxSessions): GLOBAL across all apps
 *   Example: If maxSessions=5, you get 5 sessions total for the day, 
 *   regardless of which apps you use
 * 
 * - Timer Limit (limitValue): PER-APP (can override global default)
 *   Example: Instagram=20min, YouTube=30min
 *   When you switch apps, limit updates but timer keeps counting
 * 
 * SESSION COMPLETION FLOW:
 * 1. User watches Instagram for 20min → Timer reaches 20min limit
 * 2. limitReached = true → Show interrupt screen
 * 3. sessionCompleted = true (but currentSession stays same)
 * 4. User clicks "Stop" → Service stops, timer pauses
 * 5. User returns after 30min gap → New session starts
 * 6. currentSession++ (now on session 2)
 * 7. Timer resets to 0, starts counting again
 * 
 * APP SWITCHING BEHAVIOR:
 * - Scenario: Instagram (20min limit), then switch to YouTube (30min limit)
 * - Timer continues: If you had 15min on Instagram, YouTube starts at 15min
 * - Limit updates: Now checking against 30min limit for YouTube
 * - limitReached resets: Fresh check for YouTube's limit
 * 
 * EXAMPLE DAY (maxSessions=3, Instagram=20min, YouTube=30min):
 * Session 1: Instagram 20min → Limit reached → Stop
 * [30min break]
 * Session 2: Instagram 10min, YouTube 20min (total 30min) → Limit reached → Stop
 * [40min break]
 * Session 3: YouTube 30min → Limit reached → Stop
 * [Try again] → Daily limit reached, blocked
 */
class OverlayService : LifecycleService() {

    private var overlayView: com.reelfocus.app.ui.OverlayView? = null
    private var windowManager: WindowManager? = null
    private lateinit var sessionState: SessionState
    private lateinit var prefsHelper: PreferencesHelper
    private lateinit var appMonitor: AppUsageMonitor
    private lateinit var detectionManager: DetectionManager
    private lateinit var historyManager: HistoryManager
    private var monitorJob: Job? = null
    @Volatile private var startAcknowledgementPending = false
    private var isMonitoringPaused = false
    @Volatile private var screenIsOn = true
    private var screenReceiverRegistered = false
    private var lastDetectionPollAt = 0L
    private var latestDetectionResult: DetectionResult? = null
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            screenIsOn = intent?.action != Intent.ACTION_SCREEN_OFF
            // The timer pauses while the display is off. Reset the monotonic baseline
            // on both transitions so screen-off time is never counted after wake.
            lastTimerUpdateTime = android.os.SystemClock.elapsedRealtime()
            if (screenIsOn) lastDetectionPollAt = 0L
        }
    }
    private var isOverlayVisible = false
    private var limitReached = false
    private var lastTimerUpdateTime = 0L  // Prevent double-counting per second
    private var currentMonitoredApp: String? = null  // Track current app to prevent flickering
    // Bug-A FIX: prevent duplicate history entries when user extends a session
    private var sessionRecordedForCurrentSession = false
    // Debounce: only declare app inactive after 5 consecutive null detections (~5 seconds).
    // Guards against transient UsageStats API glitches dropping the detection for 1-2 ticks.
    private var consecutiveNullTicks = 0
    private val NULL_TICKS_BEFORE_INACTIVE = 5
    // Haptic feedback on overlay colour-threshold crossings
    private var prevColorState = -1
    private val vibrator: android.os.Vibrator by lazy {
        getSystemService(VIBRATOR_SERVICE) as android.os.Vibrator
    }
    private var hapticEnabled = false

    companion object {
        const val ACTION_START = "com.reelfocus.app.ACTION_START"
        const val ACTION_STOP = "com.reelfocus.app.ACTION_STOP"
        const val ACTION_EXTEND = "com.reelfocus.app.ACTION_EXTEND"
        const val EXTRA_EXTENSION_RESERVATION_TOKEN = "extension_reservation_token"
        const val ACTION_NEXT_SESSION = "com.reelfocus.app.ACTION_NEXT_SESSION"
        const val ACTION_TAKE_BREAK = "com.reelfocus.app.ACTION_TAKE_BREAK"
        const val ACTION_PAUSE = "com.reelfocus.app.ACTION_PAUSE"
        const val ACTION_RESUME = "com.reelfocus.app.ACTION_RESUME"
        const val NOTIFICATION_ID = 1
        const val CHANNEL_ID = "reel_focus_monitoring_status_v2"
        /** True while the service process is alive. Safe to read from MainActivity. */
        @Volatile var isRunning = false
            private set
    }

    override fun onCreate() {
        super.onCreate()
        screenIsOn = (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive
        val screenFilter = IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenStateReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED) else @Suppress("DEPRECATION") registerReceiver(screenStateReceiver, screenFilter)
        screenReceiverRegistered = true
        isRunning = true
        createNotificationChannel()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefsHelper = PreferencesHelper(this)
        appMonitor = AppUsageMonitor(this)
        detectionManager = DetectionManager(this)
        historyManager = HistoryManager(this)
        
        // Check if new day and reset session
        prefsHelper.checkAndResetIfNewDay()
        
        // Load configuration and session state
        val config = prefsHelper.loadConfig()
        sessionState = prefsHelper.loadSessionState(config)
        
        // Initialize timer to prevent immediate increment on restart
        if (sessionState.isActive && sessionState.sessionBootCount == currentBootCount()) {
            lastTimerUpdateTime = android.os.SystemClock.elapsedRealtime()
        } else if (sessionState.isActive) {
            // Close at the last recorded activity, not at boot time. Monotonic
            // timestamps from the previous boot are never compared with this boot.
            if (sessionState.secondsElapsed >= 10 && sessionState.sessionStartTime > 0L) {
                recordSessionToHistory(
                    completed = sessionState.sessionCompleted,
                    endTimeMs = sessionState.lastActivityTime.takeIf { it > 0L }
                        ?: sessionState.sessionStartTime
                )
            }
            sessionState.isActive = false
            sessionState.sessionStartTime = 0L
            sessionState.sessionStartElapsedRealtime = 0L
            sessionState.lastActivityElapsedRealtime = 0L
            sessionState.sessionBootCount = currentBootCount()
            prefsHelper.saveSessionState(sessionState)
        }
        hapticEnabled = config.hapticEnabled
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        when (intent?.action) {
            null -> {
                // Fail closed on a reclaimed process. The next reconciliation sprint
                // will revalidate permissions and deliberately transition to Starting.
                lifecycleScope.launch {
                    val runtime = FocusStateRepositoryProvider.get(this@OverlayService).state.value
                    if (runtime.desired != DesiredFocusState.Running ||
                        runtime.actual != com.reelfocus.app.models.FocusState.Starting
                    ) {
                        stopSelf()
                    } else {
                        runCatching {
                            if (Build.VERSION.SDK_INT >= 34) {
                                startForeground(NOTIFICATION_ID, createNotification(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                            } else startForeground(NOTIFICATION_ID, createNotification())
                            startAcknowledgementPending = true
                            startMonitoring()
                        }.onFailure {
                            FocusStateRepositoryProvider.get(this@OverlayService).failStart("FOREGROUND_START_FAILED")
                            stopSelf()
                        }
                    }
                }
            }
            ACTION_START -> {
                lifecycleScope.launch {
                    val repository = FocusStateRepositoryProvider.get(this@OverlayService)
                    if (repository.state.value.desired != DesiredFocusState.Running ||
                        repository.state.value.actual != com.reelfocus.app.models.FocusState.Starting
                    ) {
                        repository.acknowledgeServiceStopped()
                        stopSelf()
                        return@launch
                    }
                    try {
                        getSharedPreferences("service_status", Context.MODE_PRIVATE).edit().putBoolean("monitoring_expected", true).apply()
                        if (Build.VERSION.SDK_INT >= 34) {
                            startForeground(NOTIFICATION_ID, createNotification(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                        } else startForeground(NOTIFICATION_ID, createNotification())
                        startAcknowledgementPending = true
                        startMonitoring()
                    } catch (e: SecurityException) {
                        repository.failStart("SECURITY_EXCEPTION")
                        stopSelf()
                    } catch (e: android.app.ForegroundServiceStartNotAllowedException) {
                        repository.failStart("FOREGROUND_START_NOT_ALLOWED")
                        stopSelf()
                    } catch (e: Exception) {
                        repository.failStart("FOREGROUND_START_FAILED")
                        stopSelf()
                    }
                }
            }
            ACTION_EXTEND -> {
                handleExtend(intent.getStringExtra(EXTRA_EXTENSION_RESERVATION_TOKEN))
            }
            ACTION_NEXT_SESSION -> {
                handleNextSession()
            }
            ACTION_TAKE_BREAK -> {
                handleTakeBreak()
            }
            ACTION_PAUSE -> {
                lifecycleScope.launch {
                    val repository = FocusStateRepositoryProvider.get(this@OverlayService)
                    repository.requestPause()
                    if (repository.state.value.actual == com.reelfocus.app.models.FocusState.Paused) {
                        isMonitoringPaused = true
                        monitorJob?.cancel()
                        monitorJob = null
                        hideOverlay()
                        updateForegroundNotification()
                    }
                }
            }
            ACTION_RESUME -> {
                lifecycleScope.launch {
                    val repository = FocusStateRepositoryProvider.get(this@OverlayService)
                    repository.requestResume()
                    if (repository.state.value.actual == com.reelfocus.app.models.FocusState.Running) {
                        isMonitoringPaused = false
                        updateForegroundNotification()
                        startMonitoring()
                    }
                }
            }
            ACTION_STOP -> {
                lifecycleScope.launch {
                    val repository = FocusStateRepositoryProvider.get(this@OverlayService)
                    repository.requestStop()
                    getSharedPreferences("service_status", Context.MODE_PRIVATE).edit().putBoolean("monitoring_expected", false).apply()
                    // Keep partial usage in history when the user explicitly stops monitoring.
                if (::sessionState.isInitialized && ::prefsHelper.isInitialized &&
                    sessionState.sessionStartTime != 0L && sessionState.secondsElapsed >= 10) {
                    recordSessionToHistory(completed = sessionState.sessionCompleted)
                }
                stopMonitoring()
                hideOverlay()
                    if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else stopForeground(true)
                    repository.acknowledgeServiceStopped()
                    stopSelf()
                }
            }
        }

        // Keep an explicitly started foreground monitor alive if Android reclaims
        // the process. stopSelf() on ACTION_STOP prevents an unwanted restart.
        return START_STICKY
    }

    // M-01 & M-02: Monitor foreground app and track session
    private fun startMonitoring() {
        // ACTION_START can be delivered more than once (e.g. rapid taps or an
        // activity recreation). Never create parallel polling loops.
        if (isMonitoringPaused || monitorJob?.isActive == true) return
        monitorJob?.cancel()
        lastDetectionPollAt = 0L
        latestDetectionResult = null
        monitorJob = lifecycleScope.launch {
            // BUG-F02 FIX: mutable so we can refresh every 30 seconds
            var config = prefsHelper.loadConfig()
            var monitoredPackages = config.monitoredApps
                .filter { it.isEnabled }
                .map { it.packageName }

            if (monitoredPackages.isEmpty()) {
                android.util.Log.e("OverlayService", "No monitored apps configured")
                FocusStateRepositoryProvider.get(this@OverlayService).failStart("NO_MONITORED_APPS")
                stopSelf()
                return@launch
            }

            var tickCount = 0

            while (true) {
                try {
                    delay(1000) // Keep the visible timer responsive while caching foreground detection.
                    if (startAcknowledgementPending) {
                        startAcknowledgementPending = false
                        FocusStateRepositoryProvider.get(this@OverlayService).acknowledgeServiceStarted()
                    }
                    if (!screenIsOn) {
                        delay(4000)
                        continue
                    }
                    tickCount++

                    // BUG-F02 FIX: reload config every 30 s to pick up Settings changes
                    if (tickCount % 30 == 0) {
                        config = prefsHelper.loadConfig()
                        monitoredPackages = config.monitoredApps
                            .filter { it.isEnabled }
                            .map { it.packageName }
                        lastDetectionPollAt = 0L
                        latestDetectionResult = null
                        if (monitoredPackages.isEmpty()) {
                            android.util.Log.i("OverlayService", "No monitored apps remain; stopping monitor")
                            stopSelf()
                            return@launch
                        }
                        // Bug-5/7 FIX: sync maxSessions so mid-day cap changes take effect immediately
                        sessionState.maxSessions = config.maxSessionsDaily
                        hapticEnabled = config.hapticEnabled
                        // Bug-4 FIX: catch midnight crossing while service is still running
                        if (prefsHelper.checkAndResetIfNewDay()) {
                            sessionState = prefsHelper.loadSessionState(config)
                            currentMonitoredApp = null
                            limitReached = false
                        }
                        // Bug-10 FIX: stop service if Usage Stats permission was revoked at runtime
                        if (!appMonitor.hasUsageStatsPermission()) {
                            android.util.Log.w("OverlayService", "Usage Stats permission revoked — stopping service")
                            stopSelf()
                            return@launch
                        }
                    }
                    
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastDetectionPollAt >= 2_000L) {
                        latestDetectionResult = withContext(Dispatchers.IO) {
                            detectionManager.getActiveReelApp(monitoredPackages)
                        }
                        lastDetectionPollAt = now
                    }
                    val detectionResult = latestDetectionResult
                    if (detectionResult != null && !detectionResult.isReelDetected) {
                        // A fresh negative reel classification is definitive; do not
                        // apply the general UsageStats debounce to this transition.
                        consecutiveNullTicks = NULL_TICKS_BEFORE_INACTIVE
                    }
                    val activeApp = detectionResult?.takeIf { it.isReelDetected }?.packageName
                    
                    if (activeApp != null) {
                        // App is in foreground — reset debounce counter
                        consecutiveNullTicks = 0
                        if (activeApp != currentMonitoredApp) {
                            currentMonitoredApp = activeApp
                            handleMonitoredAppActive(activeApp, config)
                        } else {
                            // Same app still active — just update timer / break overlay
                            updateTimerOnly(config)
                        }
                    } else {
                        // No monitored app detected — increment debounce counter
                        consecutiveNullTicks++
                        // Bug-2 FIX: advance break expiry even when the user is on the home
                        // screen or a non-monitored app — isOnBreak must not persist forever.
                        if (sessionState.isOnBreak) {
                            val breakRemaining = com.reelfocus.app.models.BootAwareTime.remainingDurationMs(
                                sessionState.breakEndWallTime,
                                System.currentTimeMillis(),
                                10 * 60 * 1000L,
                                deadlineElapsedRealtimeMs = sessionState.breakEndElapsedRealtime,
                                deadlineBootCount = sessionState.breakBootCount,
                                nowElapsedRealtimeMs = android.os.SystemClock.elapsedRealtime(),
                                currentBootCount = currentBootCount()
                            )
                            if (breakRemaining <= 0L) {
                                sessionState.isOnBreak = false
                                sessionState.breakStartTime = 0
                                sessionState.breakEndWallTime = 0L
                                sessionState.breakEndElapsedRealtime = 0L
                                sessionState.breakBootCount = -1
                                sessionState.lastActivityTime = System.currentTimeMillis()
                                sessionState.lastActivityElapsedRealtime = android.os.SystemClock.elapsedRealtime()
                                prefsHelper.saveSessionState(sessionState)
                            } else if (BreakActivity.isVisible) {
                                // The full-screen break surface owns the countdown while visible.
                                if (isOverlayVisible) hideOverlay()
                            } else {
                                // Keep the countdown visible on the launcher/other apps.
                                updateBreakOverlay()
                            }
                        }
                        if (consecutiveNullTicks >= NULL_TICKS_BEFORE_INACTIVE && currentMonitoredApp != null) {
                            // Confirmed inactive after grace period
                            currentMonitoredApp = null
                            handleMonitoredAppInactive(config)
                        }
                        // While within the grace window, keep timer ticking in case it's a glitch
                        else if (currentMonitoredApp != null) {
                            updateTimerOnly(config)
                        }
                    }

                    if (FocusStateRepositoryProvider.get(this@OverlayService).state.value.actual == com.reelfocus.app.models.FocusState.Running) {
                        FocusStateRepositoryProvider.get(this@OverlayService).recordHeartbeat()
                    }
                    
                } catch (e: Exception) {
                    android.util.Log.e("OverlayService", "Error in monitoring loop", e)
                }
            }
        }
    }
    
    private fun updateTimerOnly(config: com.reelfocus.app.models.AppConfig) {
        // Bug-C FIX: show break countdown even when timer is paused
        if (sessionState.isOnBreak) {
            updateBreakOverlay()
            return
        }
        if (!sessionState.isActive) return
        
        val wallTime = System.currentTimeMillis()
        val elapsedTime = android.os.SystemClock.elapsedRealtime()

        // Measure duration with a monotonic clock; wall-clock edits cannot
        // speed up, slow down, or reverse the focus timer.
        val elapsedSinceUpdate = (elapsedTime - lastTimerUpdateTime).coerceAtLeast(0L)
        val secondsToAdd = (elapsedSinceUpdate / 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (secondsToAdd > 0) {
            // Account for scheduler delays instead of silently losing timer seconds.
            sessionState.secondsElapsed = (sessionState.secondsElapsed.toLong() + secondsToAdd)
                .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            sessionState.lastActivityTime = wallTime
            sessionState.lastActivityElapsedRealtime = elapsedTime
            lastTimerUpdateTime += secondsToAdd * 1000L

            // Persist periodically, and immediately after a delayed tick.
            if (sessionState.secondsElapsed % 5 == 0 || secondsToAdd > 1) {
                prefsHelper.saveSessionState(sessionState)
            }
            
            // Update overlay display
            updateOverlay()

            // Haptic vibration when overlay colour crosses a threshold (opt-in)
            maybeFireThresholdHaptic()

            // Check if limit reached
            checkLimitReached(config)
        }
    }
    
    private fun handleMonitoredAppActive(packageName: String, config: com.reelfocus.app.models.AppConfig) {
        val currentTime = System.currentTimeMillis()

        // Apply the local-day boundary before enforcing session limits. Active
        // break metadata is preserved by resetDailySession and remains enforced.
        if (prefsHelper.checkAndResetIfNewDay()) {
            sessionState = prefsHelper.loadSessionState(config)
            currentMonitoredApp = null
            limitReached = false
        }

        // Enforce any active break before checking the daily session limit.

        // BUG-005 FIX: enforce the 10-minute break before allowing session to resume
        // Bug-C FIX: show break countdown overlay so user knows why timer is paused
        if (sessionState.isOnBreak) {
            val breakRemaining = com.reelfocus.app.models.BootAwareTime.remainingDurationMs(
                sessionState.breakEndWallTime,
                currentTime,
                10 * 60 * 1000L,
                deadlineElapsedRealtimeMs = sessionState.breakEndElapsedRealtime,
                deadlineBootCount = sessionState.breakBootCount,
                nowElapsedRealtimeMs = android.os.SystemClock.elapsedRealtime(),
                currentBootCount = currentBootCount()
            )
            if (com.reelfocus.app.models.BreakEnforcementPolicy.shouldInterruptMonitoredApp(sessionState.isOnBreak, breakRemaining)) {
                sessionState.isActive = false
                currentMonitoredApp = null
                prefsHelper.saveSessionState(sessionState)
                hideOverlay()
                if (!BreakActivity.isVisible) {
                    val breakIntent = Intent(this, BreakActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    }
                    runCatching { startActivity(breakIntent) }
                        .onFailure {
                            android.util.Log.w("OverlayService", "Unable to open break screen; keeping countdown overlay", it)
                            updateBreakOverlay(config)
                        }
                }
                return
            }
            hideOverlay()
            sessionState.isOnBreak = false
            sessionState.breakStartTime = 0L
            sessionState.breakEndWallTime = 0L
            sessionState.breakEndElapsedRealtime = 0L
            sessionState.breakBootCount = -1
            prefsHelper.saveSessionState(sessionState)
        }

        // Always enforce the latest configured cap, including changes made while
        // the monitoring service was already running.
        sessionState.maxSessions = config.maxSessionsDaily.coerceAtLeast(1)

        // The daily limit applies after the active break has expired.
        if (com.reelfocus.app.models.SessionLimitPolicy.isDailyLimitReached(
                sessionState.currentSession,
                sessionState.maxSessions,
                sessionState.sessionCompleted
            )
        ) {
            showDailyBlockScreen(packageName, config)
            return
        }

        // Initialize session on first run
        if (sessionState.sessionStartTime == 0L) {
            startNewSession(packageName, config)
            lastTimerUpdateTime = android.os.SystemClock.elapsedRealtime()
        }
        
        // Resume session if paused
        if (!sessionState.isActive) {
            // User decision: same session up to 60 seconds; longer gaps or
            // a reboot always start a fresh session.
            val startFresh = com.reelfocus.app.models.BootAwareTime.shouldStartFreshSession(
                lastActivityBootCount = sessionState.sessionBootCount,
                currentBootCount = currentBootCount(),
                lastActivityElapsedRealtimeMs = sessionState.lastActivityElapsedRealtime,
                nowElapsedRealtimeMs = android.os.SystemClock.elapsedRealtime()
            )
            if (startFresh) {
                if (sessionState.sessionCompleted) {
                    sessionState.currentSession++
                    sessionState.sessionCompleted = false
                }
                startNewSession(packageName, config)
            } else {
                sessionState.isActive = true
                sessionState.activeAppPackage = packageName
            }
            lastTimerUpdateTime = android.os.SystemClock.elapsedRealtime()
        }
        
        // Update limit when switching apps
        if (sessionState.activeAppPackage != packageName) {
            sessionState.activeAppPackage = packageName
            val monitoredApp = config.monitoredApps.find { it.packageName == packageName }
            val newLimitValue = if (config.isPerAppLimitEnabled)
                monitoredApp?.customLimitValue ?: config.defaultLimitValue
            else
                config.defaultLimitValue
            sessionState.limitValue = newLimitValue
            limitReached = false
        }
        
        // Show overlay once when app becomes active
        if (!isOverlayVisible) {
            showOverlay(config)
        }
    }
    
    private fun checkLimitReached(config: com.reelfocus.app.models.AppConfig) {
        if (limitReached) return
        
        val limitExceeded = if (sessionState.isInExtension) {
            // In extension: main limit in seconds + 5-minute flat extension
            val mainSessionLimit = sessionState.limitValue * 60
            val extensionLimit = mainSessionLimit + (5 * 60)
            sessionState.secondsElapsed >= extensionLimit
        } else {
            // Main session: check time limit in seconds
            val totalSecondsLimit = sessionState.limitValue * 60
            sessionState.secondsElapsed >= totalSecondsLimit
        }
        
        if (limitExceeded) {
            limitReached = true
            
            if (sessionState.isInExtension) {
                // Extension completed
                sessionState.sessionCompleted = true
                sessionState.isInExtension = false
            } else {
                // Main session completed
                sessionState.sessionCompleted = true
            }
            
            prefsHelper.saveSessionState(sessionState)
            recordSessionToHistory(completed = true)
            showInterruptScreen(config)
        }
    }
    
    private fun showInterruptScreen(config: com.reelfocus.app.models.AppConfig) {
        val appName = config.monitoredApps
            .find { it.packageName == sessionState.activeAppPackage }
            ?.appName ?: "App"
        
        // Bug-B FIX: use >= so the final session shows "Daily Limit Reached" directly
        // instead of offering "Start Next Session" which then immediately hits the block screen
        val dailyLimitReached = sessionState.currentSession >= sessionState.maxSessions
        // Bump the counter so a service restart doesn't re-allow the exhausted session
        if (dailyLimitReached) {
            sessionState.currentSession = sessionState.maxSessions + 1
            prefsHelper.saveSessionState(sessionState)
        }
        val isExtensionCompleted = sessionState.extensionUsed && !sessionState.isInExtension && sessionState.sessionCompleted
        
        val intent = Intent(this, InterruptActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(InterruptActivity.EXTRA_APP_NAME, appName)
            putExtra(InterruptActivity.EXTRA_LIMIT_VALUE, sessionState.limitValue)
            putExtra(InterruptActivity.EXTRA_CURRENT_SESSION, sessionState.currentSession)
            putExtra(InterruptActivity.EXTRA_MAX_SESSIONS, sessionState.maxSessions)
            putExtra(InterruptActivity.EXTRA_DAILY_LIMIT_REACHED, dailyLimitReached)
            putExtra(InterruptActivity.EXTRA_IS_EXTENSION_COMPLETED, isExtensionCompleted)
            putExtra(InterruptActivity.EXTRA_EXTENSION_USED, sessionState.extensionUsed)
        }
        startActivity(intent)
        
        hideOverlay()
        sessionState.isActive = false
        prefsHelper.saveSessionState(sessionState)
    }
    
    private fun showDailyBlockScreen(packageName: String, config: com.reelfocus.app.models.AppConfig) {
        val appName = config.monitoredApps
            .find { it.packageName == packageName }
            ?.appName ?: "App"

        // Persist exhaustion before attempting UI launch. Android may reject an
        // activity launch from a service; the next foreground event must still block.
        sessionState.currentSession = maxOf(sessionState.currentSession, sessionState.maxSessions + 1)
        sessionState.sessionCompleted = true
        sessionState.isActive = false
        currentMonitoredApp = packageName
        prefsHelper.saveSessionState(sessionState)
        hideOverlay()

        val intent = Intent(this, DailyBlockActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(DailyBlockActivity.EXTRA_APP_NAME, appName)
            putExtra(DailyBlockActivity.EXTRA_CURRENT_SESSION, sessionState.currentSession)
            putExtra(DailyBlockActivity.EXTRA_MAX_SESSIONS, sessionState.maxSessions)
        }
        runCatching { startActivity(intent) }
            .onFailure {
                android.util.Log.e("OverlayService", "Unable to open daily block screen", it)
                android.widget.Toast.makeText(
                    this,
                    "Today's focus sessions are complete. Return to Reel Focus to review your limit.",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
    }

    private fun handleExtend(reservationToken: String?) {
        val config = prefsHelper.loadConfig()
        val dayWasReset = prefsHelper.checkAndResetIfNewDay()
        val persistedState = prefsHelper.loadSessionState(config)

        // Duplicate or delayed intents cannot consume/refund another request's
        // allowance: only the exact outstanding reservation may be finalized.
        if (persistedState.isInExtension) {
            sessionState = persistedState
            return
        }
        if (dayWasReset || !persistedState.sessionCompleted || reservationToken.isNullOrBlank()) {
            sessionState = persistedState
            currentMonitoredApp = null
            limitReached = false
            reservationToken?.let { prefsHelper.refundDailyExtension(it) }
            return
        }
        if (!prefsHelper.finalizeDailyExtensionReservation(reservationToken)) {
            sessionState = persistedState
            return
        }

        sessionState = persistedState
        sessionState.extensionUsed = true
        sessionState.extensionsUsedCount = (sessionState.extensionsUsedCount + 1).coerceAtMost(
            com.reelfocus.app.models.DailyExtensionPolicy.MAX_PER_LOCAL_DAY
        )
        sessionState.isInExtension = true
        sessionState.sessionCompleted = false
        limitReached = false
        // Reset so extension completion can be recorded as the final entry.
        sessionRecordedForCurrentSession = false
        sessionState.isActive = true
        lastTimerUpdateTime = android.os.SystemClock.elapsedRealtime()
        prefsHelper.saveSessionState(sessionState)

        // Show overlay again
        showOverlay(config)
    }
    
    private fun handleNextSession() {
        val nextSessionConfig = prefsHelper.loadConfig()
        val dayWasReset = prefsHelper.checkAndResetIfNewDay()
        val persistedState = prefsHelper.loadSessionState(nextSessionConfig)
        sessionState = persistedState

        if (dayWasReset) {
            currentMonitoredApp = null
            limitReached = false
            return
        }

        // Accept only a genuinely completed session. The elapsed-time fallback
        // recovers sessions completed by older builds that did not persist the flag.
        val completedLimitSeconds = persistedState.limitValue.coerceAtLeast(1) * 60 +
            if (persistedState.isInExtension) 5 * 60 else 0
        val completionConfirmed = persistedState.sessionCompleted ||
            (persistedState.sessionStartTime > 0L &&
                persistedState.secondsElapsed >= completedLimitSeconds)
        if (!completionConfirmed) {
            android.util.Log.w("OverlayService", "Ignoring stale next-session action for an incomplete session")
            return
        }

        sessionState.maxSessions = nextSessionConfig.maxSessionsDaily.coerceAtLeast(1)
        if (!com.reelfocus.app.models.SessionLimitPolicy.canStartNextSession(
                sessionState.currentSession,
                sessionState.maxSessions,
                completionConfirmed
            )
        ) {
            // A stale/duplicate action must never bypass the daily cap.
            sessionState.currentSession = sessionState.maxSessions + 1
            sessionState.sessionCompleted = true
            sessionState.isActive = false
            prefsHelper.saveSessionState(sessionState)
            val blockedPackage = sessionState.activeAppPackage
                ?: currentMonitoredApp
                ?: nextSessionConfig.monitoredApps.firstOrNull { it.isEnabled }?.packageName
            if (blockedPackage != null) showDailyBlockScreen(blockedPackage, nextSessionConfig)
            return
        }

        // Start the next session exactly once. Clearing completion makes duplicate
        // ACTION_NEXT_SESSION intents harmless.
        sessionState.currentSession++
        sessionState.extensionUsed = false
        sessionState.extensionsUsedCount = 0
        sessionState.isInExtension = false
        sessionState.sessionCompleted = false
        sessionState.secondsElapsed = 0
        sessionState.sessionStartTime = System.currentTimeMillis()
        sessionState.sessionStartElapsedRealtime = android.os.SystemClock.elapsedRealtime()
        sessionState.lastActivityTime = sessionState.sessionStartTime
        sessionState.lastActivityElapsedRealtime = sessionState.sessionStartElapsedRealtime
        sessionState.sessionBootCount = currentBootCount()
        sessionState.activeAppPackage = null
        currentMonitoredApp = null
        sessionRecordedForCurrentSession = false
        limitReached = false
        sessionState.isActive = true
        lastTimerUpdateTime = android.os.SystemClock.elapsedRealtime()
        prefsHelper.saveSessionState(sessionState)
        showOverlay(nextSessionConfig)
    }

    private fun handleTakeBreak() {
        // Start 10-minute break
        sessionState.isOnBreak = true
        sessionState.breakStartTime = System.currentTimeMillis()
        sessionState.breakEndWallTime = sessionState.breakStartTime + 10 * 60 * 1000L
        sessionState.breakEndElapsedRealtime = android.os.SystemClock.elapsedRealtime() + 10 * 60 * 1000L
        sessionState.breakBootCount = currentBootCount()
        sessionState.isActive = false
        currentMonitoredApp = null
        prefsHelper.saveSessionState(sessionState)
        // Bug-C FIX: show break countdown overlay immediately
        val config = prefsHelper.loadConfig()
        if (!isOverlayVisible) showOverlay(config)
        overlayView?.updateBreakState(10 * 60)
    }
    
    private fun handleMonitoredAppInactive(config: com.reelfocus.app.models.AppConfig) {
        // App not in foreground → PAUSE timer
        if (sessionState.isActive) {
            sessionState.isActive = false
            sessionState.lastActivityTime = System.currentTimeMillis()
            sessionState.lastActivityElapsedRealtime = android.os.SystemClock.elapsedRealtime()
            prefsHelper.saveSessionState(sessionState)
        }
        
        // Hide overlay
        if (isOverlayVisible) {
            hideOverlay()
        }
    }
    
    private fun startNewSession(packageName: String, config: com.reelfocus.app.models.AppConfig) {
        val monitoredApp = config.monitoredApps.find { it.packageName == packageName }
        
        // BUG-001 FIX: reset service-level flag so limit is re-evaluated for the new session
        limitReached = false
        // Bug-A FIX: new session — allow history recording again
        sessionRecordedForCurrentSession = false

        sessionState.apply {
            activeAppPackage = packageName
            isActive = true
            secondsElapsed = 0
            sessionStartTime = System.currentTimeMillis()
            sessionStartElapsedRealtime = android.os.SystemClock.elapsedRealtime()
            lastActivityTime = System.currentTimeMillis()
            lastActivityElapsedRealtime = sessionStartElapsedRealtime
            sessionBootCount = currentBootCount()
            breakStartTime = 0L
            breakEndWallTime = 0L
            breakEndElapsedRealtime = 0L
            breakBootCount = -1
            limitValue = if (config.isPerAppLimitEnabled)
                monitoredApp?.customLimitValue ?: config.defaultLimitValue
            else
                config.defaultLimitValue
            maxSessions = config.maxSessionsDaily
            extensionUsed = false
            extensionsUsedCount = 0
            isInExtension = false
            sessionCompleted = false
            isOnBreak = false
        }
        
        prefsHelper.saveSessionState(sessionState)
    }
    
    /**
     * Bug-C FIX: Show / refresh the break countdown overlay.
     * Called every second while the monitored app is in the foreground during a break.
     * When the break timer expires this function hides the overlay automatically.
     */
    private fun updateBreakOverlay(config: com.reelfocus.app.models.AppConfig? = null) {
        val remainingMs = com.reelfocus.app.models.BootAwareTime.remainingDurationMs(
            sessionState.breakEndWallTime,
            System.currentTimeMillis(),
            10 * 60 * 1000L,
            deadlineElapsedRealtimeMs = sessionState.breakEndElapsedRealtime,
            deadlineBootCount = sessionState.breakBootCount,
            nowElapsedRealtimeMs = android.os.SystemClock.elapsedRealtime(),
            currentBootCount = currentBootCount()
        )
        val secondsRemaining = (remainingMs / 1000L).toInt()

        if (secondsRemaining <= 0) {
            // Break has silently expired — hide overlay; next monitoring tick handles resume
            if (isOverlayVisible) hideOverlay()
            return
        }

        if (!isOverlayVisible) {
            val cfg = config ?: prefsHelper.loadConfig()
            showOverlay(cfg)
        }
        overlayView?.updateBreakState(secondsRemaining)
    }

    private fun currentBootCount(): Int =
        android.provider.Settings.Global.getInt(
            contentResolver,
            android.provider.Settings.Global.BOOT_COUNT,
            0
        )

    private fun stopMonitoring() {
        monitorJob?.cancel()
        sessionState.isActive = false
        prefsHelper.saveSessionState(sessionState)
    }

    private fun maybeFireThresholdHaptic() {
        if (!hapticEnabled || sessionState.isOnBreak) {
            prevColorState = -1
            return
        }
        val totalSec = sessionState.limitValue * 60
        if (totalSec == 0) return
        val remaining = maxOf(0, totalSec - sessionState.secondsElapsed)
        val progress = remaining.toFloat() / totalSec
        val state = when {
            progress > 0.20f -> 0  // teal
            progress > 0.10f -> 1  // amber
            else             -> 2  // red
        }
        if (prevColorState != -1 && state != prevColorState) fireHaptic()
        prevColorState = state
    }

    private fun fireHaptic() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(android.os.VibrationEffect.createOneShot(25, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(25)
            }
        } catch (e: Exception) {
            // Vibrator unavailable on this device — ignore
        }
    }

    private fun showOverlay(config: com.reelfocus.app.models.AppConfig) {
        android.util.Log.d("OverlayService", "showOverlay called - isOverlayVisible=$isOverlayVisible")
        
        if (isOverlayVisible) {
            android.util.Log.d("OverlayService", "Overlay already visible, skipping")
            return
        }
        
        // Check overlay permission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (!android.provider.Settings.canDrawOverlays(this)) {
                android.util.Log.e("OverlayService", "Cannot draw overlays - permission not granted!")
                return
            }
        }
        android.util.Log.d("OverlayService", "Overlay permission granted, creating overlay view")

        val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutParams.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        // Position overlay from config
        layoutParams.gravity = when (config.overlayPosition) {
            OverlayPosition.TOP_LEFT -> android.view.Gravity.TOP or android.view.Gravity.START
            OverlayPosition.TOP_RIGHT -> android.view.Gravity.TOP or android.view.Gravity.END
            OverlayPosition.CENTER_RIGHT -> android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.END
            OverlayPosition.BOTTOM_LEFT -> android.view.Gravity.BOTTOM or android.view.Gravity.START
            OverlayPosition.BOTTOM_RIGHT -> android.view.Gravity.BOTTOM or android.view.Gravity.END
        }

        layoutParams.x = 40
        layoutParams.y = 120

        overlayView = com.reelfocus.app.ui.OverlayView(this, config.overlayTextSize, config.overlayStyle).apply {
            if (sessionState.isInExtension) {
                val extRemaining = maxOf(0, (sessionState.limitValue * 60 + 5 * 60) - sessionState.secondsElapsed)
                updateExtensionState(extRemaining)
            } else {
                updateState(
                    sessionState.secondsElapsed,
                    sessionState.limitValue,
                    sessionState.currentSession,
                    sessionState.maxSessions
                )
            }
        }

        try {
            windowManager?.addView(overlayView, layoutParams)
            isOverlayVisible = true
            android.util.Log.d("OverlayService", "Overlay view added successfully to WindowManager")
        } catch (e: android.view.WindowManager.BadTokenException) {
            android.util.Log.e("OverlayService", "Invalid window token - overlay permission may be revoked", e)
            isOverlayVisible = false
        } catch (e: IllegalStateException) {
            android.util.Log.e("OverlayService", "Illegal state when adding overlay view", e)
            isOverlayVisible = false
        } catch (e: SecurityException) {
            android.util.Log.e("OverlayService", "Security exception - missing overlay permission", e)
            isOverlayVisible = false
        }
    }

    private fun hideOverlay() {
        if (!isOverlayVisible) return
        
        overlayView?.let {
            try {
                windowManager?.removeView(it)
            } catch (e: Exception) {
                android.util.Log.e("OverlayService", "Error removing overlay view", e)
            }
            overlayView = null
        }
        isOverlayVisible = false
    }

    private fun updateOverlay() {
        if (sessionState.isInExtension) {
            // BUG-F01 FIX: extension countdown rather than frozen 0:00
            val extRemaining = maxOf(0, (sessionState.limitValue * 60 + 5 * 60) - sessionState.secondsElapsed)
            overlayView?.updateExtensionState(extRemaining)
        } else {
            overlayView?.updateState(
                sessionState.secondsElapsed,
                sessionState.limitValue,
                sessionState.currentSession,
                sessionState.maxSessions
            )
        }
    }

    private fun createNotification(): Notification {
        val openIntent = Intent(this, WellnessActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(this, 10, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val toggleAction = if (isMonitoringPaused) ACTION_RESUME else ACTION_PAUSE
        val toggleLabel = if (isMonitoringPaused) "Resume" else "Pause"
        val toggleIntent = PendingIntent.getService(this, 11,
            Intent(this, OverlayService::class.java).setAction(toggleAction),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(android.graphics.Color.rgb(198, 227, 107))
            .setContentTitle("Reel Focus is active")
            .setContentText(if (isMonitoringPaused) "Monitoring is paused" else "Watching for break time")
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                if (isMonitoringPaused) "Monitoring is paused. Resume when you're ready."
                else "Watching for break time. Selected app activity is checked on this device."
            ))
            .setContentIntent(openPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, toggleLabel, toggleIntent)
            .addAction(0, "Open Reel Focus", openPendingIntent)
            .build()
    }

    private fun updateForegroundNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, createNotification())
    }

    private fun showNotification(title: String, message: String) {
        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, notificationIntent,
            PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(message)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID + 1, notification)  // Use different ID than foreground
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Monitoring status",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows when Reel Focus is watching for breaks."
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }
    
    private fun recordSessionToHistory(
        completed: Boolean,
        endTimeMs: Long = System.currentTimeMillis()
    ) {
        // Bug-A FIX: one record per session lifetime — prevent double entry when user extends
        if (sessionRecordedForCurrentSession) return
        // Only record if session has meaningful duration (at least 10 seconds)
        if (sessionState.secondsElapsed < 10 || sessionState.sessionStartTime == 0L) return
        sessionRecordedForCurrentSession = true
        
        val config = prefsHelper.loadConfig()
        val monitoredApp = config.monitoredApps.find { it.packageName == sessionState.activeAppPackage }
        
        val session = SessionHistory(
            id = "focus-session-${sessionState.sessionStartTime}",
            appName = monitoredApp?.appName ?: "Unknown App",
            appPackage = sessionState.activeAppPackage ?: "",
            startTime = sessionState.sessionStartTime,
            endTime = endTimeMs,
            durationSeconds = sessionState.secondsElapsed,
            limitValue = sessionState.limitValue,
            extensionsUsed = sessionState.extensionsUsedCount,
            completed = completed,
            date = historyManager.getDateForTimestamp(sessionState.sessionStartTime)
        )
        
        historyManager.recordSession(session)
    }

    override fun onDestroy() {
        // Preserve a meaningful partial session before marking the service inactive.
        if (::sessionState.isInitialized && ::prefsHelper.isInitialized && ::historyManager.isInitialized &&
            (sessionState.isActive || sessionState.sessionCompleted) && sessionState.secondsElapsed >= 10) {
            recordSessionToHistory(completed = sessionState.sessionCompleted)
        }

        monitorJob?.cancel()
        monitorJob = null
        hideOverlay()
        if (::sessionState.isInitialized && ::prefsHelper.isInitialized) {
            sessionState.isActive = false
            prefsHelper.saveSessionState(sessionState)
        }
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }
}
