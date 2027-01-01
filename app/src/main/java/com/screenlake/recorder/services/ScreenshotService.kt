package com.screenlake.recorder.services

import android.R
import android.app.Activity
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.CountDownTimer
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.googlecode.tesseract.android.TessBaseAPI
import com.screenlake.MainActivity
import com.screenlake.data.database.ScreenshotState
import com.screenlake.data.database.entity.ScreenshotEntity
import com.screenlake.data.database.entity.SessionTempEntity
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.model.AppInfo
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.data.repository.ParticipantDataGate
import com.screenlake.data.repository.RestrictedAppRepository
import com.screenlake.data.repository.ScreenshotRepository
import com.screenlake.data.repository.SessionRepository
import com.screenlake.data.repository.SettingsRepository
import com.screenlake.data.repository.UserRepository
import com.screenlake.di.ApplicationScope
import com.screenlake.di.IoDispatcher
import com.screenlake.recorder.constants.CaptureSettings
import com.screenlake.recorder.constants.ConstantSettings.ACTION_PAUSE_SERVICE
import com.screenlake.recorder.constants.ConstantSettings.ACTION_STOP_SERVICE
import com.screenlake.recorder.constants.ConstantSettings.SCREENSHOT_MAPPING
import com.screenlake.recorder.constants.ResearchConfig
import com.screenlake.recorder.ocr.Assets
import com.screenlake.recorder.ocr.Recognize
import com.screenlake.recorder.screenshot.ScreenCollectorSvc
import com.screenlake.recorder.services.util.ScreenshotData
import com.screenlake.recorder.utilities.BaseUtility.getForegroundTaskPackageName
import com.screenlake.recorder.utilities.ScreenshotBitmap
import com.screenlake.recorder.utilities.TimeUtility
import com.screenlake.recorder.utilities.record
import com.screenlake.recorder.viewmodels.WorkerProgressManager
import dagger.hilt.android.AndroidEntryPoint
import jakarta.inject.Inject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Collections
import java.util.Date
import java.util.HashSet
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.collections.chunked
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import timber.log.Timber

