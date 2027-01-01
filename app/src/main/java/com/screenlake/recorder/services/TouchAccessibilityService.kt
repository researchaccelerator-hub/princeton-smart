package com.screenlake.recorder.services

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import com.screenlake.data.database.entity.AccessibilityEventEntity
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.enums.BehavioralEvents
import com.screenlake.data.repository.AccessibilityEventRepository
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.ParticipantDataGate
import com.screenlake.data.repository.UserRepository
import com.screenlake.di.ApplicationScope
import com.screenlake.recorder.behavior.TrackingManager
import com.screenlake.recorder.constants.ConstantSettings
import com.screenlake.recorder.constants.ConstantSettings.RESTRICTED_APPS
import com.screenlake.recorder.services.AccessibilityServiceDependencies.context
import com.screenlake.recorder.services.AccessibilityServiceDependencies.eventHandler
import com.screenlake.recorder.services.AccessibilityServiceDependencies.ioDispatcher
import com.screenlake.recorder.services.util.AccessibilityEventUtils
import com.screenlake.recorder.services.util.CustomObserver
import com.screenlake.recorder.utilities.BaseUtility
import com.screenlake.recorder.utilities.TimeUtility
import dagger.hilt.android.AndroidEntryPoint
import java.lang.ref.WeakReference
import java.time.Instant
import java.util.*
import javax.inject.Inject
import kotlin.text.contains
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import timber.log.Timber

object AccessibilityServiceDependencies {
    var ioDispatcher: CoroutineDispatcher? = null
    var eventHandler: AccessibilityEventHandler? = null
    var trackingManager: TrackingManager? = null
    var context: WeakReference<Context>? = null
}

@AndroidEntryPoint
class TouchAccessibilityService : AccessibilityService() {

    @Inject
    lateinit var userRepository: UserRepository

    @Inject
    lateinit var accessibilityEventRepository: AccessibilityEventRepository

    @Inject
    lateinit var trackingManager: TrackingManager

    @Inject
    lateinit var captureState: CaptureStateRepository

    @Inject
    lateinit var participantData: ParticipantDataGate

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    companion object {
        val isScreenOn = MutableLiveData<Boolean>()
        var prevUrl = ""
        var prevMeta = ""
        var appAccessibilitySessionId = UUID.randomUUID().toString()
        var framesPerSecond = ConstantSettings.SCREENSHOT_MAPPING[ScreenshotService.framesPerSecondConst] ?: 3333L
        var sessionStartTime: Long? = null
        var appIntervalId = UUID.randomUUID().toString()
        var user: UserEntity? = null

        @Volatile private var latestPackageName: String? = null

        @Volatile private var latestPackageTime: Long = 0L
        private val activityClassCache = HashMap<String, Boolean>()

        /**
         * Records the foreground app when an Activity window comes to the front. Other windows
         * (keyboard, notification shade, volume panel, dialogs from other packages) are ignored,
         * so a restricted app stays the foreground app while one of them is drawn over it.
         */
        fun updateLatestPackage(context: Context, event: AccessibilityEvent) {
            if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
            val packageName = event.packageName?.toString()
            val className = event.className?.toString()
            if (packageName.isNullOrBlank() || packageName == "android" || className.isNullOrBlank()) return
            if (!isActivity(context, packageName, className)) return
            latestPackageName = packageName
            latestPackageTime = System.currentTimeMillis()
        }

        private fun isActivity(context: Context, packageName: String, className: String): Boolean {
            val key = "$packageName/$className"
            synchronized(activityClassCache) { activityClassCache[key]?.let { return it } }
            val isActivity = try {
                context.packageManager.getActivityInfo(ComponentName(packageName, className), 0)
                true
            } catch (e: PackageManager.NameNotFoundException) {
                false
            }
            synchronized(activityClassCache) { activityClassCache[key] = isActivity }
            return isActivity
        }

        /** The service is gone, so the cached app can no longer be trusted. */
        fun clearLatestPackage() {
            latestPackageName = null
            latestPackageTime = 0L
        }

        fun getLatestPackage(maxAgeMs: Long): String? =
            if (System.currentTimeMillis() - latestPackageTime <= maxAgeMs) latestPackageName else null

        fun isAccessibilitySettingsOn(mContext: Context): Boolean = isAccessServiceEnabled(mContext)

        private fun isAccessServiceEnabled(context: Context): Boolean {
            val prefString = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
            return prefString != null && prefString.contains(
                context.packageName + "/" + TouchAccessibilityService::class.java.name
            )
        }
    }

    private val handler = CoroutineExceptionHandler { _, exception ->
        Timber.e(exception, "ScreenRecording Service ExceptionHandler caught an exception")
        // Uncomment to log to Firebase Crashlytics
        // FirebaseCrashlytics.getInstance().recordException(exception)
    }

    private val workCoordinatorLimit = 30000L
    private val workCoordinatorMutex = Mutex()

    private var mReceiver: BroadcastReceiver? = null
    private var mPackageEventReceiver: BroadcastReceiver? = null
    private var workCoordinatorCounter = 0L
    private var job: Job? = null

