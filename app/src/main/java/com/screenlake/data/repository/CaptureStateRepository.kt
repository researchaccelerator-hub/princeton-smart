package com.screenlake.data.repository

import android.os.Handler
import android.os.Looper
import androidx.annotation.VisibleForTesting
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.recorder.constants.ConstantSettings
import com.screenlake.recorder.constants.ResearchConfig
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber

/**
 * Process-wide runtime state shared between the capture service, the workers and the screens,
 * replacing the `ScreenshotService` companion statics one group at a time (AC-1563).
 *
 * Each group is one immutable value in a [StateFlow]. Writers change it with [MutableStateFlow.update],
 * so writers on different threads cannot overwrite each other's fields. Screens collect it with
 * `repeatOnLifecycle(STARTED)`. Nothing here survives process death.
 *
 * Groups that came from LiveData the service both set and posted keep both kinds of write:
 * `set...` changes the value now, `post...` changes it later on the main thread, with the same
 * coalescing as `LiveData.postValue`. The service's start, stop and pause logic depends on that
 * ordering, so the two are not merged while it is moved here.
 */
@Singleton
class CaptureStateRepository @Inject constructor() {

    private val _uploadProgress = MutableStateFlow(UploadProgress())

    /** Upload and capture counters shown on the record screen. */
    val uploadProgress: StateFlow<UploadProgress> = _uploadProgress.asStateFlow()

    fun setCapturedThisRun(count: Int) = _uploadProgress.update { it.copy(capturedThisRun = count) }

    fun setUploadCounts(uploadedTotal: Int, lastBatch: Int) =
        _uploadProgress.update { it.copy(uploadedTotal = uploadedTotal, lastBatchUploaded = lastBatch) }

    fun setNotUploaded(count: Int) = _uploadProgress.update { it.copy(notUploaded = count) }

    fun setUploadFractionComplete(fraction: Double) =
        _uploadProgress.update { it.copy(uploadFractionComplete = fraction) }

    /** A new capture run, or sign-out: the run's capture count starts again at 0. */
    fun resetCapturedThisRun() = setCapturedThisRun(0)

    private val _settings = MutableStateFlow(CaptureSettings())

    /**
     * Upload and capture settings. Nothing observes them: the service and the collector read the
     * current value when they need it, so writes apply at once.
     */
    val settings: StateFlow<CaptureSettings> = _settings.asStateFlow()

    fun setScreenshotInterval(millis: Long?) = _settings.update { it.copy(screenshotInterval = millis) }
    fun setUploadOverWifi(wifiOnly: Boolean) = _settings.update { it.copy(uploadOverWifi = wifiOnly) }
    fun setUploadOverPower(powerOnly: Boolean) = _settings.update { it.copy(uploadOverPower = powerOnly) }
    fun setOptimizeUploads(optimize: Boolean) = _settings.update { it.copy(optimizeUploads = optimize) }

    /**
     * A fresh service, or sign-out: the given capture interval, the study's upload defaults, and
     * upload optimization off until the service reads the participant's choice.
     */
    fun resetSettings(screenshotInterval: Long?) = _settings.update {
        CaptureSettings(
            screenshotInterval = screenshotInterval,
            uploadOverWifi = ResearchConfig.UPLOAD_OVER_WIFI_ONLY,
            uploadOverPower = ResearchConfig.UPLOAD_OVER_POWER_ONLY,
            optimizeUploads = false
        )
    }

    // Screen-sharing consent prompt. MainActivity, the record screen and the service share one
    // system consent dialog; these gates stop a second one opening while one is showing and stop
    // MainActivity reopening it right after a denial. Nothing observes them, so they are atomics
    // rather than a StateFlow, and the claim is a compare-and-set.
    private val projectionPromptInFlight = AtomicBoolean(false)
    private val projectionPromptSuppressedUntilUnlock = AtomicBoolean(false)

    /** The consent dialog has been launched and its result has not been handled yet. */
    val isProjectionPromptInFlight: Boolean get() = projectionPromptInFlight.get()

    /** Claims the consent dialog. False when another caller already has it open. */
    fun tryStartProjectionPrompt(): Boolean = projectionPromptInFlight.compareAndSet(false, true)

    /** The consent dialog is closed, or failed to open, and may be launched again. */
    fun endProjectionPrompt() = projectionPromptInFlight.set(false)

    /** True after a denial or while locked: the next foreground resume must not reopen the dialog. */
    fun setProjectionPromptSuppressedUntilUnlock(suppressed: Boolean) =
        projectionPromptSuppressedUntilUnlock.set(suppressed)

