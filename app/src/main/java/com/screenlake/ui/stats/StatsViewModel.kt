package com.screenlake.ui.stats

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asFlow
import androidx.lifecycle.viewModelScope
import com.screenlake.data.model.AppStat
import com.screenlake.data.model.ScreenshotCounts
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.ScreenshotRepository
import com.screenlake.data.repository.ServiceStatus
import com.screenlake.data.repository.SettingsRepository
import com.screenlake.di.DefaultDispatcher
import com.screenlake.recorder.services.ZipFileWorker
import com.screenlake.recorder.viewmodels.WorkerProgressManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/** What the stats screen shows. */
data class StatsUiState(
    val counts: ScreenshotCounts = ScreenshotCounts(),
    /** Screenshots per app, with app labels. */
    val byApp: List<AppStat> = emptyList(),
    val status: ServiceStatus = ServiceStatus(),
    val ocrRequested: Boolean? = null,
    /** Null until the first scan finishes. */
    val fileCounts: FileCounts? = null,
    /** A zip or upload is queued or running, or was just asked for: the upload button waits. */
    val uploadBusy: Boolean = false,
    /** Whether the link to the upload log shows. */
    val uploadLogLinkShown: Boolean = false,
    /** The stored battery optimization choice; null while it loads (the switch is off meanwhile). */
    val batteryOptimizationDisabled: Boolean? = null
)

sealed interface StatsEffect {
    /** Recording is stopped, so only screenshots that already have their text were queued. */
    data object UploadQueuedWhileStopped : StatsEffect

    /** The zip and upload could not be queued; the button is usable again. */
    data object UploadQueueFailed : StatsEffect
}

