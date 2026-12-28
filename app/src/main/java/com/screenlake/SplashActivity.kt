package com.screenlake

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.screenlake.recorder.authentication.CloudAuthentication
import com.screenlake.recorder.services.WorkerStarter
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@AndroidEntryPoint
class SplashActivity : AppCompatActivity() {
    /** Duration of wait  */
    private val splashDisplayLengthMs = 2000L

    @Inject
    lateinit var cloudAuthentication: CloudAuthentication

    @Inject
    lateinit var workerStarter: WorkerStarter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContentView(R.layout.fragment_splash_screen)
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)

        workerStarter.invoke()
        cloudAuthentication.fetchCurrentAuthSession()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // If Android 12 or above, go directly to MainActivity
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        } else {
            // Show custom splash screen for pre-Android 12
            setContentView(R.layout.fragment_splash_screen)
            // Proceed to MainActivity after a delay
            runAfterVisibleDelay(splashDisplayLengthMs) {
                startActivity(Intent(this@SplashActivity, MainActivity::class.java))
                finish()
            }
        }
    }
}

/**
 * Runs [action] once this owner has stayed at least STARTED (visible) for [delayMs]. Leaving the
 * screen, for example pressing Home, cancels the wait, and it starts over when the screen is
 * visible again, so [action] never runs while the screen is in the background. [action] should
 * finish the screen; if it does not, it runs again each time the screen becomes visible.
 */
internal fun LifecycleOwner.runAfterVisibleDelay(delayMs: Long, action: () -> Unit): Job = lifecycleScope.launch {
    repeatOnLifecycle(Lifecycle.State.STARTED) {
        delay(delayMs)
        action()
    }
}