    /** Returns whether the prompt was suppressed, and lifts the suppression for the next resume. */
    fun consumeProjectionPromptSuppression(): Boolean = projectionPromptSuppressedUntilUnlock.getAndSet(false)

    /**
     * Display names of the apps the participant switched off in Settings > Apps being Recorded.
     * [isRestrictedApp] matches user restrictions by display name, so an app's package name here
     * restricts nothing. Nothing observes it: capture reads it at each check, so writes apply at once.
     */
    @Volatile
    var userRestrictedAppNames: Set<String> = emptySet()
        private set

    /** Each installed app's display name by package name, loaded by the service at start. */
    @Volatile
    var appNamesByPackage: Map<String, String> = emptyMap()
        private set

    fun setUserRestrictedAppNames(names: Set<String>) {
        userRestrictedAppNames = names.toSet()
    }

    fun setAppNamesByPackage(namesByPackage: Map<String, String>) {
        appNamesByPackage = namesByPackage.toMap()
    }

    /**
     * Whether capture must skip [packageName]: it is on the built-in or study block list, or the
     * participant switched off an app with the same display name. The study allow list overrides
     * all three. A null or empty package name is never restricted.
     */
    fun isRestrictedApp(packageName: String?): Boolean {
        if (packageName.isNullOrEmpty()) return false

        if (ResearchConfig.ALLOWED_APPS_OVERRIDE.contains(packageName)) return false

        val name = appNamesByPackage.getOrDefault(packageName, "")
        val restricted = ConstantSettings.RESTRICTED_APPS.contains(packageName) ||
            ResearchConfig.ADDITIONAL_BLOCKED_APPS.contains(packageName) ||
            userRestrictedAppNames.contains(name)

        if (restricted) {
            Timber.tag("RestrictedApps").d("*** Restricted App: %s ***", name)
        }

        return restricted
    }

    /**
     * The id written on every capture row and on the session row when it ends. A new one starts at
     * an unlock after a screen-off and when capture restarts after a Stop. Process-wide; a new
     * process starts with a new id.
     */
    @Volatile
    var sessionId: String = UUID.randomUUID().toString()
        private set

    /** Starts a new session id and returns it. */
    fun startNewSessionId(): String = UUID.randomUUID().toString().also { sessionId = it }

    @VisibleForTesting
    internal fun setSessionIdForTest(id: String) {
        sessionId = id
    }

    /**
     * When the screen was last unlocked, in epoch milliseconds, from `System.currentTimeMillis()`.
     * Null until the first unlock in this process. Capture rows derive `sessionDepth` from it.
     */
    @Volatile
    var lastUnlockTime: Long? = null
        private set

    fun setLastUnlockTime(millis: Long) {
        lastUnlockTime = millis
    }

    /**
     * The participant the capture rows, sessions and accessibility events are stamped with. Loaded
     * from the user table when recording starts and replaced when an invite code is entered. An
     * empty [UserEntity] until then. Kept in memory so a sign-out that deletes the user row while
     * a Stop is saving its session still has an identity to stamp.
     */
    @Volatile
    var user: UserEntity = UserEntity()
        private set

    fun setUser(user: UserEntity) {
        this.user = user
    }

    /**
     * Set when a Stop ends the capture service. The next service instance in this process then
     * keeps the values in this repository (for example settings changed in the app) instead of
     * resetting them, as they were kept when the stopped service stayed alive. A new process
     * starts false.
     */
    private val keepValuesOnNextCreate = AtomicBoolean(false)

    fun markKeepValuesOnNextCreate() = keepValuesOnNextCreate.set(true)

    /** Returns whether a Stop asked to keep the values, and clears the request. */
    fun consumeKeepValuesOnNextCreate(): Boolean = keepValuesOnNextCreate.getAndSet(false)

    /**
     * Id of the session a Stop saved as USER_STOP. While set, the next capture start must begin a
     * new session instead of adding rows to the one that was saved. Cleared when it does.
     */
    private val captureWritersLock = Any()
    private var captureServiceAlive = false
    private var activeCaptureWriters = 0
    private val _captureIdle = MutableStateFlow(true)

    /**
     * True when nothing of the recording can still write capture data: the recording service is
     * not running and none of its writers (OCR, the Stop's saves, the final session save) is
     * active. A sign-out waits for this before it deletes or hands over the data. Owned by
     * ScreenshotService.
     */
    val captureIdle: StateFlow<Boolean> = _captureIdle.asStateFlow()

    fun onCaptureServiceCreated() = updateCaptureWriters { captureServiceAlive = true }

