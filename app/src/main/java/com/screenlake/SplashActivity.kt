package com.screenlake

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.lifecycleScope
import com.screenlake.recorder.authentication.CloudAuthentication
import com.screenlake.recorder.services.WorkerStarter
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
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
            lifecycleScope.launch {
                delay(splashDisplayLengthMs)
                startActivity(Intent(this@SplashActivity, MainActivity::class.java))
                finish()
            }
        }
    }
}