/**
 * The stats screen (AC-1557 step 5.1): screenshot counters, screenshots per app, stored file
 * counts, the upload button and the battery optimization switch. Work runs only while the screen
 * is shown (the state is shared while subscribed).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class StatsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    screenshotRepository: ScreenshotRepository,
    private val captureState: CaptureStateRepository,
    private val settingsRepository: SettingsRepository,
    private val sources: StatsSources,
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher
) : ViewModel() {

    private val _effects = Channel<StatsEffect>(Channel.BUFFERED)
    val effects: Flow<StatsEffect> = _effects.receiveAsFlow()

    // Test seam for the zip request made while recording is stopped.
    internal var enqueueZipThenUpload: () -> Unit = { ZipFileWorker.enqueueThenUpload(context) }

    /** Bumped when an upload finishes, to rescan the files at once. */
    private val refresh = MutableStateFlow(0)

    /** Set by a tap on upload until the work it asked for shows up (or not) in the busy state. */
    private val uploadTapped = MutableStateFlow(false)
    private var tapTimeout: Job? = null

    private val batteryOptimizationDisabled = MutableStateFlow<Boolean?>(null)

    /** App labels by package, for the life of the ViewModel. */
    private val appLabels = ConcurrentHashMap<String, String>()

    // No timeout of its own: the state's timeout already covers a rotation.
    private val stats = screenshotRepository.observeStats()
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(), replay = 1)

    private val byApp = stats.map { it.byApp }
        .distinctUntilChanged()
        .mapLatest { list ->
            withContext(defaultDispatcher) {
                list.map { AppStat(appLabels.getOrPut(it.appPackage) { sources.appLabel(it.appPackage) }, it.count) }
            }
        }
        .onStart { emit(emptyList()) }

    /** File counts now, then every [FILE_COUNT_REFRESH_MS]; a refresh restarts a scan in progress. */
    private val fileCounts = refresh.flatMapLatest {
        flow {
            while (true) {
                emit(sources.countFiles())
                delay(FILE_COUNT_REFRESH_MS)
            }
        }
    }.onStart<FileCounts?> { emit(null) }

    private val uploadBusy = run {
        var wasBusy = false
        combine(captureState.ocrRequested, sources.uploadWorkBusy) { ocr, work -> ocr == true || work }
            .distinctUntilChanged()
            .onEach { busy ->
                // Only busy ends a tap's wait: an idle reading (such as the flows' first one,
                // which can arrive after the tap) says nothing about the work it asked for.
                // A failed queue and the tap timeout cover work that never shows up.
                if (busy) {
                    tapTimeout?.cancel()
                    uploadTapped.value = false
                }
                // An upload finished: rescan the files now.
                if (wasBusy && !busy) refresh.value++
                wasBusy = busy
            }
            .onStart { emit(false) }
            .let { busy -> combine(busy, uploadTapped) { b, tapped -> b || tapped } }
    }

    private val hasUploadLog = WorkerProgressManager.progressUpdates.asFlow().map { !it.isNullOrBlank() }
        .onStart { emit(false) }

    val state: StateFlow<StatsUiState> = combine(
        combine(stats, byApp, captureState.status) { s, apps, status -> Triple(s.counts, apps, status) },
        combine(captureState.ocrRequested, fileCounts, uploadBusy) { ocr, files, busy -> Triple(ocr, files, busy) },
        hasUploadLog,
        batteryOptimizationDisabled
    ) { (counts, apps, status), (ocr, files, busy), hasLog, battery ->
        StatsUiState(
            counts = counts,
            byApp = apps,
            status = status,
            ocrRequested = ocr,
            fileCounts = files,
            uploadBusy = busy,
            uploadLogLinkShown = ocr == true || hasLog,
            batteryOptimizationDisabled = battery
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), StatsUiState())

    /**
     * OCR requested or upload work queued or running, followed for as long as the screen's
     * ViewModel lives and independent of the stats queries, so a tap can be refused before
     * the screen's state has loaded. A second request would clear the running upload's log.
     * Null until the first reading: an upload already running is not known yet, so a tap then
     * is refused too (the first reading comes quickly).
     */
    private val workBusy = MutableStateFlow<Boolean?>(null)

    init {
        viewModelScope.launch {
            combine(captureState.ocrRequested, sources.uploadWorkBusy) { ocr, work -> ocr == true || work }
                .collect { workBusy.value = it }
        }
        viewModelScope.launch {
            // Loaded before the switch can be used, so a tap during a slow load is not overwritten.
            batteryOptimizationDisabled.value = settingsRepository.isBatteryOptimizationDisabled()
        }
    }

    fun onUploadClicked() {
        // Checked and set at once, so two quick taps (even before the state has loaded) ask once.
        if (workBusy.value != false || state.value.uploadBusy ||
            !uploadTapped.compareAndSet(expect = false, update = true)
        ) {
            return
        }
        // If the work it asked for never shows as busy (it failed to queue, or ran and finished
        // between readings), the button is usable again after a while.
        tapTimeout?.cancel()
        tapTimeout = viewModelScope.launch {
            delay(UPLOAD_TAP_TIMEOUT_MS)
            uploadTapped.value = false
        }
        WorkerProgressManager.clear()
        if (captureState.isRunning == true) {
            WorkerProgressManager.updateProgress("Manual OCR zip and upload requested.")
            captureState.postOcrRequested(true)
        } else {
            // OCR runs in the recording service, so with recording stopped only screenshots that
            // already have their text are zipped; the rest upload after recording restarts.
            WorkerProgressManager.updateProgress("Manual zip and upload requested while recording is stopped.")
            val queued = try {
                enqueueZipThenUpload()
                true
            } catch (e: Exception) {
                Timber.tag(TAG).e("Could not queue the zip and upload: %s", e.javaClass.simpleName)
                false
            }
            if (!queued) {
                tapTimeout?.cancel()
                uploadTapped.value = false
                _effects.trySend(StatsEffect.UploadQueueFailed)
                return
            }
            _effects.trySend(StatsEffect.UploadQueuedWhileStopped)
        }
    }

    fun onBatteryOptimizationChanged(disabled: Boolean) {
        if (batteryOptimizationDisabled.value == null || batteryOptimizationDisabled.value == disabled) return
        batteryOptimizationDisabled.value = disabled
        captureState.setOptimizeUploads(disabled)
        // App-scoped save: leaving this screen does not cancel it.
        settingsRepository.setBatteryOptimizationDisabled(disabled)
    }

    internal companion object {
        const val FILE_COUNT_REFRESH_MS = 5_000L

        /** How long a tap keeps the upload button busy if its work never shows up. */
        const val UPLOAD_TAP_TIMEOUT_MS = 30_000L
        const val TAG = "StatsViewModel"

        /** Keeps the work going across a rotation, but not when the screen is left. */
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