@AndroidEntryPoint
class ScreenshotService :
    Service(),
    ScreenStateReceiver.ScreenStateCallback {
    companion object {

        val framesPerSecondConst: Double get() = ResearchConfig.ACTIVE_PRESET.fps
        const val NOTIFICATION_ID = 1337
        const val CHANNEL_ID = "screenshot_service_channel"
        const val INTERRUPTION_CHANNEL_ID = "screen_sharing_interruption_v2"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"

        /** Time between screenshots, from the study's capture preset. */
        val SCREENSHOT_INTERVAL_MS: Long = ResearchConfig.ACTIVE_PRESET.intervalMs
        const val RESTART_NOTIFICATION_ID = 1338
        private const val MAX_RETRY_ATTEMPTS = 3
        private const val SCREENSHOT_TIMEOUT_MS = 5000L // 5 seconds timeout for screenshot operations
        private const val ERROR_NOTIFICATION_ID = 1339
        private const val SCREEN_UNLOCK_PROBE_DELAY_MS = 500L
        private const val MAX_SCREEN_UNLOCK_PROBES = 10
        private val CONSENT_REQUIRED_STATES = setOf(
            ProjectionInterruptionState.CONSENT_REQUIRED,
            ProjectionInterruptionState.SCREEN_LOCKED_CONSENT_REQUIRED
        )

        // Action for restarting media projection
        const val ACTION_RESTART_PROJECTION = "com.example.screenshotapp.RESTART_PROJECTION"
        const val ACTION_REQUEST_MEDIA_PROJECTION = "ACTION_REQUEST_MEDIA_PROJECTION"
        const val ACTION_RESUME_SERVICE = "ACTION_RESUME_SERVICE"

        /**
         * Extra on ACTION_STOP_SERVICE set when the Stop is part of a sign-out. The user record is
         * deleted right after, so the Stop must not run OCR (it reads that record, and deletes a
         * screenshot when the read fails) or queue an upload under a missing identity.
         */
        const val EXTRA_SIGN_OUT = "EXTRA_SIGN_OUT"
        const val ACTION_MEDIA_PROJECTION_DENIED = "ACTION_MEDIA_PROJECTION_DENIED"
        private const val PREFS_NAME = "screenshot_service_state"
        private const val PREF_PENDING_MEDIA_PROJECTION_REQUEST = "pending_media_projection_request"

        private const val TAG = "OcrWorker"
        private const val BATCH_SIZE = 10 // Number of images to process per batch
        private const val OCR_IMAGE_THRESHOLD = 5 // Minimum number of images to trigger OCR
        private const val OCR_FETCH_BATCH_SIZE = 100

        fun isMediaProjectionRequestPending(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREF_PENDING_MEDIA_PROJECTION_REQUEST, false)

        fun markMediaProjectionRequestPending(context: Context) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_PENDING_MEDIA_PROJECTION_REQUEST, true)
                .apply()
        }

        fun clearMediaProjectionRequest(context: Context) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_PENDING_MEDIA_PROJECTION_REQUEST, false)
                .apply()
        }
    }

    private var imagesProduced = 0
    private var countDownTimer: CountDownTimer? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handler: Handler? = null
    private var handlerThread: Thread? = null
    private var width = 0
    private var height = 0
    private var density = 0
    private var isScreenLocked = AtomicBoolean(false)
    private var screenStateReceiver: ScreenStateReceiver? = null
    private var shutdownReceiver: BootReceiver? = null
    private var consecutiveErrors = AtomicInteger(0)
    private var suppressNextProjectionStopPrompt = AtomicBoolean(false)
    private var suppressNextVirtualDisplayStop = AtomicBoolean(false)
    private var isResettingCapture = AtomicBoolean(false)
    private val interruptionSessionFinalized = AtomicBoolean(false)
    private val projectionStateLock = Any()
    private var currentProjectionState = ProjectionInterruptionState.IDLE
    private val projectionPromptHandler = Handler(Looper.getMainLooper())
    private var screenUnlockProbe: Runnable? = null
    var moveForward = true
    private var screenshotJob: Job? = null

    // Marker rows and screenshot rows still being written; segmentation (and the OCR run that
    // follows) waits for them so they get a segment (the zip queries need one) in the same pass.
    private val pendingRowWrites: MutableList<Job> = Collections.synchronizedList(mutableListOf())
    private var ocrJob: Job? = null
    private val ocrLock = Any()
    var ocrSubmitted = false
    private var captureThread: Thread? = null
    private var threadLooper: Looper? = null
    var mHandler: Handler? = null
    var processedCount = 0

    // Create an exception handler for coroutines
    private val errorHandler = CoroutineExceptionHandler { _, exception ->
        if (exception !is CancellationException) {
            Timber.e(exception, "Coroutine error: ${exception.message}")
            handleScreenshotError(exception as Exception)
        }
    }

    private val coroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob() + errorHandler)

    @Inject
    lateinit var userRepository: UserRepository

    @Inject
    lateinit var restrictedAppRepository: RestrictedAppRepository

    @Inject
    lateinit var screenshotRepository: ScreenshotRepository

    @Inject
    lateinit var sessionRepository: SessionRepository

    @Inject
    lateinit var logRepository: LogRepository

    @Inject
    lateinit var captureState: CaptureStateRepository

    @Inject
    lateinit var participantData: ParticipantDataGate

    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var screenCollectorSvc: ScreenCollectorSvc

    @Inject
    lateinit var recognize: Recognize

    // Process-wide scope for work that must finish even after this service is destroyed,
    // such as the log and session writes in onDestroy. Not cancelled with coroutineScope.
    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    var currentAppInUse = AppInfo()

    // Store media projection data for later restart
    private var resultCode: Int = Activity.RESULT_CANCELED
    private var resultData: Intent? = null

    // Prevents multiple concurrent code paths from each posting a restart notification.
    // Reset when a fresh consent token is successfully consumed in setupMediaProjection().
    private var restartNotificationShown = false

    // True once a Stop has saved this instance's session and is ending the service, so
    // onDestroy does not save the same session a second time.
    private var sessionSavedByUserStop = false

    // Whether the last Stop's session row was saved. Set right after the insert, so a failure
    // later in the Stop (segmentation) never leads onDestroy to save the same session twice.
    @Volatile
    private var stopSessionPersisted = false

    // The accessibility-only startup coroutine. A Stop cancels it, so a start that was still
    // running cannot set the recording expectation again after the Stop cleared it.
    private var startupJob: Job? = null

    // The running Stop, so a second Stop can wait for it instead of saving the session again.
    private var stopJob: Job? = null

    /** A Stop was requested and no start has come since: no new OCR work starts. */
    @Volatile
    private var stopRequested = false

    /**
     * Launches something that writes capture data (screenshot, marker, session or segment rows,
     * OCR, the capture loop itself) in [scope], counted in [CaptureStateRepository.captureIdle]
     * from now until it ends, cancelled included. Every such write the service launches goes
     * through here, including those on the app scope that outlive the service. Log rows do not:
     * they are not research data and a sign-out does not delete them.
     */
    private fun trackedCaptureWrite(
        context: kotlin.coroutines.CoroutineContext = kotlin.coroutines.EmptyCoroutineContext,
        scope: CoroutineScope = coroutineScope,
        block: suspend CoroutineScope.() -> Unit
    ): Job {
        captureState.beginCaptureWrite()
        return scope.launch(context, block = block).also { job ->
            job.invokeOnCompletion { captureState.endCaptureWrite() }
        }
    }

    // Makes "mark recording expected" (a start) and "clear it" (a Stop) mutually exclusive, with a
    // counter that tells a start whether a Stop has happened since it began.
    private val expectationLock = Any()

    @Volatile
    private var stopGeneration = 0

    // Guards starting the capture loop, which assigns screenshotJob from inside its own
    // coroutine. captureLoopStarter is that coroutine, so a second call can tell a loop is starting.
    private val captureLoopLock = Any()
    private var captureLoopStarter: Job? = null

    // Completed once a Stop has saved the session it is ending. A start that arrives before then
    // waits on it, so new capture cannot begin under the session being saved as USER_STOP.
    @Volatile
    private var stopSaveGate: CompletableDeferred<Unit>? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        RecordingState.serviceAliveInProcess = true
        captureState.onCaptureServiceCreated()
        try {
            createNotificationChannel()
            startForeground()

            // Get screen metrics with error handling
            try {
                val metrics = DisplayMetrics()
                val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
                windowManager.defaultDisplay.getMetrics(metrics)
                width = metrics.widthPixels
                height = metrics.heightPixels
                density = metrics.densityDpi
            } catch (e: Exception) {
                Timber.e(e, "Error getting display metrics")
                // Use default values if metrics cannot be obtained
                width = 1080
                height = 1920
                density = 240
            }

            if (captureState.consumeKeepValuesOnNextCreate()) {
                // The previous instance ended on a Stop, and nothing ran while the service was gone
                // to rearm the screen-off gate that only ACTION_USER_PRESENT sets (an unlock while
                // no service existed never reached it). Upload settings and other companion
                // values are kept.
                captureState.postScreenOffGateArmed(true)
                startNewSessionIfStopped()
            } else {
                captureState.postInitialScreenAndOcrFlags()
                captureState.setUserRestrictedAppNames(emptySet())
                captureState.resetSettings(SCREENSHOT_MAPPING[framesPerSecondConst])
                captureState.postInitialRunState()
                captureState.resetCapturedThisRun()
            }

            // Follow the participant's choice for this service's lifetime. A save from the Stats
            // screen reaches the capture loop, and an older read cannot overwrite a newer choice.
            coroutineScope.launch {
                settingsRepository.batteryOptimizationDisabled
                    .catch { (it as? Exception)?.record() }
                    .collect { captureState.setOptimizeUploads(it) }
            }

            // Register screen state receiver
            screenStateReceiver = ScreenStateReceiver(this, captureState)
            screenStateReceiver?.register(this)

            // Log POWER_OFF; shutdown is not delivered to the manifest-registered BootReceiver.
            shutdownReceiver = BootReceiver().also { receiver ->
                val filter = IntentFilter().apply { BootReceiver.RUNTIME_ACTIONS.forEach(::addAction) }
                ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            }
        } catch (e: Exception) {
            Timber.e(e, "Error in onCreate")
            stopSelf()
        }
    }

    private fun pauseRecordingForMinutes() {
        if (captureState.isRunning == true && captureState.isPaused!!) {
            countDownTimer = object : CountDownTimer(captureState.pauseTiming!!, 1000) {

                override fun onTick(millisUntilFinished: Long) {
                    if (captureState.isPaused == false) {
                        handleResumeService()
                    } else {
                        captureState.postPausedTimer(
                            getString(
                                com.screenlake.R.string.pause_resuming_in,
                                TimeUnit.MILLISECONDS.toMinutes(millisUntilFinished),
                                TimeUnit.MILLISECONDS.toSeconds(millisUntilFinished) -
                                    TimeUnit.MINUTES.toSeconds(TimeUnit.MILLISECONDS.toMinutes(millisUntilFinished))
                            )
                        )
                    }
                }

                override fun onFinish() {
                    handleResumeService()
                }
            }

            countDownTimer?.start()
        } else if (captureState.isPaused != null && !captureState.isPaused!!) {
            countDownTimer?.cancel()
            captureState.postPausedTimer("")
            captureState.postPaused(false)
        }
    }

    private fun handlePauseService() {
        val wasPaused = captureState.isPaused == true
        captureState.setPaused(true)
        transitionProjectionState(ProjectionInterruptionState.USER_PAUSED, "user_pause")
        if (captureState.isRunning == true && !wasPaused) {
            logScreenshotState(ScreenshotState.PAUSE_START)
        }
        pauseRecordingForMinutes()
        Timber.d("Service paused")
    }

    private fun handleResumeService() {
        if (captureState.isPaused != true) return

        countDownTimer?.cancel()
        countDownTimer = null
        captureState.setPaused(false)
        transitionProjectionState(
            if (mediaProjection != null && virtualDisplay != null) {
                ProjectionInterruptionState.CAPTURING
            } else {
                ProjectionInterruptionState.CONSENT_REQUIRED
            },
            "user_resume"
        )
        captureState.setPausedTimer(getString(com.screenlake.R.string.recording))

        logScreenshotState(ScreenshotState.PAUSE_END)
        resetCapturing()
    }

    /** This instance accepted a start command (so it may have captured). */
    private var startAccepted = false

    /** This instance was started only to be refused: nothing was captured, so nothing to save. */
    private var refusedColdStart = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            // Nothing starts or resumes during an account change (a sign-out deleting the data,
            // say) or while a sign-out is unfinished: its writes could land after the cleanup.
            if (intent?.action != ACTION_STOP_SERVICE &&
                (participantData.changing.value || AccountRepository.isSignOutUnfinished(this))
            ) {
                Timber.tag(TAG).w("Not starting: an account change or sign-out is in progress.")
                // A refused cold start never captured: onDestroy must not save a session for it.
                if (!startAccepted) refusedColdStart = true
                stopSelf(startId)
                return START_NOT_STICKY
            }
            startAccepted = true
            if (intent != null) {
                when (intent.action) {
                    ACTION_STOP_SERVICE -> handleStop(startId, intent.getBooleanExtra(EXTRA_SIGN_OUT, false))

                    ACTION_PAUSE_SERVICE -> handlePauseService()

                    ACTION_RESUME_SERVICE -> handleResumeService()

                    ACTION_MEDIA_PROJECTION_DENIED -> {
                        markMediaProjectionRequestPending(this)
                        logProjectionPromptEvent("result=denied")
                        // The notification that opened the consent flow is auto-cancelled by
                        // Android, but restartNotificationShown still remembers it. Reset both
                        // sides before reposting so a denial always leaves an obvious action.
                        cancelProjectionStoppedNotification()
                        showProjectionStoppedNotification()
                        logProjectionPromptEvent("visibility=notification_reposted_after_denial")
                    }

                    ACTION_RESTART_PROJECTION -> {
                        if (!ResearchConfig.SCREENSHOTS_ENABLED) {
                            startAccessibilityOnlyCapture()
                            return START_NOT_STICKY
                        }
                        Timber.d("Restarting media projection")
                        val newResultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                        val newData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(EXTRA_DATA)
                        }

                        if (newResultCode != Activity.RESULT_CANCELED && newData != null) {
                            resultCode = newResultCode
                            resultData = newData
                            setupMediaProjection(newResultCode, newData)
                        } else {
                            Timber.e("Permission screensharing denied by user.")
                        }

                        // Does nothing unless the projection was set up above.
                        startCapturing()
                    }

                    else -> {
                        if (!ResearchConfig.SCREENSHOTS_ENABLED) {
                            startAccessibilityOnlyCapture()
                            return START_NOT_STICKY
                        }
                        val newResultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                        val newData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(EXTRA_DATA)
                        }

                        if (newResultCode != Activity.RESULT_CANCELED && newData != null) {
                            resultCode = newResultCode
                            resultData = newData
                            setupMediaProjection(newResultCode, newData)
                        } else {
                            appScope.launch(ioDispatcher) {
                                logRepository.saveLog(
                                    "MEDIA_PROJECTION",
                                    "Permission denied for initial start"
                                )
                            }
                            Timber.e("Permission screensharing denied for initial start")
                        }

                        // Does nothing unless the projection was set up above.
                        startCapturing()
                    }
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "Error in onStartCommand")
            appScope.launch(ioDispatcher) {
                logRepository.saveLog("MEDIA_PROJECTION", "${e.message} -> ${e.stackTrace}")
            }
            showErrorNotification(
                getString(com.screenlake.R.string.notif_error_service_start_title),
                getString(com.screenlake.R.string.notif_error_service_start_text, e.message.orEmpty())
            )
        }
        return START_NOT_STICKY
    }

    private fun screenshotIntervalText(): String {
        val seconds = (SCREENSHOT_INTERVAL_MS / 1000).toInt()
        return resources.getQuantityString(
            com.screenlake.R.plurals.taking_screenshots_every_n_seconds,
            seconds,
            seconds
        )
    }

    private fun startForeground() {
        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            PendingIntent.FLAG_IMMUTABLE
        )

        val screenshotsEnabled = ResearchConfig.SCREENSHOTS_ENABLED
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(
                if (screenshotsEnabled) {
                    getString(com.screenlake.R.string.notif_screenshot_service_title)
                } else {
                    getString(com.screenlake.R.string.accessibility_only_service_title)
                }
            )
            .setContentText(
                if (screenshotsEnabled) {
                    screenshotIntervalText()
                } else {
                    getString(com.screenlake.R.string.accessibility_only_notification_text)
                }
            )
            .setSmallIcon(com.screenlake.R.drawable.logo_just_square_small)
            .setContentIntent(pendingIntent)
            .build()

        try {
            val type = CaptureSettings.foregroundServiceType(Build.VERSION.SDK_INT, screenshotsEnabled)
            if (type != null) {
                startForeground(NOTIFICATION_ID, notification, type)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Timber.e(e, "Error starting foreground service")
            appScope.launch(ioDispatcher) {
                logRepository.saveLog("MEDIA_PROJECTION", "${e.message} -> ${e.stackTrace}")
            }
            // Fallback to starting foreground without type
            try {
                if (!screenshotsEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    // The retry uses the same specialUse type, so this only covers transient
                    // failures on API 34+; an untyped start would use the manifest types, which
                    // include mediaProjection and need screen sharing consent.
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            } catch (e2: Exception) {
                Timber.e(e2, "Critical error starting foreground service")
                appScope.launch(ioDispatcher) {
                    logRepository.saveLog("MEDIA_PROJECTION", "${e.message} -> ${e.stackTrace}")
                }
                stopSelf()
            }
        }
    }

    private fun setupMediaProjection(resultCode: Int, data: Intent) {
        if (mediaProjection != null) {
            Timber.w("setupMediaProjection: projection already active, ignoring duplicate call")
            captureState.endProjectionPrompt()
            return
        }
        // Fresh consent token received — allow the restart notification to be shown again
        // if projection is lost in this new session.
        restartNotificationShown = false
        interruptionSessionFinalized.set(false)
        RecordingState.markStarted(this)
        transitionProjectionState(ProjectionInterruptionState.STARTING, "fresh_consent_received")
        try {
            val mediaProjectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // On API 34+, the consent token is single-use. This call consumes it permanently.
                // Any subsequent call with the same token will throw SecurityException or return null.
                Timber.d("setupMediaProjection: consuming single-use token (API 34+)")
            }
            mediaProjection = mediaProjectionManager.getMediaProjection(resultCode, data)

            if (mediaProjection == null) {
                Timber.e("Media projection is null after getMediaProjection")
                captureState.endProjectionPrompt()
                showErrorNotification(
                    getString(com.screenlake.R.string.notif_error_generic_title),
                    getString(com.screenlake.R.string.notif_error_media_projection_null)
                )
                transitionProjectionState(ProjectionInterruptionState.ERROR, "get_media_projection_returned_null")
                return
            }

            mediaProjection?.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        Timber.d("MediaProjection.Callback.onStop() fired")

                        val stopWasRequestedByApp = suppressNextProjectionStopPrompt.getAndSet(false)
                        val locked = isScreenLocked.get() || isDeviceCurrentlyLocked()
                        if (!stopWasRequestedByApp) {
                            transitionProjectionState(
                                if (locked) {
                                    ProjectionInterruptionState.SCREEN_LOCKED_CONSENT_REQUIRED
                                } else {
                                    ProjectionInterruptionState.CONSENT_REQUIRED
                                },
                                "media_projection_on_stop"
                            )
                            markMediaProjectionRequestPending(this@ScreenshotService)
                            showProjectionStoppedNotificationWhenAppropriate("media_projection_stopped")
                            finalizeInterruptionSession(
                                if (locked) {
                                    "SCREEN_OFF_MEDIA_PROJECTION_REVOKED"
                                } else {
                                    "MEDIA_PROJECTION_REVOKED"
                                }
                            )
                        }

                        releaseProjectionResources()
                    }
                },
                Handler(Looper.getMainLooper())
            )
        } catch (e: Exception) {
            Timber.e(e, "Error setting up media projection")
            captureState.endProjectionPrompt()
            appScope.launch(ioDispatcher) {
                logRepository.saveLog("MEDIA_PROJECTION", "${e.message} -> ${e.stackTrace}")
            }
            showErrorNotification(
                getString(com.screenlake.R.string.notif_error_setup_title),
                getString(com.screenlake.R.string.notif_error_setup_text, e.message.orEmpty())
            )
            transitionProjectionState(ProjectionInterruptionState.ERROR, "setup_media_projection_exception")
        }
    }

    private fun showProjectionStoppedNotification() {
        if (restartNotificationShown) return
        restartNotificationShown = true
        try {
            // Create a notification to inform the user that projection stopped
            val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

            val notification = NotificationCompat.Builder(this, INTERRUPTION_CHANNEL_ID)
                .setContentTitle(getString(com.screenlake.R.string.notif_recording_paused_title))
                .setContentText(getString(com.screenlake.R.string.notif_recording_stopped_text))
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ERROR)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setSmallIcon(com.screenlake.R.drawable.logo_just_square_small)
                .setContentIntent(NotificationHelper(this).getMainActivityPendingIntent())
                .setAutoCancel(true)
                .setOngoing(false)
                .setOnlyAlertOnce(true)
                .build()

            notificationManager.notify(RESTART_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            appScope.launch(ioDispatcher) {
                logRepository.saveLog("PROJECTION_NOTIFICATION", "${e.message} -> ${e.stackTrace}")
            }
            Timber.e(e, "Error showing projection stopped notification")
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = getString(com.screenlake.R.string.notif_screenshot_service_title)
            val description = getString(com.screenlake.R.string.notif_screenshot_channel_description)
            val importance = NotificationManager.IMPORTANCE_HIGH
            val channel = NotificationChannel(CHANNEL_ID, name, importance).apply {
                this.description = description
            }
            val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)

            val interruptionChannel = NotificationChannel(
                INTERRUPTION_CHANNEL_ID,
                getString(com.screenlake.R.string.notif_interruption_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                this.description = getString(com.screenlake.R.string.notif_interruption_channel_description)
                enableVibration(true)
            }
            notificationManager.createNotificationChannel(interruptionChannel)
        }
    }

    private fun showErrorNotification(title: String, message: String) {
        try {
            val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

            val notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setSmallIcon(R.drawable.stat_notify_error)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()

            notificationManager.notify(ERROR_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Timber.e(e, "Error showing error notification")
            appScope.launch(ioDispatcher) {
                logRepository.saveLog("PROJECTION_NOTIFICATION", "${e.message} -> ${e.stackTrace}")
            }
        }
    }

    private fun startCapturing() {
        // While a Stop is still saving, isRunning has not gone false yet, but the Stop is about to
        // cancel capture. Do not treat this start as a duplicate and drop it; it waits below.
        if (
            !isStopPending() &&
            captureState.isRunning == true &&
            virtualDisplay != null &&
            imageReader != null
        ) {
            return
        }

        // Reset consecutive errors counter
        consecutiveErrors.set(0)

        coroutineScope.launch {
            try {
                stopSaveGate?.await()
                startNewSessionIfStopped()
                // Check if screen is currently locked
                val keyguardManager = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
                isScreenLocked.set(keyguardManager.isKeyguardLocked)

                val virtualDisplayReady = withContext(Dispatchers.Main) {
                    // Setup virtual display on main thread (MediaProjection requires main thread)
                    if (!setupVirtualDisplay()) {
                        Timber.e("Failed to set up virtual display (Screensharing not enabled)")
                        // Let the participant retry consent instead of leaving the gate closed.
                        captureState.endProjectionPrompt()
                        false
                    } else {
                        // A new consent token is only recovered after its virtual display starts.
                        captureState.setRunning(true)
                        transitionProjectionState(ProjectionInterruptionState.CAPTURING, "virtual_display_started")
                        clearMediaProjectionRequest(this@ScreenshotService)
                        captureState.endProjectionPrompt()
                        cancelProjectionStoppedNotification()
                        logProjectionPromptEvent("result=granted;capture=started")
                        true
                    }
                }

                if (!virtualDisplayReady) return@launch

                loadStudyDataAndStartLoop()
            } catch (e: CancellationException) {
                // The service ended while this start was running; not a capture error.
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Error in startCapturing")
                showErrorNotification(
                    getString(com.screenlake.R.string.notif_error_capture_title),
                    getString(com.screenlake.R.string.notif_error_capture_text, e.message.orEmpty())
                )
                stopCapturing()
            }
        }
    }

    /** Loads the app list and participant, then starts the periodic screenshot loop. */
    private suspend fun loadStudyDataAndStartLoop() {
        try {
            val allApps = withContext(Dispatchers.Default) {
                try {
                    restrictedAppRepository.getAllApps()
                } catch (e: Exception) {
                    Timber.e(e, "Error fetching apps")
                    emptyList()
                }
            }

            val restricted = allApps.filter { it.isUserRestricted }.map { it.appName }.toHashSet()
            captureState.setUserRestrictedAppNames(restricted)

            captureState.setAppNamesByPackage(allApps.associate { it.packageName to it.appName })

            val loadedUser = withContext(Dispatchers.Default) {
                try {
                    userRepository.getUser()
                } catch (e: Exception) {
                    Timber.e(e, "Error fetching user")
                    UserEntity() // Fallback to empty user
                }
            }
            captureState.setUser(loadedUser)

            if (screenshotJob?.isActive != true) {
                startProcessingWithRestarts()
            }
        } catch (e: CancellationException) {
            // A Stop or the service ending cancelled this start; not an error to log.
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Error loading initial data with timeout")
            appScope.launch(ioDispatcher) {
                logRepository.saveLog("START_CAPTURE", "${e.message} -> ${e.stackTrace}")
            }
            // Continue anyway, will use empty data
        }
    }

    /**
     * Handles a Stop: saves the session, finishes OCR when screenshots are on, and ends the service.
     * A Stop that arrives while an earlier one is still finishing (for example a sign-out during
     * the OCR) does not save the session again, which would add a second row under the same session
     * id. It waits for the earlier Stop and then ends the service, which the earlier Stop could not
     * do because this newer start command had been delivered.
     */
    private fun handleStop(startId: Int, signOut: Boolean) {
        // A start that is still running must not mark recording as expected again after this Stop
        // clears it. Starts that arrive later are not affected.
        startupJob?.cancel()
        // Stop the pause countdown first so it cannot end the pause mid-save.
        countDownTimer?.cancel()
        countDownTimer = null
        // Under the same lock a start uses to mark recording expected, so the two cannot
        // interleave: a start either marks before this Stop clears it, or sees the new generation
        // and does not mark at all.
        synchronized(expectationLock) {
            stopGeneration++
            RecordingState.markStoppedIntentionally(this)
        }
        stopRequested = true
        // A stopped study needs no screen sharing consent.
        clearMediaProjectionRequest(this)
        cancelProjectionStoppedNotification()

        val previousStop = stopJob
        // Only coalesce with a Stop for the same recording. Once that Stop has saved its session
        // (stoppedSessionId is set until a start begins a new one), a null id means a Record has
        // since begun a new session, which this Stop must stop and save itself.
        val newSessionSinceStop = stopSaveGate?.isCompleted == true && captureState.stoppedSessionId == null
        if (previousStop?.isActive == true && !newSessionSinceStop) {
            stopJob = coroutineScope.launch {
                previousStop.join()
                withContext(Dispatchers.Main) { finishStop(startId) }
            }
            return
        }

        val saveGate = CompletableDeferred<Unit>()
        stopSaveGate = saveGate
        stopSessionPersisted = false
        stopJob = trackedCaptureWrite {
            try {
                // Stop capture first and let every row it was writing land, so the
                // segmentation below runs once over the final rows. Segmenting again
                // later would rebuild the whole session under new segment ids and
                // duplicate the earlier segments. onDestroy skips segmentation after
                // a Stop, so this is the only pass.
                val captureJob = screenshotJob
                stopCapturing()
                captureJob?.join()
                synchronized(pendingRowWrites) { pendingRowWrites.toList() }.joinAll()
                // Clear the pause only after capture is cancelled, so a paused session
                // never takes screenshots while it is being saved. Not done in
                // stopCapturing(), which also runs before error restarts.
                captureState.postPaused(false)
                captureState.postPausedTimer("")
                saveSessionThenSegments("USER_STOP") {
                    stopSessionPersisted = true
                    captureState.setStoppedSessionId(captureState.sessionId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The Stop still ends the service below: a service left alive keeps the
                // recording counted as busy, and a sign-out waiting for it would never finish.
                Timber.e(e, "Stop could not save the session")
                logRepository.saveLogInBackground("STOP_SAVE_FAILED", e.javaClass.simpleName)
            } finally {
                saveGate.complete(Unit)
            }
            // With the service gone nothing else runs OCR, and screenshots only
            // become exportable after it, so finish it before ending the service.
            // Not on a sign-out: the user record is being deleted, and the rows
            // stay for the same account to finish after signing back in. Nor when the
            // session was not saved: its rows stay on the device for a later run rather
            // than be exported without their session.
            if (!signOut && stopSessionPersisted) {
                try {
                    drainPendingOcr()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "Stop could not finish OCR")
                    logRepository.saveLogInBackground("STOP_OCR_FAILED", e.javaClass.simpleName)
                }
            }
            // End the service and remove its notification. This must come last:
            // onDestroy cancels coroutineScope.
            withContext(Dispatchers.Main) { finishStop(startId) }
        }
    }

    /**
     * stopSelfResult(startId) keeps the service running if a newer start command arrived while the
     * Stop was working, so a Record pressed in that time is not killed.
     */
    private fun finishStop(startId: Int) {
        if (stopSelfResult(startId)) {
            // Not saved: onDestroy's fallback saves the session once.
            sessionSavedByUserStop = stopSessionPersisted
            captureState.markKeepValuesOnNextCreate()
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    /** True from the moment a Stop is accepted until it has saved the session it is ending. */
    private fun isStopPending(): Boolean = stopSaveGate?.isCompleted == false

    /**
     * Begins a new session if a Stop saved the current one. Stop ends the service, so the screen
     * callbacks that normally start the next session never ran, and a Record pressed while the
     * Stop was still finishing reaches the same service instance. Either way new rows must not
     * join the saved session or count the stopped time in it.
     */
    private fun startNewSessionIfStopped() {
        // A start after a Stop: OCR may run again.
        stopRequested = false
        if (captureState.stoppedSessionId == null) return
        captureState.setStoppedSessionId(null)
        captureState.startNewSessionId()
        sessionRepository.currentSession =
            SessionTempEntity(sessionStart = TimeUtility.getCurrentTimestamp().toInstant())
        captureState.postScreenOffGateArmed(true)
    }

    /**
     * Starts the session loop without screen capture. isRunning is normally set once the virtual
     * display starts; with screenshots disabled there is none, so it is set here.
     */
    private fun startAccessibilityOnlyCapture() {
        // See startCapturing(): a start that arrives while a Stop is saving must wait for it.
        // A start that is still loading counts as running too: screenshotJob is not set until it
        // finishes, and a second startup would otherwise run beside it and go untracked.
        if (!isStopPending() &&
            (startupJob?.isActive == true || (captureState.isRunning == true && screenshotJob?.isActive == true))
        ) {
            return
        }

        consecutiveErrors.set(0)

        // A Stop that arrives after this point makes this start stale. Starts after that Stop
        // read the new value, so they are not.
        val startGeneration = stopGeneration
        startupJob = coroutineScope.launch {
            try {
                stopSaveGate?.await()
                if (startGeneration != stopGeneration) return@launch
                startNewSessionIfStopped()
                val keyguardManager = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
                isScreenLocked.set(keyguardManager.isKeyguardLocked)

                withContext(Dispatchers.Main) { captureState.setRunning(true) }
                ensureActive()
                val stillWanted = synchronized(expectationLock) {
                    if (startGeneration != stopGeneration) {
                        false
                    } else {
                        RecordingState.markStarted(this@ScreenshotService)
                        true
                    }
                }
                if (!stillWanted) {
                    // A Stop landed while this start was running; leave it stopped.
                    withContext(Dispatchers.Main) { captureState.setRunning(false) }
                    return@launch
                }
                // Recording is back, so a "recording stopped" reminder from the watchdog is stale.
                cancelProjectionStoppedNotification()

                loadStudyDataAndStartLoop()
            } catch (e: CancellationException) {
                // Cancelled by a Stop; not an error.
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Error in startAccessibilityOnlyCapture")
                showErrorNotification(
                    getString(com.screenlake.R.string.notif_error_recording_title),
                    getString(com.screenlake.R.string.notif_error_recording_text, e.message.orEmpty())
                )
                stopCapturing()
            }
        }
    }

    private fun startProcessingWithRestarts() {
        // screenshotJob is only assigned once the coroutine below runs, so two calls close
        // together would each start a capture loop. Check and claim under a lock, and treat a
        // launch that has not assigned screenshotJob yet as a loop that is starting.
        synchronized(captureLoopLock) {
            if (captureLoopStarter?.isActive == true || screenshotJob?.isActive == true) return
            captureLoopStarter = launchCaptureLoop()
        }
    }

    // Counted until it has unwound after a cancel, so a destroy does not look idle while a
    // screenshot is still being taken.
    private fun launchCaptureLoop(): Job = trackedCaptureWrite {
        while (isActive) {
            try {
                screenshotJob = launch(errorHandler) {
                    // Runs while the service runs, whether or not screen sharing is active;
                    // takeScreenshot() logs a NoScreenSharing row when it is not.
                    while (captureState.isRunning == true && isActive) {
                        if (captureState.isPaused != true && !isScreenLocked.get()) {
                            try {
                                withTimeout(SCREENSHOT_TIMEOUT_MS) {
                                    captureState.setLastIsAliveTime(System.currentTimeMillis())
                                    takeScreenshot()
                                }
                                if (consecutiveErrors.get() > 0) {
                                    consecutiveErrors.set(0)
                                }
                            } catch (e: Exception) {
                                Timber.d("Screenshot failed or timed out: ${e.message}")
                            }
                        } else if (captureState.isPaused == true) {
                            Timber.d("Recording paused. Skipping screenshot.")
                        }

                        if (captureState.isOcrRequested == true && !ocrSubmitted) {
                            ocrSubmitted = true
                            beginOcr()
                        }

                        // Strict interval maintained independent of capture status
                        delay(SCREENSHOT_INTERVAL_MS)
                    }
                }
                break
            } catch (e: TimeoutCancellationException) {
                Timber.d("Master loop timed out, restarting...")
                delay(1000)
                continue
            }
        }
    }

    private fun handleScreenshotError(e: Exception) {
        val count = consecutiveErrors.incrementAndGet()
        Timber.e(e, "Screenshot error ($count/$MAX_RETRY_ATTEMPTS): ${e.message}")

        if (count >= MAX_RETRY_ATTEMPTS) {
            // Too many consecutive errors, try to restart the capture
            Timber.e("Too many consecutive errors, restarting capture")

            coroutineScope.launch {
                try {
                    stopCapturing()
                    delay(1000) // Wait a bit before restarting

                    // Only try to restart if we have valid data
                    if (resultCode != Activity.RESULT_CANCELED && resultData != null) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            // On API 34+, the consent token is single-use and has already been
                            // consumed by the original getMediaProjection() call. Attempting to
                            // reuse it will throw a SecurityException or silently return null.
                            // Instead, prompt the user for fresh consent.
                            showProjectionStoppedNotification()
                        } else {
                            setupMediaProjection(resultCode, resultData!!)
                            startCapturing()
                        }
                    } else {
                        showErrorNotification(
                            getString(
                                if (ResearchConfig.SCREENSHOTS_ENABLED) {
                                    com.screenlake.R.string.notif_error_service_title
                                } else {
                                    com.screenlake.R.string.notif_error_recording_title
                                }
                            ),
                            getString(com.screenlake.R.string.notif_error_too_many)
                        )
                    }
                } catch (e: Exception) {
                    Timber.e(e, "Error during error recovery")
                    appScope.launch(ioDispatcher) {
                        logRepository.saveLog("SCREENSHOT_ERROR", "${e.message} -> ${e.stackTrace}")
                    }
                    showErrorNotification(
                        getString(com.screenlake.R.string.notif_error_critical_title),
                        getString(com.screenlake.R.string.notif_error_critical_text, e.message.orEmpty())
                    )
                }
            }
        }
    }

    private fun setupVirtualDisplay(): Boolean {
        try {
            if (mediaProjection == null) {
                Timber.e("MediaProjection is null when setting up virtual display")
                return false
            }

            // Create image reader to capture screenshots
            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)

            // Create the session's single virtual display. Pauses are recoverable, but
            // onStopped() is terminal and API 34+ requires fresh consent for a new display.
            suppressNextVirtualDisplayStop.set(false)
            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "ScreenCapture",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                object : VirtualDisplay.Callback() {
                    override fun onPaused() {
                        transitionProjectionState(
                            if (isDeviceCurrentlyLocked()) {
                                ProjectionInterruptionState.SCREEN_LOCKED_CAPTURE_SUSPENDED
                            } else {
                                ProjectionInterruptionState.STARTING
                            },
                            "virtual_display_paused"
                        )
                    }

                    override fun onResumed() {
                        transitionProjectionState(
                            ProjectionInterruptionState.CAPTURING,
                            "virtual_display_resumed"
                        )
                    }

                    override fun onStopped() {
                        if (suppressNextVirtualDisplayStop.getAndSet(false)) {
                            Timber.d("VirtualDisplay stopped as requested by the app")
                            return
                        }
                        Timber.w("VirtualDisplay stopped permanently")
                        handleVirtualDisplayStopped()
                    }
                },
                Handler(Looper.getMainLooper())
            )

            return virtualDisplay != null
        } catch (e: Exception) {
            Timber.e(e, "Error setting up virtual display")
            return false
        }
    }

    private suspend fun takeScreenshot() {
        try {
            val currentAppInUse = withContext(Dispatchers.Default) {
                getForegroundTaskPackageName(this@ScreenshotService)
            }

            if (captureState.isPaused == true) {
                Timber.d("Recording paused.")
                return
            }

            moveForward = !captureState.isRestrictedApp(currentAppInUse.apk)

            if (!moveForward) {
                val screenshotData = ScreenshotData.saveScreenshotData(
                    captureState,
                    "",
                    currentAppInUse,
                    captureState.sessionId,
                    captureState.user,
                    ScreenshotState.RESTRICTED,
                    true
                )

                imagesProduced++
                captureState.setCapturedThisRun(imagesProduced)

                try {
                    screenCollectorSvc.add(screenshotData)
                } catch (e: Exception) {
                    Timber.e(e, "Error adding restricted app data to collector")
                }
                return
            }

            if (!ResearchConfig.SCREENSHOTS_ENABLED) {
                // No image, but the row keeps sessions, app segments and accessibility data flowing
                // through the same zip and upload path as a normal capture.
                val row = ScreenshotData.accessibilityOnlyRow(
                    captureState,
                    currentAppInUse,
                    captureState.sessionId,
                    captureState.user
                )
                try {
                    screenCollectorSvc.add(row)
                } catch (e: Exception) {
                    Timber.e(e, "Error adding activity row to collector")
                }
                return
            }

            var image = captureScreenshotWithRetry(2, 500)

            if (
                image == null &&
                mediaProjection != null &&
                !isScreenLocked.get() &&
                !isMediaProjectionRequestPending(this@ScreenshotService)
            ) {
                Timber.d("No image available, resetting capture surface before retrying")
                withContext(Dispatchers.Main) { resetCapturing() }
                delay(500)
                image = captureScreenshotWithRetry(2, 500)
            }

            if (image == null) {
                val projectionUnavailable =
                    mediaProjection == null ||
                        isMediaProjectionRequestPending(this@ScreenshotService)

                if (projectionUnavailable) {
                    // The SCREEN_SHARING_STATE log already records why capture stopped.
                    Timber.d("No screen sharing consent; skipping screenshot")
                } else {
                    Timber.w(
                        "Projection remains active but no image was available after retry; " +
                            "skipping transient missing frame"
                    )
                }
                return
            }

            try {
                saveImageToFile(image, currentAppInUse)
            } finally {
                // Always close the image to avoid memory leaks
                withContext(Dispatchers.IO) {
                    try {
                        image.close()
                    } catch (e: Exception) {
                        Timber.e(e, "Error closing image")
                    }
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "Error in takeScreenshot")
            throw e
        }
    }

    private suspend fun captureScreenshotWithRetry(maxRetries: Int = 5, delayMs: Long = 500): Image? {
        var attempts = 0

        while (attempts < maxRetries) {
            try {
                val image = imageReader?.acquireLatestImage()

                if (image == null) {
                    Timber.d("No image available, attempt ${attempts + 1}/$maxRetries, retrying in ${delayMs}ms")
                    attempts++
                    delay(delayMs)
                    continue
                }

                return image
            } catch (e: Exception) {
                Timber.e(e, "Error acquiring image, attempt ${attempts + 1}/$maxRetries")
                attempts++
                delay(delayMs)
            }
        }

        Timber.e("Failed to acquire image after $maxRetries attempts")
        return null
    }

    private suspend fun saveImageToFile(image: Image, appInfo: AppInfo) = withContext(Dispatchers.IO) {
        var bitmap: Bitmap? = null
        var fileOutputStream: FileOutputStream? = null

        try {
            val plane = image.planes[0]

            // Create bitmap, without the ImageReader's row padding
            bitmap = ScreenshotBitmap.fromPlane(plane.buffer, plane.pixelStride, plane.rowStride, width, height)

            // Create file
            val dateFormat = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)
            val timestamp = dateFormat.format(Date())

            val filename = "${applicationContext.filesDir.path}/img_${UUID.randomUUID()}Screenshot_$timestamp.jpg"

            val screenshotData = ScreenshotData.saveScreenshotData(
                captureState,
                filename,
                appInfo,
                captureState.sessionId,
                captureState.user
            )

            try {
                // Tracked so a Stop can wait for the row before it segments and runs OCR.
                val insert = trackedCaptureWrite(ioDispatcher, scope = appScope) {
                    withTimeout(3000) {
                        screenCollectorSvc.add(screenshotData)
                    }
                }
                pendingRowWrites.add(insert)
                insert.invokeOnCompletion { pendingRowWrites.remove(insert) }
            } catch (e: Exception) {
                Timber.e(e, "Error adding screenshot data to collector ${e.message}")
            }

            val screenshotsDir = File(filename)

            // Save the bitmap to a file
            fileOutputStream = FileOutputStream(screenshotsDir)
            bitmap.compress(Bitmap.CompressFormat.JPEG, 50, fileOutputStream)
            Timber.d("Screenshot saved: ${screenshotsDir.absolutePath}")
        } catch (e: IOException) {
            e.record()
            appScope.launch(ioDispatcher) {
                logRepository.saveLog("IMAGE_READER", "${e.message} -> ${e.stackTrace}")
            }
            Timber.e(e, "I/O error saving screenshot")
            throw e
        } catch (e: OutOfMemoryError) {
            appScope.launch(ioDispatcher) {
                logRepository.saveLog("IMAGE_READER", "${e.message} -> ${e.stackTrace}")
            }
            Timber.e(e, "Out of memory when creating bitmap")
            throw e
        } catch (e: Exception) {
            e.record()
            appScope.launch(ioDispatcher) {
                logRepository.saveLog("IMAGE_READER", "${e.message} -> ${e.stackTrace}")
            }
            Timber.e(e, "Error saving screenshot")
            throw e
        } finally {
            // Close resources
            try {
                fileOutputStream?.close()
            } catch (e: IOException) {
                e.record()
                appScope.launch(ioDispatcher) {
                    logRepository.saveLog("IMAGE_READER", "${e.message} -> ${e.stackTrace}")
                }
                Timber.e(e, "Error closing FileOutputStream")
            }

            bitmap?.recycle()
        }
    }

    private fun resetCapturing() {
        if (isResettingCapture.getAndSet(true)) return

        // Android 14+ allows only one VirtualDisplay per MediaProjection session.
        // Keep that display alive and replace only its ImageReader surface.
        var newImageReader: ImageReader? = null
        try {
            if (mediaProjection == null || isMediaProjectionRequestPending(this)) {
                Timber.d("resetCapturing: media projection is no longer active")
                return
            }

            val display = virtualDisplay
            if (display == null) {
                // Before Android 14 a projection can create another display, e.g. after one
                // stopped while locked and paused. From 14 on, onStopped() asks for consent.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE && setupVirtualDisplay()) {
                    transitionProjectionState(
                        ProjectionInterruptionState.CAPTURING,
                        "legacy_reset_virtual_display_recreated"
                    )
                } else {
                    Timber.w("resetCapturing: virtual display is unavailable")
                }
                return
            }

            val replacementImageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            newImageReader = replacementImageReader
            display.setSurface(replacementImageReader.surface)

            val previousImageReader = imageReader
            imageReader = replacementImageReader
            newImageReader = null

            try {
                previousImageReader?.close()
            } catch (e: Exception) {
                appScope.launch(ioDispatcher) {
                    logRepository.saveLog("STOP_CAPTURE_RESET", "${e.message} -> ${e.stackTrace}")
                }
                e.record()
                Timber.e(e, "Error closing previous image reader during reset")
            }
        } catch (e: Exception) {
            appScope.launch(ioDispatcher) {
                logRepository.saveLog("STOP_CAPTURE_RESET", "${e.message} -> ${e.stackTrace}")
            }
            e.record()
            Timber.e(e, "Error replacing image reader surface during reset")
        } finally {
            try {
                newImageReader?.close()
            } catch (e: Exception) {
                Timber.e(e, "Error closing replacement image reader after reset failure")
            }
            isResettingCapture.set(false)
        }
    }

    private fun stopCapturing() {
        cancelScreenUnlockProbe()
        captureState.postRunning(false)
        transitionProjectionState(ProjectionInterruptionState.STOPPED, "capture_stopped")

        // Cancel the screenshot job
        screenshotJob?.cancel()
        screenshotJob = null

        try {
            if (virtualDisplay != null) suppressNextVirtualDisplayStop.set(true)
            virtualDisplay?.release()
        } catch (e: Exception) {
            suppressNextVirtualDisplayStop.set(false)
            e.record()
            appScope.launch(ioDispatcher) {
                logRepository.saveLog("STOP_CAPTURE", "${e.message} -> ${e.stackTrace}")
            }
            Timber.e(e, "Error releasing virtual display")
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (e: Exception) {
            appScope.launch(ioDispatcher) {
                logRepository.saveLog("STOP_CAPTURE", "${e.message} -> ${e.stackTrace}")
            }
            e.record()
            Timber.e(e, "Error closing image reader")
        }
        imageReader = null

        try {
            val projectionToStop = mediaProjection
            if (projectionToStop != null) {
                suppressNextProjectionStopPrompt.set(true)
                projectionToStop.stop()
            }
        } catch (e: Exception) {
            suppressNextProjectionStopPrompt.set(false)
            e.record()
            appScope.launch(ioDispatcher) {
                logRepository.saveLog("STOP_CAPTURE", "${e.message} -> ${e.stackTrace}")
            }
            Timber.e(e, "Error stopping media projection")
        }
        mediaProjection = null
    }

    override fun onDestroy() {
        try {
            tearDown()
        } finally {
            // Always, or a failure above would leave the recording counted as running and a
            // sign-out waiting for it could never finish.
            captureState.onCaptureServiceDestroyed()
            super.onDestroy()
        }
    }

    private fun tearDown() {
        RecordingState.onServiceDestroyed(this)
        try {
            screenStateReceiver?.unregister(this)
        } catch (e: Exception) {
            Timber.e(e, "Error unregistering screen state receiver")
        }
        screenStateReceiver = null

        try {
            shutdownReceiver?.let { unregisterReceiver(it) }
        } catch (e: IllegalArgumentException) {
            Timber.e(e, "Error unregistering shutdown receiver")
        }
        shutdownReceiver = null

        // After a Stop the session is already saved with USER_STOP. Saving again would add a
        // second row for the same sessionId, because session rows use generated keys.
        if (!sessionSavedByUserStop && !refusedColdStart) {
            trackedCaptureWrite(ioDispatcher, scope = appScope) {
                // On the application scope, which has no handler: a failure here (the database
                // still unavailable after a failed Stop save) would end the process. Reported as
                // a non-fatal only, since a database log would fail the same way; the rows stay
                // for a later run.
                try {
                    saveSessionThenSegments("SERVICE_DESTROYED") { stopSessionPersisted = true }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "Could not save the session on destroy")
                    e.record()
                }
            }
        }

        stopCapturing()

        try {
            coroutineScope.cancel() // Cancel all coroutines when service is destroyed
        } catch (e: Exception) {
            e.record()
            appScope.launch(ioDispatcher) {
                logRepository.saveLog("ON_DESTROY", "${e.message} -> ${e.stackTrace}")
            }
            Timber.e(e, "Error cancelling coroutine scope")
        }
        // Its writers each end on their own; onDestroy then stops counting the service as running.
    }

    // Screen state callback implementations

    /**
     * Writes a marker row to screenshot_data when the capture state changes (lock, unlock,
     * pause, screen sharing lost). Marker rows have no image; their `state` says what changed.
     */
    private fun logScreenshotState(state: String) {
        // The service outlives a Stop or sign-out until it is destroyed; record nothing then.
        // Consent-required interruptions keep recording expected, so they are still recorded.
        if (!RecordingState.isExpected(this)) return
        val markerSessionId = captureState.sessionId
        val eventTime = Instant.now()
        val job = trackedCaptureWrite(Dispatchers.IO) {
            try {
                val appInfo = withContext(Dispatchers.Default) {
                    getForegroundTaskPackageName(this@ScreenshotService)
                }
                val marker = ScreenshotData.saveScreenshotData(
                    captureState,
                    "",
                    appInfo,
                    markerSessionId,
                    captureState.user,
                    state,
                    eventTime = eventTime
                ).apply { isOcrComplete = true }
                screenCollectorSvc.add(marker)
            } catch (e: Exception) {
                Timber.e(e, "Error writing $state marker row")
            }
        }
        pendingRowWrites.add(job)
        job.invokeOnCompletion { pendingRowWrites.remove(job) }
    }

    private fun handleVirtualDisplayStopped() {
        val stoppedDisplay = virtualDisplay
        virtualDisplay = null
        try {
            stoppedDisplay?.release()
        } catch (e: Exception) {
            Timber.e(e, "Error releasing stopped virtual display")
        }

        try {
            imageReader?.close()
        } catch (e: Exception) {
            Timber.e(e, "Error closing image reader for stopped virtual display")
        }
        imageReader = null

        val projectionStillPresent = mediaProjection != null
        if (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            projectionStillPresent
        ) {
            if (isDeviceCurrentlyLocked()) {
                transitionProjectionState(
                    ProjectionInterruptionState.SCREEN_LOCKED_CAPTURE_SUSPENDED,
                    "legacy_virtual_display_stopped_while_locked"
                )
            } else {
                val recovered = setupVirtualDisplay()
                transitionProjectionState(
                    if (recovered) {
                        ProjectionInterruptionState.CAPTURING
                    } else {
                        ProjectionInterruptionState.ERROR
                    },
                    if (recovered) {
                        "legacy_virtual_display_recreated"
                    } else {
                        "legacy_virtual_display_recreation_failed"
                    }
                )
            }
            return
        }

        markMediaProjectionRequestPending(this)
        transitionProjectionState(
            if (isDeviceCurrentlyLocked()) {
                ProjectionInterruptionState.SCREEN_LOCKED_CONSENT_REQUIRED
            } else {
                ProjectionInterruptionState.CONSENT_REQUIRED
            },
            "virtual_display_stopped_requires_fresh_consent"
        )
        showProjectionStoppedNotificationWhenAppropriate("virtual_display_stopped")

        // API 34+ permits only one VirtualDisplay per MediaProjection session. End the
        // unusable projection so its callback performs the remaining resource cleanup.
        try {
            mediaProjection?.stop()
        } catch (e: Exception) {
            Timber.e(e, "Error stopping projection after virtual display termination")
            releaseProjectionResources()
        }
    }

    private fun showProjectionStoppedNotificationWhenAppropriate(reason: String) {
        if (isDeviceCurrentlyLocked()) {
            captureState.setProjectionPromptSuppressedUntilUnlock(true)
            logProjectionPromptEvent("visibility=deferred_while_locked;reason=$reason")
            return
        }

        showProjectionStoppedNotification()
        logProjectionPromptEvent("visibility=notification_shown;reason=$reason")
    }

    private fun cancelProjectionStoppedNotification() {
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancel(RESTART_NOTIFICATION_ID)
        restartNotificationShown = false
    }

    private fun logProjectionPromptEvent(message: String) {
        Timber.i("Projection consent prompt: $message")
        coroutineScope.launch(Dispatchers.IO) {
            logRepository.saveLog("SCREEN_SHARING_PROMPT", message)
        }
    }

    private fun isDeviceCurrentlyLocked(): Boolean {
        val keyguardManager = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        return keyguardManager.isDeviceLocked || keyguardManager.isKeyguardLocked
    }

    private fun finalizeInterruptionSession(reason: String) {
        if (!interruptionSessionFinalized.compareAndSet(false, true)) {
            Timber.d("Interruption session already finalized; ignoring duplicate reason=$reason")
            return
        }

        // Segments are built at the start of beginOcr() (AC-1043), not here, so a screen-off
        // does not build them twice.
        trackedCaptureWrite(Dispatchers.IO) {
            sessionRepository.buildCurrentSession(framesPerSecondConst, reason)
            sessionRepository.saveSession(sessionRepository.currentSession)
            captureState.startNewSessionId()
        }
    }

    private fun transitionProjectionState(newState: ProjectionInterruptionState, reason: String) {
        // Screen sharing is never used when screenshots are disabled, so there is no state to track
        // and no NoScreenSharing rows or consent prompts to produce.
        if (!ResearchConfig.SCREENSHOTS_ENABLED) return

        val transitionMessage = synchronized(projectionStateLock) {
            val oldState = currentProjectionState
            if (oldState == newState) return

            currentProjectionState = newState
            if (newState in CONSENT_REQUIRED_STATES && oldState !in CONSENT_REQUIRED_STATES) {
                logScreenshotState(ScreenshotState.NO_SCREEN_SHARING)
            }
            "${oldState.name}->${newState.name};" +
                "reason=$reason;" +
                "screenLocked=${isScreenLocked.get()};" +
                "studyRunning=${captureState.isRunning == true};" +
                "userPaused=${captureState.isPaused == true};" +
                "projectionPresent=${mediaProjection != null};" +
                "virtualDisplayPresent=${virtualDisplay != null};" +
                "consentPending=${isMediaProjectionRequestPending(this)};" +
                "promptInFlight=${captureState.isProjectionPromptInFlight}"
        }

        Timber.i("Screen-sharing state: $transitionMessage")
        coroutineScope.launch(Dispatchers.IO) {
            logRepository.saveLog("SCREEN_SHARING_STATE", transitionMessage)
        }
    }

    override fun onScreenOff() {
        Timber.d("Screen turned off")
        cancelScreenUnlockProbe()
        logScreenshotState(ScreenshotState.SCREEN_LOCKED)
        // IMPORTANT: Do NOT call mediaProjection.stop() or stopCapturing() here.
        // On Android 14+, stopping the projection requires fresh user consent to restart.
        // The capture loop skips frames while isScreenLocked = true. Android 15 QPR1+
        // can stop projection automatically on lock; MediaProjection.Callback.onStop() is
        // authoritative and starts the fresh-consent recovery flow in that case.
        isScreenLocked.set(true)
        transitionProjectionState(
            if (mediaProjection != null && !isMediaProjectionRequestPending(this)) {
                ProjectionInterruptionState.SCREEN_LOCKED_CAPTURE_SUSPENDED
            } else {
                ProjectionInterruptionState.SCREEN_LOCKED_CONSENT_REQUIRED
            },
            "screen_off"
        )

        finalizeInterruptionSession("SCREEN_OFF")

        if (ResearchConfig.SCREENSHOTS_ENABLED && isMediaProjectionRequestPending(this)) {
            showProjectionStoppedNotificationWhenAppropriate("screen_off_with_consent_pending")
        }

        // Also runs when screenshots are off: it builds the app segments that make rows zip-eligible,
        // and finds no images to OCR.
        if (captureState.isOcrRequested == false) {
            beginOcr()
        }
    }

    override fun onScreenOn() {
        Timber.d("Screen turned on, but may still be locked")
        scheduleScreenUnlockProbe()
    }

    override fun onScreenUnlocked() {
        cancelScreenUnlockProbe()
        val firstUnlockSignal = isScreenLocked.compareAndSet(true, false)
        if (!firstUnlockSignal) {
            Timber.d("Duplicate screen-unlocked signal; rechecking projection recovery")
            if (ResearchConfig.SCREENSHOTS_ENABLED && isMediaProjectionRequestPending(this)) {
                captureState.setProjectionPromptSuppressedUntilUnlock(false)
                handleProjectionInterruption()
            }
            return
        }

        Timber.d("Screen unlocked")
        // Rearm ScreenStateReceiver's screen-off gate; the keyguard probe path has no
        // ACTION_USER_PRESENT to do it.
        captureState.postScreenOffGateArmed(true)
        logScreenshotState(ScreenshotState.SCREEN_UNLOCKED)

        captureState.setLastUnlockTime(System.currentTimeMillis())

        val currentTime = TimeUtility.getCurrentTimestamp()
        Timber.tag("SR_START").d("**** $currentTime ****")
        val sessionStartTime = currentTime.toInstant()
        sessionRepository.currentSession = SessionTempEntity(sessionStart = sessionStartTime)
        interruptionSessionFinalized.set(false)

        if (ResearchConfig.SCREENSHOTS_ENABLED && isMediaProjectionRequestPending(this)) {
            transitionProjectionState(ProjectionInterruptionState.CONSENT_REQUIRED, "screen_unlocked")
            // Remind the participant; the consent dialog opens when they tap the notification
            // or open the app, and MainActivity's gate prevents a second dialog.
            captureState.setProjectionPromptSuppressedUntilUnlock(false)
            handleProjectionInterruption()
        } else if (
            captureState.isRunning == true &&
            captureState.isPaused != true &&
            mediaProjection != null &&
            virtualDisplay != null
        ) {
            transitionProjectionState(ProjectionInterruptionState.CAPTURING, "screen_unlocked_projection_alive")
            resetCapturing()
        } else if (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            captureState.isRunning == true &&
            captureState.isPaused != true &&
            mediaProjection != null &&
            virtualDisplay == null
        ) {
            val recovered = setupVirtualDisplay()
            transitionProjectionState(
                if (recovered) {
                    ProjectionInterruptionState.CAPTURING
                } else {
                    ProjectionInterruptionState.ERROR
                },
                if (recovered) {
                    "legacy_unlock_virtual_display_recreated"
                } else {
                    "legacy_unlock_virtual_display_recreation_failed"
                }
            )
        }
    }

    private fun handleProjectionInterruption() {
        // Consent is requested only when the participant acts: tapping this notification or
        // opening the app (MainActivity.requestPendingProjectionConsentIfNeeded). The app does
        // not launch the consent dialog from the background. Repost in case the participant
        // dismissed it; setOnlyAlertOnce keeps a still-visible one from alerting again.
        restartNotificationShown = false
        showProjectionStoppedNotification()
        logProjectionPromptEvent("visibility=notification_shown;reason=projection_interrupted")
    }

    private fun scheduleScreenUnlockProbe(attempt: Int = 0) {
        cancelScreenUnlockProbe()
        val probe = Runnable {
            screenUnlockProbe = null
            if (!isScreenLocked.get()) return@Runnable

            if (!isDeviceCurrentlyLocked()) {
                logProjectionPromptEvent("unlock=detected_by_keyguard_probe;attempt=$attempt")
                onScreenUnlocked()
            } else if (attempt + 1 < MAX_SCREEN_UNLOCK_PROBES) {
                scheduleScreenUnlockProbe(attempt + 1)
            } else {
                logProjectionPromptEvent("unlock=probe_timeout;attempts=$MAX_SCREEN_UNLOCK_PROBES")
            }
        }
        screenUnlockProbe = probe
        projectionPromptHandler.postDelayed(probe, SCREEN_UNLOCK_PROBE_DELAY_MS)
    }

    private fun cancelScreenUnlockProbe() {
        screenUnlockProbe?.let(projectionPromptHandler::removeCallbacks)
        screenUnlockProbe = null
    }

    /**
     * Initializes the Tesseract OCR engine if not already initialized.
     */
    private fun initializeTesseract() {
        val dataPath = Assets.getTessDataPath(applicationContext)
        val language = Assets.language

        recognize.initTesseract(dataPath, language, TessBaseAPI.OEM_LSTM_ONLY)
    }

    /**
     * Finishes OCR for everything captured so far, for a Stop that is about to end the service.
     * Waits for a run already in progress (which gives up once the phone is unlocked), then runs
     * once more without the lock and size gates. Does nothing when screenshots are disabled: those
     * rows need no OCR and their segments are built by the Stop itself.
     */
    private suspend fun drainPendingOcr() {
        if (!ResearchConfig.SCREENSHOTS_ENABLED) return
        try {
            // OCR reads the user record; without one a failed read deletes the screenshot.
            if (!userRepository.userExists()) return
            synchronized(ocrLock) { ocrJob }?.join()
            beginOcr(drain = true)
            synchronized(ocrLock) { ocrJob }?.join()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Error finishing OCR before stop")
        }
    }

    /**
     * @param drain run past the lock and size gates, as a manual request does, but only zip and
     * upload when something was processed. Used when a Stop ends the service.
     */
    private fun beginOcr(drain: Boolean = false) {
        synchronized(ocrLock) {
            if (ocrJob?.isActive == true) {
                Timber.tag(TAG).d("OCR is already running; ignoring duplicate request.")
                return
            }
            // After a Stop only the Stop's own drain runs: new OCR work would write while the
            // recording is being ended (and, on a sign-out, while its data is being dealt with).
            if (stopRequested && !drain) {
                Timber.tag(TAG).d("A Stop was requested; not starting OCR.")
                return
            }
            ocrJob = trackedCaptureWrite(Dispatchers.IO) {
                val manualRequest = captureState.isOcrRequested == true
                val bypassGates = manualRequest || drain
                var processedAny = false
                try {
                    synchronized(pendingRowWrites) { pendingRowWrites.toList() }.joinAll()
                    // The run works on the screenshots that exist now. Capture continues during a
                    // manual run, and without a bound the queue might never empty, so zip and
                    // upload would never start. Taken before segmenting so every row in the
                    // workset gets a segment.
                    val worksetMaxId = screenshotRepository.getMaxScreenshotId()

                    // Screenshots only become zip-eligible once they belong to an app segment (see
                    // ScreenshotDao's batch queries). The manual-upload trigger (button2 -> uploadCommand())
                    // calls straight into this function without going through a session-ending event
                    // first, so segments must be built here rather than assumed to already exist.
                    sessionRepository.saveAllSessionSegments()

                    processedCount = 0
                    var screenshots = screenshotRepository.getScreenshotsToOcr(
                        OCR_FETCH_BATCH_SIZE,
                        worksetMaxId
                    )
                    Timber.tag(TAG).d("Starting OCR: ${screenshots.size} images in the first batch.")

                    val ocrDue = screenshots.size >= OCR_IMAGE_THRESHOLD &&
                        isOlderThanTwoHours(captureState.status.value.lastOcrTime)
                    if (ocrDue || bypassGates) {
                        captureState.setLastOcrTime(System.currentTimeMillis())

                        // A manual request already started a fresh log with its request entry.
                        if (!manualRequest) {
                            WorkerProgressManager.clear()
                        }
                        initializeTesseract()
                        delay(3000)

                        // Oldest first, one batch at a time, until none are left. Automatic OCR runs
                        // only while the phone is locked; a manual request runs to the end.
                        var batchIndex = 0
                        while (screenshots.isNotEmpty() && isActive) {
                            if (!bypassGates && !isScreenLocked.get()) {
                                Timber.tag(TAG).d("Stopping automatic OCR because the screen was unlocked.")
                                break
                            }
                            batchIndex++
                            WorkerProgressManager.updateProgress("Starting OCR batch $batchIndex")
                            val batch = recognizeImages(screenshots, bypassGates)
                            if (batch.processed > 0) processedAny = true
                            if (batch.engineUnavailable || batch.processed == 0) break
                            screenshots =
                                screenshotRepository.getScreenshotsToOcr(OCR_FETCH_BATCH_SIZE, worksetMaxId)
                        }
                        Timber.tag(TAG).d("Ending OCR.")
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    logRepository.saveLog("OCR_ERROR", "OCR failed: ${ex.stackTraceToString()}")
                    ex.record()
                } finally {
                    // A manual request always zips and uploads, even with nothing new to OCR,
                    // so the Upload button never silently does nothing.
                    if (processedAny || manualRequest) {
                        enqueueZipAndUpload()
                    }
                    System.gc()
                    ocrSubmitted = false
                    captureState.postOcrRequested(false)
                    synchronized(ocrLock) {
                        ocrJob = null
                    }
                }
            }
        }
    }

    private suspend fun enqueueZipAndUpload() {
        if (participantData.changing.value) {
            Timber.d("ScreenshotService: signing out, not enqueueing zip and upload")
            return
        }
        // After a sign-out the user record is gone, and the zip step needs it. The rows stay for
        // the same account to export after signing back in.
        if (!userRepository.userExists()) {
            Timber.d("ScreenshotService: no user, not enqueueing zip and upload")
            return
        }
        WorkerProgressManager.updateProgress("OCR finished. Starting zip.")
        try {
            ZipFileWorker.enqueueThenUpload(this@ScreenshotService)
            Timber.d("ScreenshotService: zip and upload enqueued")
        } catch (e: Exception) {
            Timber.e(e, "ScreenshotService: could not enqueue zip and upload")
            WorkerProgressManager.updateProgress("Could not start zip and upload: ${e.message}")
        }
    }

    private class OcrBatchResult(val processed: Int, val engineUnavailable: Boolean)

    private suspend fun recognizeImages(images: List<ScreenshotEntity>, allowWhenUnlocked: Boolean): OcrBatchResult {
        if (!recognize.isInitialized) {
            Timber.tag(TAG).d("Tesseract is not initialized.")
            return OcrBatchResult(0, engineUnavailable = true)
        }

        val startTime = System.currentTimeMillis()
        var processedInBatch = 0
        for (screenshot in images) {
            if (!allowWhenUnlocked && !isScreenLocked.get()) break
            if (!processScreenshot(screenshot)) {
                return OcrBatchResult(processedInBatch, engineUnavailable = true)
            }
            processedInBatch++
            processedCount++
            WorkerProgressManager.updateProgress("Processing OCR image $processedCount.")
        }

        Timber.d("OCR completed for $processedInBatch images in ${System.currentTimeMillis() - startTime} ms.")
        return OcrBatchResult(processedInBatch, engineUnavailable = false)
    }

    /**
     * Runs OCR on one screenshot. Every row is finished, whatever happens, so the next fetch
     * does not return it again: a missing image or a timeout is stored with empty text (the
     * row's metadata still uploads), and a Tesseract error deletes the row (Recognize).
     *
     * @return false only when the OCR engine is unavailable; the row is left for a later run.
     */
    private suspend fun processScreenshot(screenshot: ScreenshotEntity): Boolean {
        try {
            Timber.tag(TAG).d("Processing image: ${screenshot.filePath}")
            if (recognize.processImage(screenshot)) {
                screenshotRepository.setScreenToOcrComplete(screenshot)
                return true
            }
            if (!recognize.isInitialized || recognize.stopped) {
                return false
            }
            screenshot.text = ""
            deleteImageIfTextOnly(screenshot)
            screenshotRepository.setScreenToOcrComplete(screenshot)
            logOcrFailure(screenshot.filePath, "Stored without OCR text")
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            ex.record()
            Timber.tag(TAG).w("Error processing image: ${screenshot.filePath}, ${ex.message}")
            screenshot.text = ""
            deleteImageIfTextOnly(screenshot)
            screenshot.id?.let { screenshotRepository.setScreenToOcrComplete(screenshot) }
            logOcrFailure(screenshot.filePath, "Error processing image: ${ex.stackTraceToString()}")
        }
        return true
    }

    /**
     * Without image uploads the zip step never collects images, so the image would stay on
     * the phone. Successful OCR deletes it in Recognize; failed rows need the same.
     */
    private suspend fun deleteImageIfTextOnly(screenshot: ScreenshotEntity) {
        val uploadImages = runCatching { userRepository.getUser().uploadImages }.getOrDefault(true)
        if (!uploadImages) screenshot.filePath?.takeIf { it.isNotEmpty() }?.let { File(it).delete() }
    }

    private suspend fun logOcrFailure(filePath: String?, msg: String) {
        Timber.tag(TAG).w("Could not process OCR for file: $filePath")
        logRepository.saveLog("OCRProcess", "Could not process OCR for filePath $filePath -> $msg")
    }

    /**
     * Saves the current session, then its segments: the one order for every path that ends a
     * session with both. Segmenting makes rows that are already OCR complete zip eligible (with
     * screenshots off, all of them), so segmenting first would let a periodic zip run export
     * and delete them before their session is saved. [onSaved] runs right after the session
     * row is inserted, so a failure while segmenting never makes a caller save it again.
     */
    private suspend fun saveSessionThenSegments(reason: String, onSaved: () -> Unit) {
        sessionRepository.buildCurrentSession(framesPerSecondConst, reason)
        sessionRepository.saveSession(sessionRepository.currentSession)
        onSaved()
        saveSessionSegmentsInBackground()
    }

    /**
     * Launches a coroutine to save all session segments in the background.
     */
    private suspend fun saveSessionSegmentsInBackground() {
        withContext(Dispatchers.IO) {
            sessionRepository.saveAllSessionSegments()
        }
    }

    /**
     * Checks if the provided timestamp is older than 5 minutes compared to the current time.
     *
     * @param timestamp The timestamp to check, in milliseconds since epoch
     * @return true if the timestamp is more than 5 minutes old, false otherwise
     */
    fun isOlderThanTwoHours(timestamp: Long): Boolean {
        val fiveMinutesInMillis = 2 * 60 * 60 * 1000L // 5 minutes in milliseconds
        val currentTime = System.currentTimeMillis()
        val elapsedTime = currentTime - timestamp

        return (elapsedTime > fiveMinutesInMillis) || captureState.settings.value.optimizeUploads == false
    }

    private fun releaseProjectionResources() {
        try {
            if (virtualDisplay != null) suppressNextVirtualDisplayStop.set(true)
            virtualDisplay?.release()
        } catch (e: Exception) {
            suppressNextVirtualDisplayStop.set(false)
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (e: Exception) {}
        imageReader = null

        mediaProjection = null
    }
}