    fun onCaptureServiceDestroyed() = updateCaptureWriters { captureServiceAlive = false }

    /** A capture writer starts; pair with [endCaptureWrite] however it ends. */
    fun beginCaptureWrite() = updateCaptureWriters { activeCaptureWriters++ }

    fun endCaptureWrite() = updateCaptureWriters { activeCaptureWriters = (activeCaptureWriters - 1).coerceAtLeast(0) }

    private fun updateCaptureWriters(change: () -> Unit) = synchronized(captureWritersLock) {
        change()
        _captureIdle.value = !captureServiceAlive && activeCaptureWriters == 0
    }

    private val _accountChanging = MutableStateFlow(false)

    /**
     * A sign-out is in progress. While set, nothing queues zip or upload work, and the zip and
     * upload workers stop at their next check (at start, and between batches or files), so no
     * export writes rows or zips while the sign-out deletes or hands over the data. Set and
     * cleared by the sign-out.
     */
    val accountChanging: StateFlow<Boolean> = _accountChanging.asStateFlow()

    fun setAccountChanging(changing: Boolean) {
        _accountChanging.value = changing
    }

    @Volatile
    var stoppedSessionId: String? = null
        private set

    fun setStoppedSessionId(id: String?) {
        stoppedSessionId = id
    }

    private val _status = MutableStateFlow(ServiceStatus())

    /**
     * When the service last did its periodic work and how the last upload went, for the Stats
     * screen and the metric worker. Each is read when needed, so writes apply at once.
     */
    val status: StateFlow<ServiceStatus> = _status.asStateFlow()

    fun setLastUploadResult(successful: Boolean) = _status.update { it.copy(lastUploadSuccessful = successful) }
    fun setLastUploadTime(millis: Long) = _status.update { it.copy(lastUploadTime = millis) }
    fun setLastOcrTime(millis: Long) = _status.update { it.copy(lastOcrTime = millis) }
    fun setLastIsAliveTime(millis: Long) = _status.update { it.copy(lastIsAliveTime = millis) }

    private val _runState = MutableStateFlow(RunState())

    /** Whether capture is running or paused, and the pause countdown. */
    val runState: StateFlow<RunState> = _runState.asStateFlow()

    val isRunning: Boolean? get() = _runState.value.isRunning
    val isPaused: Boolean? get() = _runState.value.isPaused
    val pauseTiming: Long? get() = _runState.value.pauseTiming

    fun setRunning(running: Boolean) = _runState.update { it.copy(isRunning = running) }
    fun postRunning(running: Boolean) = runningPoster.post(running)

    fun setPaused(paused: Boolean) = _runState.update { it.copy(isPaused = paused) }
    fun postPaused(paused: Boolean) = pausedPoster.post(paused)

    fun setPausedTimer(text: String) = _runState.update { it.copy(pausedTimer = text) }
    fun postPausedTimer(text: String) = pausedTimerPoster.post(text)

    fun postPauseTiming(millis: Long) = pauseTimingPoster.post(millis)

    /** A fresh service, or sign-out: not running, not paused, and a 5 minute pause length. */
    fun postInitialRunState() {
        postPaused(false)
        postRunning(false)
        postPauseTiming(DEFAULT_PAUSE_MILLIS)
    }

    private val _ocrRequested = MutableStateFlow<Boolean?>(null)

    /**
     * The participant pressed Upload while recording: the capture loop runs OCR now, and the Stats
     * screen keeps its Upload button disabled until the run clears it. Null until first set in
     * this process. Writes are posted, as they were with LiveData.
     */
    val ocrRequested: StateFlow<Boolean?> = _ocrRequested.asStateFlow()

    val isOcrRequested: Boolean? get() = _ocrRequested.value

    fun postOcrRequested(requested: Boolean) = ocrRequestedPoster.post(requested)

    @Volatile
    private var screenOffGate: Boolean? = null

    /**
     * Armed by an unlock, disarmed by the first screen-off after it, so ScreenStateReceiver reports
     * one screen-off (which ends the session) per unlock. Null until first set in this process.
     */
    val isScreenOffGateArmed: Boolean? get() = screenOffGate

    fun setScreenOffGateArmed(armed: Boolean?) {
        screenOffGate = armed
    }

    fun postScreenOffGateArmed(armed: Boolean) = screenOffGatePoster.post(armed)

    /** A fresh service, or sign-out: no OCR requested, and the screen-off gate armed. */
    fun postInitialScreenAndOcrFlags() {
        postOcrRequested(false)
        postScreenOffGateArmed(true)
    }

