package com.reelfocus.app

import androidx.activity.enableEdgeToEdge

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.activity.addCallback
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.view.View
import androidx.appcompat.app.AppCompatActivity

// M-05: Daily Blocking Manager - Shows when max daily sessions exceeded
class DailyBlockActivity : AppCompatActivity() {

    private var orbDriftAnimator: ValueAnimator? = null
    private var orbRingAnimator: ObjectAnimator? = null

    companion object {
        const val EXTRA_APP_NAME = "app_name"
        const val EXTRA_CURRENT_SESSION = "current_session"
        const val EXTRA_MAX_SESSIONS = "max_sessions"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_daily_block)
        applyLegacySystemInsets()
        com.reelfocus.app.ui.CalmMotion.revealScreen(findViewById(android.R.id.content))

        // BUG-015 FIX: use OnBackPressedDispatcher instead of deprecated onBackPressed()
        onBackPressedDispatcher.addCallback(this) {
            startActivity(Intent(this@DailyBlockActivity, WellnessActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP
            })
            finish()
        }

        val appName = intent.getStringExtra(EXTRA_APP_NAME) ?: "App"
        val currentSession = intent.getIntExtra(EXTRA_CURRENT_SESSION, 1)
        val maxSessions = intent.getIntExtra(EXTRA_MAX_SESSIONS, 5).coerceAtLeast(1)
        val completedSessions = com.reelfocus.app.models.SessionLimitPolicy
            .displayedCompletedSessions(currentSession, maxSessions)

        val titleText = findViewById<TextView>(R.id.block_title)
        val messageText = findViewById<TextView>(R.id.block_message)
        val sessionInfo = findViewById<TextView>(R.id.block_session_info)
        val homeButton = findViewById<Button>(R.id.home_button)
        val settingsButton = findViewById<Button>(R.id.open_settings_button)

        titleText.text = "Your focus time is complete"
        
        messageText.text = "You've reached the sessions you planned for $appName today.\n\n" +
                "Your allowance gently resets at midnight. Take the rest of today at your own pace."
        
        sessionInfo.text = "Sessions today: $completedSessions of $maxSessions"

        homeButton.setOnClickListener {
            startActivity(Intent(this, WellnessActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP
            })
            finish()
        }

        settingsButton.setOnClickListener {
            // Return to the current app navigation; settings now lives inside Today.
            val settingsIntent = Intent(this, WellnessActivity::class.java).putExtra("open_focus_controls", true)
            startActivity(settingsIntent)
            finish()
        }
    }

    override fun onStart() {
        super.onStart()
        startOrbAnimation()
    }

    private fun startOrbAnimation() {
        val halo = findViewById<View>(R.id.block_orb_halo)
        val ring = findViewById<View>(R.id.block_orb_ring)
        val density = resources.displayMetrics.density
        orbDriftAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 3200L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener { animator ->
                val phase = (animator.animatedValue as Float) * (Math.PI * 2.0)
                halo.translationX = (27f + kotlin.math.sin(phase).toFloat() * 13f) * density
                halo.translationY = (-20f + kotlin.math.cos(phase).toFloat() * 10f) * density
                val scale = 0.94f + ((kotlin.math.sin(phase) + 1.0) * 0.04).toFloat()
                halo.scaleX = scale
                halo.scaleY = scale
                halo.alpha = 0.72f + ((kotlin.math.cos(phase) + 1.0) * 0.12).toFloat()
            }
            start()
        }
        orbRingAnimator = ObjectAnimator.ofFloat(ring, View.ROTATION, 0f, 360f).apply {
            duration = 7200L
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    override fun onStop() {
        orbDriftAnimator?.cancel()
        orbDriftAnimator = null
        orbRingAnimator?.cancel()
        orbRingAnimator = null
        super.onStop()
    }

    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        super.onBackPressed() // handled by dispatcher callback above
    }
}