    // Custom observer for observing changes in screen state
    @RequiresApi(Build.VERSION_CODES.R)
    private val customObserver = CustomObserver<Boolean> { data ->
        if (data) {
            startService()
        } else {
            stopService()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        updateLatestPackage(this, event)
        eventHandler?.handleEvent(event)
    }

    override fun onInterrupt() {
        // Handle accessibility service interruption
    }

    @RequiresApi(Build.VERSION_CODES.R)
    public override fun onServiceConnected() {
        // Initialize the tracking manager if not injected

        if (AccessibilityServiceDependencies.context == null) {
            AccessibilityServiceDependencies.context = WeakReference(this)
        }

        Timber.d("Accessibility Service Connected")

        // Register broadcast receiver to listen for screen state changes
        registerScreenStateReceiver()
        registerPackageEventReceiver()

        Handler(Looper.getMainLooper()).post {
            // Call observeForever on the main thread
            isScreenOn.observeForever(customObserver)
        }

        // Set initial screen state to on
        isScreenOn.postValue(true)

        ioDispatcher = Dispatchers.IO

        super.onServiceConnected()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onDestroy() {
        clearLatestPackage()
        // Unregister broadcast receiver and remove observer
        mReceiver?.let { context?.get()?.unregisterReceiver(it) }
        mPackageEventReceiver?.let { context?.get()?.unregisterReceiver(it) }
        Handler(Looper.getMainLooper()).post {
            // Call observeForever on the main thread
            isScreenOn.removeObserver(customObserver)
        }
        super.onDestroy()
    }

    private fun registerScreenStateReceiver() {
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        mReceiver = SystemAccessibilityEventReceiver(context?.get())
        context?.get()?. let { ctx ->
            ContextCompat.registerReceiver(ctx, mReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        }
    }

    private fun registerPackageEventReceiver() {
        val filter = IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply {
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        mPackageEventReceiver = PackageEventReceiver()
        context?.get()?.let { ctx ->
            ContextCompat.registerReceiver(ctx, mPackageEventReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun startService() {
        // Captured now, when the run is queued: its first writes come after a suspending user
        // lookup, and must not land if an account change began in between.
        val generation = participantData.generation()
        job = appScope.launch(ioDispatcher?.plus(handler) ?: Dispatchers.IO) {
            try {
                startAccessibilityService(generation)
            } catch (e: CancellationException) {
                Timber.d("Accessibility Service Job Cancelled")
            }
        }
    }

    private fun stopService() {
        job?.cancel()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun startAccessibilityService(queuedGeneration: Long) {
        val account =
            AccessibilityRunAccount(participantData, current = {
                captureState.signedInUser
            }) { userRepository.getUserOrNull() }
        account.start(queuedGeneration)
        user = account.user
        // No participant signed in (after a sign-out): no session to start. The loop idles until
        // one signs in.
        if (account.user != null) {
            saveEvent(
                AccessibilityEventEntity(
                    user = account.user?.emailHash,
                    eventTime = Instant.now().toEpochMilli(),
                    eventType = "SESSION_START",
                    appIntervalId = appIntervalId,
                    accessibilitySessionId = appAccessibilitySessionId
                ),
                account.generation
            )
        }

        sessionStartTime = Instant.now().epochSecond
        var firstRun = true
        var screenOffDetected = true

        while (true) {
            delay(framesPerSecond)

            // Update appIntervalId on subsequent runs
            if (!firstRun) {
                appIntervalId = UUID.randomUUID().toString()
            } else {
                firstRun = false
            }

            // An account change since the last pass, or no participant signed in: read the account
            // again and write nothing in this pass.
            if (!account.readyForPass()) {
                user = account.user
                continue
            }

            if (captureState.isRunning != true) {
                Timber.d("<<<< ScreenshotService not running >>>>")
                continue
            }

            // Handle screen-off events
            if (isScreenOn.value != true) {
                if (screenOffDetected) {
                    trackingManager.handleAccessibilityEvent(
                        AccessibilityEventEntity().apply {
                            user = Companion.user?.emailHash
                            behavorType = BehavioralEvents.SESSION_OVER
                        }
                    )
                    screenOffDetected = false
                    Timber.d("<<<< Screen Off Event Detected >>>>")
                }
                return
            }

            // Reset detection for screen-off events if screen is on
            screenOffDetected = true

            val packageName = rootInActiveWindow?.packageName

            val moveForward = !(captureState.isRestrictedApp(packageName?.toString()))

            if (!moveForward) {
                saveEvent(
                    AccessibilityEventEntity(
                        user = account.user?.emailHash,
                        eventTime = Instant.now().toEpochMilli(),
                        eventType = "APP_RESTRICTED",
                        appIntervalId = appIntervalId,
                        accessibilitySessionId = appAccessibilitySessionId,
                        packageName = packageName.toString()
                    ),
                    account.generation
                )
                continue
            }

            // Process the active root node if available
            rootInActiveWindow?.let { rootNode ->
                Timber.d("Processing Accessibility Node at ${TimeUtility.getCurrentTimestamp()}")
                trackingManager.handleAccessibilityNode(rootNode, account.generation)
            }
        }
    }

    // Through the repository, which drops it during a sign-out, or once [generation] is no
    // longer current (see ParticipantDataGate).
    private fun saveEvent(event: AccessibilityEventEntity, generation: Long) {
        accessibilityEventRepository.save(event, generation)
    }
}