    private val zippedFileNames = ConcurrentHashMap.newKeySet<String>()

    /**
     * Records that a screenshot file went into a zip in this process. Returns false when the name
     * was already recorded, which the zip worker logs as a duplicate. Never cleared.
     */
    fun recordZippedFileName(fileName: String): Boolean = zippedFileNames.add(fileName)

    private val ocrRequestedPoster = MainThreadPoster<Boolean> { v -> _ocrRequested.value = v }
    private val screenOffGatePoster = MainThreadPoster<Boolean> { setScreenOffGateArmed(it) }
    private val runningPoster = MainThreadPoster<Boolean> { setRunning(it) }
    private val pausedPoster = MainThreadPoster<Boolean> { setPaused(it) }
    private val pausedTimerPoster = MainThreadPoster<String> { setPausedTimer(it) }
    private val pauseTimingPoster = MainThreadPoster<Long> { v -> _runState.update { it.copy(pauseTiming = v) } }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** Runs a posted write. The main looper in the app; tests replace it. */
    internal var postToMain: (Runnable) -> Unit = { mainHandler.post(it) }

    /**
     * `LiveData.postValue` semantics for one field: posts made before the main thread runs the
     * write are merged, and the write applies the latest one.
     */
    private inner class MainThreadPoster<T>(private val apply: (T) -> Unit) {
        private val lock = Any()
        private var pending: Any? = NOT_SET

        fun post(value: T) {
            val schedule = synchronized(lock) {
                val idle = pending === NOT_SET
                pending = value
                idle
            }
            if (schedule) postToMain(Runnable { write() })
        }

        @Suppress("UNCHECKED_CAST")
        private fun write() {
            val value = synchronized(lock) {
                val v = pending
                pending = NOT_SET
                v
            }
            apply(value as T)
        }
    }

    private companion object {
        val NOT_SET = Any()
        const val DEFAULT_PAUSE_MILLIS = 300_000L
    }
}

/** Upload and capture settings. A null field has not been set yet in this process. */
data class CaptureSettings(
    /** Milliseconds between screenshots, from the frames-per-second setting. */
    val screenshotInterval: Long? = null,
    /** Upload only on an unmetered connection. */
    val uploadOverWifi: Boolean? = null,
    /** Upload only while charging. */
    val uploadOverPower: Boolean? = null,
    /** Battery optimization is disabled for the app, so OCR may run before its 2 hour gap. */
    val optimizeUploads: Boolean? = null
)

/** Service status for diagnostics. Times are epoch milliseconds; 0 means not yet in this process. */
data class ServiceStatus(
    /** Whether the last screenshot zip upload succeeded (CSV uploads are not counted). Null before any. */
    val lastUploadSuccessful: Boolean? = null,
    /**
     * When the latest screenshot zip upload attempt started: the device clock when its S3 path
     * was built, before the request is sent. Not a completion time; CSV uploads do not set it.
     * Null before any.
     */
    val lastUploadTime: Long? = null,
    /** When the last OCR run started. */
    val lastOcrTime: Long = 0L,
    /**
     * When the capture loop last started a screenshot attempt (it skips paused and locked
     * periods). The metric worker warns when it is 30 minutes old.
     */
    val lastIsAliveTime: Long = 0L
)

/** Run and pause state. A null field has not been set yet in this process. */
data class RunState(
    /** Capture is running (true from the virtual display start until a Stop or error ends it). */
    val isRunning: Boolean? = null,
    /** The participant paused capture. */
    val isPaused: Boolean? = null,
    /** Text under the record button: the pause countdown, "Recording", or empty. */
    val pausedTimer: String? = null,
    /** Length of the next pause in milliseconds, chosen in the pause dialog. */
    val pauseTiming: Long? = null
)

/**
 * Counters for the record screen. A null field has not been reported yet in this process, and the
 * screen leaves that view as it is. Only [capturedThisRun] is visible today; the upload counters
 * and progress bar sit in layout groups that are `gone`.
 */
data class UploadProgress(
    /** Restricted-app placeholder rows the service produced since it last reset (shown in `tvUpdates`). */
    val capturedThisRun: Int? = null,
    /** All screenshots uploaded, from the upload history table. */
    val uploadedTotal: Int? = null,
    /** Files in the most recent zip batch (shown under the "this week" label). */
    val lastBatchUploaded: Int? = null,
    /** Screenshots waiting in zip files that have not been uploaded. */
    val notUploaded: Int? = null,
    /** Progress of the current upload run, from 0.0 to 1.0. */
    val uploadFractionComplete: Double? = null
)
